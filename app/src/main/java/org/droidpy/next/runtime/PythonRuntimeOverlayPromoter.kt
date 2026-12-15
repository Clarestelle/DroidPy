package org.droidpy.next.runtime

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import java.util.Base64

/**
 * Installs one distribution plan into a runtime-only site-packages directory.
 *
 * Files are staged and verified before any live path is changed. Existing files are never
 * overwritten: replacement and uninstall require a separate ownership-aware transaction.
 * If a move fails, files already moved by this call are removed on a best-effort basis.
 */
internal class PythonRuntimeOverlayPromotionException(
    message: String,
    val residualFiles: List<File>,
    cause: Throwable
) : IllegalStateException(message, cause)

internal object PythonRuntimeOverlayPromoter {
    private data class PreparedFile(
        val source: File,
        val relativePath: String,
        val destination: File,
        val expectedHash: String?,
        val expectedSize: Long?
    )

    fun promote(
        stagingDirectory: File,
        plan: PythonStagedDistributionPlanner.DistributionPlan,
        runtimeSitePackages: File
    ): List<File> {
        require(plan.placement == PythonStagedDistributionPlanner.Placement.RUNTIME_OVERLAY) {
            "Only runtime-overlay distributions can be promoted to a runtime site-packages directory"
        }
        require(plan.files.isNotEmpty()) { "Runtime-overlay distribution has no installed files" }
        require(!Files.isSymbolicLink(stagingDirectory.toPath())) {
            "Package staging directory cannot be a symbolic link"
        }
        require(stagingDirectory.isDirectory) { "Package staging directory is unavailable" }
        require(!Files.isSymbolicLink(runtimeSitePackages.toPath())) {
            "Runtime package directory cannot be a symbolic link"
        }
        require(runtimeSitePackages.isDirectory || runtimeSitePackages.mkdirs()) {
            "Runtime package directory is unavailable"
        }

        val stagingRoot = stagingDirectory.canonicalFile
        val overlayRoot = runtimeSitePackages.canonicalFile
        val claimedPaths = mutableSetOf<String>()
        val prepared = plan.files.map { planned ->
            val relative = normalizeRelativePath(planned.relativePath)
            require(claimedPaths.add(relative)) {
                "Runtime-overlay distribution contains duplicate file paths"
            }
            val source = resolveRegularFile(stagingRoot, planned.source)
            verifyRecordIntegrity(source, relative, planned.expectedHash, planned.expectedSize)
            val destination = resolveDestination(overlayRoot, relative)
            require(!Files.exists(destination.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                "Runtime package file already exists: $relative"
            }
            validateExistingParents(overlayRoot, relative)
            PreparedFile(source, relative, destination, planned.expectedHash, planned.expectedSize)
        }

        val temporaryRoot = Files.createTempDirectory(
            overlayRoot.toPath(), ".droidpy-overlay-stage-"
        ).toFile()
        val movedFiles = mutableListOf<File>()
        val createdDirectories = mutableListOf<File>()
        try {
            prepared.forEach { file ->
                val temporaryTarget = resolveDestination(temporaryRoot, file.relativePath)
                ensureParentDirectories(temporaryRoot, file.relativePath, null)
                Files.copy(file.source.toPath(), temporaryTarget.toPath())
                verifyRecordIntegrity(
                    temporaryTarget, file.relativePath, file.expectedHash, file.expectedSize
                )
            }

            // Recheck immediately before publishing to avoid overwriting a concurrent installation.
            prepared.forEach { file ->
                validateExistingParents(overlayRoot, file.relativePath)
                require(!Files.exists(file.destination.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    "Runtime package file appeared during installation: ${file.relativePath}"
                }
            }

            prepared.forEach { file ->
                val parent = ensureParentDirectories(
                    overlayRoot, file.relativePath, createdDirectories
                )
                require(parent.toPath().startsWith(overlayRoot.toPath())) {
                    "Runtime package destination escapes its overlay"
                }
                val staged = resolveDestination(temporaryRoot, file.relativePath)
                // Do not use ATOMIC_MOVE: on some providers it may replace a concurrently-created target.
                Files.move(staged.toPath(), file.destination.toPath())
                movedFiles += file.destination
            }
            return movedFiles.toList()
        } catch (error: Exception) {
            val rollbackFailures = mutableListOf<Exception>()
            movedFiles.asReversed().forEach { file ->
                try {
                    Files.deleteIfExists(file.toPath())
                } catch (rollbackError: Exception) {
                    rollbackFailures += rollbackError
                }
            }
            createdDirectories.asReversed().forEach { directory ->
                runCatching { Files.deleteIfExists(directory.toPath()) }
            }
            if (rollbackFailures.isNotEmpty()) {
                val residualFiles = movedFiles.filter {
                    Files.exists(it.toPath(), LinkOption.NOFOLLOW_LINKS)
                }
                val rollbackError = PythonRuntimeOverlayPromotionException(
                    message = "Runtime overlay promotion rollback was incomplete; " +
                        "recovery is required for ${residualFiles.size} published file(s)",
                    residualFiles = residualFiles,
                    cause = error
                )
                rollbackFailures.forEach(rollbackError::addSuppressed)
                throw rollbackError
            }
            throw error
        } finally {
            temporaryRoot.deleteRecursively()
        }
    }

    private fun verifyRecordIntegrity(file: File, relativePath: String, hash: String?, size: Long?) {
        if (relativePath.matches(Regex(".+\\.dist-info/RECORD"))) {
            require(hash == null && size == null) {
                "Distribution RECORD must not contain a self hash or size"
            }
            return
        }
        require(!hash.isNullOrBlank() && size != null && size >= 0L) {
            "Runtime-overlay file '$relativePath' is missing its RECORD hash or size " +
                "(hashPresent=${!hash.isNullOrBlank()}, size=$size)"
        }
        require(Files.size(file.toPath()) == size) {
            "Runtime-overlay file size does not match its RECORD entry"
        }
        val separator = hash.indexOf('=')
        require(separator > 0 && hash.substring(0, separator).equals("sha256", ignoreCase = true)) {
            "Runtime-overlay RECORD must use SHA-256 hashes"
        }
        val expected = runCatching {
            Base64.getUrlDecoder().decode(hash.substring(separator + 1))
        }.getOrElse {
            throw IllegalArgumentException("Runtime-overlay RECORD contains an invalid SHA-256 hash", it)
        }
        require(expected.size == 32) {
            "Runtime-overlay RECORD contains an invalid SHA-256 digest length"
        }
        val actual = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
        require(MessageDigest.isEqual(expected, actual)) {
            "Runtime-overlay file hash does not match its RECORD entry"
        }
    }

    private fun resolveRegularFile(root: File, candidate: File): File {
        val lexical = candidate.absoluteFile.toPath().normalize()
        require(lexical != root.toPath() && lexical.startsWith(root.toPath())) {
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

    private fun resolveDestination(root: File, relative: String): File {
        val path = java.nio.file.Paths.get(relative)
        val target = root.toPath().resolve(path).normalize()
        require(target.startsWith(root.toPath()) && target != root.toPath()) {
            "Runtime package destination escapes its isolated directory"
        }
        return target.toFile()
    }

    private fun normalizeRelativePath(raw: String): String {
        require(raw.isNotBlank() && '\\' !in raw && raw.none { it.code == 0 }) {
            "Runtime-overlay manifest contains an unsafe path"
        }
        val path = java.nio.file.Paths.get(raw)
        require(!path.isAbsolute && path.nameCount > 0 && path.normalize() == path) {
            "Runtime-overlay manifest contains an unsafe path"
        }
        require(path.none {
            it.toString().isEmpty() || it.toString() == "." || it.toString() == ".."
        }) {
            "Runtime-overlay manifest contains an unsafe path"
        }
        return path.toString().replace(File.separatorChar, '/')
    }

    private fun validateExistingParents(root: File, relative: String) {
        var current = root
        relative.split('/').dropLast(1).forEach { segment ->
            current = File(current, segment)
            require(!Files.isSymbolicLink(current.toPath())) {
                "Runtime package path cannot traverse symbolic links"
            }
            if (current.exists()) {
                require(current.isDirectory) {
                    "Runtime package parent path is not a directory"
                }
                require(current.canonicalFile.toPath().startsWith(root.toPath())) {
                    "Runtime package parent path escapes its overlay"
                }
            }
        }
    }

    private fun ensureParentDirectories(
        root: File,
        relative: String,
        created: MutableList<File>?
    ): File {
        var current = root.canonicalFile
        relative.split('/').dropLast(1).forEach { segment ->
            val next = File(current, segment)
            require(!Files.isSymbolicLink(next.toPath())) {
                "Runtime package path cannot traverse symbolic links"
            }
            if (!next.exists()) {
                require(next.mkdir()) { "Unable to create runtime package directory" }
                created?.add(next)
            }
            require(next.isDirectory) {
                "Runtime package parent path is not a directory"
            }
            current = next.canonicalFile
            require(current.toPath().startsWith(root.canonicalFile.toPath())) {
                "Runtime package directory escapes its overlay"
            }
        }
        return current
    }
}
