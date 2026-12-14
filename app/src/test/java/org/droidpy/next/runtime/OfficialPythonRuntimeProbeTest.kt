package org.droidpy.next.runtime

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test

class OfficialPythonRuntimeProbeTest {
    private lateinit var prefix: File
    private val probe = OfficialPythonRuntimeProbe()

    @Before fun setUp() {
        val root = Files.createTempDirectory("droidpy-cpython-probe").toFile()
        prefix = File(root, "prefix")
        val stdlib = File(prefix, "lib/python3.14")
        File(stdlib, "encodings").mkdirs()
        File(stdlib, "sysconfig").mkdirs()
        File(prefix, "lib/libpython3.14.so").writeBytes(arm64ElfHeader())
        File(stdlib, "os.py").writeText("import posix")
        File(stdlib, "encodings/__init__.py").writeText("# encodings")
        File(stdlib, "sysconfig/__init__.py").writeText("# sysconfig")
    }

    @Test fun validatesEmbeddedRuntimeWithoutCommandLineInterpreter() {
        val result = probe.probe(prefix, "3.14.11")
        assertEquals("3.14.11", result.version)
        assertEquals("aarch64", result.machine)
        assertEquals("cpython-314-aarch64-linux-android", result.soabi)
        assertEquals(File(prefix, "lib/libpython3.14.so").canonicalFile, result.runtimeLibrary)
        assertFalse(File(prefix, "bin/python3").exists())
    }

    @Test fun rejectsMissingSharedLibrary() {
        File(prefix, "lib/libpython3.14.so").delete()
        assertThrows(IllegalArgumentException::class.java) { probe.probe(prefix, "3.14.11") }
    }

    @Test fun rejectsIncompleteStandardLibrary() {
        File(prefix, "lib/python3.14/encodings/__init__.py").delete()
        assertThrows(IllegalArgumentException::class.java) { probe.probe(prefix, "3.14.11") }
    }

    @Test fun rejectsNonArm64SharedLibrary() {
        File(prefix, "lib/libpython3.14.so").writeBytes(arm64ElfHeader().also { it[18] = 62 })
        assertThrows(java.io.IOException::class.java) { probe.probe(prefix, "3.14.11") }
    }

    private fun arm64ElfHeader(): ByteArray = ByteArray(20).apply {
        this[0] = 0x7f
        this[1] = 'E'.code.toByte()
        this[2] = 'L'.code.toByte()
        this[3] = 'F'.code.toByte()
        this[4] = 2
        this[5] = 1
        this[18] = 183.toByte()
        this[19] = 0
    }
}