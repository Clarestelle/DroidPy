package org.droidpy.next.runtime

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths

/**
 * Reads an installed distribution's PEP 376 RECORD without trusting paths from package metadata.
 *
 * The returned paths are confined to one isolated pip staging directory. Missing files,
 * symlinks, duplicate entries, malformed CSV, and path traversal make the entire manifest
 * unusable; callers must keep that distribution in its runtime overlay.
 */
internal object PythonInstalledDistributionRecord {
    data class Entry(
        val relativePath: String,
        val hash: String?,
        val size: Long?
    )

    data class Manifest(
        val recordFile: File,
        val entries: List<Entry>
    )

    fun read(stagingDirectory: File, recordFile: File): Manifest {
        require(!Files.isSymbolicLink(stagingDirectory.toPath())) {
            "Package staging directory cannot be a symbolic link"
        }
        require(stagingDirectory.isDirectory) {
            "Package staging directory is unavailable"
        }
        val root = stagingDirectory.canonicalFile
        val record = resolveSafeFile(root, recordFile)
        val relativeRecord = root.toPath().relativize(record.toPath()).toString()
            .replace(File.separatorChar, '/')
        require(relativeRecord.matches(Regex(".+\\.dist-info/RECORD"))) {
            "Distribution RECORD must be inside a .dist-info directory"
        }

        val rows = parseCsv(record.readText(Charsets.UTF_8))
        require(rows.isNotEmpty()) { "Distribution RECORD is empty" }
        val seen = mutableSetOf<String>()
        val entries = rows.map { row ->
            require(row.size == 3) { "Distribution RECORD row must contain three columns" }
            val rawPath = row[0]
            require(rawPath.isNotBlank()) { "Distribution RECORD contains an empty path" }
            val path = Paths.get(rawPath)
            require(!path.isAbsolute && path.nameCount > 0 &&
                '\\' !in rawPath && '\u0000' !in rawPath
            ) { "Distribution RECORD contains an unsafe relative path" }

            // PEP 376 RECORD entries can contain harmless in-root dot segments (for
            // example package/../bin/tool). Normalize first, then enforce the staging
            // root boundary and symlink checks in resolveSafeFile below.
            val normalized = path.normalize()
            require(normalized.nameCount > 0 && normalized.toString().isNotBlank()) {
                "Distribution RECORD contains an empty normalized path"
            }
            // pip --target records files from its prefix schemes relative to purelib.
            // Accept only the known bin/share layouts and map them into the isolated target;
            // every other parent-relative path remains rejected.
            val stagingRelative = when {
                normalized.nameCount >= 4 &&
                    normalized.getName(0).toString() == ".." &&
                    normalized.getName(1).toString() == ".." &&
                    normalized.getName(2).toString() in setOf("bin", "share") -> {
                    val schemeDirectory = normalized.getName(2).toString()
                    Paths.get(schemeDirectory).resolve(normalized.subpath(3, normalized.nameCount))
                }
                normalized.nameCount > 0 && normalized.getName(0).toString() == ".." ->
                    throw IllegalArgumentException(
                        "Distribution RECORD contains an unsupported parent-relative path " +
                            "(relative=${diagnosticRelativePath(root, File(root, rawPath))})"
                    )
                else -> normalized
            }
            val relative = stagingRelative.toString().replace(File.separatorChar, '/')
            require(seen.add(relative)) { "Distribution RECORD contains a duplicate path" }
            val file = resolveSafeFile(root, File(root, relative))
            require(Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                "Distribution RECORD references a missing or non-file entry"
            }
            val size = row[2].takeIf { it.isNotEmpty() }?.toLongOrNull()
            require(row[2].isEmpty() || (size != null && size >= 0L)) {
                "Distribution RECORD contains an invalid file size"
            }
            Entry(relative, row[1].takeIf { it.isNotEmpty() }, size)
        }
        require(relativeRecord in seen) {
            "Distribution RECORD does not list itself"
        }
        return Manifest(record, entries)
    }

    private fun resolveSafeFile(root: File, candidate: File): File {
        val lexicalPath = candidate.absoluteFile.toPath().normalize()
        require(lexicalPath != root.toPath() && lexicalPath.startsWith(root.toPath())) {
            "Distribution staging path escapes its isolated directory " +
                "(relative=${diagnosticRelativePath(root, candidate)})"
        }
        var current = root
        val relative = root.toPath().relativize(lexicalPath)
        for (segment in relative) {
            current = File(current, segment.toString())
            require(!Files.isSymbolicLink(current.toPath())) {
                "Distribution staging path cannot traverse symbolic links"
            }
        }
        val canonical = lexicalPath.toFile().canonicalFile
        require(canonical.toPath() == lexicalPath && canonical.toPath().startsWith(root.toPath())) {
            "Distribution staging path resolves outside its isolated directory"
        }
        return canonical
    }

    private fun diagnosticRelativePath(root: File, candidate: File): String =
        runCatching {
            root.toPath().relativize(candidate.absoluteFile.toPath()).toString()
        }.getOrDefault(candidate.name)
            .replace(Regex("[\\p{Cntrl}]"), "?")
            .take(160)

    /** Small strict CSV reader for RECORD's three-column format, including quoted commas. */
    private fun parseCsv(input: String): List<List<String>> {
        if (input.isEmpty()) return emptyList()
        val rows = mutableListOf<List<String>>()
        var index = 0
        while (index < input.length) {
            val fields = mutableListOf<String>()
            var rowFinished = false
            while (!rowFinished) {
                val value = StringBuilder()
                if (index < input.length && input[index] == '"') {
                    index++
                    var closed = false
                    while (index < input.length) {
                        val character = input[index++]
                        if (character == '"') {
                            if (index < input.length && input[index] == '"') {
                                value.append('"')
                                index++
                            } else {
                                closed = true
                                break
                            }
                        } else {
                            value.append(character)
                        }
                    }
                    require(closed) { "Distribution RECORD contains an unterminated CSV field" }
                    require(index == input.length || input[index] == ',' ||
                        input[index] == '\n' || input[index] == '\r'
                    ) { "Distribution RECORD contains invalid CSV after a quoted field" }
                } else {
                    while (index < input.length && input[index] != ',' &&
                        input[index] != '\n' && input[index] != '\r'
                    ) {
                        require(input[index] != '"') {
                            "Distribution RECORD contains an invalid quote in an unquoted field"
                        }
                        value.append(input[index++])
                    }
                }
                fields += value.toString()
                if (index >= input.length) {
                    rowFinished = true
                } else {
                    when (input[index]) {
                        ',' -> index++
                        '\n' -> {
                            index++
                            rowFinished = true
                        }
                        '\r' -> {
                            index++
                            if (index < input.length && input[index] == '\n') index++
                            rowFinished = true
                        }
                    }
                }
            }
            rows += fields
        }
        return rows
    }
}
