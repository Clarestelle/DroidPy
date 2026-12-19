package org.droidpy.next.data.session

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class CrawlerSessionExpiryWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val host = inputData.getString(KEY_HOST)?.takeIf { it.isNotBlank() }
            ?: return@withContext Result.failure()
        try {
            CrawlerSessionStore.deleteIfExpired(applicationContext, host)
            Result.success()
        } catch (_: Exception) {
            Result.retry()
        }
    }

    companion object {
        const val KEY_HOST = "crawler_session_host"
        fun uniqueWorkName(host: String) = "crawler-session-expiry:${host.trim().lowercase()}"
    }
}
