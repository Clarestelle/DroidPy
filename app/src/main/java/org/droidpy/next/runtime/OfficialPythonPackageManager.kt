package org.droidpy.next.runtime

import java.io.File
import org.json.JSONArray

/**
 * Runs pip commands inside the selected official CPython session.
 *
 * All arguments are passed as argv values through runpy; no package name or option is
 * interpolated into a shell command.
 */
internal class OfficialPythonPackageManager(
    private val session: OfficialPythonRuntimeSession,
    private val workingDirectory: File,
    private val targetDirectory: File? = null
) {
    private val packageTarget = targetDirectory?.canonicalFile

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
        onOutput: (String) -> Unit
    ): Int = execute(
        buildInstallArguments(listOf(packageName), upgrade, trustedHost, packageTarget),
        onOutput
    )

    fun uninstall(packageName: String, onOutput: (String) -> Unit): Int =
        execute(buildUninstallArguments(packageName), onOutput)

    fun upgradeAll(
        packageNames: List<String>,
        trustedHost: Boolean = false,
        onOutput: (String) -> Unit
    ): Int = execute(buildUpgradeAllArguments(packageNames, trustedHost, packageTarget), onOutput)

    fun listInstalled(): List<InstalledPackage> {
        val result = executeCaptured(buildList {
            add("list")
            add("--format=json")
            packageTarget?.let { addAll(listOf("--path", it.absolutePath)) }
        })
        check(result.exitCode == 0) { "pip inventory failed (exit=${result.exitCode}): ${result.output.take(1200)}" }
        return parseInstalledPackages(result.output)
    }

    fun listOutdated(trustedHost: Boolean = false): List<OutdatedPackage> {
        val arguments = buildList {
            add("list")
            add("--outdated")
            add("--format=json")
            packageTarget?.let { addAll(listOf("--path", it.absolutePath)) }
            if (trustedHost) addTrustedHosts(this)
        }
        val result = executeCaptured(arguments)
        check(result.exitCode == 0) { "pip update check failed (exit=${result.exitCode}): ${result.output.take(1200)}" }
        return parseOutdatedPackages(result.output)
    }

    private fun execute(arguments: List<String>, onOutput: (String) -> Unit): Int {
        require(arguments.isNotEmpty()) { "pip arguments cannot be empty" }
        return session.executeModule(
            module = "pip",
            arguments = arguments,
            workingDirectory = workingDirectory,
            moduleSearchPaths = listOfNotNull(packageTarget),
            onOutput = onOutput
        )
    }

    private fun executeCaptured(arguments: List<String>): CommandResult {
        val output = StringBuilder()
        val exitCode = execute(arguments) { output.append(it) }
        return CommandResult(exitCode, output.toString())
    }

    private data class CommandResult(val exitCode: Int, val output: String)

    companion object {
        private const val PYPI_INDEX_URL = "https://pypi.org/simple"
        private val PACKAGE_NAME = Regex("[A-Za-z0-9][A-Za-z0-9_.+:-]{0,127}")
        private val PROTECTED_PACKAGES = setOf("pip", "setuptools", "wheel")

        internal fun buildInstallArguments(
            packageNames: List<String>,
            upgrade: Boolean,
            trustedHost: Boolean,
            targetDirectory: File? = null
        ): List<String> {
            require(packageNames.isNotEmpty()) { "At least one package is required" }
            packageNames.forEach(::requireValidPackageName)
            return buildList {
                add("install")
                add("--no-cache-dir")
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

        private fun parsePackageArray(output: String): JSONArray {
            val start = output.indexOf('[')
            val end = output.lastIndexOf(']')
            require(start >= 0 && end > start) { "pip returned an invalid JSON package list" }
            return JSONArray(output.substring(start, end + 1))
        }

        private fun requireValidPackageName(packageName: String) {
            require(PACKAGE_NAME.matches(packageName)) { "Invalid Python package name" }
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
