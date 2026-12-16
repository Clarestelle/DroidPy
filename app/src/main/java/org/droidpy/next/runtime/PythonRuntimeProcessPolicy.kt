package org.droidpy.next.runtime

/**
 * Process-name policy shared by the Application and isolated Python service.
 *
 * Keep process selection explicit: the UI process must never initialize JNI CPython,
 * while the Python service must never initialize UI-only application facilities.
 */
internal object PythonRuntimeProcessPolicy {
    const val PROCESS_SUFFIX = ":python"

    fun pythonProcessName(packageName: String): String = "$packageName$PROCESS_SUFFIX"

    fun isPythonProcess(packageName: String, processName: String): Boolean =
        processName == pythonProcessName(packageName)

    fun shouldInitializeUiProcess(packageName: String, processName: String): Boolean =
        processName == packageName
}
