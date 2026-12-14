package org.droidpy.next.runtime

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.GZIPInputStream

/**
 * Safely unpacks a verified official Android CPython archive into a disposable staging directory.
 *
 * It never activates a runtime or writes into an installed slot. Promotion and registry updates
 * belong to a later installer transaction after the embedded libpython and standard library payload have passed structural validation.
 */
class OfficialPythonRuntimeArchiveExtractor {
    data class Progress(val entriesExtracted: Int, val totalEntries: Int, val bytesExtracted: Long)

    data class ExtractedRuntime(
        val stagingDirectory: File,
        val runtimePrefix: File,
        val version: String,
        val archiveSha256: String
    )

    fun extract(
        release: OfficialPythonRuntimeCatalog.Release,
        archive: File,
        filesRoot: File,
        onProgress: (Progress) -> Unit = {}
    ): ExtractedRuntime {
        val pinned = OfficialPythonRuntimeCatalog.find(release.version)
            ?: throw IllegalArgumentException("Runtime release is not in the official catalog")
        require(pinned == release) { "Runtime metadata differs from the pinned catalog" }
        require(archive.name == release.archiveFileName) {
            "Runtime archive filename does not match the pinned release"
        }

        val root = filesRoot.canonicalFile.toPath()
        val archivePath = archive.canonicalFile.toPath()
        require(archivePath.startsWith(root) && archive.isFile) {
            "Runtime archive must be a regular file inside app-private storage"
        }
        require(!Files.isSymbolicLink(archive.toPath())) {
            "Runtime archive cannot be a symbolic link"
        }
        require(archive.length() in 1..MAX_ARCHIVE_BYTES) {
            "Runtime archive size is outside the permitted range"
        }

        val actualSha256 = sha256(archive)
        if (actualSha256 != release.sha256) {
            throw IOException("Runtime archive SHA-256 mismatch")
        }

        val runtimeRoot = File(filesRoot, "python-runtimes")
        val stagingRoot = File(runtimeRoot, "staging")
        requireSafeDirectory(filesRoot.canonicalFile.toPath(), runtimeRoot)
        requireSafeDirectory(runtimeRoot.canonicalFile.toPath(), stagingRoot)
        val staging = File(stagingRoot, "${release.version}-${UUID.randomUUID()}")
        require(!Files.exists(staging.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            "Runtime staging directory already exists"
        }

        return try {
            val prefix = extractArchivePayload(archive, staging, release, onProgress)
            ExtractedRuntime(staging, prefix, release.version, actualSha256)
        } catch (error: Exception) {
            staging.deleteRecursively()
            throw error
        }
    }

    /**
     * Package-visible for deterministic archive-safety tests. Production callers must use
     * [extract], which checks the pinned official archive digest and app-private location.
     */
    internal fun extractArchivePayload(
        archive: File,
        staging: File,
        release: OfficialPythonRuntimeCatalog.Release,
        onProgress: (Progress) -> Unit = {}
    ): File {
        require(!staging.exists()) { "Runtime staging directory must not already exist" }
        require(staging.mkdirs()) { "Cannot create runtime staging directory" }
        val root = staging.canonicalFile.toPath()
        val seen = mutableSetOf<String>()
        val explicitDirectories = mutableSetOf<String>()
        val symbolicLinks = mutableListOf<Pair<Path, String>>()
        val hardLinks = mutableListOf<Pair<Path, String>>()
        var entries = 0
        var bytes = 0L

        try {
            TarArchiveInputStream(
                BufferedInputStream(
                    GZIPInputStream(BufferedInputStream(FileInputStream(archive)))
                )
            ).use { tar ->
                while (true) {
                    val entry = tar.nextTarEntry ?: break
                    entries += 1
                    if (entries > MAX_ENTRIES) throw IOException("Runtime archive contains too many entries")

                    val relative = safeArchivePath(entry.name) ?: continue
                    val key = relative.toString()
                    if (!seen.add(key)) throw IOException("Runtime archive contains a duplicate path: $key")
                    val target = root.resolve(relative).normalize()
                    requireInsideRoot(root, target)
                    requireNoSymlinkParents(root, target.parent)

                    when {
                        entry.isDirectory -> {
                            if (!explicitDirectories.add(key) && Files.exists(target)) {
                                throw IOException("Runtime archive repeats a directory: $key")
                            }
                            Files.createDirectories(target)
                            requireNoSymlinkParents(root, target)
                            target.toFile().setReadable(true, true)
                            target.toFile().setWritable(true, true)
                            target.toFile().setExecutable(true, true)
                        }
                        entry.isSymbolicLink -> {
                            validateLinkText(entry.linkName)
                            symbolicLinks += target to entry.linkName
                        }
                        entry.isLink -> {
                            validateLinkText(entry.linkName)
                            hardLinks += target to entry.linkName
                        }
                        entry.isFile -> {
                            if (entry.size < 0 || entry.size > MAX_FILE_BYTES) {
                                throw IOException("Runtime archive member has an invalid size: $key")
                            }
                            bytes += entry.size
                            if (bytes > MAX_UNPACKED_BYTES) {
                                throw IOException("Runtime archive expands beyond the permitted size")
                            }
                            Files.createDirectories(target.parent)
                            requireNoSymlinkParents(root, target.parent)
                            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                                throw IOException("Runtime archive path collides with an existing entry: $key")
                            }
                            var copied = 0L
                            FileOutputStream(target.toFile()).use { output ->
                                val buffer = ByteArray(BUFFER_SIZE)
                                while (true) {
                                    val count = tar.read(buffer)
                                    if (count < 0) break
                                    copied += count
                                    if (copied > entry.size) {
                                        throw IOException("Runtime archive member exceeded its declared size: $key")
                                    }
                                    output.write(buffer, 0, count)
                                }
                            }
                            if (copied != entry.size) {
                                throw IOException("Runtime archive member was truncated: $key")
                            }
                            applyFileMode(target.toFile(), entry.mode)
                        }
                        else -> throw IOException("Runtime archive contains an unsupported special file: $key")
                    }
                    onProgress(Progress(entries, -1, bytes))
                }
            }

            // Hard links are copied from already extracted regular files rather than created
            // as filesystem aliases. This avoids link-count tricks and keeps staging self-contained.
            hardLinks.forEach { (linkPath, linkName) ->
                val sourceRelative = safeArchivePath(linkName)
                    ?: throw IOException("Runtime hard link has an empty target")
                val source = root.resolve(sourceRelative).normalize()
                requireInsideRoot(root, source)
                requireNoSymlinkParents(root, source.parent)
                if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS) ||
                    Files.isSymbolicLink(source) ||
                    Files.exists(linkPath, LinkOption.NOFOLLOW_LINKS)
                ) {
                    throw IOException("Runtime hard link target is missing or not a regular file: $linkName")
                }
                Files.createDirectories(linkPath.parent)
                Files.copy(source, linkPath, StandardCopyOption.COPY_ATTRIBUTES)
            }

            symbolicLinks.forEach { (linkPath, linkName) ->
                val rawTarget = Paths.get(linkName)
                if (rawTarget.isAbsolute) throw IOException("Runtime archive contains an absolute symbolic link")
                val resolvedTarget = linkPath.parent.resolve(rawTarget).normalize()
                requireInsideRoot(root, resolvedTarget)
                requireNoSymlinkParents(root, linkPath.parent)
                requireNoSymlinkParents(root, resolvedTarget.parent)
                if (resolvedTarget == root ||
                    !Files.exists(resolvedTarget, LinkOption.NOFOLLOW_LINKS) ||
                    Files.isSymbolicLink(resolvedTarget) ||
                    Files.exists(linkPath, LinkOption.NOFOLLOW_LINKS)
                ) {
                    throw IOException("Runtime symbolic link target is missing, chained, or unsafe: $linkName")
                }
                Files.createSymbolicLink(linkPath, rawTarget)
                val realTarget = linkPath.toRealPath()
                requireInsideRoot(root, realTarget)
            }

            val prefix = staging.toPath().resolve("prefix").normalize()
            requireInsideRoot(root, prefix)
            if (!Files.isDirectory(prefix, LinkOption.NOFOLLOW_LINKS)) {
                throw IOException("Official Android CPython archive does not contain prefix/")
            }
            val libpython = prefix.resolve("lib").resolve(release.libpython)
            if (!Files.isRegularFile(libpython) || Files.isSymbolicLink(libpython)) {
                throw IOException("Official CPython libpython is missing or is not a regular file")
            }
            verifyArm64Elf(libpython)
            val minor = release.version.split(".").take(2).joinToString(".")
            val standardLibrary = prefix.resolve("lib").resolve("python$minor")
            if (!Files.isDirectory(standardLibrary, LinkOption.NOFOLLOW_LINKS) ||
                Files.isSymbolicLink(standardLibrary)
            ) {
                throw IOException("Official CPython standard library directory is missing or unsafe")
            }
            listOf(
                standardLibrary.resolve("os.py"),
                standardLibrary.resolve("encodings").resolve("__init__.py"),
                standardLibrary.resolve("sysconfig").resolve("__init__.py")
            ).forEach { required ->
                if (!Files.isRegularFile(required, LinkOption.NOFOLLOW_LINKS) ||
                    Files.isSymbolicLink(required)
                ) {
                    throw IOException("Official CPython standard library is incomplete: " + prefix.relativize(required))
                }
            }
            // Android CPython is embedded through libpython + JNI; no bin/python3 is shipped.
            return prefix.toFile()
        } catch (error: Exception) {
            staging.deleteRecursively()
            throw error
        }
    }

    private fun safeArchivePath(name: String): Path? {
        if (name.isBlank() || '\\' in name) throw IOException("Runtime archive contains an invalid path")
        val raw = Paths.get(name)
        if (raw.isAbsolute || name.startsWith("/") ||
            raw.any { it.toString() == ".." } ||
            raw.firstOrNull()?.toString()?.matches(Regex("^[A-Za-z]:.*")) == true
        ) {
            throw IOException("Runtime archive contains an unsafe path: $name")
        }
        val normalized = raw.normalize()
        if (normalized.toString().isBlank() || normalized.toString() == ".") return null
        if (normalized.startsWith("..")) throw IOException("Runtime archive path escapes staging: $name")
        return normalized
    }

    private fun validateLinkText(linkName: String) {
        if (linkName.isBlank() || '\\' in linkName) {
            throw IOException("Runtime archive contains an invalid link target")
        }
    }

    private fun requireInsideRoot(root: Path, target: Path) {
        if (!target.normalize().startsWith(root)) {
            throw IOException("Runtime archive path escapes staging")
        }
    }

    private fun requireNoSymlinkParents(root: Path, directory: Path?) {
        if (directory == null) return
        val normalized = directory.normalize()
        requireInsideRoot(root, normalized)
        var cursor = root
        val relative = root.relativize(normalized)
        for (part in relative) {
            cursor = cursor.resolve(part)
            if (Files.isSymbolicLink(cursor)) {
                throw IOException("Runtime archive attempts to write through a symbolic link")
            }
            if (Files.exists(cursor, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(cursor, LinkOption.NOFOLLOW_LINKS)) {
                throw IOException("Runtime archive parent path is not a directory")
            }
        }
    }

    private fun applyFileMode(file: File, mode: Int) {
        file.setReadable(true, true)
        file.setWritable(true, true)
        if (mode and 0b001001001 != 0) {
            // The runtime is stored in app-private storage. Mark executable payloads runnable
            // consistently across host filesystems used by CI and Android's app sandbox.
            val changed = file.setExecutable(true, false)
            if (!changed && !file.canExecute()) {
                throw IOException("Cannot preserve executable permission for runtime file: ${file.name}")
            }
        }
    }

    private fun verifyArm64Elf(file: Path) {
        val header = ByteArray(20)
        FileInputStream(file.toFile()).use { input ->
            var offset = 0
            while (offset < header.size) {
                val count = input.read(header, offset, header.size - offset)
                if (count < 0) break
                offset += count
            }
            if (offset != header.size) throw IOException("libpython ELF header is truncated")
        }
        if (header[0] != 0x7f.toByte() || header[1] != 'E'.code.toByte() ||
            header[2] != 'L'.code.toByte() || header[3] != 'F'.code.toByte() ||
            header[4] != 2.toByte() || header[5] != 1.toByte()
        ) {
            throw IOException("libpython is not a little-endian ELF64 library")
        }
        val machine = (header[18].toInt() and 0xff) or ((header[19].toInt() and 0xff) shl 8)
        if (machine != ELF_MACHINE_AARCH64) {
            throw IOException("libpython is not Android ARM64 (ELF machine $machine)")
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun requireSafeDirectory(root: Path, directory: File) {
        val path = directory.toPath()
        require(!Files.isSymbolicLink(path)) { "Runtime staging parent cannot be a symbolic link" }
        require(path.toAbsolutePath().normalize().startsWith(root.toAbsolutePath().normalize())) {
            "Runtime staging directory must remain inside app-private storage"
        }
        if (!directory.exists()) require(directory.mkdirs()) { "Cannot create runtime staging parent" }
        require(directory.isDirectory && directory.canonicalFile.toPath().startsWith(root)) {
            "Runtime staging parent escapes app-private storage"
        }
    }

    companion object {
        private const val BUFFER_SIZE = 64 * 1024
        private const val MAX_ARCHIVE_BYTES = 512L * 1024L * 1024L
        private const val MAX_FILE_BYTES = 512L * 1024L * 1024L
        private const val MAX_UNPACKED_BYTES = 1536L * 1024L * 1024L
        private const val MAX_ENTRIES = 100_000
        private const val ELF_MACHINE_AARCH64 = 183
    }
}
