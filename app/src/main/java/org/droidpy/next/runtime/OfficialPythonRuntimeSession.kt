package org.droidpy.next.runtime

import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Owns the process-scoped embedded interpreter thread and its bidirectional terminal transport.
 * Python runs in-process through JNI; a loopback socket carries stdout/stderr and stdin.
 */
internal class OfficialPythonRuntimeSession(
    private val initializeRuntime: () -> String,
    private val executeCode: (String) -> Int,
    private val interruptRuntime: () -> Unit
) : Closeable {
    private val runtimeExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "DroidPy-Official-CPython").apply { isDaemon = true }
    }
    // A fair lock serializes every script, pip command, and inventory probe that
    // enters through execute/executeSource/executeModule on this process-scoped JNI VM.
    private val executionLock = java.util.concurrent.locks.ReentrantLock(true)
    private val stateLock = Any()
    private val inputLock = Any()
    private val closed = AtomicBoolean(false)
    private val pendingInterrupt = AtomicBoolean(false)
    private val pendingInputClose = AtomicBoolean(false)

    @Volatile private var initializedVersion: String? = null
    @Volatile private var activeSocket: Socket? = null
    @Volatile private var executionActive = false

    val isInputReady: Boolean
        get() = activeSocket != null

    fun initialize(): String {
        check(!closed.get()) { "Official Python runtime session is closed" }
        initializedVersion?.let { return it }
        val version = runtimeExecutor.submit<String> {
            initializedVersion ?: initializeRuntime().also { initializedVersion = it }
        }.get(90, TimeUnit.SECONDS)
        require(version.isNotBlank()) { "Official CPython initialization returned an empty version" }
        return version
    }

    fun execute(
        script: File,
        workingDirectory: File,
        arguments: List<String> = emptyList(),
        bridgeUrl: String = "",
        bridgeToken: String = "",
        isCancelled: () -> Boolean = { false },
        onOutput: (String) -> Unit
    ): Int {
        executionLock.lock()
        try {
            check(!closed.get()) { "Official Python runtime session is closed" }
            val scriptFile = script.canonicalFile
        val workDir = workingDirectory.canonicalFile
        require(scriptFile.isFile) { "Python script does not exist: ${scriptFile.name}" }
        require(workDir.isDirectory) { "Python working directory is missing" }

        var server: ServerSocket? = null
        var execution: java.util.concurrent.Future<Int>? = null
        var connection: Socket? = null
        var scriptExitCode = 1
        try {
            synchronized(stateLock) { executionActive = true }
            if (isCancelled()) return 130
            initialize()
            // A Stop received during runtime initialization cancels this script before it starts.
            if (isCancelled() || pendingInterrupt.compareAndSet(true, false)) {
                pendingInputClose.set(false)
                return 130
            }

            val localServer = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).apply {
                soTimeout = ACCEPT_POLL_MS
            }
            server = localServer
            val source = buildBootstrap(
                port = localServer.localPort,
                scriptPath = scriptFile.absolutePath,
                workingDirectory = workDir.absolutePath,
                arguments = arguments,
                bridgeUrl = bridgeUrl,
                bridgeToken = bridgeToken
            )
            val localExecution = runtimeExecutor.submit<Int> { executeCode(source) }
            execution = localExecution

            val acceptDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(STARTUP_TIMEOUT_SECONDS)
            while (connection == null) {
                try {
                    connection = localServer.accept()
                } catch (_: SocketTimeoutException) {
                    if (localExecution.isDone) {
                        val nativeResult = localExecution.get()
                        throw IllegalStateException(
                            "Embedded CPython returned before opening its terminal channel (status=$nativeResult)"
                        )
                    }
                    if (System.nanoTime() >= acceptDeadline) {
                        throw IOException("Timed out waiting for embedded CPython to open its terminal channel")
                    }
                }
            }
            connection.tcpNoDelay = true
            synchronized(stateLock) { activeSocket = connection }
            if (isCancelled()) {
                pendingInterrupt.set(true)
                pendingInputClose.set(true)
            }
            if (pendingInterrupt.compareAndSet(true, false)) interruptRuntime()
            if (pendingInputClose.compareAndSet(true, false)) connection.shutdownOutput()

            val input = DataInputStream(connection.getInputStream())
            while (true) {
                val frameType = try {
                    input.readUnsignedByte().toChar()
                } catch (_: EOFException) {
                    break
                }
                when (frameType) {
                    OUTPUT_FRAME -> {
                        val length = input.readInt()
                        if (length !in 0..MAX_OUTPUT_FRAME_BYTES) {
                            throw IOException("Embedded Python returned an invalid output frame length")
                        }
                        val bytes = ByteArray(length)
                        input.readFully(bytes)
                        if (bytes.isNotEmpty()) onOutput(String(bytes, StandardCharsets.UTF_8))
                    }
                    EXIT_FRAME -> {
                        scriptExitCode = input.readInt()
                        break
                    }
                    else -> throw IOException("Embedded Python returned an unknown terminal frame")
                }
            }

            val nativeResult = localExecution.get(EXECUTION_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            return if (nativeResult == 0) scriptExitCode else if (scriptExitCode == 0) 1 else scriptExitCode
        } catch (error: Exception) {
            if (executionActive && initializedVersion != null) {
                try { interruptRuntime() } catch (_: Exception) {}
            }
            try { execution?.cancel(true) } catch (_: Exception) {}
            throw error
        } finally {
            synchronized(stateLock) {
                if (activeSocket === connection) activeSocket = null
                executionActive = false
            }
            try { connection?.close() } catch (_: Exception) {}
            try { server?.close() } catch (_: Exception) {}
            pendingInterrupt.set(false)
            pendingInputClose.set(false)
            executionLock.unlock()
        }
        } catch (error: Exception) {
            // The lock is acquired before entering the execution body; ensure any
            // validation or setup failure after acquisition cannot strand the queue.
            if (executionLock.isHeldByCurrentThread) executionLock.unlock()
            throw error
        }
    }

    /** Execute generated, trusted Python source through the same isolated runtime channel. */
    fun executeSource(
        source: String,
        workingDirectory: File,
        onOutput: (String) -> Unit
    ): Int {
        val workDir = workingDirectory.canonicalFile
        require(workDir.isDirectory) { "Python source working directory is missing" }
        val runner = File.createTempFile(".droidpy-source-", ".py", workDir)
        return try {
            runner.writeText(source, StandardCharsets.UTF_8)
            execute(
                script = runner,
                workingDirectory = workDir,
                onOutput = onOutput
            )
        } finally {
            try { runner.delete() } catch (_: Exception) {}
        }
    }

    /**
     * Execute a Python module as if it had been invoked with `python -m <module>`.
     * Arguments are passed as Python argv values, never through a shell command.
     */
    fun executeModule(
        module: String,
        arguments: List<String>,
        workingDirectory: File,
        moduleSearchPaths: List<File> = emptyList(),
        bridgeUrl: String = "",
        bridgeToken: String = "",
        isCancelled: () -> Boolean = { false },
        onOutput: (String) -> Unit
    ): Int {
        val workDir = workingDirectory.canonicalFile
        require(workDir.isDirectory) { "Python module working directory is missing" }
        val searchPaths = moduleSearchPaths.map { it.canonicalFile }
        searchPaths.forEach { require(it.isDirectory) { "Python module search path is missing" } }
        val runner = File.createTempFile(".droidpy-module-", ".py", workDir)
        return try {
            runner.writeText(buildModuleRunnerSource(module, arguments, searchPaths), StandardCharsets.UTF_8)
            execute(
                script = runner,
                workingDirectory = workDir,
                bridgeUrl = bridgeUrl,
                bridgeToken = bridgeToken,
                isCancelled = isCancelled,
                onOutput = onOutput
            )
        } finally {
            try { runner.delete() } catch (_: Exception) {}
        }
    }

    /** Build the short in-runtime shim used by executeModule; exposed internally for unit tests. */
    internal fun buildModuleRunnerSource(
        module: String,
        arguments: List<String>,
        moduleSearchPaths: List<File> = emptyList()
    ): String {
        require(MODULE_NAME_PATTERN.matches(module)) { "Invalid Python module name" }
        val argv = (listOf(module) + arguments).joinToString(", ") { pythonLiteral(it) }
        val searchPaths = moduleSearchPaths.joinToString(", ") {
            pythonLiteral(it.canonicalPath)
        }
        return """
            import runpy
            import sys

            sys.path[:0] = [$searchPaths]
            sys.argv = [$argv]
            runpy.run_module(${pythonLiteral(module)}, run_name="__main__")
        """.trimIndent()
    }

    fun writeInput(data: String) {
        val socket = activeSocket ?: throw IllegalStateException("Official Python terminal input is not ready")
        synchronized(inputLock) {
            socket.getOutputStream().write(data.toByteArray(StandardCharsets.UTF_8))
            socket.getOutputStream().flush()
        }
    }

    /** Interrupt the running script; optionally close stdin for a Stop request. */
    fun interrupt(closeInput: Boolean = false): Boolean {
        if (closed.get()) return false
        if (!executionActive) {
            if (initializedVersion == null) {
                pendingInterrupt.set(true)
                if (closeInput) pendingInputClose.set(true)
                return true
            }
            return false
        }

        val socket = activeSocket
        if (socket == null) {
            pendingInterrupt.set(true)
            if (closeInput) pendingInputClose.set(true)
            return true
        }
        return try {
            synchronized(inputLock) {
                socket.getOutputStream().write(byteArrayOf(3, 10))
                socket.getOutputStream().flush()
            }
            interruptRuntime()
            if (closeInput) socket.shutdownOutput()
            true
        } catch (_: Exception) {
            false
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        interrupt(closeInput = true)
        try { activeSocket?.close() } catch (_: Exception) {}
        runtimeExecutor.shutdown()
        if (!runtimeExecutor.awaitTermination(3, TimeUnit.SECONDS)) runtimeExecutor.shutdownNow()
    }

    private fun buildBootstrap(
        port: Int,
        scriptPath: String,
        workingDirectory: String,
        arguments: List<String>,
        bridgeUrl: String,
        bridgeToken: String
    ): String {
        val args = arguments.joinToString(", ") { pythonLiteral(it) }
        return """
            import os
            import runpy
            import socket
            import struct
            import sys
            import traceback

            _droidpy_socket = socket.create_connection(("127.0.0.1", $port), timeout=20)
            _droidpy_socket.settimeout(None)
            _droidpy_input = _droidpy_socket.makefile("rb", buffering=0)

            def _droidpy_send_output(data):
                if data:
                    _droidpy_socket.sendall(b"O" + struct.pack("!I", len(data)) + data)

            class _DroidPyBinaryOutput:
                def write(self, data):
                    raw = bytes(data)
                    _droidpy_send_output(raw)
                    return len(raw)
                def flush(self):
                    pass
                def writable(self):
                    return True

            class _DroidPyTextOutput:
                encoding = "utf-8"
                errors = "replace"
                buffer = _DroidPyBinaryOutput()
                def write(self, value):
                    if isinstance(value, bytes):
                        return self.buffer.write(value)
                    text = str(value)
                    _droidpy_send_output(text.encode("utf-8", "replace"))
                    return len(text)
                def flush(self):
                    pass
                def isatty(self):
                    return True
                def writable(self):
                    return True

            def _droidpy_decode_input(data):
                if b"\\x03" in data:
                    raise KeyboardInterrupt
                return data.decode("utf-8", "replace")

            class _DroidPyInput:
                encoding = "utf-8"
                errors = "replace"
                buffer = _droidpy_input
                def read(self, size=-1):
                    return _droidpy_decode_input(self.buffer.read(size))
                def readline(self, size=-1):
                    return _droidpy_decode_input(self.buffer.readline(size))
                def isatty(self):
                    return True
                def readable(self):
                    return True

            _droidpy_old_stdout = sys.stdout
            _droidpy_old_stderr = sys.stderr
            _droidpy_old_stdin = sys.stdin
            _droidpy_output = _DroidPyTextOutput()
            _droidpy_exit_code = 0
            _droidpy_script = ${pythonLiteral(scriptPath)}
            try:
                os.chdir(${pythonLiteral(workingDirectory)})
                if ${pythonLiteral(bridgeUrl)}:
                    os.environ["DROIDPY_BRIDGE_URL"] = ${pythonLiteral(bridgeUrl)}
                    os.environ["DROIDPY_CRAWLER_MONITOR"] = "1"
                if ${pythonLiteral(bridgeToken)}:
                    os.environ["DROIDPY_BRIDGE_TOKEN"] = ${pythonLiteral(bridgeToken)}
                sys.stdout = _droidpy_output
                sys.stderr = _droidpy_output
                sys.stdin = _DroidPyInput()
                sys.argv = [_droidpy_script, $args]
                if sys.path:
                    sys.path[0] = os.path.dirname(_droidpy_script)
                else:
                    sys.path.insert(0, os.path.dirname(_droidpy_script))
                runpy.run_path(_droidpy_script, run_name="__main__")
            except SystemExit as error:
                if error.code is None:
                    _droidpy_exit_code = 0
                elif isinstance(error.code, int):
                    _droidpy_exit_code = error.code
                else:
                    _droidpy_exit_code = 1
                    _droidpy_output.write(str(error.code) + "\\n")
            except KeyboardInterrupt:
                _droidpy_exit_code = 130
                traceback.print_exc()
            except BaseException:
                _droidpy_exit_code = 1
                traceback.print_exc()
            finally:
                sys.stdout = _droidpy_old_stdout
                sys.stderr = _droidpy_old_stderr
                sys.stdin = _droidpy_old_stdin
                try:
                    _droidpy_socket.sendall(b"E" + struct.pack("!i", _droidpy_exit_code))
                except OSError:
                    pass
                try:
                    _droidpy_input.close()
                except OSError:
                    pass
                try:
                    _droidpy_socket.close()
                except OSError:
                    pass
        """.trimIndent()
    }

    private fun pythonLiteral(value: String): String =
        "'" + value
            .replace("\\", "\\\\")
            .replace("'", "\\'")
            .replace("\n", "\\n")
            .replace("\r", "\\r") + "'"

    companion object {
        private const val OUTPUT_FRAME = 'O'
        private const val EXIT_FRAME = 'E'
        private const val ACCEPT_POLL_MS = 250
        private const val STARTUP_TIMEOUT_SECONDS = 30L
        private const val EXECUTION_TIMEOUT_SECONDS = 24L * 60L * 60L
        private const val MAX_OUTPUT_FRAME_BYTES = 16 * 1024 * 1024
        private val MODULE_NAME_PATTERN = Regex("^[A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z_][A-Za-z0-9_]*)*$")
    }
}
