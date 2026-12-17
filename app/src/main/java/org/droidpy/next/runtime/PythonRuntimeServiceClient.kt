package org.droidpy.next.runtime

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.os.SystemClock
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import org.json.JSONArray
import org.json.JSONObject

/**
 * Main-process proxy for the official CPython session hosted by LongTaskService in :python.
 *
 * Binding callbacks and replies are handled asynchronously. Blocking session methods reject
 * calls from the UI thread so a pending ServiceConnection callback can never deadlock it.
 * Only app-private paths and primitive Bundle payloads cross the Binder boundary.
 */
internal class PythonRuntimeServiceClient(
    context: Context,
    private val runtimePrefix: File,
    private val expectedMinorVersion: String
) : PythonRuntimeSession {
    private val appContext = context.applicationContext
    private val privateRoot = appContext.filesDir.canonicalFile
    private val runnerDirectory = File(privateRoot, "droidpy_ipc").apply { mkdirs() }
    private val closed = AtomicBoolean(false)
    private val executionLock = ReentrantLock(true)
    private val lastPingAt = AtomicLong(0L)
    @Volatile private var inputReady = false
    @Volatile private var remote: Messenger? = null
    @Volatile private var binding = false
    private var connectionLatch: CountDownLatch? = null
    private val connectionLock = Any()
    private val pending = ConcurrentHashMap<String, (Message) -> Unit>()
    private val replyThread = HandlerThread("DroidPy-Python-IPC").apply { start() }
    private val replyMessenger = Messenger(Handler(replyThread.looper) { message ->
        val id = message.data.getString(PythonRuntimeIpc.KEY_REQUEST_ID).orEmpty()
        pending[id]?.invoke(message)
        true
    })

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            synchronized(connectionLock) {
                remote = service?.let(::Messenger)
                binding = remote != null
                connectionLatch?.countDown()
            }
            if (remote == null) failPending(IllegalStateException("Python service returned no Binder"))
            else requestPingAsync()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            synchronized(connectionLock) {
                remote = null
                binding = false
                connectionLatch?.countDown()
            }
            inputReady = false
            failPending(IllegalStateException("Python service disconnected"))
        }

        override fun onBindingDied(name: ComponentName?) {
            onServiceDisconnected(name)
        }

        override fun onNullBinding(name: ComponentName?) {
            onServiceDisconnected(name)
        }
    }

    override val isInputReady: Boolean
        get() {
            if (!closed.get() && SystemClock.elapsedRealtime() - lastPingAt.get() >= PING_INTERVAL_MS) {
                requestPingAsync()
            }
            return inputReady
        }

    override fun initialize(): String {
        ensureConnected()
        val response = requestOnce(
            PythonRuntimeIpc.MESSAGE_INITIALIZE,
            PythonRuntimeIpc.MESSAGE_INITIALIZED,
            INITIALIZE_TIMEOUT_MS
        ) {
            putString(PythonRuntimeIpc.KEY_RUNTIME_PREFIX, runtimePrefix.canonicalPath)
            putString(PythonRuntimeIpc.KEY_EXPECTED_VERSION, expectedMinorVersion)
        }
        return response.getString(PythonRuntimeIpc.KEY_RUNTIME_VERSION)
            ?.takeIf { it.isNotBlank() }
            ?: error("Python service initialized without reporting its runtime version")
    }

    override fun execute(
        script: File,
        workingDirectory: File,
        arguments: List<String>,
        bridgeUrl: String,
        bridgeToken: String,
        isCancelled: () -> Boolean,
        onOutput: (String) -> Unit,
        onDiagnostic: (JSONObject) -> Unit,
        scriptSearchPaths: List<File>
    ): Int {
        checkNotMainThread()
        executionLock.lockInterruptibly()
        try {
            check(!closed.get()) { "Python service session is closed" }
            val safeScript = requirePrivatePath(script, "script", directory = false)
            val safeWorkingDirectory = requirePrivatePath(workingDirectory, "working directory", directory = true)
            val safeSearchPaths = scriptSearchPaths.map {
                requirePrivatePath(it, "script search path", directory = true)
            }
            require(arguments.size <= MAX_ARGUMENTS && arguments.all { it.length <= MAX_ARGUMENT_LENGTH }) {
                "Python execution arguments exceed the supported size"
            }
            require(bridgeToken.length <= MAX_TOKEN_LENGTH) { "Python bridge token exceeds the supported size" }

            ensureConnected()
            val requestId = UUID.randomUUID().toString()
            val result = CompletableFuture<Int>()
            val accepted = AtomicBoolean(false)
            pending[requestId] = { message ->
                val data = message.data
                when (message.what) {
                    PythonRuntimeIpc.MESSAGE_EXECUTE_ACCEPTED -> {
                        if (!data.getBoolean(PythonRuntimeIpc.KEY_ACCEPTED, false)) {
                            result.completeExceptionally(
                                IllegalStateException(data.getString(PythonRuntimeIpc.KEY_ERROR) ?: "Python execution was rejected")
                            )
                        } else {
                            accepted.set(true)
                        }
                    }
                    PythonRuntimeIpc.MESSAGE_OUTPUT -> {
                        runCatching { onOutput(data.getString(PythonRuntimeIpc.KEY_OUTPUT).orEmpty()) }
                    }
                    PythonRuntimeIpc.MESSAGE_DIAGNOSTIC -> {
                        val json = data.getString(PythonRuntimeIpc.KEY_DIAGNOSTIC_JSON)
                        if (!json.isNullOrBlank()) runCatching { onDiagnostic(JSONObject(json)) }
                    }
                    PythonRuntimeIpc.MESSAGE_EXECUTION_COMPLETED -> {
                        val error = data.getString(PythonRuntimeIpc.KEY_ERROR)
                        if (!error.isNullOrBlank()) {
                            result.completeExceptionally(IllegalStateException(error))
                        } else {
                            result.complete(data.getInt(PythonRuntimeIpc.KEY_EXIT_CODE, 1))
                        }
                    }
                }
            }

            val request = Message.obtain(null, PythonRuntimeIpc.MESSAGE_EXECUTE).apply {
                replyTo = replyMessenger
                data = Bundle().apply {
                    putInt(PythonRuntimeIpc.KEY_PROTOCOL_VERSION, PythonRuntimeIpc.PROTOCOL_VERSION)
                    putString(PythonRuntimeIpc.KEY_REQUEST_ID, requestId)
                    putString(PythonRuntimeIpc.KEY_SCRIPT_PATH, safeScript.canonicalPath)
                    putString(PythonRuntimeIpc.KEY_WORKING_DIRECTORY, safeWorkingDirectory.canonicalPath)
                    putString(PythonRuntimeIpc.KEY_ARGUMENTS_JSON, JSONArray(arguments).toString())
                    putString(
                        PythonRuntimeIpc.KEY_SCRIPT_SEARCH_PATHS_JSON,
                        JSONArray(safeSearchPaths.map { it.canonicalPath }).toString()
                    )
                    putString(PythonRuntimeIpc.KEY_BRIDGE_URL, bridgeUrl)
                    putString(PythonRuntimeIpc.KEY_BRIDGE_TOKEN, bridgeToken)
                }
            }
            try {
                remote?.send(request) ?: error("Python service is not connected")
                val deadline = System.nanoTime() + TimeUnit.HOURS.toNanos(MAX_EXECUTION_HOURS)
                var interruptSent = false
                while (true) {
                    if (!interruptSent && isCancelled()) {
                        interruptSent = true
                        runCatching { interrupt(closeInput = true) }
                    }
                    if (System.nanoTime() >= deadline) {
                        runCatching { interrupt(closeInput = true) }
                        throw TimeoutException("Python service execution exceeded its maximum duration")
                    }
                    try {
                        return result.get(EXECUTION_POLL_MS, TimeUnit.MILLISECONDS)
                    } catch (_: TimeoutException) {
                        // Poll cancellation without blocking the Messenger reply thread.
                    } catch (error: ExecutionException) {
                        throw (error.cause ?: error)
                    }
                }
            } finally {
                pending.remove(requestId)
            }
        } finally {
            executionLock.unlock()
        }
    }

    override fun executeSource(source: String, workingDirectory: File, onOutput: (String) -> Unit): Int {
        val workDir = requirePrivatePath(workingDirectory, "source working directory", directory = true)
        return withRunner("source", source) { runner ->
            execute(runner, workDir, onOutput = onOutput)
        }
    }

    override fun executeModule(
        module: String,
        arguments: List<String>,
        workingDirectory: File,
        moduleSearchPaths: List<File>,
        bridgeUrl: String,
        bridgeToken: String,
        isCancelled: () -> Boolean,
        onOutput: (String) -> Unit
    ): Int {
        require(MODULE_NAME_PATTERN.matches(module)) { "Invalid Python module name" }
        val workDir = requirePrivatePath(workingDirectory, "module working directory", directory = true)
        val searchPaths = moduleSearchPaths.map {
            requirePrivatePath(it, "module search path", directory = true)
        }
        val source = buildModuleRunnerSource(module, arguments, searchPaths)
        return withRunner("module", source) { runner ->
            execute(
                script = runner,
                workingDirectory = workDir,
                bridgeUrl = bridgeUrl,
                bridgeToken = bridgeToken,
                isCancelled = isCancelled,
                onOutput = onOutput
            )
        }
    }

    override fun writeInput(data: String) {
        requestOnce(PythonRuntimeIpc.MESSAGE_WRITE_INPUT, PythonRuntimeIpc.MESSAGE_INPUT_WRITTEN) {
            putString(PythonRuntimeIpc.KEY_INPUT, data)
        }
    }

    override fun setPaused(paused: Boolean): Boolean {
        val response = requestOnce(PythonRuntimeIpc.MESSAGE_SET_PAUSED, PythonRuntimeIpc.MESSAGE_PAUSE_CHANGED) {
            putBoolean(PythonRuntimeIpc.KEY_PAUSED, paused)
        }
        return response.getBoolean(PythonRuntimeIpc.KEY_ACCEPTED, false)
    }

    override fun interrupt(closeInput: Boolean): Boolean {
        val response = requestOnce(PythonRuntimeIpc.MESSAGE_INTERRUPT, PythonRuntimeIpc.MESSAGE_INTERRUPTED) {
            putBoolean(PythonRuntimeIpc.KEY_CLOSE_INPUT, closeInput)
        }
        return response.getBoolean(PythonRuntimeIpc.KEY_ACCEPTED, false)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        inputReady = false
        if (remote != null) {
            runCatching {
                requestOnce(
                    PythonRuntimeIpc.MESSAGE_CLOSE,
                    PythonRuntimeIpc.MESSAGE_CLOSED,
                    CLOSE_TIMEOUT_MS
                )
            }
        }
        synchronized(connectionLock) {
            if (binding || remote != null) {
                runCatching { appContext.unbindService(serviceConnection) }
            }
            remote = null
            binding = false
            connectionLatch?.countDown()
        }
        failPending(IllegalStateException("Python service session is closed"))
        replyThread.quitSafely()
    }

    private fun withRunner(prefix: String, source: String, action: (File) -> Int): Int {
        check(!closed.get()) { "Python service session is closed" }
        require(runnerDirectory.canonicalFile.toPath().startsWith(privateRoot.toPath())) {
            "Python IPC runner directory escaped app-private storage"
        }
        val runner = File.createTempFile(".droidpy-$prefix-", ".py", runnerDirectory)
        return try {
            runner.writeText(source, StandardCharsets.UTF_8)
            action(runner)
        } finally {
            runCatching { runner.delete() }
        }
    }

    private fun requirePrivatePath(file: File, label: String, directory: Boolean): File {
        require(!java.nio.file.Files.isSymbolicLink(file.toPath())) { "Python $label cannot be a symbolic link" }
        val canonical = file.canonicalFile
        require(canonical != privateRoot && canonical.toPath().startsWith(privateRoot.toPath())) {
            "Python $label must remain inside app-private storage"
        }
        require(if (directory) canonical.isDirectory else canonical.isFile) { "Python $label is missing" }
        return canonical
    }

    private fun ensureConnected() {
        check(!closed.get()) { "Python service session is closed" }
        checkNotMainThread()
        val latch: CountDownLatch
        synchronized(connectionLock) {
            if (remote != null) return
            if (!binding) {
                binding = true
                connectionLatch = CountDownLatch(1)
                val started = runCatching {
                    appContext.bindService(
                        Intent(appContext, LongTaskService::class.java),
                        serviceConnection,
                        Context.BIND_AUTO_CREATE
                    )
                }.getOrDefault(false)
                if (!started) {
                    binding = false
                    connectionLatch?.countDown()
                }
            }
            latch = connectionLatch ?: error("Python service binding was not initialized")
        }
        check(latch.await(BIND_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            "Timed out waiting for the isolated Python service to bind"
        }
        check(remote != null) { "Unable to bind the isolated Python service" }
    }

    private fun requestOnce(
        what: Int,
        expectedReply: Int,
        timeoutMs: Long = REQUEST_TIMEOUT_MS,
        populate: Bundle.() -> Unit = {}
    ): Bundle {
        ensureConnected()
        val requestId = UUID.randomUUID().toString()
        val future = CompletableFuture<Bundle>()
        pending[requestId] = { message ->
            if (message.what != expectedReply) {
                future.completeExceptionally(IllegalStateException("Unexpected Python service reply"))
            } else {
                val data = message.data
                if (data.getInt(PythonRuntimeIpc.KEY_PROTOCOL_VERSION, -1) != PythonRuntimeIpc.PROTOCOL_VERSION) {
                    future.completeExceptionally(IllegalStateException("Python service IPC protocol mismatch"))
                } else if (data.containsKey(PythonRuntimeIpc.KEY_ACCEPTED) &&
                    !data.getBoolean(PythonRuntimeIpc.KEY_ACCEPTED)
                ) {
                    future.completeExceptionally(
                        IllegalStateException(data.getString(PythonRuntimeIpc.KEY_ERROR) ?: "Python service request was rejected")
                    )
                } else {
                    future.complete(data)
                }
            }
        }
        try {
            val request = Message.obtain(null, what).apply {
                replyTo = replyMessenger
                data = Bundle().apply {
                    putInt(PythonRuntimeIpc.KEY_PROTOCOL_VERSION, PythonRuntimeIpc.PROTOCOL_VERSION)
                    putString(PythonRuntimeIpc.KEY_REQUEST_ID, requestId)
                    populate()
                }
            }
            remote?.send(request) ?: error("Python service is not connected")
            return future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (error: ExecutionException) {
            throw (error.cause ?: error)
        } finally {
            pending.remove(requestId)
        }
    }

    private fun requestPingAsync() {
        if (closed.get() || remote == null) return
        val now = SystemClock.elapsedRealtime()
        val previous = lastPingAt.get()
        if (now - previous < PING_INTERVAL_MS || !lastPingAt.compareAndSet(previous, now)) return
        val requestId = UUID.randomUUID().toString()
        pending[requestId] = { message ->
            pending.remove(requestId)
            val data = message.data
            val processName = data.getString(PythonRuntimeIpc.KEY_PROCESS_NAME).orEmpty()
            val expectedProcess = appContext.packageName + ":python"
            inputReady = message.what == PythonRuntimeIpc.MESSAGE_PONG &&
                data.getInt(PythonRuntimeIpc.KEY_PROTOCOL_VERSION, -1) == PythonRuntimeIpc.PROTOCOL_VERSION &&
                processName == expectedProcess &&
                data.getInt(PythonRuntimeIpc.KEY_PROCESS_ID, -1) > 0 &&
                data.getBoolean(PythonRuntimeIpc.KEY_INPUT_READY, false)
        }
        val request = Message.obtain(null, PythonRuntimeIpc.MESSAGE_PING).apply {
            replyTo = replyMessenger
            data = Bundle().apply {
                putInt(PythonRuntimeIpc.KEY_PROTOCOL_VERSION, PythonRuntimeIpc.PROTOCOL_VERSION)
                putString(PythonRuntimeIpc.KEY_REQUEST_ID, requestId)
            }
        }
        try {
            remote?.send(request) ?: pending.remove(requestId)
        } catch (_: RemoteException) {
            pending.remove(requestId)
            inputReady = false
        }
    }

    private fun failPending(error: Throwable) {
        pending.values.toList().forEach { callback ->
            // Each callback owns its future; a synthetic failure message preserves the normal path.
            runCatching {
                val message = Message.obtain(null, -1).apply {
                    data = Bundle().apply { putString(PythonRuntimeIpc.KEY_ERROR, error.message) }
                }
                callback(message)
            }
        }
        pending.clear()
    }

    private fun checkNotMainThread() {
        check(Looper.myLooper() != Looper.getMainLooper()) {
            "Python runtime IPC must not block the Android main thread"
        }
    }

    private fun buildModuleRunnerSource(module: String, arguments: List<String>, paths: List<File>): String {
        val argv = (listOf(module) + arguments).joinToString(", ") { pythonLiteral(it) }
        val searchPaths = paths.joinToString(", ") { pythonLiteral(it.canonicalPath) }
        val pipExecution = if (module != "pip") {
            "runpy.run_module(${pythonLiteral(module)}, run_name=\"__main__\")"
        } else if (arguments.firstOrNull() == "install" && "--target" in arguments) {
            """
            import contextlib
            _droidpy_pip_install = sys.modules.get("pip._internal.commands.install")
            if _droidpy_pip_install is None:
                import pip._internal.commands.install as _droidpy_pip_install
            _droidpy_pip_install._ACTIVE_INSTALLATIONS.clear()
            _droidpy_import_blocker = getattr(_droidpy_pip_install, "_IMPORT_BLOCKER", None)
            if _droidpy_import_blocker is not None:
                sys.meta_path[:] = [finder for finder in sys.meta_path if finder is not _droidpy_import_blocker]
            _droidpy_original_prevent_further_imports = _droidpy_pip_install._prevent_further_imports
            _droidpy_pip_install._prevent_further_imports = lambda **_kwargs: contextlib.nullcontext()
            try:
                from pip._internal.cli.main import main as _droidpy_pip_main
                raise SystemExit(_droidpy_pip_main(sys.argv[1:]))
            finally:
                _droidpy_pip_install._ACTIVE_INSTALLATIONS.clear()
                _droidpy_import_blocker = getattr(_droidpy_pip_install, "_IMPORT_BLOCKER", None)
                if _droidpy_import_blocker is not None:
                    sys.meta_path[:] = [finder for finder in sys.meta_path if finder is not _droidpy_import_blocker]
                _droidpy_pip_install._prevent_further_imports = _droidpy_original_prevent_further_imports
            """.trimIndent()
        } else {
            """
            _droidpy_original_meta_path = list(sys.meta_path)
            try:
                from pip._internal.cli.main import main as _droidpy_pip_main
                raise SystemExit(_droidpy_pip_main(sys.argv[1:]))
            finally:
                sys.meta_path[:] = _droidpy_original_meta_path
            """.trimIndent()
        }
        return """
            import runpy
            import sys
            sys.path[:0] = [$searchPaths]
            sys.argv = [$argv]
            $pipExecution
        """.trimIndent()
    }

    private fun pythonLiteral(value: String): String =
        "'" + value.replace("\\", "\\\\")
            .replace("'", "\\'")
            .replace("\n", "\\n")
            .replace("\r", "\\r") + "'"

    companion object {
        private const val BIND_TIMEOUT_MS = 15_000L
        private const val REQUEST_TIMEOUT_MS = 30_000L
        private const val INITIALIZE_TIMEOUT_MS = 90_000L
        private const val CLOSE_TIMEOUT_MS = 10_000L
        private const val PING_INTERVAL_MS = 250L
        private const val EXECUTION_POLL_MS = 100L
        private const val MAX_EXECUTION_HOURS = 24L
        private const val MAX_ARGUMENTS = 128
        private const val MAX_ARGUMENT_LENGTH = 8192
        private const val MAX_TOKEN_LENGTH = 256
        private val MODULE_NAME_PATTERN = Regex("^[A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z_][A-Za-z0-9_]*)*$")
    }
}
