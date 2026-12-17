package org.droidpy.next

import android.app.Application

class DroidPyApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashDiagnostics.install(this)
    }
}
