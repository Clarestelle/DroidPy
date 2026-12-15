package org.droidpy.next.runtime

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/** Filesystem permissions that keep shared package copies immutable to ordinary pip operations. */
internal object SharedPythonPackageFileAccess {
    fun sealReadOnly(packageDirectory: File) {
        require(!Files.isSymbolicLink(packageDirectory.toPath()) && packageDirectory.isDirectory) {
            "Shared package directory is unavailable or unsafe"
        }
        val entries = packageDirectory.walkTopDown().toList()
        entries.forEach { entry ->
            require(!Files.isSymbolicLink(entry.toPath())) {
                "Shared package tree cannot contain symbolic links"
            }
        }
        entries.asReversed().forEach { entry ->
            require(entry.setWritable(false, false)) {
                "Unable to make shared package content read-only"
            }
        }
        require(!Files.isWritable(packageDirectory.toPath())) {
            "Shared package directory remains writable"
        }
    }

    /** Only call after registry ownership confirms that no runtime still references this copy. */
    fun deleteRecursively(packageDirectory: File): Boolean {
        if (!Files.exists(packageDirectory.toPath(), LinkOption.NOFOLLOW_LINKS)) return true
        require(!Files.isSymbolicLink(packageDirectory.toPath()) && packageDirectory.isDirectory) {
            "Shared package directory is unavailable or unsafe"
        }
        val entries = packageDirectory.walkTopDown().toList()
        entries.forEach { entry ->
            require(!Files.isSymbolicLink(entry.toPath())) {
                "Shared package tree cannot contain symbolic links"
            }
        }
        entries.forEach { entry ->
            require(entry.setWritable(true, false)) {
                "Unable to prepare shared package cleanup"
            }
        }
        return packageDirectory.deleteRecursively() &&
            !Files.exists(packageDirectory.toPath(), LinkOption.NOFOLLOW_LINKS)
    }
}
