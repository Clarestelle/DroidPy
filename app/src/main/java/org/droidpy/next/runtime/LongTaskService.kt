package org.droidpy.next.runtime

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import androidx.core.app.NotificationCompat
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.droidpy.next.R

/**
 * Foreground-service and Binder boundary for the isolated Python process.
 *
 * Only this process may construct OfficialPythonRuntimeHost and load libpython.
 * Runtime work is serialized off the main thread; Messenger replies retain request IDs.
 */
class LongTaskService : Service() {
    private val runtimeExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "DroidPy-Python-Service").apply { isDaemon = true }
    }

    @Volatile
    private var runtimeHost: OfficialPythonRuntimeHost? = null

    private val activeExecutionId = AtomicReference<String?>(null)
    private val activeExecutionCancelled = AtomicReference<AtomicBoolean?>(null)

    private val incomingMessenger: Messenger by lazy {
        Messenger(Handler(Looper.getMainLooper()) { message ->
            when (message.what) {
                PythonRuntimeIpc.MESSAGE_PING -> {
                    val replyTo = message.replyTo ?: return@Handler true
                    val reply = Message.obtain(null, PythonRuntimeIpc.MESSAGE_PONG).apply {
                        data = Bundle().apply {
                            putInt(PythonRuntimeIpc.KEY_PROTOCOL_VERSION, PythonRuntimeIpc.PROTOCOL_VERSION)
                            putInt(PythonRuntimeIpc.KEY_PROCESS_ID, Process.myPid())
                            putString(PythonRuntimeIpc.KEY_PROCESS_NAME, Application.getProcessName())
                            putBoolean(
                                PythonRuntimeIpc.KEY_INPUT_READY,
                                runtimeHost?.let { host -> runCatching { host.requireSession().isInputReady }.getOrDefault(false) } ?: false
                            )
                            message.data.getString(PythonRuntimeIpc.KEY_REQUEST_ID)?.let {
                                putString(PythonRuntimeIpc.KEY_REQUEST_ID, it)
                            }
                        }
                    }
                    runCatching { replyTo.send(reply) }
                    true
                }
                PythonRuntimeIpc.MESSAGE_INITIALIZE -> {
                    handleInitialize(message)
                    true
                }
                PythonRuntimeIpc.MESSAGE_CLOSE -> {
                    handleClose(message)
                    true
                }
                PythonRuntimeIpc.MESSAGE_EXECUTE -> {
                    handleExecute(message)
                    true
                }
                PythonRuntimeIpc.MESSAGE_WRITE_INPUT -> {
                    handleWriteInput(message)
                    true
                }
                PythonRuntimeIpc.MESSAGE_SET_PAUSED -> {
                    handleSetPaused(message)
                    true
                }
                PythonRuntimeIpc.MESSAGE_INTERRUPT -> {
                    handleInterrupt(message)
                    true
                }
                else -> false
            }
        })
    }

    override fun onCreate() {
        super.onCreate()
        check(PythonRuntimeProcessPolicy.isPythonProcess(packageName, Application.getProcessName())) {
            "LongTaskService must run in the isolated :python process"
        }
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val taskName = intent.getStringExtra(EXTRA_TASK_NAME)
                    ?.takeIf { it.isNotBlank() }
                    ?: getString(R.string.background_task_default_name)
                val notification = buildNotification(taskName)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                    )
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
            }
            ACTION_STOP -> {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
            }
            else -> stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = incomingMessenger.binder

    override fun onDestroy() {
        runtimeHost?.close()
        runtimeHost = null
        runtimeExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun handleInitialize(request: Message) {
        val replyTo = request.replyTo ?: return
        val payload = request.data
        val requestId = payload.getString(PythonRuntimeIpc.KEY_REQUEST_ID).orEmpty()
        val protocolVersion = payload.getInt(PythonRuntimeIpc.KEY_PROTOCOL_VERSION, -1)
        if (requestId.isBlank() || protocolVersion != PythonRuntimeIpc.PROTOCOL_VERSION) {
            sendReply(replyTo, PythonRuntimeIpc.MESSAGE_INITIALIZED, requestId) {
                putBoolean(PythonRuntimeIpc.KEY_ACCEPTED, false)
                putString(PythonRuntimeIpc.KEY_ERROR, "Unsupported or missing IPC request envelope")
            }
            return
        }

        val prefixPath = payload.getString(PythonRuntimeIpc.KEY_RUNTIME_PREFIX).orEmpty()
        val expectedVersion = payload.getString(PythonRuntimeIpc.KEY_EXPECTED_VERSION).orEmpty()
        if (prefixPath.isBlank() || expectedVersion.isBlank()) {
            sendReply(replyTo, PythonRuntimeIpc.MESSAGE_INITIALIZED, requestId) {
                putBoolean(PythonRuntimeIpc.KEY_ACCEPTED, false)
                putString(PythonRuntimeIpc.KEY_ERROR, "Runtime prefix and expected version are required")
            }
            return
        }

        runtimeExecutor.execute {
            try {
                val host = runtimeHost ?: OfficialPythonRuntimeHost(filesDir).also { runtimeHost = it }
                val version = host.initialize(File(prefixPath), expectedVersion)
                sendReply(replyTo, PythonRuntimeIpc.MESSAGE_INITIALIZED, requestId) {
                    putBoolean(PythonRuntimeIpc.KEY_ACCEPTED, true)
                    putString(PythonRuntimeIpc.KEY_RUNTIME_VERSION, version)
                    putInt(PythonRuntimeIpc.KEY_PROCESS_ID, Process.myPid())
                    putString(PythonRuntimeIpc.KEY_PROCESS_NAME, Application.getProcessName())
                }
            } catch (error: Exception) {
                sendReply(replyTo, PythonRuntimeIpc.MESSAGE_INITIALIZED, requestId) {
                    putBoolean(PythonRuntimeIpc.KEY_ACCEPTED, false)
                    putString(
                        PythonRuntimeIpc.KEY_ERROR,
                        "${error.javaClass.simpleName}: ${error.message.orEmpty()}".take(1000)
                    )
                }
            }
        }
    }


    private fun handleExecute(request: Message) {
        val replyTo = request.replyTo ?: return
        val payload = request.data
        val requestId = payload.getString(PythonRuntimeIpc.KEY_REQUEST_ID).orEmpty()
        if (!isValidEnvelope(payload, requestId)) {
            sendReply(replyTo, PythonRuntimeIpc.MESSAGE_EXECUTE_ACCEPTED, requestId) {
                putBoolean(PythonRuntimeIpc.KEY_ACCEPTED, false)
                putString(PythonRuntimeIpc.KEY_ERROR, "Unsupported or missing IPC request envelope")
            }
            return
        }

        val scriptPath = payload.getString(PythonRuntimeIpc.KEY_SCRIPT_PATH).orEmpty()
        val workingPath = payload.getString(PythonRuntimeIpc.KEY_WORKING_DIRECTORY).orEmpty()
        val parsedArrays = runCatching {
            parseStringArray(payload.getString(PythonRuntimeIpc.KEY_ARGUMENTS_JSON), MAX_ARGUMENTS) to
                parseStringArray(payload.getString(PythonRuntimeIpc.KEY_SCRIPT_SEARCH_PATHS_JSON), MAX_SEARCH_PATHS)
        }.getOrElse { error ->
            sendReply(replyTo, PythonRuntimeIpc.MESSAGE_EXECUTE_ACCEPTED, requestId) {
                putBoolean(PythonRuntimeIpc.KEY_ACCEPTED, false)
                putString(PythonRuntimeIpc.KEY_ERROR, error.message ?: "Invalid Python execution arguments")
            }
            return
        }
        val arguments = parsedArrays.first
        val searchPaths = parsedArrays.second
        val bridgeUrl = payload.getString(PythonRuntimeIpc.KEY_BRIDGE_URL).orEmpty()
        val bridgeToken = payload.getString(PythonRuntimeIpc.KEY_BRIDGE_TOKEN).orEmpty()

        val script = runCatching { validatePrivatePath(scriptPath, "script", mustBeDirectory = false) }.getOrElse {
            sendReply(replyTo, PythonRuntimeIpc.MESSAGE_EXECUTE_ACCEPTED, requestId) {
                putBoolean(PythonRuntimeIpc.KEY_ACCEPTED, false)
                putString(PythonRuntimeIpc.KEY_ERROR, it.message ?: "Invalid script path")
            }
            return
        }
        val workingDirectory = runCatching {
            validatePrivatePath(workingPath, "working directory", mustBeDirectory = true)
        }.getOrElse {
            sendReply(replyTo, PythonRuntimeIpc.MESSAGE_EXECUTE_ACCEPTED, requestId) {
                putBoolean(PythonRuntimeIpc.KEY_ACCEPTED, false)
                putString(PythonRuntimeIpc.KEY_ERROR, it.message ?: "Invalid working directory")
            }
            return
        }
        val safeSearchPaths = runCatching {
            searchPaths.map { validatePrivatePath(it, "script search path", mustBeDirectory = true) }
        }.getOrElse {
            sendReply(replyTo, PythonRuntimeIpc.MESSAGE_EXECUTE_ACCEPTED, requestId) {
                putBoolean(PythonRuntimeIpc.KEY_ACCEPTED, false)
                putString(PythonRuntimeIpc.KEY_ERROR, it.message ?: "Invalid script search path")
            }
            return
        }
        if (arguments.size > 128 || arguments.any { it.length > 8192 } ||
            bridgeToken.length > 256 || !isLoopbackBridgeUrl(bridgeUrl)
        ) {
            sendReply(replyTo, PythonRuntimeIpc.MESSAGE_EXECUTE_ACCEPTED, requestId) {
                putBoolean(PythonRuntimeIpc.KEY_ACCEPTED, false)
                putString(PythonRuntimeIpc.KEY_ERROR, "Python execution request exceeds the supported envelope")
            }
            return
        }

        val cancellation = AtomicBoolean(false)
        if (!activeExecutionId.compareAndSet(null, requestId)) {
            sendReply(replyTo, PythonRuntimeIpc.MESSAGE_EXECUTE_ACCEPTED, requestId) {
                putBoolean(PythonRuntimeIpc.KEY_ACCEPTED, false)
                putString(PythonRuntimeIpc.KEY_ERROR, "Another Python execution is already active")
            }
            return
        }
        activeExecutionCancelled.set(cancellation)
        sendReply(replyTo, PythonRuntimeIpc.MESSAGE_EXECUTE_ACCEPTED, requestId) {
            putBoolean(PythonRuntimeIpc.KEY_ACCEPTED, true)
        }

        try {
            runtimeExecutor.execute {
            try {
                val session = runtimeHost?.requireSession()
                    ?: throw IllegalStateException("Official CPython is not initialized in :python")
                val exitCode = session.execute(
                    script = script,
                    workingDirectory = workingDirectory,
                    arguments = arguments,
                    bridgeUrl = bridgeUrl,
                    bridgeToken = bridgeToken,
                    isCancelled = { cancellation.get() },
                    onOutput = { output ->
                        output.chunked(MAX_OUTPUT_CHARS).forEach { chunk ->
                            sendReply(replyTo, PythonRuntimeIpc.MESSAGE_OUTPUT, requestId) {
                                putString(PythonRuntimeIpc.KEY_OUTPUT, chunk)
                            }
                        }
                    },
                    onDiagnostic = { diagnostic ->
                        sendReply(replyTo, PythonRuntimeIpc.MESSAGE_DIAGNOSTIC, requestId) {
                            putString(PythonRuntimeIpc.KEY_DIAGNOSTIC_JSON, diagnostic.toString())
                        }
                    },
                    scriptSearchPaths = safeSearchPaths
                )
                sendReply(replyTo, PythonRuntimeIpc.MESSAGE_EXECUTION_COMPLETED, requestId) {
                    putInt(PythonRuntimeIpc.KEY_EXIT_CODE, exitCode)
                }
            } catch (error: Exception) {
                sendReply(replyTo, PythonRuntimeIpc.MESSAGE_EXECUTION_COMPLETED, requestId) {
                    putInt(PythonRuntimeIpc.KEY_EXIT_CODE, 1)
                    putString(
                        PythonRuntimeIpc.KEY_ERROR,
                        "${error.javaClass.simpleName}: ${error.message.orEmpty()}".take(1000)
                    )
                }
            } finally {
                activeExecutionCancelled.compareAndSet(cancellation, null)
                activeExecutionId.compareAndSet(requestId, null)
            }
            }
        } catch (error: RejectedExecutionException) {
            activeExecutionCancelled.compareAndSet(cancellation, null)
            activeExecutionId.compareAndSet(requestId, null)
            sendReply(replyTo, PythonRuntimeIpc.MESSAGE_EXECUTION_COMPLETED, requestId) {
                putInt(PythonRuntimeIpc.KEY_EXIT_CODE, 1)
                putString(PythonRuntimeIpc.KEY_ERROR, "Python service is shutting down")
            }
        }
    }

    private fun handleWriteInput(request: Message) {
        val replyTo = request.replyTo ?: return
        val requestId = request.data.getString(PythonRuntimeIpc.KEY_REQUEST_ID).orEmpty()
        try {
            require(isValidEnvelope(request.data, requestId)) { "Unsupported IPC request envelope" }
            val input = request.data.getString(PythonRuntimeIpc.KEY_INPUT).orEmpty()
            require(input.length <= MAX_INPUT_CHARS) { "Python input exceeds the supported size" }
            runtimeHost?.requireSession()?.writeInput(input)
            sendReply(replyTo, PythonRuntimeIpc.MESSAGE_INPUT_WRITTEN, requestId) {
                putBoolean(PythonRuntimeIpc.KEY_ACCEPTED, true)
            }
        } catch (error: Exception) {
            sendReply(replyTo, PythonRuntimeIpc.MESSAGE_INPUT_WRITTEN, requestId) {
                putBoolean(PythonRuntimeIpc.KEY_ACCEPTED, false)
                putString(PythonRuntimeIpc.KEY_ERROR, error.message ?: "Python input was rejected")
            }
        }
    }

    private fun handleSetPaused(request: Message) {
        val replyTo = request.replyTo ?: return
        val requestId = request.data.getString(PythonRuntimeIpc.KEY_REQUEST_ID).orEmpty()
        try {
            require(isValidEnvelope(request.data, requestId)) { "Unsupported IPC request envelope" }
            val paused = request.data.getBoolean(PythonRuntimeIpc.KEY_PAUSED)
            val changed = runtimeHost?.requireSession()?.setPaused(paused) == true
            sendReply(replyTo, PythonRuntimeIpc.MESSAGE_PAUSE_CHANGED, requestId) {
                putBoolean(PythonRuntimeIpc.KEY_ACCEPTED, changed)
                putBoolean(PythonRuntimeIpc.KEY_PAUSED, paused && changed)
            }
        } catch (error: Exception) {
            sendReply(replyTo, PythonRuntimeIpc.MESSAGE_PAUSE_CHANGED, requestId) {
                putBoolean(PythonRuntimeIpc.KEY_ACCEPTED, false)
                putString(PythonRuntimeIpc.KEY_ERROR, error.message ?: "Python pause request failed")
            }
        }
    }

    private fun handleInterrupt(request: Message) {
        val replyTo = request.replyTo ?: return
        val requestId = request.data.getString(PythonRuntimeIpc.KEY_REQUEST_ID).orEmpty()
        try {
            require(isValidEnvelope(request.data, requestId)) { "Unsupported IPC request envelope" }
            activeExecutionCancelled.get()?.set(true)
            val closeInput = request.data.getBoolean(PythonRuntimeIpc.KEY_CLOSE_INPUT, false)
            val interrupted = runtimeHost?.requireSession()?.interrupt(closeInput) == true
            sendReply(replyTo, PythonRuntimeIpc.MESSAGE_INTERRUPTED, requestId) {
                putBoolean(PythonRuntimeIpc.KEY_ACCEPTED, interrupted)
            }
        } catch (error: Exception) {
            sendReply(replyTo, PythonRuntimeIpc.MESSAGE_INTERRUPTED, requestId) {
                putBoolean(PythonRuntimeIpc.KEY_ACCEPTED, false)
                putString(PythonRuntimeIpc.KEY_ERROR, error.message ?: "Python interrupt request failed")
            }
        }
    }

    private fun isValidEnvelope(payload: Bundle, requestId: String): Boolean =
        requestId.isNotBlank() &&
            payload.getInt(PythonRuntimeIpc.KEY_PROTOCOL_VERSION, -1) == PythonRuntimeIpc.PROTOCOL_VERSION

    private fun parseStringArray(encoded: String?, maxItems: Int): List<String> {
        if (encoded.isNullOrBlank()) return emptyList()
        require(encoded.length <= MAX_JSON_CHARS) { "Python request array is too large" }
        val array = JSONArray(encoded)
        require(array.length() <= maxItems) { "Python request contains too many entries" }
        return (0 until array.length()).map { index ->
            array.getString(index).also {
                require(it.isNotBlank() && it.length <= 8192) { "Python request contains an invalid path or argument" }
            }
        }
    }

    private fun validatePrivatePath(path: String, label: String, mustBeDirectory: Boolean): File {
        require(path.isNotBlank()) { "Python $label path is missing" }
        val root = filesDir.canonicalFile
        val candidate = File(path).absoluteFile
        require(!Files.isSymbolicLink(candidate.toPath())) { "Python $label cannot be a symbolic link" }
        val canonical = candidate.canonicalFile
        require(canonical.toPath().startsWith(root.toPath()) && canonical != root) {
            "Python $label must remain inside app-private storage"
        }
        var current = root
        val relative = root.toPath().relativize(canonical.toPath())
        for (segment in relative) {
            current = File(current, segment.toString())
            require(!Files.isSymbolicLink(current.toPath())) {
                "Python $label cannot traverse symbolic links"
            }
        }
        require(if (mustBeDirectory) canonical.isDirectory else canonical.isFile) {
            "Python $label is missing"
        }
        return canonical
    }

    private fun isLoopbackBridgeUrl(value: String): Boolean {
        if (value.isEmpty()) return true
        return runCatching {
            val uri = URI(value)
            uri.scheme == "http" &&
                (uri.host == "127.0.0.1" || uri.host == "localhost") &&
                uri.userInfo == null &&
                uri.port in 1..65535 &&
                (uri.rawPath.isNullOrEmpty() || uri.rawPath == "/") &&
                uri.rawQuery == null &&
                uri.rawFragment == null
        }.getOrDefault(false)
    }

    private fun handleClose(request: Message) {
        val replyTo = request.replyTo ?: return
        val requestId = request.data.getString(PythonRuntimeIpc.KEY_REQUEST_ID).orEmpty()
        runtimeExecutor.execute {
            try {
                runtimeHost?.close()
                runtimeHost = null
                sendReply(replyTo, PythonRuntimeIpc.MESSAGE_CLOSED, requestId) {
                    putBoolean(PythonRuntimeIpc.KEY_ACCEPTED, true)
                }
            } catch (error: Exception) {
                sendReply(replyTo, PythonRuntimeIpc.MESSAGE_CLOSED, requestId) {
                    putBoolean(PythonRuntimeIpc.KEY_ACCEPTED, false)
                    putString(PythonRuntimeIpc.KEY_ERROR, error.javaClass.simpleName)
                }
            }
        }
    }

    private fun sendReply(
        target: Messenger,
        what: Int,
        requestId: String,
        populate: Bundle.() -> Unit
    ) {
        val reply = Message.obtain(null, what).apply {
            data = Bundle().apply {
                putInt(PythonRuntimeIpc.KEY_PROTOCOL_VERSION, PythonRuntimeIpc.PROTOCOL_VERSION)
                putString(PythonRuntimeIpc.KEY_REQUEST_ID, requestId)
                populate()
            }
        }
        runCatching { target.send(reply) }
    }

    private fun buildNotification(taskName: String): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(getString(R.string.background_task_notification_title))
            .setContentText(taskName)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.background_task_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.background_task_channel_description)
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(channel)
        }
    }

    companion object {
        private const val MAX_OUTPUT_CHARS = 16 * 1024
        private const val MAX_INPUT_CHARS = 64 * 1024
        private const val MAX_JSON_CHARS = 1024 * 1024
        private const val MAX_ARGUMENTS = 128
        private const val MAX_SEARCH_PATHS = 64

        const val ACTION_START = "org.droidpy.next.action.START_LONG_TASK"
        const val ACTION_STOP = "org.droidpy.next.action.STOP_LONG_TASK"
        const val EXTRA_TASK_NAME = "org.droidpy.next.extra.TASK_NAME"

        private const val CHANNEL_ID = "droidpy_long_tasks"
        private const val NOTIFICATION_ID = 2001

        fun start(context: Context, taskName: String) {
            val intent = Intent(context, LongTaskService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_TASK_NAME, taskName)
            }
            androidx.core.content.ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, LongTaskService::class.java).apply {
                action = ACTION_STOP
            })
        }
    }
}
