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

    /**
     * Removes only a legacy pip distribution under DroidPy's PYTHONUSERBASE.
     * RECORD paths are resolved and validated before any file is deleted; Termux PREFIX
     * packages and the managed overlay/shared stores are never considered.
     */
    fun uninstallLegacyUserDistribution(
        packageName: String,
        userBaseRoot: File,
        legacySitePackages: File
    ): Boolean {
        OfficialPythonPackageManager.buildUninstallArguments(packageName)
        val root = userBaseRoot.canonicalFile
        val site = legacySitePackages.canonicalFile
        require(site.toPath() != root.toPath() && site.toPath().startsWith(root.toPath())) {
            "Legacy user site-packages directory is outside PYTHONUSERBASE"
        }
        if (!site.isDirectory) return false

        val payload = JSONObject()
            .put("package", packageName)
            .put("userBase", root.absolutePath)
            .put("sitePackages", site.absolutePath)
            .toString()
        val output = StringBuilder()
        val exitCode = execute(
            listOf(pythonExecutable.absolutePath, "-c", buildLegacyUninstallSource(payload)),
            workingDirectory,
            pipEnvironment(),
            { chunk -> output.append(chunk) }
        )
        check(exitCode == 0) {
            "Legacy Termux user-site uninstall failed (exit=$exitCode): ${output.toString().take(800)}"
        }
        val resultLine = output.lineSequence()
            .lastOrNull { it.startsWith(LEGACY_UNINSTALL_RESULT_PREFIX) }
            ?: throw IllegalStateException("Legacy Termux user-site uninstall returned no result")
        return JSONObject(resultLine.removePrefix(LEGACY_UNINSTALL_RESULT_PREFIX))
            .optBoolean("removed", false)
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

        const val LEGACY_UNINSTALL_RESULT_PREFIX = "DROIDPY_LEGACY_USER_UNINSTALL_RESULT="

        internal fun buildLegacyUninstallSource(payload: String): String = """
            import importlib.metadata as metadata
            import json
            import os
            from pathlib import Path
            import re

            _payload = json.loads(${JSONObject.quote(payload)})
            _root = Path(_payload["userBase"]).resolve()
            _site = Path(_payload["sitePackages"]).resolve()
            if not _site.is_relative_to(_root):
                raise RuntimeError("Legacy site-packages path escaped PYTHONUSERBASE")
            _wanted = re.sub(r"[-_.]+", "-", _payload["package"]).lower()
            _matches = [
                _dist for _dist in metadata.distributions(path=[str(_site)])
                if re.sub(r"[-_.]+", "-", (_dist.metadata.get("Name") or "")).lower() == _wanted
            ]
            if not _matches:
                print(${JSONObject.quote(LEGACY_UNINSTALL_RESULT_PREFIX)} + json.dumps({"removed": False}))
                raise SystemExit(0)
            if len(_matches) != 1:
                raise RuntimeError("Multiple legacy user-site distributions match the package")
            _dist = _matches[0]
            _entries = _dist.files
            if not _entries:
                raise RuntimeError("Legacy distribution has no safe RECORD inventory")
            _targets = []
            for _entry in _entries:
                _target = Path(os.path.abspath(str(_dist.locate_file(_entry))))
                if not _target.is_relative_to(_root):
                    raise RuntimeError("Legacy distribution RECORD escapes PYTHONUSERBASE")
                if not _target.parent.resolve().is_relative_to(_root):
                    raise RuntimeError("Legacy distribution RECORD traverses a symbolic link")
                if _target.is_symlink():
                    _targets.append(_target)
                elif _target.exists():
                    if not _target.resolve().is_relative_to(_root) or not _target.is_file():
                        raise RuntimeError("Legacy distribution RECORD contains an unsafe file")
                    _targets.append(_target)
            for _target in dict.fromkeys(_targets):
                if _target.is_symlink() or _target.is_file():
                    _target.unlink()
            for _current, _directories, _files in os.walk(_root, topdown=False, followlinks=False):
                _directory = Path(_current)
                if _directory != _root and not _directory.is_symlink():
                    try:
                        _directory.rmdir()
                    except OSError:
                        pass
            print(${JSONObject.quote(LEGACY_UNINSTALL_RESULT_PREFIX)} + json.dumps({"removed": True}))
        """.trimIndent()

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
