package org.droidpy.next.runtime

import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * Runs pip commands inside the selected official CPython session.
 *
 * All arguments are passed as argv values through runpy; no package name or option is
 * interpolated into a shell command.
 */
internal class OfficialPythonPackageManager(
    private val session: PythonRuntimeExecutor,
    private val workingDirectory: File,
    private val targetDirectory: File? = null,
    private val additionalModuleSearchPaths: List<File> = emptyList()
) {
    private val packageTarget = targetDirectory?.canonicalFile
    private val pipModuleSearchPaths = (
        listOfNotNull(packageTarget) + additionalModuleSearchPaths
    ).distinctBy { it.canonicalPath }

    internal fun moduleSearchPathsForPip(): List<File> = pipModuleSearchPaths

    init {
        packageTarget?.let {
            require(it.isDirectory || it.mkdirs()) {
                "Official Python runtime package directory is unavailable"
            }
        }
    }
    data class InstalledPackage(val name: String, val version: String)
    data class OutdatedPackage(val name: String, val currentVersion: String, val latestVersion: String)

    fun install(
        packageName: String,
        upgrade: Boolean = false,
        trustedHost: Boolean = false,
        onOutput: (String) -> Unit,
        preferBinary: Boolean = false
    ): Int = execute(
        buildInstallArguments(
            listOf(packageName), upgrade, trustedHost, packageTarget, preferBinary
        ),
        onOutput
    )

    /**
     * Installs one request into a caller-owned, empty staging directory.
     * The staged tree is not added to sys.path and is not visible to runtime imports.
     */
    fun installToStaging(
        packageName: String,
        stagingDirectory: File,
        upgrade: Boolean = false,
        trustedHost: Boolean = false,
        onOutput: (String) -> Unit,
        preferBinary: Boolean = false
    ): Int {
        val stagingTarget = validateStagingDirectory(stagingDirectory, packageTarget)
        return execute(
            buildInstallArguments(
                listOf(packageName), upgrade, trustedHost, stagingTarget, preferBinary
            ),
            onOutput
        )
    }

    fun uninstall(packageName: String, onOutput: (String) -> Unit): Int =
        execute(buildUninstallArguments(packageName), onOutput)

    fun upgradeAll(
        packageNames: List<String>,
        trustedHost: Boolean = false,
        onOutput: (String) -> Unit
    ): Int = execute(buildUpgradeAllArguments(packageNames, trustedHost, packageTarget), onOutput)

    /** Installs the selected upgrade set into an isolated staging directory. */
    fun upgradeAllToStaging(
        packageNames: List<String>,
        stagingDirectory: File,
        trustedHost: Boolean = false,
        onOutput: (String) -> Unit
    ): Int {
        val stagingTarget = validateStagingDirectory(stagingDirectory, packageTarget)
        return execute(buildUpgradeAllArguments(packageNames, trustedHost, stagingTarget), onOutput)
    }

    fun listInstalled(): List<InstalledPackage> {
        val packagesBySearchPath = pipModuleSearchPaths.map { path ->
            val result = executeSourceCaptured(buildInstalledInventorySource(path))
            check(result.exitCode == 0) {
                "Python package inventory failed for ${path.name} (exit=${result.exitCode}): ${result.output.takeLast(4000)}"
            }
            parseInstalledPackageInventory(result.output)
        }
        return prioritizeInstalledPackagesBySearchPath(packagesBySearchPath)
    }

    fun listOutdated(trustedHost: Boolean = false): List<OutdatedPackage> {
        val outdatedBySearchPath = pipModuleSearchPaths.map { path ->
            val result = executeCaptured(buildListOutdatedArguments(listOf(path), trustedHost))
            check(result.exitCode == 0) {
                "pip update check failed for ${path.name} (exit=${result.exitCode}): ${result.output.take(1200)}"
            }
            parseOutdatedPackages(result.output)
        }
        return prioritizeOutdatedPackagesBySearchPath(outdatedBySearchPath)
    }

    private fun execute(arguments: List<String>, onOutput: (String) -> Unit): Int {
        require(arguments.isNotEmpty()) { "pip arguments cannot be empty" }
        return session.executeModule(
            module = "pip",
            arguments = arguments,
            workingDirectory = workingDirectory,
            moduleSearchPaths = pipModuleSearchPaths,
            onOutput = onOutput
        )
    }

    private fun executeCaptured(arguments: List<String>): CommandResult {
        val output = StringBuilder()
        val exitCode = execute(arguments) { output.append(it) }
        return CommandResult(exitCode, output.toString())
    }

    private fun executeSourceCaptured(source: String): CommandResult {
        val output = StringBuilder()
        val exitCode = session.executeSource(source, workingDirectory) { output.append(it) }
        return CommandResult(exitCode, output.toString())
    }

    private data class CommandResult(val exitCode: Int, val output: String)

    companion object {
        /**
         * Reads installed distributions directly from their metadata directories.
         * This avoids pip's JSON formatter inside the long-lived embedded interpreter.
         */
        internal fun buildInstalledInventorySource(path: File): String {
            val pathLiteral = JSONObject.quote(path.canonicalPath)
            return """
                import importlib.metadata
                import json
                import sys

                _droidpy_package_path = $pathLiteral
                if _droidpy_package_path not in sys.path:
                    sys.path.insert(0, _droidpy_package_path)

                _droidpy_packages = []
                for _droidpy_distribution in importlib.metadata.distributions(
                    path=[_droidpy_package_path]
                ):
                    try:
                        _droidpy_name = _droidpy_distribution.metadata.get("Name")
                        _droidpy_version = _droidpy_distribution.version
                        if _droidpy_name and _droidpy_version:
                            _droidpy_packages.append({
                                "name": str(_droidpy_name),
                                "version": str(_droidpy_version)
                            })
                    except Exception:
                        continue

                _droidpy_packages.sort(
                    key=lambda item: item["name"].casefold()
                )
                print(
                    "DROIDPY_PACKAGE_INVENTORY="
                    + json.dumps(
                        _droidpy_packages,
                        ensure_ascii=True,
                        separators=(",", ":")
                    )
                )
            """.trimIndent()
        }

        internal fun buildListOutdatedArguments(paths: List<File>, trustedHost: Boolean): List<String> = buildList {
            add("list")
            add("--outdated")
            add("--format=json")
            paths.distinctBy { it.canonicalPath }.forEach { path ->
                addAll(listOf("--path", path.canonicalPath))
            }
            if (trustedHost) addTrustedHosts(this)
        }

        private const val PYPI_INDEX_URL = "https://pypi.org/simple"
        private val PACKAGE_NAME = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}")
        private val PACKAGE_REQUIREMENT = Regex(
            "[A-Za-z0-9][A-Za-z0-9._+-]*(?:\\[[A-Za-z0-9._,-]+\\])?" +
                "(?:===|==|~=|!=|<=|>=|<|>)?[A-Za-z0-9.*+!_-]*"
        )
        private val PROTECTED_PACKAGES = setOf("pip", "setuptools", "wheel")

        /**
         * A staging target must already exist, be empty, and be physically separate from
         * the runtime overlay. This prevents pip --target from merging into live packages.
         */
        internal fun validateStagingDirectory(
            stagingDirectory: File,
            runtimeOverlay: File?
        ): File {
            require(!java.nio.file.Files.isSymbolicLink(stagingDirectory.toPath())) {
                "Package staging directory cannot be a symbolic link"
            }
            require(stagingDirectory.isDirectory) {
                "Package staging directory must already exist"
            }
            val staging = stagingDirectory.canonicalFile
            val overlay = runtimeOverlay?.canonicalFile
            if (overlay != null) {
                val stagingPath = staging.toPath()
                val overlayPath = overlay.toPath()
                require(stagingPath != overlayPath &&
                    !stagingPath.startsWith(overlayPath) &&
                    !overlayPath.startsWith(stagingPath)
                ) { "Package staging directory must be isolated from the runtime overlay" }
            }
            require(staging.listFiles().orEmpty().isEmpty()) {
                "Package staging directory must be empty before pip installation"
            }
            return staging
        }

        internal fun buildInstallArguments(
            packageNames: List<String>,
            upgrade: Boolean,
            trustedHost: Boolean,
            targetDirectory: File? = null,
            preferBinary: Boolean = false
        ): List<String> {
            require(packageNames.isNotEmpty()) { "At least one package is required" }
            packageNames.forEach(::requireValidPackageRequirement)
            return buildList {
                add("install")
                add("--no-cache-dir")
                if (preferBinary) add("--prefer-binary")
                add("--index-url")
                add(PYPI_INDEX_URL)
                if (upgrade) add("--upgrade")
                if (trustedHost) addTrustedHosts(this)
                targetDirectory?.canonicalFile?.let {
                    addAll(listOf("--target", it.absolutePath))
                }
                addAll(packageNames)
            }
        }

        internal fun buildUninstallArguments(packageName: String): List<String> {
            requireValidPackageName(packageName)
            require(normalizePackageName(packageName) !in PROTECTED_PACKAGES) {
                "Core pip tooling cannot be removed from the package manager"
            }
            return listOf("uninstall", "-y", packageName)
        }

        internal fun buildUpgradeAllArguments(
            packageNames: List<String>,
            trustedHost: Boolean,
            targetDirectory: File? = null
        ): List<String> {
            val targets = packageNames
                .onEach(::requireValidPackageName)
                .filterNot { normalizePackageName(it) in PROTECTED_PACKAGES }
                .distinctBy(::normalizePackageName)
                .ifEmpty { listOf("pip") }
            return buildInstallArguments(
                targets,
                upgrade = true,
                trustedHost = trustedHost,
                targetDirectory = targetDirectory
            )
        }

        /** Earlier import paths win when a normalized distribution exists in multiple roots. */
        internal fun prioritizeInstalledPackagesBySearchPath(
            packagesBySearchPath: List<List<InstalledPackage>>
        ): List<InstalledPackage> = packagesBySearchPath
            .flatten()
            .distinctBy { normalizePackageName(it.name) }
            .sortedBy { it.name.lowercase() }

        /** Outdated status follows the package copy Python imports first. */
        internal fun prioritizeOutdatedPackagesBySearchPath(
            outdatedBySearchPath: List<List<OutdatedPackage>>
        ): List<OutdatedPackage> = outdatedBySearchPath
            .flatten()
            .distinctBy { normalizePackageName(it.name) }
            .sortedBy { it.name.lowercase() }

        internal fun parseInstalledPackageInventory(output: String): List<InstalledPackage> {
            val payload = output.lineSequence()
                .map { it.trim() }
                .lastOrNull { it.startsWith(INSTALLED_INVENTORY_MARKER) }
                ?.removePrefix(INSTALLED_INVENTORY_MARKER)
                ?: throw IllegalArgumentException("Python returned no package inventory marker")
            return parseInstalledPackages(payload)
        }

        internal fun parseInstalledPackages(output: String): List<InstalledPackage> {
            val array = parsePackageArray(output)
            return (0 until array.length()).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                val name = item.optString("name").trim().takeIf { it.isNotEmpty() }
                    ?: return@mapNotNull null
                val version = item.optString("version").trim().takeIf { it.isNotEmpty() }
                    ?: return@mapNotNull null
                InstalledPackage(name, version)
            }.sortedBy { it.name.lowercase() }
        }

        internal fun parseOutdatedPackages(output: String): List<OutdatedPackage> {
            val array = parsePackageArray(output)
            return (0 until array.length()).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                val name = item.optString("name").trim().takeIf { it.isNotEmpty() }
                    ?: return@mapNotNull null
                val current = item.optString("version").trim().takeIf { it.isNotEmpty() }
                    ?: return@mapNotNull null
                val latest = item.optString("latest_version").trim().takeIf { it.isNotEmpty() }
                    ?: return@mapNotNull null
                if (current == latest) null else OutdatedPackage(name, current, latest)
            }.sortedBy { it.name.lowercase() }
        }

        private const val INSTALLED_INVENTORY_MARKER = "DROIDPY_PACKAGE_INVENTORY="

        private fun parsePackageArray(output: String): JSONArray {
            val start = output.indexOf('[')
            val end = output.lastIndexOf(']')
            require(start >= 0 && end > start) { "pip returned an invalid JSON package list" }
            return JSONArray(output.substring(start, end + 1))
        }

        private fun requireValidPackageName(packageName: String) {
            require(PACKAGE_NAME.matches(packageName)) { "Invalid Python package name" }
        }

        private fun requireValidPackageRequirement(requirement: String) {
            require(PACKAGE_REQUIREMENT.matches(requirement)) {
                "Invalid Python package requirement"
            }
        }

        private fun normalizePackageName(packageName: String): String =
            packageName.lowercase().replace(Regex("[-_.]+"), "-")

        private fun addTrustedHosts(arguments: MutableList<String>) {
            arguments += listOf(
                "--trusted-host", "pypi.org",
                "--trusted-host", "files.pythonhosted.org"
            )
        }
    }
}
