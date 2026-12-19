package org.droidpy.next

import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.droidpy.next.data.session.CrawlerSessionStore

class DroidPyApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashDiagnostics.install(this)
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatching { CrawlerSessionStore.schedulePendingExpirations(this@DroidPyApplication) }
        }
    }
}
