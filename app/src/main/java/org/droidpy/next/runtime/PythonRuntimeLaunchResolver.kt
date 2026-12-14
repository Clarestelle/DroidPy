package org.droidpy.next.runtime

import java.io.File
import java.nio.file.Files

/**
 * Resolves the single Python executable used by streamed script execution.
 *
 * An explicitly activated official runtime is authoritative: if it is damaged,
 * execution fails clearly instead of silently running against a different Python.
 * With no official runtime selected, the existing Termux Python remains the
 * compatibility default for legacy projects and Python 3.10–3.13 installations.
 */
class PythonRuntimeLaunchResolver(
    private val filesRoot: File,
    private val termuxPrefix: File
) {
    data class Launch(
        val executable: File,
        val prefix: File,
        val version: String?,
        val source: Source,
        private val termuxBinPath: String
    ) {
        enum class Source { OFFICIAL, TERMUX }

        fun applyEnvironment(environment: MutableMap<String, String>) {
            if (source != Source.OFFICIAL) return
            val bin = File(prefix, "bin").absolutePath
            val lib = File(prefix, "lib").absolutePath
            environment["PYTHONHOME"] = prefix.absolutePath
            environment.remove("PYTHONPATH")
            environment["PYTHONNOUSERSITE"] = "1"
            environment["PYTHONDONTWRITEBYTECODE"] = "1"
            environment["LD_LIBRARY_PATH"] = listOf(lib, environment["LD_LIBRARY_PATH"])
                .filterNot { it.isNullOrBlank() }.joinToString(File.pathSeparator)
            environment["PATH"] = listOf(
                bin,
                termuxBinPath,
                environment["PATH"]
            ).filterNot { it.isNullOrBlank() }.joinToString(File.pathSeparator)
        }
    }

    fun resolve(): Launch {
        val root = filesRoot.canonicalFile
        require(root.isDirectory) { "DroidPy private files directory is unavailable" }
        val selected = PythonRuntimeSlotRegistry(root).snapshot().activeRuntime()
        if (selected != null) return resolveOfficial(root, selected)

        val prefix = termuxPrefix.canonicalFile
        require(prefix.isDirectory && prefix.toPath().startsWith(root.toPath())) {
            "Legacy Termux Python prefix is missing or outside app-private storage"
        }
        val executable = listOf(File(prefix, "bin/python"), File(prefix, "bin/python3"))
            .firstOrNull { it.isFile && it.canExecute() && !Files.isSymbolicLink(it.toPath()) }
            ?: throw IllegalStateException("No executable Termux Python was found")
        return Launch(executable.canonicalFile, prefix, null, Launch.Source.TERMUX, File(prefix, "bin").absolutePath)
    }

    private fun resolveOfficial(
        filesRoot: File,
        runtime: PythonRuntimeSlotRegistry.InstalledRuntime
    ): Launch {
        val directory = runtime.runtimeDirectory.canonicalFile
        require(directory.toPath().startsWith(File(filesRoot, "python-runtimes/slots").canonicalFile.toPath())) {
            "Selected official Python runtime escapes app-private storage"
        }
        require(!Files.isSymbolicLink(runtime.runtimeDirectory.toPath())) {
            "Selected official Python runtime directory is unsafe"
        }
        val prefix = File(directory, "prefix")
        require(prefix.isDirectory && !Files.isSymbolicLink(prefix.toPath())) {
            "Selected official Python runtime prefix is missing or unsafe"
        }
        val executable = File(prefix, "bin/python3")
        require(executable.isFile && executable.canExecute() && !Files.isSymbolicLink(executable.toPath())) {
            "Selected official Python interpreter is missing or not executable"
        }
        val library = File(prefix, "lib/libpython3.${runtime.version.minor}.so")
        require(library.isFile && !Files.isSymbolicLink(library.toPath())) {
            "Selected official Python shared library is missing"
        }
        require(executable.canonicalFile.toPath().startsWith(prefix.canonicalFile.toPath())) {
            "Selected official Python executable resolves outside its runtime prefix"
        }
        return Launch(executable.canonicalFile, prefix.canonicalFile, runtime.version.toString(), Launch.Source.OFFICIAL, File(termuxPrefix, "bin").absolutePath)
    }
}
