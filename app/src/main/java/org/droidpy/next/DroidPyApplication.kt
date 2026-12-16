package org.droidpy.next

import android.app.Application
import org.droidpy.next.runtime.PythonRuntimeProcessPolicy

class DroidPyApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // Application.onCreate runs once in every process. UI crash-history import and
        // diagnostics hooks belong only to the main process, never the isolated Python host.
        if (PythonRuntimeProcessPolicy.shouldInitializeUiProcess(
                packageName = packageName,
                processName = Application.getProcessName()
            )
        ) {
            CrashDiagnostics.install(this)
        }
    }
}
