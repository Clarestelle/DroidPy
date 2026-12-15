package org.droidpy.next.runtime

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * Discovers pip's expanded distributions in one isolated --target directory.
 *
 * Discovery is deliberately all-or-nothing: malformed metadata, unsafe paths, or files that
 * are not claimed by a distribution RECORD abort discovery. The caller must then retain the
 * complete staging tree in the requesting runtime's overlay rather than partially promoting it.
 */
internal object PythonStagedDistributionDiscovery {
    fun discover(
        stagingDirectory: File,
        runtimePythonVersion: String,
        satisfiesRequiresPython: (specifier: String, pythonVersion: String) -> Boolean
    ): List<PythonStagedDistributionPlanner.StagedDistribution> {
        require(!Files.isSymbolicLink(stagingDirectory.toPath())) {
            "Package staging directory cannot be a symbolic link"
        }
        require(stagingDirectory.isDirectory) { "Package staging directory is unavailable" }
        require(runtimePythonVersion.isNotBlank()) { "Runtime Python version is required" }
        val root = stagingDirectory.canonicalFile
        val distInfoDirectories = root.listFiles().orEmpty()
            .filter { it.name.endsWith(".dist-info", ignoreCase = true) }
            .sortedBy { it.name.lowercase() }
        require(distInfoDirectories.isNotEmpty()) {
            "Pip staging directory contains no installed distribution metadata"
        }

        val discovered = distInfoDirectories.map { directory ->
            require(!Files.isSymbolicLink(directory.toPath()) && directory.isDirectory) {
                "Distribution metadata directory is unsafe"
            }
            require(directory.canonicalFile.parentFile == root) {
                "Distribution metadata directory escapes the staging root"
            }
            val wheelFile = requireMetadataFile(directory, "WHEEL")
            val metadataFile = requireMetadataFile(directory, "METADATA")
            val recordFile = requireMetadataFile(directory, "RECORD")
            val wheelHeaders = parseHeaders(wheelFile.readText(Charsets.UTF_8))
            val packageHeaders = parseHeaders(metadataFile.readText(Charsets.UTF_8))

            val name = packageHeaders.singleHeader("name")
            val version = packageHeaders.singleHeader("version")
            require(name.matches(DISTRIBUTION_NAME)) { "Distribution METADATA has an invalid Name" }
            require(version.matches(DISTRIBUTION_VERSION)) { "Distribution METADATA has an invalid Version" }

            val tags = wheelHeaders["tag"].orEmpty().flatMap { it.split(',') }
                .map(String::trim).filter(String::isNotEmpty).toSet()
            val rootIsPure = wheelHeaders.singleHeader("root-is-purelib")
                .equals("true", ignoreCase = true)
            val requiresPython = packageHeaders["requires-python"]?.singleOrNull()
                ?.trim()?.takeIf(String::isNotEmpty)
            val manifest = PythonInstalledDistributionRecord.read(root, recordFile)

            val invalidTag = tags.isEmpty() || "py3-none-any" !in tags ||
                tags.any { it !in UNIVERSAL_TAGS }
            val unsafeFile = manifest.entries.firstOrNull { entry ->
                isRuntimeSpecificPath(entry.relativePath)
            }
            val inspection = when {
                !rootIsPure -> overlay(name, version, requiresPython,
                    "Installed WHEEL metadata does not declare Root-Is-Purelib: true")
                invalidTag -> overlay(name, version, requiresPython,
                    "Installed WHEEL tags are not universal across Python 3 runtimes")
                unsafeFile != null -> overlay(name, version, requiresPython,
                    "Installed distribution contains runtime-specific file: ${unsafeFile.relativePath.take(160)}")
                requiresPython != null && !runCatching {
                    satisfiesRequiresPython(requiresPython, runtimePythonVersion)
                }.getOrDefault(false) -> overlay(name, version, requiresPython,
                    "Requires-Python is not satisfied by the requesting runtime")
                else -> PythonWheelCompatibilityInspector.Inspection(
                    distribution = name,
                    version = version,
                    requiresPython = requiresPython,
                    placement = PythonWheelCompatibilityInspector.Placement.SHARED_PURE_PYTHON_CANDIDATE,
                    reason = null
                )
            }
            PythonStagedDistributionPlanner.StagedDistribution(inspection, manifest)
        }

        // One physical file must have exactly one distribution owner. A set union alone would
        // hide overlapping RECORD claims and could let an overlay copy overwrite a shared copy.
        val claimOwners = mutableMapOf<String, MutableSet<String>>()
        discovered.forEachIndexed { index, staged ->
            val owner = distInfoDirectories[index].name
            staged.manifest.entries.forEach { entry ->
                claimOwners.getOrPut(entry.relativePath) { linkedSetOf() }.add(owner)
            }
        }
        require(claimOwners.values.none { it.size > 1 }) {
            "Pip staging directory contains files claimed by multiple distribution RECORDs"
        }

        val claimedPaths = claimOwners.keys
        val actualFiles = collectRegularFiles(root)
        require(actualFiles.all { it in claimedPaths }) {
            "Pip staging directory contains files not claimed by any distribution RECORD"
        }
        return discovered
    }

    private fun requireMetadataFile(directory: File, name: String): File {
        val file = File(directory, name)
        require(!Files.isSymbolicLink(file.toPath()) &&
            Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)
        ) { "Installed distribution is missing a safe $name file" }
        require(file.canonicalFile.parentFile == directory.canonicalFile) {
            "Installed distribution $name file escapes its metadata directory"
        }
        return file.canonicalFile
    }

    private fun parseHeaders(content: String): Map<String, List<String>> {
        val headers = linkedMapOf<String, MutableList<String>>()
        var previousKey: String? = null
        content.lineSequence().forEach { line ->
            if ((line.startsWith(' ') || line.startsWith('\t')) && previousKey != null) {
                val values = headers.getValue(previousKey)
                values[values.lastIndex] = values.last() + " " + line.trim()
                return@forEach
            }
            val separator = line.indexOf(':')
            if (separator <= 0) {
                previousKey = null
                return@forEach
            }
            val key = line.substring(0, separator).trim().lowercase()
            val value = line.substring(separator + 1).trim()
            headers.getOrPut(key) { mutableListOf() }.add(value)
            previousKey = key
        }
        return headers
    }

    private fun Map<String, List<String>>.singleHeader(name: String): String {
        val values = get(name).orEmpty()
        require(values.size == 1 && values.single().isNotBlank()) {
            "Installed distribution metadata must contain exactly one $name header"
        }
        return values.single().trim()
    }

    private fun collectRegularFiles(root: File): Set<String> {
        val result = linkedSetOf<String>()
        fun visit(directory: File) {
            directory.listFiles().orEmpty().forEach { child ->
                require(!Files.isSymbolicLink(child.toPath())) {
                    "Pip staging directory cannot contain symbolic links"
                }
                if (child.isDirectory) {
                    visit(child)
                } else {
                    require(Files.isRegularFile(child.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                        "Pip staging directory contains a non-regular file"
                    }
                    result += root.toPath().relativize(child.canonicalFile.toPath())
                        .toString().replace(File.separatorChar, '/')
                }
            }
        }
        visit(root)
        return result
    }

    private fun isRuntimeSpecificPath(value: String): Boolean {
        val path = value.lowercase()
        val segments = path.split('/')
        return segments.firstOrNull() == "bin" ||
            path.endsWith(".pth") ||
            NATIVE_SUFFIXES.any(path::endsWith) ||
            segments.any { it == "__pycache__" || it.endsWith(".data") }
    }

    private fun overlay(
        name: String,
        version: String,
        requiresPython: String?,
        reason: String
    ) = PythonWheelCompatibilityInspector.Inspection(
        distribution = name,
        version = version,
        requiresPython = requiresPython,
        placement = PythonWheelCompatibilityInspector.Placement.RUNTIME_OVERLAY,
        reason = reason
    )

    private val UNIVERSAL_TAGS = setOf("py2-none-any", "py3-none-any")
    private val NATIVE_SUFFIXES = setOf(".so", ".pyd", ".dll", ".dylib", ".a", ".o", ".pyc", ".pyo")
    private val DISTRIBUTION_NAME = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}")
    private val DISTRIBUTION_VERSION = Regex("[A-Za-z0-9][A-Za-z0-9.+!_-]{0,127}")
}
