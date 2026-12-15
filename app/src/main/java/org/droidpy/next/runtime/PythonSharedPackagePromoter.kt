package org.droidpy.next.runtime

import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.COPY_ATTRIBUTES
import java.nio.file.Paths
import java.security.MessageDigest
import java.util.Base64

/**
 * Copies one verified pure-Python distribution into an isolated shared import root.
 *
 * The caller must register the returned directory only after this method succeeds. If registry
 * registration fails, the caller is responsible for deleting the returned directory. This class
 * never changes ownership metadata and never modifies the staging tree.
 */
internal object PythonSharedPackagePromoter {
    fun promote(
        stagingDirectory: File,
        plan: PythonStagedDistributionPlanner.DistributionPlan,
        sharedSitePackages: File,
        compatibilityKey: String
    ): File {
        require(plan.placement == PythonStagedDistributionPlanner.Placement.SHARED_PURE_PYTHON) {
            "Only a verified shared pure-Python distribution can be promoted"
        }
        val name = validateSegment(
            plan.distribution.trim().lowercase().replace(Regex("[-_.]+"), "-"),
            DISTRIBUTION_NAME,
            "distribution name"
        )
        val version = validateSegment(plan.version, DISTRIBUTION_VERSION, "distribution version")
        val key = validateSegment(compatibilityKey.lowercase(), COMPATIBILITY_KEY, "compatibility key")

        require(!Files.isSymbolicLink(stagingDirectory.toPath())) {
            "Package staging directory cannot be a symbolic link"
        }
        require(stagingDirectory.isDirectory) { "Package staging directory is unavailable" }
        val stagingRoot = stagingDirectory.canonicalFile
        val sharedRoot = prepareRoot(sharedSitePackages)
        val packageRoot = ensureDirectories(sharedRoot, listOf(name, version, key))
        val destination = File(packageRoot, "site-packages")
        require(!Files.exists(destination.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            "Shared distribution destination already exists"
        }
        require(plan.files.isNotEmpty()) { "Shared distribution has no installed files" }

        val temporary = Files.createTempDirectory(packageRoot.toPath(), ".site-packages-stage-").toFile()
        var destinationPublished = false
        try {
            val claimed = mutableSetOf<String>()
            plan.files.forEach { planned ->
                val relative = normalizeRelativePath(planned.relativePath)
                require(claimed.add(relative)) { "Shared distribution contains duplicate file paths" }
                val source = resolveStagedFile(stagingRoot, planned.source)
                verifyRecordIntegrity(source, relative, planned.expectedHash, planned.expectedSize)
                val target = resolveDestinationFile(temporary, relative)
                val parentSegments = mutableListOf<String>()
                temporary.toPath().relativize(target.parentFile.toPath()).forEach { segment ->
                    val name = segment.toString()
                    if (name.isNotEmpty()) parentSegments += name
                }
                if (parentSegments.isNotEmpty()) {
                    ensureDirectories(temporary, parentSegments)
                }
                Files.copy(source.toPath(), target.toPath(), COPY_ATTRIBUTES)
                require(Files.size(source.toPath()) == Files.size(target.toPath())) {
                    "Shared package file copy verification failed"
                }
                verifyRecordIntegrity(target, relative, planned.expectedHash, planned.expectedSize)
            }
            try {
                Files.move(temporary.toPath(), destination.toPath(), ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary.toPath(), destination.toPath())
            }
            destinationPublished = true
            SharedPythonPackageFileAccess.sealReadOnly(destination)
            return destination.canonicalFile
        } catch (error: Exception) {
            if (destinationPublished) {
                runCatching { SharedPythonPackageFileAccess.deleteRecursively(destination) }
            } else {
                temporary.deleteRecursively()
            }
            throw error
        }
    }


    private fun verifyRecordIntegrity(file: File, relativePath: String, hash: String?, size: Long?) {
        val isRecordFile = relativePath.matches(Regex(".+\\.dist-info/RECORD"))
        if (isRecordFile) {
            require(hash == null && size == null) {
                "Distribution RECORD must not contain a self hash or size"
            }
            return
        }
        require(!hash.isNullOrBlank() && size != null && size >= 0L) {
            "Shared package file is missing its RECORD hash or size"
        }
        require(Files.size(file.toPath()) == size) {
            "Shared package file size does not match its RECORD entry"
        }
        val separator = hash.indexOf('=')
        require(separator > 0 && hash.substring(0, separator).equals("sha256", ignoreCase = true)) {
            "Shared package RECORD must use SHA-256 hashes"
        }
        val encoded = hash.substring(separator + 1)
        val expected = runCatching { Base64.getUrlDecoder().decode(encoded) }.getOrElse {
            throw IllegalArgumentException("Shared package RECORD contains an invalid SHA-256 hash", it)
        }
        require(expected.size == 32) { "Shared package RECORD contains an invalid SHA-256 digest length" }
        val actual = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
        require(MessageDigest.isEqual(expected, actual)) {
            "Shared package file hash does not match its RECORD entry"
        }
    }

    private fun prepareRoot(root: File): File {
        require(!Files.isSymbolicLink(root.toPath())) {
            "Shared Python package root cannot be a symbolic link"
        }
        require(root.isDirectory || root.mkdirs()) {
            "Shared Python package root is unavailable"
        }
        return root.canonicalFile
    }

    private fun ensureDirectories(root: File, segments: List<String>): File {
        var current = root.canonicalFile
        segments.forEach { segment ->
            validateSegment(segment, PATH_SEGMENT, "shared package path")
            val next = File(current, segment)
            require(!Files.isSymbolicLink(next.toPath())) {
                "Shared package path cannot traverse symbolic links"
            }
            require(next.isDirectory || next.mkdir()) {
                "Unable to create shared package directory"
            }
            current = next.canonicalFile
            require(current.toPath().startsWith(root.canonicalFile.toPath())) {
                "Shared package directory escapes its root"
            }
        }
        return current
    }

    private fun resolveStagedFile(root: File, candidate: File): File {
        val lexical = candidate.absoluteFile.toPath().normalize()
        require(lexical.startsWith(root.toPath()) && lexical != root.toPath()) {
            "Staged package file escapes its staging directory"
        }
        var current = root
        root.toPath().relativize(lexical).forEach { segment ->
            current = File(current, segment.toString())
            require(!Files.isSymbolicLink(current.toPath())) {
                "Staged package files cannot traverse symbolic links"
            }
        }
        val canonical = lexical.toFile().canonicalFile
        require(canonical.toPath() == lexical && canonical.toPath().startsWith(root.toPath())) {
            "Staged package file resolves outside its staging directory"
        }
        require(Files.isRegularFile(canonical.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            "Staged package entry is not a regular file"
        }
        return canonical
    }

    private fun resolveDestinationFile(root: File, relative: String): File {
        val path = Paths.get(relative)
        val target = root.toPath().resolve(path).normalize()
        require(target.startsWith(root.toPath()) && target != root.toPath()) {
            "Shared package destination escapes its isolated directory"
        }
        return target.toFile()
    }

    private fun normalizeRelativePath(raw: String): String {
        require(raw.isNotBlank() && '\\' !in raw && '\u0000' !in raw) {
            "Shared package manifest contains an unsafe path"
        }
        val path = Paths.get(raw)
        require(!path.isAbsolute && path.nameCount > 0 && path.normalize() == path) {
            "Shared package manifest contains an unsafe path"
        }
        require(path.none { it.toString().isEmpty() || it.toString() == "." || it.toString() == ".." }) {
            "Shared package manifest contains an unsafe path"
        }
        return path.toString().replace(File.separatorChar, '/')
    }

    private fun validateSegment(value: String, pattern: Regex, label: String): String {
        require(pattern.matches(value)) { "Invalid $label for shared package storage" }
        return value
    }

    private val DISTRIBUTION_NAME = Regex("[a-z0-9]+(?:-[a-z0-9]+)*")
    private val DISTRIBUTION_VERSION = Regex("[A-Za-z0-9][A-Za-z0-9.+!_-]{0,127}")
    private val COMPATIBILITY_KEY = Regex("[a-f0-9]{64}")
    private val PATH_SEGMENT = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
}
