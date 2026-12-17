package org.droidpy.next.runtime

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import org.droidpy.next.R

/**
 * Foreground-service foundation for user-visible, long-running DroidPy tasks.
 *
 * The durable task coordinator and Python process are intentionally separate:
 * this service must not be treated as a process-alive guarantee. It currently
 * provides the Android lifecycle/notification boundary for the future runner.
 */
class LongTaskService : Service() {

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != ACTION_START) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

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

        // The task runner will be attached in the next implementation milestone.
        // Do not return START_STICKY until durable task restoration is implemented.
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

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
            context.stopService(Intent(context, LongTaskService::class.java))
        }
    }
}
