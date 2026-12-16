package org.droidpy.next.runtime

import java.io.Closeable
import java.io.File
import java.nio.file.Files

/**
 * Owns the single official CPython interpreter for the isolated :python process.
 *
 * This class must only be constructed by LongTaskService after its process-name guard
 * succeeds. The UI process talks to this host through Messenger and must never create
 * OfficialPythonRuntimeJni directly.
 */
internal class OfficialPythonRuntimeHost(
    filesRoot: File
) : Closeable {
    private val privateRoot = filesRoot.canonicalFile
    private val lock = Any()

    @Volatile
    private var session: OfficialPythonRuntimeSession? = null

    @Volatile
    private var runtimeKey: String? = null

    fun initialize(runtimePrefix: File, expectedMinorVersion: String): String {
        require(expectedMinorVersion == "3.14" || expectedMinorVersion == "3.15") {
            "Unsupported official CPython minor version"
        }
        val prefix = validatePrivateDirectory(runtimePrefix, "runtime prefix")
        val library = File(prefix, "lib/libpython$expectedMinorVersion.so")
        require(library.isFile && !Files.isSymbolicLink(library.toPath())) {
            "Official CPython shared library is missing or unsafe"
        }
        val key = prefix.absolutePath + "@" + expectedMinorVersion

        val active = synchronized(lock) {
            val existing = session
            if (existing != null) {
                check(runtimeKey == key) {
                    "A different official CPython runtime is already hosted; restart the Python service"
                }
                existing
            } else {
                val jni = OfficialPythonRuntimeJni(privateRoot)
                OfficialPythonRuntimeSession(
                    initializeRuntime = {
                        jni.initializeVerifiedRuntime(prefix, expectedMinorVersion).pythonVersion
                    },
                    executeCode = { source -> jni.executeSimpleString(source) },
                    interruptRuntime = { jni.requestInterrupt() },
                    setPausedRuntime = { paused -> jni.setExecutionPaused(paused) }
                ).also {
                    session = it
                    runtimeKey = key
                }
            }
        }
        return active.initialize()
    }

    fun requireSession(): OfficialPythonRuntimeSession =
        session ?: error("Official CPython runtime has not been initialized in :python")

    override fun close() {
        val previous = synchronized(lock) {
            val current = session
            session = null
            runtimeKey = null
            current
        }
        previous?.close()
    }

    private fun validatePrivateDirectory(candidate: File, label: String): File {
        require(!Files.isSymbolicLink(candidate.toPath())) {
            "Official Python $label cannot be a symbolic link"
        }
        val canonical = candidate.canonicalFile
        require(canonical.toPath().startsWith(privateRoot.toPath()) && canonical != privateRoot) {
            "Official Python $label must remain inside app-private storage"
        }
        require(canonical.isDirectory) { "Official Python $label is missing" }
        return canonical
    }
}
