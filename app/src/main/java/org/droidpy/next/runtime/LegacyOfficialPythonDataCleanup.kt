package org.droidpy.next.runtime

import java.io.File
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * Removes only data directories owned exclusively by the retired Official ARM64 CPython runtime.
 * Shared site-packages, Termux overlays, the Termux prefix, and user workspace are not allowlisted.
 * All traversal uses NOFOLLOW_LINKS semantics.
 */
object LegacyOfficialPythonDataCleanup {
    private val ownedRelativePaths = listOf(
        "python-runtimes",
        "py_user/lib/python/runtimes/official-jni"
    )

    data class Result(
        val removedEntries: Int,
        val freedBytes: Long,
        val failures: List<String>,
        val skippedTargets: List<String>
    )

    fun cleanup(filesDir: File): Result {
        var removedEntries = 0
        var freedBytes = 0L
        val failures = mutableListOf<String>()
        val skipped = mutableListOf<String>()

        val inputRoot = filesDir.toPath().toAbsolutePath().normalize()
        if (Files.isSymbolicLink(inputRoot) || !Files.isDirectory(inputRoot)) {
            return Result(0, 0L, listOf("filesDir-unavailable-or-symlink"), ownedRelativePaths)
        }

        val root = try {
            filesDir.canonicalFile.toPath().normalize()
        } catch (error: Exception) {
            return Result(0, 0L, listOf("filesDir-canonical-${error.javaClass.simpleName}"), ownedRelativePaths)
        }

        for (relative in ownedRelativePaths) {
            val target = root.resolve(relative).normalize()
            if (!target.startsWith(root) || target == root) {
                failures += "$relative:invalid-target"
                continue
            }
            if (!Files.exists(target, java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue

            // Reject symlink ancestors; the target itself may be a symlink and is only unlinked.
            var ancestor = target.parent
            var unsafeAncestor = false
            while (ancestor != null && ancestor.startsWith(root) && ancestor != root) {
                if (Files.isSymbolicLink(ancestor) ||
                    !Files.exists(ancestor, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                ) {
                    unsafeAncestor = true
                    break
                }
                ancestor = ancestor.parent
            }
            if (unsafeAncestor || ancestor != root) {
                skipped += relative
                continue
            }

            val parentCanonical = try {
                target.parent.toFile().canonicalFile.toPath().normalize()
            } catch (error: Exception) {
                failures += "$relative:parent-canonical-${error.javaClass.simpleName}"
                continue
            }
            if (parentCanonical != target.parent) {
                skipped += relative
                continue
            }

            // walkFileTree does not follow symbolic links by default. A symlink at the
            // target or below it is unlinked as an entry; its destination survives.
            try {
                Files.walkFileTree(target, object : SimpleFileVisitor<Path>() {
                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        try {
                            val size = attrs.size()
                            Files.delete(file)
                            removedEntries += 1
                            freedBytes += size
                        } catch (error: Exception) {
                            failures += "$relative:${file.fileName}-${error.javaClass.simpleName}"
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(file: Path, error: java.io.IOException): FileVisitResult {
                        failures += "$relative:${file.fileName}-${error.javaClass.simpleName}"
                        return FileVisitResult.CONTINUE
                    }

                    override fun postVisitDirectory(dir: Path, error: java.io.IOException?): FileVisitResult {
                        if (error != null) {
                            failures += "$relative:${dir.fileName}-${error.javaClass.simpleName}"
                            return FileVisitResult.CONTINUE
                        }
                        try {
                            Files.delete(dir)
                            removedEntries += 1
                        } catch (deleteError: Exception) {
                            failures += "$relative:${dir.fileName}-${deleteError.javaClass.simpleName}"
                        }
                        return FileVisitResult.CONTINUE
                    }
                })
            } catch (error: Exception) {
                failures += "$relative:${error.javaClass.simpleName}"
            }
        }

        return Result(removedEntries, freedBytes, failures, skipped)
    }
}
