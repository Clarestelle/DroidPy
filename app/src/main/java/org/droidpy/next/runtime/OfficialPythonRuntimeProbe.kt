package org.droidpy.next.runtime

import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption

/** Structural validation for python.org's embedded Android CPython package. */
class OfficialPythonRuntimeProbe {
    data class Result(
        val runtimeLibrary: File,
        val version: String,
        val machine: String,
        val soabi: String
    )

    fun probe(runtimePrefix: File, expectedVersion: String): Result {
        val prefix = runtimePrefix.canonicalFile
        require(prefix.isDirectory && !Files.isSymbolicLink(runtimePrefix.toPath())) {
            "Official Python staging prefix is missing or unsafe"
        }
        require(expectedVersion.matches(Regex("^3\\.(14|15)\\.\\d+$"))) {
            "Unsupported official CPython version: $expectedVersion"
        }
        val parts = expectedVersion.split(".")
        val minor = parts.take(2).joinToString(".")
        val library = File(prefix, "lib/libpython$minor.so")
        require(Files.isRegularFile(library.toPath(), LinkOption.NOFOLLOW_LINKS) &&
            !Files.isSymbolicLink(library.toPath())
        ) { "Official CPython shared library is missing or unsafe" }
        val canonicalLibrary = library.canonicalFile
        require(canonicalLibrary.toPath().startsWith(prefix.toPath())) {
            "Official CPython shared library resolves outside its runtime prefix"
        }
        verifyArm64Elf(canonicalLibrary)

        val stdlib = File(prefix, "lib/python$minor")
        require(Files.isDirectory(stdlib.toPath(), LinkOption.NOFOLLOW_LINKS) &&
            !Files.isSymbolicLink(stdlib.toPath())
        ) { "Official CPython standard library directory is missing or unsafe" }
        listOf("os.py", "encodings/__init__.py", "sysconfig/__init__.py").forEach { relative ->
            val file = File(stdlib, relative)
            require(Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                !Files.isSymbolicLink(file.toPath())
            ) { "Official CPython standard library is incomplete: $relative" }
            require(file.canonicalFile.toPath().startsWith(stdlib.canonicalFile.toPath())) {
                "Official CPython standard library path escapes its version directory"
            }
        }

        // The pinned Android target triplet supplies the package ABI. JNI activation
        // will query and verify CPython's live SOABI before enabling this runtime.
        val abiDigits = parts[0].dropWhile { !it.isDigit() } + parts[1]
        return Result(canonicalLibrary, expectedVersion, "aarch64",
            "cpython-$abiDigits-aarch64-linux-android")
    }

    private fun verifyArm64Elf(file: File) {
        val header = ByteArray(20)
        FileInputStream(file).use { input ->
            var offset = 0
            while (offset < header.size) {
                val count = input.read(header, offset, header.size - offset)
                if (count < 0) break
                offset += count
            }
            if (offset != header.size) throw IOException("Official CPython libpython ELF header is truncated")
        }
        if (header[0] != 0x7f.toByte() || header[1] != 'E'.code.toByte() ||
            header[2] != 'L'.code.toByte() || header[3] != 'F'.code.toByte() ||
            header[4] != 2.toByte() || header[5] != 1.toByte()
        ) throw IOException("Official CPython libpython is not a little-endian ELF64 library")
        val machine = (header[18].toInt() and 0xff) or ((header[19].toInt() and 0xff) shl 8)
        if (machine != 183) throw IOException("Official CPython libpython is not Android ARM64 (ELF machine $machine)")
    }
}