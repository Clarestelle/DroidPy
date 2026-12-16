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
import org.json.JSONObject

/**
 * Owns the process-scoped embedded interpreter thread and its bidirectional terminal transport.
 * Python runs in-process through JNI; a loopback socket carries stdout/stderr and stdin.
 */
internal class OfficialPythonRuntimeSession(
    private val initializeRuntime: () -> String,
    private val executeCode: (String) -> Int,
    private val interruptRuntime: () -> Unit,
    private val setPausedRuntime: (Boolean) -> Boolean = { false }
) : PythonRuntimeExecutor, Closeable {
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
        onOutput: (String) -> Unit,
        onDiagnostic: (JSONObject) -> Unit = {},
        scriptSearchPaths: List<File> = emptyList()
    ): Int {
        executionLock.lock()
        try {
            check(!closed.get()) { "Official Python runtime session is closed" }
            val scriptFile = script.canonicalFile
        val workDir = workingDirectory.canonicalFile
        val searchPaths = scriptSearchPaths.map { it.canonicalFile }
        searchPaths.forEach { require(it.isDirectory) { "Python script search path is missing" } }
        require(scriptFile.isFile) { "Python script does not exist: ${scriptFile.name}" }
        require(workDir.isDirectory) { "Python working directory is missing" }

        var server: ServerSocket? = null
        var execution: java.util.concurrent.Future<Int>? = null
        var connection: Socket? = null
        var scriptExitCode = 1
        var stdoutBytes = 0L
        var stderrBytes = 0L
        var stdoutFrames = 0
        var stderrFrames = 0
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
                scriptSearchPaths = searchPaths,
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
                    OUTPUT_FRAME, STDERR_FRAME -> {
                        val length = input.readInt()
                        if (length !in 0..MAX_OUTPUT_FRAME_BYTES) {
                            throw IOException("Embedded Python returned an invalid output frame length")
                        }
                        val bytes = ByteArray(length)
                        input.readFully(bytes)
                        if (frameType == OUTPUT_FRAME) {
                            stdoutBytes += length
                            stdoutFrames += 1
                        } else {
                            stderrBytes += length
                            stderrFrames += 1
                        }
                        if (bytes.isNotEmpty()) onOutput(String(bytes, StandardCharsets.UTF_8))
                    }
                    DIAGNOSTIC_FRAME -> {
                        val length = input.readInt()
                        if (length !in 0..MAX_DIAGNOSTIC_FRAME_BYTES) {
                            throw IOException("Embedded Python returned an invalid diagnostic frame length")
                        }
                        val bytes = ByteArray(length)
                        input.readFully(bytes)
                        if (bytes.isNotEmpty()) {
                            runCatching { onDiagnostic(JSONObject(String(bytes, StandardCharsets.UTF_8))) }
                        }
                    }
                    EXIT_FRAME -> {
                        scriptExitCode = input.readInt()
                        break
                    }
                    else -> throw IOException("Embedded Python returned an unknown terminal frame")
                }
            }

            val nativeResult = localExecution.get(EXECUTION_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            runCatching {
                onDiagnostic(
                    JSONObject()
                        .put("event", "output_summary")
                        .put("stdout_bytes", stdoutBytes)
                        .put("stderr_bytes", stderrBytes)
                        .put("stdout_frames", stdoutFrames)
                        .put("stderr_frames", stderrFrames)
                )
            }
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
        }
        } finally {
            // Release the queue lock for every exit path, including validation failures and Errors.
            executionLock.unlock()
        }
    }

    /** Execute generated, trusted Python source through the same isolated runtime channel. */
    override fun executeSource(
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
    override fun executeModule(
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
        val isStagedInstall = module == "pip" &&
            arguments.firstOrNull() == "install" &&
            "--target" in arguments
        val moduleExecution = if (module == "pip") {
            if (isStagedInstall) {
                """
                import contextlib

                # A previous CLI-style pip run may have left its process-exit
                # import guard active in this long-lived JNI interpreter.
                _droidpy_pip_install = sys.modules.get("pip._internal.commands.install")
                if _droidpy_pip_install is None:
                    import pip._internal.commands.install as _droidpy_pip_install
                _droidpy_pip_install._ACTIVE_INSTALLATIONS.clear()
                _droidpy_import_blocker = getattr(
                    _droidpy_pip_install, "_IMPORT_BLOCKER", None
                )
                if _droidpy_import_blocker is not None:
                    sys.meta_path[:] = [
                        finder for finder in sys.meta_path
                        if finder is not _droidpy_import_blocker
                    ]

                # --target writes only to the isolated staging directory, which is
                # deliberately absent from sys.path. Pip's import guard is therefore
                # unnecessary here and is unsafe in an interpreter that stays alive.
                _droidpy_original_prevent_further_imports = (
                    _droidpy_pip_install._prevent_further_imports
                )
                _droidpy_pip_install._prevent_further_imports = (
                    lambda **_kwargs: contextlib.nullcontext()
                )
                try:
                    from pip._internal.cli.main import main as _droidpy_pip_main
                    raise SystemExit(_droidpy_pip_main(sys.argv[1:]))
                finally:
                    # pip 26.3 installs a process-wide audit hook that cannot be
                    # unregistered. Its policy is controlled by this active-token
                    # set, so always release tokens before returning to user code.
                    _droidpy_pip_install._ACTIVE_INSTALLATIONS.clear()
                    _droidpy_import_blocker = getattr(
                        _droidpy_pip_install, "_IMPORT_BLOCKER", None
                    )
                    if _droidpy_import_blocker is not None:
                        sys.meta_path[:] = [
                            finder for finder in sys.meta_path
                            if finder is not _droidpy_import_blocker
                        ]
                    _droidpy_pip_install._prevent_further_imports = (
                        _droidpy_original_prevent_further_imports
                    )
                """.trimIndent()
            } else {
                """
                _droidpy_original_meta_path = list(sys.meta_path)
                try:
                    # Use pip's in-process entry point: unlike cli(), main() releases
                    # its temporary import guard when the command returns.
                    from pip._internal.cli.main import main as _droidpy_pip_main
                    raise SystemExit(_droidpy_pip_main(sys.argv[1:]))
                finally:
                    sys.meta_path[:] = _droidpy_original_meta_path
                """.trimIndent()
            }
        } else {
            "runpy.run_module(${pythonLiteral(module)}, run_name=\"__main__\")"
        }
        val runnerPrefix = """
            import runpy
            import sys

            sys.path[:0] = [$searchPaths]
            sys.argv = [$argv]
        """.trimIndent()
        return "$runnerPrefix\n$moduleExecution"
    }

    fun writeInput(data: String) {
        val socket = activeSocket ?: throw IllegalStateException("Official Python terminal input is not ready")
        synchronized(inputLock) {
            socket.getOutputStream().write(data.toByteArray(StandardCharsets.UTF_8))
            socket.getOutputStream().flush()
        }
    }

    /**
     * Pause or resume the active in-process interpreter without signaling the Android process.
     * The native runtime applies the request at the next Python line event; blocking native
     * extension calls finish before the pause takes effect.
     */
    fun setPaused(paused: Boolean): Boolean {
        if (closed.get() || !executionActive || activeSocket == null) return false
        return runCatching { setPausedRuntime(paused) }.getOrDefault(false)
    }

    /** Interrupt the running script; optionally close stdin for a Stop request. */
    fun interrupt(closeInput: Boolean = false): Boolean =
        if (closed.get()) false else interruptActive(closeInput)

    /** Internal variant also used by close() after it has atomically marked the session closed. */
    private fun interruptActive(closeInput: Boolean): Boolean {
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
        interruptActive(closeInput = true)
        try { activeSocket?.close() } catch (_: Exception) {}
        runtimeExecutor.shutdown()
        if (!runtimeExecutor.awaitTermination(3, TimeUnit.SECONDS)) runtimeExecutor.shutdownNow()
    }

    private fun buildBootstrap(
        port: Int,
        scriptPath: String,
        workingDirectory: String,
        arguments: List<String>,
        scriptSearchPaths: List<File>,
        bridgeUrl: String,
        bridgeToken: String
    ): String {
        val args = arguments.joinToString(", ") { pythonLiteral(it) }
        val searchPaths = scriptSearchPaths.joinToString(", ") { pythonLiteral(it.canonicalPath) }
        return """
            import json
            import os
            import runpy
            import socket
            import struct
            import sys
            import traceback

            _droidpy_socket = socket.create_connection(("127.0.0.1", $port), timeout=20)
            _droidpy_socket.settimeout(None)
            _droidpy_input = _droidpy_socket.makefile("rb", buffering=0)
            def _droidpy_send_frame(frame_type, data):
                if data:
                    _droidpy_socket.sendall(frame_type + struct.pack("!I", len(data)) + data)

            def _droidpy_send_output(data, stream):
                _droidpy_send_frame(b"S" if stream == "stderr" else b"O", data)

            def _droidpy_send_diagnostic(event, **details):
                try:
                    payload = json.dumps(
                        {"event": event, **details},
                        ensure_ascii=True,
                        separators=(",", ":")
                    ).encode("utf-8")
                    _droidpy_send_frame(b"D", payload)
                except OSError:
                    pass

            def _droidpy_system_exit_trace(error):
                # Record only bounded function names and line numbers. Never include
                # source text, absolute paths, argv values, or exception messages.
                frames = []
                current = error.__traceback__
                while current is not None and len(frames) < 8:
                    name = current.tb_frame.f_code.co_name
                    safe_name = "".join(
                        char for char in name
                        if char.isalnum() or char in "._<>-"
                    )[:48]
                    frames.append(safe_name + ":" + str(current.tb_lineno))
                    current = current.tb_next
                return ">".join(frames)

            class _DroidPyBinaryOutput:
                def __init__(self, stream):
                    self.stream = stream
                def write(self, data):
                    raw = bytes(data)
                    _droidpy_send_output(raw, self.stream)
                    return len(raw)
                def flush(self):
                    pass
                def writable(self):
                    return True

            class _DroidPyTextOutput:
                encoding = "utf-8"
                errors = "replace"
                def __init__(self, stream):
                    self.stream = stream
                    self.buffer = _DroidPyBinaryOutput(stream)
                def write(self, value):
                    if isinstance(value, bytes):
                        return self.buffer.write(value)
                    text = str(value)
                    _droidpy_send_output(text.encode("utf-8", "replace"), self.stream)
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
            _droidpy_stdout = _DroidPyTextOutput("stdout")
            _droidpy_stderr = _DroidPyTextOutput("stderr")
            _droidpy_exit_code = 0
            _droidpy_script = ${pythonLiteral(scriptPath)}
            try:
                os.chdir(${pythonLiteral(workingDirectory)})
                if ${pythonLiteral(bridgeUrl)}:
                    os.environ["DROIDPY_BRIDGE_URL"] = ${pythonLiteral(bridgeUrl)}
                    os.environ["DROIDPY_CRAWLER_MONITOR"] = "1"
                if ${pythonLiteral(bridgeToken)}:
                    os.environ["DROIDPY_BRIDGE_TOKEN"] = ${pythonLiteral(bridgeToken)}
                sys.stdout = _droidpy_stdout
                sys.stderr = _droidpy_stderr
                sys.stdin = _DroidPyInput()
                sys.argv = [_droidpy_script, $args]
                if sys.path:
                    sys.path[0] = os.path.dirname(_droidpy_script)
                else:
                    sys.path.insert(0, os.path.dirname(_droidpy_script))
                # Keep the script directory first, then expose this runtime's pip overlay.
                sys.path[1:1] = [$searchPaths]
                runpy.run_path(_droidpy_script, run_name="__main__")
            except SystemExit as error:
                if error.code is None:
                    _droidpy_exit_code = 0
                elif isinstance(error.code, int):
                    _droidpy_exit_code = error.code
                    if error.code != 0:
                        _droidpy_send_diagnostic(
                            "system_exit",
                            exit_code=error.code,
                            exit_trace=_droidpy_system_exit_trace(error)
                        )
                else:
                    _droidpy_exit_code = 1
                    _droidpy_send_diagnostic(
                        "system_exit",
                        exit_code_type=type(error.code).__name__,
                        exit_trace=_droidpy_system_exit_trace(error)
                    )
                    _droidpy_stderr.write(str(error.code) + "\\n")
            except KeyboardInterrupt:
                _droidpy_exit_code = 130
                _droidpy_send_diagnostic("keyboard_interrupt")
                traceback.print_exc(file=_droidpy_stderr)
            except BaseException as error:
                _droidpy_exit_code = 1
                _droidpy_exception_type = type(error).__name__
                if isinstance(error, ModuleNotFoundError):
                    # Record only the bounded import name, never the exception message or paths.
                    _droidpy_missing_module = getattr(error, "name", None)
                    if (
                        isinstance(_droidpy_missing_module, str)
                        and 0 < len(_droidpy_missing_module) <= 96
                        and all(
                            char.isalnum() or char in "._-"
                            for char in _droidpy_missing_module
                        )
                    ):
                        _droidpy_exception_type += "_missing_" + _droidpy_missing_module
                _droidpy_send_diagnostic(
                    "unhandled_exception",
                    exception_type=_droidpy_exception_type
                )
                traceback.print_exc(file=_droidpy_stderr)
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
        private const val STDERR_FRAME = 'S'
        private const val DIAGNOSTIC_FRAME = 'D'
        private const val EXIT_FRAME = 'E'
        private const val MAX_DIAGNOSTIC_FRAME_BYTES = 64 * 1024
        private const val ACCEPT_POLL_MS = 250
        private const val STARTUP_TIMEOUT_SECONDS = 30L
        private const val EXECUTION_TIMEOUT_SECONDS = 24L * 60L * 60L
        private const val MAX_OUTPUT_FRAME_BYTES = 16 * 1024 * 1024
        private val MODULE_NAME_PATTERN = Regex("^[A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z_][A-Za-z0-9_]*)*$")
    }
}