package org.droidpy.next.runtime

import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.zip.ZipFile

/**
 * Conservatively identifies wheels that may be promoted into the shared pure-Python store.
 *
 * This is only a compatibility gate: callers must still install into an isolated staging
 * directory and verify the Requires-Python field against each runtime before registering owners.
 * Anything uncertain remains in its runtime-specific overlay.
 */
internal object PythonWheelCompatibilityInspector {
    enum class Placement {
        SHARED_PURE_PYTHON_CANDIDATE,
        RUNTIME_OVERLAY
    }

    data class Inspection(
        val distribution: String,
        val version: String,
        val requiresPython: String?,
        val placement: Placement,
        val reason: String?
    )

    fun inspect(
        wheelFile: File,
        runtimePythonVersion: String,
        satisfiesRequiresPython: (specifier: String, pythonVersion: String) -> Boolean
    ): Inspection {
        val filename = wheelFile.name
        val segments = filename.removeSuffixIgnoreCase(".whl").split('-')
        if (!wheelFile.isFile || !filename.endsWith(".whl", ignoreCase = true) || segments.size < 5) {
            return overlay(segments.firstOrNull().orEmpty(), segments.getOrNull(1).orEmpty(), null,
                "Wheel file name or file is invalid")
        }

        val pythonTags = segments[segments.size - 3].split('.').toSet()
        val abiTag = segments[segments.size - 2]
        val platformTag = segments[segments.size - 1]
        if (pythonTags.isEmpty() || "py3" !in pythonTags ||
            pythonTags.any { it !in UNIVERSAL_PYTHON_TAGS } ||
            abiTag != "none" || platformTag != "any"
        ) {
            return overlay(segments[0], segments[1], null,
                "Wheel tags are not universal across Python 3 runtimes")
        }

        return runCatching {
            ZipFile(wheelFile).use { archive ->
                val entries = Collections.list(archive.entries()).filterNot { it.isDirectory }
                val wheelMetadata = entries.filter { it.name.endsWith(".dist-info/WHEEL", ignoreCase = true) }
                val packageMetadata = entries.filter { it.name.endsWith(".dist-info/METADATA", ignoreCase = true) }
                if (wheelMetadata.size != 1 || packageMetadata.size != 1) {
                    return@use overlay(segments[0], segments[1], null,
                        "Wheel must contain exactly one WHEEL and METADATA file")
                }

                val wheelHeaders = archive.getInputStream(wheelMetadata.single()).bufferedReader(StandardCharsets.UTF_8).use {
                    parseHeaders(it.readLines())
                }
                val packageHeaders = archive.getInputStream(packageMetadata.single()).bufferedReader(StandardCharsets.UTF_8).use {
                    parseHeaders(it.readLines())
                }

                if (wheelHeaders["root-is-purelib"]?.singleOrNull()?.equals("true", ignoreCase = true) != true) {
                    return@use overlay(segments[0], segments[1], packageHeaders["requires-python"]?.singleOrNull(),
                        "Wheel metadata does not declare Root-Is-Purelib: true")
                }

                val expectedTags = pythonTags.map { "$it-none-any" }.toSet()
                val declaredTags = wheelHeaders["tag"].orEmpty().toSet()
                if (declaredTags != expectedTags) {
                    return@use overlay(segments[0], segments[1], packageHeaders["requires-python"]?.singleOrNull(),
                        "Wheel filename tags and WHEEL metadata tags do not match")
                }

                val unsafeEntry = entries.firstOrNull { entry ->
                    val path = entry.name.lowercase()
                    NATIVE_SUFFIXES.any(path::endsWith) ||
                        path.endsWith(".pth") ||
                        "/.data/platlib/" in "/$path" ||
                        "/.data/scripts/" in "/$path"
                }
                if (unsafeEntry != null) {
                    return@use overlay(segments[0], segments[1], packageHeaders["requires-python"]?.singleOrNull(),
                        "Wheel contains native, startup-path, or platform-specific files")
                }

                val requiresPython = packageHeaders["requires-python"]?.singleOrNull()?.trim()
                    ?.takeIf { it.isNotEmpty() }
                if (requiresPython != null && !satisfiesRequiresPython(requiresPython, runtimePythonVersion)) {
                    return@use overlay(segments[0], segments[1], requiresPython,
                        "Requires-Python is not satisfied by this runtime")
                }

                Inspection(
                    distribution = segments[0],
                    version = segments[1],
                    requiresPython = requiresPython,
                    placement = Placement.SHARED_PURE_PYTHON_CANDIDATE,
                    reason = null
                )
            }
        }.getOrElse {
            overlay(segments[0], segments[1], null,
                "Wheel compatibility inspection failed: ${it.javaClass.simpleName}")
        }
    }

    private fun parseHeaders(lines: List<String>): Map<String, List<String>> {
        val headers = linkedMapOf<String, MutableList<String>>()
        var previousKey: String? = null
        for (line in lines) {
            if ((line.startsWith(' ') || line.startsWith('\t')) && previousKey != null) {
                val values = headers.getValue(previousKey)
                values[values.lastIndex] = values.last() + " " + line.trim()
                continue
            }
            val separator = line.indexOf(':')
            if (separator <= 0) {
                previousKey = null
                continue
            }
            val key = line.substring(0, separator).trim().lowercase()
            val value = line.substring(separator + 1).trim()
            headers.getOrPut(key) { mutableListOf() }.add(value)
            previousKey = key
        }
        return headers
    }

    private fun overlay(
        distribution: String,
        version: String,
        requiresPython: String?,
        reason: String
    ) = Inspection(
        distribution = distribution,
        version = version,
        requiresPython = requiresPython,
        placement = Placement.RUNTIME_OVERLAY,
        reason = reason
    )

    private fun String.removeSuffixIgnoreCase(suffix: String): String =
        if (endsWith(suffix, ignoreCase = true)) dropLast(suffix.length) else this

    private val UNIVERSAL_PYTHON_TAGS = setOf("py2", "py3")
    private val NATIVE_SUFFIXES = setOf(".so", ".pyd", ".dll", ".dylib", ".a", ".o", ".pyc")
}
