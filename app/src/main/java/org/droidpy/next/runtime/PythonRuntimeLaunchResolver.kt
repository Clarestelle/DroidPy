package org.droidpy.next.runtime

import java.io.File
import java.nio.file.Files

/**
 * Resolves the active Python runtime without treating Android's embedded CPython
 * distribution as a command-line executable.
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
        enum class Source { TERMUX }

        fun applyEnvironment(environment: MutableMap<String, String>) {
            // Preserve the existing Termux environment. Embedded CPython is initialized by JNI.
        }
    }

    /** Returns the selected embedded runtime, or null when Termux remains the active runtime. */
    fun resolveOfficialRuntime(): PythonRuntimeSlotRegistry.InstalledRuntime? {
        val root = filesRoot.canonicalFile
        require(root.isDirectory) { "DroidPy private files directory is unavailable" }
        // Runtime selection is process-scoped: changing active_slot in settings only
        // affects the next Android process. Every bridge request in this process must
        // keep using the same CPython library that JNI has already loaded.
        val selected = synchronized(processSelectionLock) {
            processSelections.getOrPut(root.absolutePath) {
                ProcessSelection(PythonRuntimeSlotRegistry(root).snapshot().activeRuntime())
            }.runtime
        } ?: return null
        val slotsRoot = File(root, "python-runtimes/slots").canonicalFile
        val directory = selected.runtimeDirectory.canonicalFile
        require(directory.toPath().startsWith(slotsRoot.toPath())) {
            "Selected official Python runtime escapes app-private storage"
        }
        require(!Files.isSymbolicLink(selected.runtimeDirectory.toPath())) {
            "Selected official Python runtime directory is unsafe"
        }
        val prefix = File(directory, "prefix")
        require(prefix.isDirectory && !Files.isSymbolicLink(prefix.toPath())) {
            "Selected official Python runtime prefix is missing or unsafe"
        }
        val library = File(prefix, "lib/libpython3.${selected.version.minor}.so")
        require(library.isFile && !Files.isSymbolicLink(library.toPath())) {
            "Selected official Python shared library is missing"
        }
        require(library.canonicalFile.toPath().startsWith(prefix.canonicalFile.toPath())) {
            "Selected official Python shared library resolves outside its runtime prefix"
        }
        return selected
    }

    /**
     * Resolve only the legacy executable path. A selected official runtime must be
     * launched through JNI and is deliberately rejected here rather than mis-exec'd.
     */
    fun resolve(): Launch {
        val root = filesRoot.canonicalFile
        require(root.isDirectory) { "DroidPy private files directory is unavailable" }
        check(resolveOfficialRuntime() == null) {
            "Selected official CPython is an embedded Android runtime and must be launched through JNI"
        }

        val prefix = termuxPrefix.canonicalFile
        require(prefix.isDirectory && prefix.toPath().startsWith(root.toPath())) {
            "Legacy Termux Python prefix is missing or outside app-private storage"
        }
        val binDirectory = File(prefix, "bin")
        val candidates = buildList {
            add(File(binDirectory, "python"))
            add(File(binDirectory, "python3"))
            binDirectory.listFiles()
                ?.asSequence()
                ?.filter {
                    it.name.startsWith("python3.") &&
                        !it.name.endsWith("-config") &&
                        it.isFile
                }
                ?.sortedBy { it.name }
                ?.forEach(::add)
        }
        val executable = candidates.firstOrNull {
            it.isFile && it.canExecute() && !Files.isSymbolicLink(it.toPath())
        } ?: throw IllegalStateException("No executable Termux Python was found")
        return Launch(
            executable.canonicalFile,
            prefix,
            null,
            Launch.Source.TERMUX,
            File(prefix, "bin").absolutePath
        )
    }

    private data class ProcessSelection(
        val runtime: PythonRuntimeSlotRegistry.InstalledRuntime?
    )

    private companion object {
        val processSelectionLock = Any()
        val processSelections = mutableMapOf<String, ProcessSelection>()
    }
}
