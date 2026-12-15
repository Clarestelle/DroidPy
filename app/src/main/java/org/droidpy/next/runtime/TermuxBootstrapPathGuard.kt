package org.droidpy.next.runtime

import java.io.File
import java.nio.file.Paths

/**
 * Validates paths supplied by the Termux bootstrap archive before writing files
 * or creating symlinks. Path containment is component-aware, not string-based.
 */
internal object TermuxBootstrapPathGuard {
    fun resolveArchiveEntry(root: File, entryName: String): File {
        val rootPath = root.canonicalFile.toPath()
        val relativePath = Paths.get(entryName)
        require(!relativePath.isAbsolute) {
            "Termux bootstrap archive contains an absolute entry path"
        }

        val destination = rootPath.resolve(relativePath).normalize()
        require(destination.startsWith(rootPath)) {
            "Termux bootstrap archive entry escapes its extraction directory"
        }
        return destination.toFile()
    }

    fun resolveSymlinkPath(root: File, linkPath: String): File {
        val link = resolveArchiveEntry(root, linkPath)
        require(link.toPath().normalize() != root.canonicalFile.toPath()) {
            "Termux bootstrap symlink cannot replace the extraction directory"
        }
        verifySymlinkParent(root, link)
        return link
    }

    fun verifySymlinkParent(root: File, link: File) {
        val rootPath = root.canonicalFile.toPath()
        val linkPath = link.toPath().toAbsolutePath().normalize()
        require(linkPath.startsWith(rootPath) && linkPath != rootPath) {
            "Termux bootstrap symlink path escapes its extraction directory"
        }

        val parent = link.parentFile
            ?: throw IllegalArgumentException("Termux bootstrap symlink has no parent directory")
        val canonicalParent = parent.canonicalFile.toPath()
        require(canonicalParent.startsWith(rootPath)) {
            "Termux bootstrap symlink parent resolves outside its extraction directory"
        }
    }
}
