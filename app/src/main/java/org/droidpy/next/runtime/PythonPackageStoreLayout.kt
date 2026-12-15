package org.droidpy.next.runtime

import java.io.File
import java.nio.file.Files

/**
 * Resolves DroidPy's app-private Python package storage.
 *
 * Pure-Python distributions may be promoted into the shared site-packages directory only after
 * wheel compatibility has been verified. Until then, installs stay in the provider/runtime
 * overlay so native extensions can never leak across CPython or Termux environments.
 */
internal class PythonPackageStoreLayout(privateRoot: File) {
    enum class Provider(val directoryName: String) {
        OFFICIAL_JNI("official-jni"),
        TERMUX("termux")
    }

    data class RuntimeIdentity(
        val provider: Provider,
        val pythonVersion: String,
        val abiTag: String,
        val platformTag: String
    )

    data class Directories(
        val sharedPurePython: File,
        val runtimeSitePackages: File
    )

    private val root = privateRoot.canonicalFile

    init {
        require(root.isDirectory || root.mkdirs()) {
            "Python package storage root is unavailable"
        }
    }

    fun directoriesFor(identity: RuntimeIdentity): Directories {
        val version = validateSegment(identity.pythonVersion, "Python version")
        val abi = validateSegment(identity.abiTag, "Python ABI")
        val platform = validateSegment(identity.platformTag, "Python platform")

        val shared = resolveDirectory(
            "py_user", "lib", "python", "site-packages"
        )
        val runtime = resolveDirectory(
            "py_user", "lib", "python", "runtimes",
            identity.provider.directoryName, version, abi, platform, "site-packages"
        )
        return Directories(shared, runtime)
    }

    /**
     * Stable ownership key for one provider/version/ABI/platform combination.
     * Compatible runtimes can own the same shared package without sharing overlays.
     */
    fun environmentIdFor(identity: RuntimeIdentity): String {
        val version = validateSegment(identity.pythonVersion, "Python version")
        val abi = validateSegment(identity.abiTag, "Python ABI")
        val platform = validateSegment(identity.platformTag, "Python platform")
        return listOf(identity.provider.directoryName, version, abi, platform).joinToString(":")
    }

    /**
     * Runtime-specific packages take precedence; only compatibility-verified shared
     * package directories registered to this exact runtime identity are then exposed.
     */
    fun importPathsFor(identity: RuntimeIdentity): List<File> {
        val directories = directoriesFor(identity)
        val sharedPaths = SharedPythonPackageRegistry(directories.sharedPurePython)
            .runtimeImportPathsFor(environmentIdFor(identity))
        return (listOf(directories.runtimeSitePackages) + sharedPaths)
            .distinctBy { it.canonicalPath }
    }

    private fun resolveDirectory(vararg segments: String): File {
        var candidate = root
        segments.forEach { segment ->
            candidate = File(candidate, segment)
            if (candidate.exists()) {
                require(!Files.isSymbolicLink(candidate.toPath())) {
                    "Python package storage cannot traverse symbolic links"
                }
            } else {
                require(candidate.mkdir() || candidate.isDirectory) {
                    "Unable to create Python package storage directory"
                }
            }
            val canonical = candidate.canonicalFile
            require(canonical.toPath().startsWith(root.toPath())) {
                "Python package storage path escapes app-private storage"
            }
            candidate = canonical
        }
        return candidate
    }

    private fun validateSegment(value: String, label: String): String {
        require(SEGMENT_PATTERN.matches(value)) { "Invalid $label for Python package storage" }
        return value.lowercase()
    }

    private companion object {
        val SEGMENT_PATTERN = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
    }
}
