package org.droidpy.next.runtime

import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * Runs pip inside the embedded Termux interpreter while keeping every install isolated.
 *
 * The bridge supplies the process executor so it can stream output and retain process-control
 * ownership. Pip configuration is disabled for staging installs; the bridge-provided CA and
 * index environment remain intact.
 */
internal class TermuxPythonPackageManager(
    private val pythonExecutable: File,
    private val workingDirectory: File,
    private val baseEnvironment: Map<String, String>,
    private val execute: (
        command: List<String>,
        workingDirectory: File,
        environment: Map<String, String>,
        onOutput: (String) -> Unit
    ) -> Int
) {
    fun installToStaging(
        packageName: String,
        stagingDirectory: File,
        runtimeSitePackages: File,
        upgrade: Boolean,
        trustedHost: Boolean,
        preferBinary: Boolean,
        onOutput: (String) -> Unit
    ): Int {
        val target = OfficialPythonPackageManager.validateStagingDirectory(
            stagingDirectory,
            runtimeSitePackages
        )
        val arguments = buildInstallArguments(
            packageName = packageName,
            stagingDirectory = target,
            upgrade = upgrade,
            trustedHost = trustedHost,
            preferBinary = preferBinary
        )
        return execute(
            listOf(pythonExecutable.absolutePath, "-m", "pip") + arguments,
            workingDirectory,
            pipEnvironment(),
            onOutput
        )
    }

    /** Evaluate PEP 440 constraints with the exact packaging implementation bundled in Termux pip. */
    fun evaluateRequiresPython(
        specifier: String,
        pythonVersions: Set<String>
    ): Map<String, Boolean> {
        require(specifier.isNotBlank()) { "Requires-Python specifier cannot be blank" }
        require(pythonVersions.isNotEmpty() && pythonVersions.all { it.isNotBlank() }) {
            "At least one exact Python runtime version is required"
        }
        val payload = JSONObject()
            .put("specifier", specifier)
            .put("versions", JSONArray(pythonVersions.toList().sorted()))
            .toString()
        val output = StringBuilder()
        val exitCode = execute(
            listOf(pythonExecutable.absolutePath, "-c", buildRequiresPythonSource(payload)),
            workingDirectory,
            pipEnvironment(),
            output::append
        )
        check(exitCode == 0) {
            "Termux PEP 440 Requires-Python evaluation failed (exit=$exitCode)"
        }
        val resultLine = output.lineSequence()
            .lastOrNull { it.startsWith(REQUIRES_PYTHON_RESULT_PREFIX) }
            ?: throw IllegalStateException("Termux PEP 440 evaluator returned no result")
        val results = JSONObject(resultLine.removePrefix(REQUIRES_PYTHON_RESULT_PREFIX))
        return pythonVersions.associateWith { version ->
            require(results.has(version)) {
                "Termux PEP 440 evaluator omitted a runtime version"
            }
            results.optBoolean(version, false)
        }
    }

    private fun pipEnvironment(): Map<String, String> = baseEnvironment.toMutableMap().apply {
        // Prevent machine/user pip.conf files from silently changing the isolated transaction.
        // Preserve PIP_CERT, SSL_CERT_FILE, proxy and other bridge-provided transport settings.
        put("PIP_CONFIG_FILE", "/dev/null")
        put("PIP_NO_CACHE_DIR", "1")
        put("PIP_DISABLE_PIP_VERSION_CHECK", "1")
        remove("PIP_TARGET")
    }

    companion object {
        const val REQUIRES_PYTHON_RESULT_PREFIX = "DROIDPY_TERMUX_REQUIRES_PYTHON_RESULT="

        internal fun buildInstallArguments(
            packageName: String,
            stagingDirectory: File,
            upgrade: Boolean,
            trustedHost: Boolean,
            preferBinary: Boolean
        ): List<String> {
            val arguments = OfficialPythonPackageManager.buildInstallArguments(
                packageNames = listOf(packageName),
                upgrade = upgrade,
                trustedHost = trustedHost,
                targetDirectory = stagingDirectory,
                preferBinary = preferBinary
            ).toMutableList()
            // --target alone may let pip skip a distribution already visible in the runtime.
            // Force the complete dependency closure into staging before RECORD inspection.
            arguments.add(1, "--ignore-installed")
            return arguments
        }

        internal fun buildRequiresPythonSource(payload: String): String = """
            import json
            from pip._vendor.packaging.specifiers import SpecifierSet
            from pip._vendor.packaging.version import Version

            _droidpy_payload = json.loads(${JSONObject.quote(payload)})
            _droidpy_specifier = SpecifierSet(_droidpy_payload["specifier"])
            _droidpy_results = {}
            for _droidpy_version in _droidpy_payload["versions"]:
                try:
                    _droidpy_results[_droidpy_version] = _droidpy_specifier.contains(
                        Version(_droidpy_version),
                        prereleases=True
                    )
                except Exception:
                    _droidpy_results[_droidpy_version] = False
            print(${JSONObject.quote(REQUIRES_PYTHON_RESULT_PREFIX)} + json.dumps(
                _droidpy_results,
                separators=(",", ":")
            ))
        """.trimIndent()
    }
}
