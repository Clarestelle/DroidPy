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
 *
 * Python runs in-process through JNI. A loopback socket carries framed stdout/stderr back to the
 * bridge and terminal input to Python's stdin; no downloaded executable or child process is used.
 */
internal class OfficialPythonRuntimeSession(
    private val initializeRuntime: () -> String,
    private val executeCode: (String) -> Int,
    private val interruptRuntime: () -> Unit
) : Closeable {
    private val runtimeExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "DroidPy-Official-CPython").apply { isDaemon = true }
    }
    private val stateLock = Any()
    private val inputLock = Any()
    private val closed = AtomicBoolean(false)

    @Volatile private var initializedVersion: String? = null
    @Volatile private var activeSocket: Socket? = null
    @Volatile private var executionActive = false

    fun initialize(): String {
        check(!closed.get()) { "Official Python runtime session is closed" }
        initializedVersion?.let { return it }
        val version = runtimeExecutor.submit<String> {
            initializedVersion ?: initializeRuntime().also { initializedVersion = it }
        }.get(90, TimeUnit.SECONDS)
        require(version.isNotBlank()) { "Official CPython initialization returned an empty version" }
        return version
    }

    /** Execute a workspace script on the dedicated interpreter thread. */
    fun execute(
        script: File,
        workingDirectory: File,
        arguments: List<String> = emptyList(),
        bridgeUrl: String = "",
        bridgeToken: String = "",
        onOutput: (String) -> Unit
    ): Int {
        initialize()
        check(!closed.get()) { "Official Python runtime session is closed" }
        val scriptFile = script.canonicalFile
        val workDir = workingDirectory.canonicalFile
        require(scriptFile.isFile) { "Python script does not exist: ${scriptFile.name}" }
        require(workDir.isDirectory) { "Python working directory is missing" }

        synchronized(stateLock) {
            check(!executionActive) { "Official CPython is already executing a script" }
            executionActive = true
        }

        var server: ServerSocket? = null
        var execution: java.util.concurrent.Future<Int>? = null
        var connection: Socket? = null
        var scriptExitCode = 1
        try {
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
            try { execution?.cancel(true) } catch (_: Exception) {}
            throw error
        } finally {
            synchronized(stateLock) {
                if (activeSocket === connection) activeSocket = null
                executionActive = false
            }
            try { connection?.close() } catch (_: Exception) {}
            try { server?.close() } catch (_: Exception) {}
        }
    }

    /** Send terminal input to the embedded interpreter's sys.stdin. */
    fun writeInput(data: String) {
        val socket = activeSocket ?: throw IllegalStateException("No active embedded Python script")
        synchronized(inputLock) {
            val output = socket.getOutputStream()
            output.write(data.toByteArray(StandardCharsets.UTF_8))
            output.flush()
        }
    }

    /** Request KeyboardInterrupt and close stdin so a blocked input() can also return. */
    fun interrupt() {
        if (!executionActive) return
        try {
            interruptRuntime()
        } finally {
            try { activeSocket?.shutdownOutput() } catch (_: Exception) {}
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        interrupt()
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

            class _DroidPyInput:
                encoding = "utf-8"
                errors = "replace"
                buffer = _droidpy_input
                def read(self, size=-1):
                    data = self.buffer.read(size)
                    return data.decode("utf-8", "replace")
                def readline(self, size=-1):
                    data = self.buffer.readline(size)
                    return data.decode("utf-8", "replace")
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
                    _droidpy_output.write(str(error.code) + "\n")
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
    }
}
