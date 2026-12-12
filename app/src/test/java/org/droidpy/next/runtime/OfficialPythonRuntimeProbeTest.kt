package org.droidpy.next.runtime

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test

class OfficialPythonRuntimeProbeTest {
    private lateinit var root: File

    @Before fun setUp() { root = Files.createTempDirectory("droidpy-python-probe").toFile() }

    @Test fun readsVersionMachineAndSoabiFromInterpreterOutput() {
        val prefix = createPrefix("""{"version":"3.14.11","machine":"aarch64","soabi":"cpython-314-aarch64-linux-android"}""")
        val result = OfficialPythonRuntimeProbe().probe(prefix, "3.14.11")
        assertEquals("3.14.11", result.version)
        assertEquals("aarch64", result.machine)
        assertEquals("cpython-314-aarch64-linux-android", result.soabi)
        assertEquals(File(prefix, "bin/python3.14").canonicalFile, result.executable)
    }

    @Test fun rejectsInterpreterVersionMismatch() {
        val prefix = createPrefix("""{"version":"3.15.3","machine":"aarch64","soabi":"cpython-315-aarch64-linux-android"}""")
        assertThrows(java.io.IOException::class.java) { OfficialPythonRuntimeProbe().probe(prefix, "3.14.11") }
    }

    @Test fun rejectsNonAndroidSoabi() {
        val prefix = createPrefix("""{"version":"3.14.11","machine":"aarch64","soabi":"cpython-314-aarch64-linux-gnu"}""")
        assertThrows(java.io.IOException::class.java) { OfficialPythonRuntimeProbe().probe(prefix, "3.14.11") }
    }

    @Test fun rejectsInterpreterThatEscapesRuntimePrefix() {
        val prefix = File(root, "prefix").apply { mkdirs() }
        val outside = File(root, "outside-python").apply {
            writeText("#!/system/bin/sh\necho '{\\"version\\":\\"3.14.11\\",\\"machine\\":\\"aarch64\\",\\"soabi\\":\\"cpython-314-aarch64-linux-android\\"}'\n")
            setExecutable(true)
        }
        File(prefix, "bin").mkdirs()
        Files.createSymbolicLink(File(prefix, "bin/python3").toPath(), outside.toPath())
        assertThrows(IllegalArgumentException::class.java) { OfficialPythonRuntimeProbe().probe(prefix, "3.14.11") }
    }

    private fun createPrefix(json: String): File {
        val prefix = File(root, "prefix").apply { mkdirs() }
        val bin = File(prefix, "bin").apply { mkdirs() }
        File(prefix, "lib").mkdirs()
        val interpreter = File(bin, "python3.14")
        interpreter.writeText("#!/system/bin/sh\nprintf '%s\\n' '" + json + "'\n")
        interpreter.setExecutable(true)
        Files.createSymbolicLink(File(bin, "python3").toPath(), java.nio.file.Paths.get(interpreter.name))
        return prefix
    }
}
