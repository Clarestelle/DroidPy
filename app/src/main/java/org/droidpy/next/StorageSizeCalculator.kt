package org.droidpy.next

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * Counts regular files without following symbolic links.
 *
 * A symlink contributes zero bytes here; its target is counted only if that
 * target is independently present in the traversed directory tree.
 */
internal object StorageSizeCalculator {
    fun directorySize(target: File): Long {
        val path = target.toPath()
        if (Files.isSymbolicLink(path)) return 0L
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return 0L
        if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            return runCatching { Files.size(path) }.getOrDefault(0L)
        }
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) return 0L

        var total = 0L
        target.listFiles()?.forEach { child ->
            total += directorySize(child)
        }
        return total
    }
}
