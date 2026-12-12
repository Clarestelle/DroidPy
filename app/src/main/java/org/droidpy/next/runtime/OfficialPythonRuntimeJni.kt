package org.droidpy.next.runtime

import java.io.File
import java.nio.file.Files

/**
 * Loads the exact official CPython shared library from an already verified runtime prefix.
 *
 * This first JNI boundary validates Android linker loading and the stable embedding symbols.
 * It intentionally does not initialize Python or change the active runtime slot yet.
 */
internal object OfficialPythonRuntimeNative {
    init {
        System.loadLibrary("droidpy_python_runtime")
    }

    @JvmStatic
    external fun loadLibrary(runtimePrefix: String, expectedVersion: String): String
}

class OfficialPythonRuntimeJni(filesRoot: File) {
    private val privateRoot = filesRoot.canonicalFile

    data class LoadedLibrary(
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
