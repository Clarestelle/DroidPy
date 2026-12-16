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
import java.util.concurrent.Executors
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
