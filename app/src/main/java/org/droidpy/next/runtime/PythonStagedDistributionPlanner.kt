package org.droidpy.next.runtime

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.security.MessageDigest
import java.util.Base64

/**
 * Builds a side-effect-free file plan for distributions installed into one isolated pip target.
 *
 * A shared placement is only a candidate: callers must still verify Requires-Python against
 * every runtime owner and perform an atomic, conflict-safe promotion before registry registration.
 * This planner never copies, deletes, or registers package files.
 */
internal object PythonStagedDistributionPlanner {
    enum class Placement {
        SHARED_PURE_PYTHON,
        RUNTIME_OVERLAY
    }

    data class StagedDistribution(
        val inspection: PythonWheelCompatibilityInspector.Inspection,
        val manifest: PythonInstalledDistributionRecord.Manifest
    )

    data class PlannedFile(
        val source: File,
        val relativePath: String,
        val expectedHash: String?,
        val expectedSize: Long?
    )

    data class DistributionPlan(
        val distribution: String,
        val version: String,
        val placement: Placement,
        val reason: String?,
        val files: List<PlannedFile>,
        val runtimeSpecificFiles: List<PlannedFile> = emptyList()
    )

    private data class Prepared(
        val name: String,
        val version: String,
        val files: List<PlannedFile>,
        val sharedFiles: List<PlannedFile>,
        val runtimeSpecificFiles: List<PlannedFile>,
        var reason: String?
    )

    fun plan(
        stagingDirectory: File,
        distributions: List<StagedDistribution>,
        existingSharedPaths: Set<String> = emptySet(),
        runtimePythonVersions: Set<String> = emptySet(),
        satisfiesRequiresPython: ((specifier: String, pythonVersion: String) -> Boolean)? = null
    ): List<DistributionPlan> {
        require(!Files.isSymbolicLink(stagingDirectory.toPath())) {
            "Package staging directory cannot be a symbolic link"
        }
        require(stagingDirectory.isDirectory) {
            "Package staging directory is unavailable"
        }
        val root = stagingDirectory.canonicalFile
        val existingPaths = existingSharedPaths.mapNotNull(::normalizeRelativePath).toSet()
        val prepared = distributions.map { staged ->
            val inspection = staged.inspection
            val name = normalizeDistributionName(inspection.distribution)
            val version = inspection.version.trim()
            val identityValid = name != null && version.isNotEmpty() &&
                '/' !in version && '\\' !in version && '\u0000' !in version
            val files = runCatching { resolveManifestFiles(root, staged.manifest) }.getOrNull()
            // CPython bytecode caches are interpreter-specific generated artifacts.
            // They are recreated by the target runtime and must never enter a package overlay.
            val allFiles = files.orEmpty().filterNot { isGeneratedBytecodeCache(it.relativePath) }
            val consoleScripts = allFiles.filter { isGeneratedConsoleScript(it.relativePath) }
            val sharedFiles = allFiles.filterNot {
                isGeneratedConsoleScript(it.relativePath) || isRuntimeSpecificPath(it.relativePath)
            }
            val hasPortablePackageContent = sharedFiles.any { !isDistributionMetadataPath(it.relativePath) }
            val hasOtherRuntimeSpecificFiles = allFiles.any {
                isRuntimeSpecificPath(it.relativePath) && !isGeneratedConsoleScript(it.relativePath)
            }
            val reason = when {
                !identityValid -> "Distribution identity is invalid"
                inspection.placement != PythonWheelCompatibilityInspector.Placement.SHARED_PURE_PYTHON_CANDIDATE ->
                    inspection.reason ?: "Wheel is restricted to its runtime overlay"
                files == null -> "Installed distribution RECORD could not be safely resolved"
                inspection.requiresPython != null && !isCompatibleWithAllRuntimes(
                    inspection.requiresPython,
                    runtimePythonVersions,
                    satisfiesRequiresPython
                ) -> "Requires-Python is not satisfied by every runtime owner or cannot be evaluated"
                hasOtherRuntimeSpecificFiles ->
                    "Installed distribution contains runtime-specific or startup-path files"
                !hasPortablePackageContent ->
                    "Distribution has no portable package files to share"
                else -> null
            }
            Prepared(
                name ?: inspection.distribution,
                version,
                allFiles,
                sharedFiles,
                consoleScripts,
                reason
            )
        }

        // A duplicated distribution identity is ambiguous; do not choose a winner.
        prepared.indices.groupBy { identityKey(prepared[it].name, prepared[it].version) }
            .values.filter { it.size > 1 }
            .flatten()
            .forEach { prepared[it].reason = prepared[it].reason ?: "Staging contains duplicate distribution identities" }

        // Never let two distributions claim the same file, or overwrite a file already in shared storage.
        val candidateOwners = mutableMapOf<String, MutableList<Int>>()
        val consoleScriptOwners = mutableMapOf<String, MutableList<Int>>()
        prepared.forEachIndexed { index, item ->
            if (item.reason == null) {
                item.sharedFiles.forEach { file ->
                    candidateOwners.getOrPut(file.relativePath) { mutableListOf() }.add(index)
                }
                item.runtimeSpecificFiles.forEach { file ->
                    consoleScriptOwners.getOrPut(file.relativePath) { mutableListOf() }.add(index)
                }
            }
        }
        candidateOwners.filterValues { it.size > 1 }.values.flatten().distinct().forEach {
            prepared[it].reason = "Another staged distribution claims the same installed file"
        }
        consoleScriptOwners.filterValues { it.size > 1 }.values.flatten().distinct().forEach {
            prepared[it].reason = "Another staged distribution claims the same runtime console script"
        }
        prepared.forEach { item ->
            if (item.reason == null && item.sharedFiles.any { it.relativePath in existingPaths }) {
                item.reason = "An installed file already exists in shared storage"
            }
        }

        return prepared.map { item ->
            val shared = item.reason == null
            DistributionPlan(
                distribution = item.name,
                version = item.version,
                placement = if (shared) Placement.SHARED_PURE_PYTHON else Placement.RUNTIME_OVERLAY,
                reason = item.reason,
                files = if (shared) item.sharedFiles else item.files,
                runtimeSpecificFiles = if (shared) item.runtimeSpecificFiles else emptyList()
            )
        }
    }

    /**
     * Plans distributions while evaluating each distinct Requires-Python specifier once
     * against the complete runtime-owner set. Missing or failed evaluator results fail closed.
     */
    fun planWithRequiresPythonEvaluator(
        stagingDirectory: File,
        distributions: List<StagedDistribution>,
        existingSharedPaths: Set<String> = emptySet(),
        runtimePythonVersions: Set<String>,
        evaluateRequiresPython: (specifier: String, pythonVersions: Set<String>) -> Map<String, Boolean>
    ): List<DistributionPlan> {
        val evaluations = mutableMapOf<String, Map<String, Boolean>>()
        return plan(
            stagingDirectory = stagingDirectory,
            distributions = distributions,
            existingSharedPaths = existingSharedPaths,
            runtimePythonVersions = runtimePythonVersions,
            satisfiesRequiresPython = { specifier, version ->
                val results = evaluations.getOrPut(specifier) {
                    runCatching {
                        evaluateRequiresPython(specifier, runtimePythonVersions)
                    }.getOrDefault(emptyMap())
                }
                results[version] == true
            }
        )
    }

    /**
     * The caller must provide all current owners plus the runtime requesting installation.
     * The evaluator must implement PEP 440 specifier semantics (for example via pip's
     * vendored packaging); missing context, invalid versions, or evaluator errors fail closed.
     */
    private fun isCompatibleWithAllRuntimes(
        specifier: String,
        runtimePythonVersions: Set<String>,
        evaluator: ((specifier: String, pythonVersion: String) -> Boolean)?
    ): Boolean {
        if (runtimePythonVersions.isEmpty() || evaluator == null) return false
        return runtimePythonVersions.all { version ->
            version.isNotBlank() && runCatching {
                evaluator(specifier, version)
            }.getOrDefault(false)
        }
    }

    private fun resolveManifestFiles(
        root: File,
        manifest: PythonInstalledDistributionRecord.Manifest
    ): List<PlannedFile> {
        val recordFile = resolveSafeFile(root, manifest.recordFile)
        val recordRelative = root.toPath().relativize(recordFile.toPath()).toString()
            .replace(File.separatorChar, '/')
        require(recordRelative.endsWith(".dist-info/RECORD")) {
            "Distribution manifest does not point to a .dist-info/RECORD file"
        }
        val entries = manifest.entries
        require(entries.isNotEmpty() && entries.any { it.relativePath == recordRelative }) {
            "Distribution manifest does not list its own RECORD file"
        }
        return entries.map { entry ->
            val relative = normalizeRelativePath(entry.relativePath)
                ?: throw IllegalArgumentException("Distribution manifest contains an unsafe path")
            val source = resolveSafeFile(root, File(root, relative))
            require(Files.isRegularFile(source.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                "Distribution manifest entry is not a regular file"
            }
            // pip --target records generated root console scripts (for example bin/httpx)
            // with empty hash and size fields. They are runtime-specific and never shared.
            // Derive integrity metadata from the isolated staged bytes so promotion still
            // verifies both the source and the published copy without trusting blank RECORD data.
            val generatedConsoleScript = isGeneratedConsoleScript(relative)
            val expectedHash = if (generatedConsoleScript && entry.hash.isNullOrBlank()) sha256(source) else entry.hash
            val expectedSize = if (generatedConsoleScript && entry.size == null) Files.size(source.toPath()) else entry.size
            PlannedFile(source, relative, expectedHash, expectedSize)
        }.sortedBy { it.relativePath }
    }

    private fun isGeneratedBytecodeCache(relativePath: String): Boolean {
        val normalized = relativePath.lowercase()
        val segments = normalized.split('/')
        return normalized.endsWith(".pyc") ||
            normalized.endsWith(".pyo") ||
            segments.any { it == "__pycache__" }
    }

    private fun isGeneratedConsoleScript(relativePath: String): Boolean {
        val segments = relativePath.split('/')
        return segments.size == 2 && segments[0] == "bin" && segments[1].isNotBlank()
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
        return "sha256=" + Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }

    private fun resolveSafeFile(root: File, candidate: File): File {
        val lexical = candidate.absoluteFile.toPath().normalize()
        require(lexical != root.toPath() && lexical.startsWith(root.toPath())) {
            val relative = runCatching {
                root.toPath().relativize(candidate.absoluteFile.toPath()).toString()
            }.getOrDefault(candidate.name)
                .replace(Regex("[\\p{Cntrl}]"), "?")
                .take(160)
            "Distribution manifest path escapes its isolated directory (relative=$relative)"
        }
        var current = root
        for (segment in root.toPath().relativize(lexical)) {
            current = File(current, segment.toString())
            require(!Files.isSymbolicLink(current.toPath())) {
                "Distribution staging path cannot traverse symbolic links"
            }
        }
        val canonical = lexical.toFile().canonicalFile
        require(canonical.toPath() == lexical && canonical.toPath().startsWith(root.toPath())) {
            "Distribution staging path resolves outside its isolated directory"
        }
        return canonical
    }

    private fun normalizeRelativePath(raw: String): String? = runCatching {
        if (raw.isBlank() || '\\' in raw || '\u0000' in raw) return null
        val path = Paths.get(raw)
        if (path.isAbsolute || path.nameCount == 0 || path.normalize() != path) return null
        if (path.any { it.toString().isEmpty() || it.toString() == "." || it.toString() == ".." }) return null
        path.toString().replace(File.separatorChar, '/')
    }.getOrNull()

    private fun normalizeDistributionName(value: String): String? {
        val normalized = value.trim().lowercase().replace(Regex("[-_.]+"), "-")
        return normalized.takeIf { it.matches(Regex("[a-z0-9]+(?:-[a-z0-9]+)*")) }
    }

    private fun identityKey(name: String, version: String): String = "$name\u0000$version"

    private fun isDistributionMetadataPath(relativePath: String): Boolean =
        relativePath.split('/').any { it.endsWith(".dist-info") || it.endsWith(".egg-info") }

    private fun isRuntimeSpecificPath(relativePath: String): Boolean {
        val path = relativePath.lowercase()
        val segments = path.split('/')
        return segments.firstOrNull() == "bin" ||
            path.endsWith(".pth") ||
            setOf(".so", ".pyd", ".dll", ".dylib", ".a", ".o", ".pyc", ".pyo").any(path::endsWith) ||
            segments.any { it == "__pycache__" || it.endsWith(".data") }
    }
}
