package org.droidpy.next.runtime

import java.io.File
import java.nio.file.Files

/**
 * JNI boundary for loading and initializing an already verified official CPython runtime.
 *
 * The interpreter is process-scoped and is intentionally never finalized while the Android
 * application is alive. OfficialPythonRuntimeSession serializes initialization and execution on
 * one dedicated worker thread; each JNI execution call acquires and releases the GIL.
 */
internal object OfficialPythonRuntimeNative {
    init {
        System.loadLibrary("droidpy_python_runtime")
    }

    @JvmStatic
    external fun loadLibrary(runtimePrefix: String, expectedVersion: String): String

    @JvmStatic
    external fun initialize(runtimePrefix: String): String

    @JvmStatic
    external fun runSimpleString(code: String): Int

    @JvmStatic
    external fun requestInterrupt()

    @JvmStatic
    external fun setExecutionPaused(paused: Boolean): Boolean
}

class OfficialPythonRuntimeJni(filesRoot: File) {
    private val privateRoot = filesRoot.canonicalFile

    data class LoadedLibrary(
        val path: File,
        val pythonVersion: String,
        val minorVersion: String
    )

    data class InitializedRuntime(
        val path: File,
        val pythonVersion: String,
        val minorVersion: String
    )

    fun loadVerifiedRuntime(runtimePrefix: File, expectedMinorVersion: String): LoadedLibrary {
        require(expectedMinorVersion == "3.14" || expectedMinorVersion == "3.15") {
            "Unsupported official CPython minor version: $expectedMinorVersion"
        }
        val prefix = validatePrefix(runtimePrefix)
        val library = File(prefix, "lib/libpython$expectedMinorVersion.so")
        require(library.isFile && !Files.isSymbolicLink(library.toPath())) {
            "Official CPython shared library is missing or unsafe"
        }

        val actualVersion = OfficialPythonRuntimeNative.loadLibrary(
            prefix.absolutePath,
            expectedMinorVersion
        )
        require(actualVersion.startsWith("$expectedMinorVersion.")) {
            "Loaded CPython version does not match the selected runtime"
        }
        return LoadedLibrary(library.canonicalFile, actualVersion, expectedMinorVersion)
    }

    /**
     * Initializes CPython from its verified prefix. Call from a background worker:
     * CPython startup performs filesystem and standard-library imports.
     */
    fun initializeVerifiedRuntime(
        runtimePrefix: File,
        expectedMinorVersion: String
    ): InitializedRuntime {
        val loaded = loadVerifiedRuntime(runtimePrefix, expectedMinorVersion)
        val prefix = validatePrefix(runtimePrefix)
        val actualVersion = OfficialPythonRuntimeNative.initialize(prefix.absolutePath)
        require(actualVersion.startsWith("$expectedMinorVersion.")) {
            "Initialized CPython version does not match the selected runtime"
        }
        return InitializedRuntime(prefix, actualVersion, expectedMinorVersion)
    }

    /** Execute Python source in the persistent embedded interpreter. */
    fun executeSimpleString(source: String): Int {
        require(source.isNotBlank()) { "Python source code cannot be blank" }
        return OfficialPythonRuntimeNative.runSimpleString(source)
    }

    /** Request KeyboardInterrupt in the initialized embedded interpreter. */
    fun requestInterrupt() {
        OfficialPythonRuntimeNative.requestInterrupt()
    }

    /** Request a cooperative pause or resume at the next CPython bytecode line boundary. */
    fun setExecutionPaused(paused: Boolean): Boolean =
        OfficialPythonRuntimeNative.setExecutionPaused(paused)

    internal fun validatePrefix(runtimePrefix: File): File {
        require(!Files.isSymbolicLink(runtimePrefix.toPath())) {
            "Official CPython runtime prefix cannot be a symbolic link"
        }
        val prefix = runtimePrefix.canonicalFile
        require(prefix.toPath().startsWith(privateRoot.toPath()) && prefix != privateRoot) {
            "Official CPython runtime must remain inside app-private storage"
        }
        require(prefix.isDirectory) { "Official CPython runtime prefix is missing" }
        val libraryDirectory = File(prefix, "lib")
        require(!Files.isSymbolicLink(libraryDirectory.toPath()) && libraryDirectory.isDirectory) {
            "Official CPython library directory is missing or unsafe"
        }
        return prefix
    }
}
