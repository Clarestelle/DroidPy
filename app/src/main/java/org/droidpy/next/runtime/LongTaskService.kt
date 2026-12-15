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
import org.droidpy.next.R

/**
 * Foreground-service and Binder boundary for the isolated Python process.
 *
 * This first slice establishes process ownership and a versioned Messenger handshake.
 * Native CPython and runtime commands are attached behind this Binder endpoint in the
 * following migration step; the UI process must never load libpython itself.
 */
class LongTaskService : Service() {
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
                        }
                    }
                    runCatching { replyTo.send(reply) }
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
        // The process is recreated on demand. Never ask Android to resurrect a stale interpreter.
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = incomingMessenger.binder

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
