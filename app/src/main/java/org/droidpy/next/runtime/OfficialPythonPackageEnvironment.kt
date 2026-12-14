package org.droidpy.next.runtime

import java.io.File
import java.nio.file.Files

/**
 * Prepares pip inside the selected embedded CPython runtime.
 *
 * The purelib path is discovered by that interpreter itself; Termux package paths are never
 * copied into or exposed to the isolated official runtime.
 */
internal class OfficialPythonPackageEnvironment(
    privateRoot: File,
    private val pipBootstrapper: OfficialPythonPipBootstrapper =
        OfficialPythonPipBootstrapper(privateRoot)
) {
    data class Status(
        val purelib: File,
        val pipVersion: String,
        val bootstrapped: Boolean
    )

    private val privateRoot = privateRoot.canonicalFile

    fun ensurePip(
        runtimePrefix: File,
        session: OfficialPythonRuntimeSession,
        workingDirectory: File
    ): Status {
        val prefix = runtimePrefix.canonicalFile
        require(prefix.isDirectory && prefix.toPath().startsWith(privateRoot.toPath())) {
            "Selected CPython prefix is outside app-private storage"
        }

        val purelibOutput = StringBuilder()
        val purelibExitCode = session.executeSource(
            source = """
                import sys
                import sysconfig

                purelib = sysconfig.get_path("purelib")
                if purelib not in sys.path:
                    sys.path.insert(0, purelib)
                print("DROIDPY_PURELIB=" + purelib)
            """.trimIndent(),
            workingDirectory = workingDirectory,
            onOutput = { purelibOutput.append(it) }
        )
        check(purelibExitCode == 0) {
            "Selected CPython could not report sysconfig purelib (exit=$purelibExitCode)"
        }

        val purelibPath = purelibOutput.toString()
            .lineSequence()
            .map { it.trim() }
            .lastOrNull { it.startsWith(PURELIB_MARKER) }
            ?.removePrefix(PURELIB_MARKER)
            ?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Selected CPython returned an invalid sysconfig purelib path")
        val purelib = File(purelibPath).canonicalFile
        require(purelib != prefix && purelib.toPath().startsWith(prefix.toPath())) {
            "Selected CPython purelib resolves outside its runtime prefix"
        }
        require(!Files.isSymbolicLink(purelib.toPath())) {
            "Selected CPython purelib cannot be a symbolic link"
        }

        val existingVersion = probePipVersion(session, workingDirectory)
        if (existingVersion != null) {
            return Status(purelib, existingVersion, bootstrapped = false)
        }

        pipBootstrapper.install(prefix, purelib)
        val installedVersion = probePipVersion(session, workingDirectory)
            ?: throw IllegalStateException("pip bootstrap completed but pip cannot be imported by selected CPython")
        return Status(purelib, installedVersion, bootstrapped = true)
    }

    private fun probePipVersion(
        session: OfficialPythonRuntimeSession,
        workingDirectory: File
    ): String? {
        val output = StringBuilder()
        val exitCode = session.executeSource(
            source = """
                import importlib
                import importlib.util
                import sys
                import sysconfig

                purelib = sysconfig.get_path("purelib")
                if purelib not in sys.path:
                    sys.path.insert(0, purelib)
                importlib.invalidate_caches()
                if importlib.util.find_spec("pip") is None:
                    print("DROIDPY_PIP_MISSING")
                else:
                    import pip
                    print("DROIDPY_PIP_VERSION=" + pip.__version__)
            """.trimIndent(),
            workingDirectory = workingDirectory,
            onOutput = { output.append(it) }
        )
        check(exitCode == 0) {
            "Selected CPython pip import probe failed (exit=$exitCode)"
        }
        val marker = output.toString().lineSequence()
            .map { it.trim() }
            .lastOrNull { it.startsWith(PIP_VERSION_MARKER) || it == PIP_MISSING_MARKER }
            ?: throw IllegalStateException("Selected CPython returned an invalid pip probe result")
        return marker.takeIf { it.startsWith(PIP_VERSION_MARKER) }
            ?.removePrefix(PIP_VERSION_MARKER)
            ?.takeIf { it.isNotBlank() }
            ?: if (marker == PIP_MISSING_MARKER) null
            else throw IllegalStateException("Selected CPython returned an invalid pip version")
    }

    private companion object {
        const val PURELIB_MARKER = "DROIDPY_PURELIB="
        const val PIP_VERSION_MARKER = "DROIDPY_PIP_VERSION="
        const val PIP_MISSING_MARKER = "DROIDPY_PIP_MISSING"
    }
}
