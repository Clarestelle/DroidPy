package org.droidpy.next.runtime

import java.io.DataOutputStream
import java.io.File
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class OfficialPythonPackageEnvironmentTest {
    @Test
    fun acceptsPipAlreadyInstalledInTheSelectedOfficialRuntimeWithoutNetwork() {
        val root = Files.createTempDirectory("droidpy-official-pip").toFile()
        val prefix = File(root, "python-runtimes/slots/3.14/prefix").apply { mkdirs() }
        val workspace = File(root, "workspace").apply { mkdirs() }
        val purelib = File(prefix, "lib/python3.14/site-packages")
        var probeCount = 0
        var networkOpened = false
        val session = OfficialPythonRuntimeSession(
            initializeRuntime = { "3.14.11" },
            executeCode = { source ->
                val response = when (++probeCount) {
                    1 -> "DROIDPY_PURELIB=${purelib.absolutePath}\\n"
                    2 -> "DROIDPY_PIP_VERSION=26.3.1\\n"
                    else -> error("Unexpected extra runtime probe")
                }
                val port = extractPort(source)
                Socket("127.0.0.1", port).use { socket ->
                    val output = DataOutputStream(socket.getOutputStream())
                    writeOutput(output, response)
                    output.writeByte('E'.code)
                    output.writeInt(0)
                    output.flush()
                }
                0
            },
            interruptRuntime = {}
        )
        val bootstrapper = OfficialPythonPipBootstrapper(root) { url ->
            networkOpened = true
            error("Existing pip must not trigger a download: $url")
        }

        try {
            val status = OfficialPythonPackageEnvironment(root, bootstrapper)
                .ensurePip(prefix, session, workspace)

            assertEquals(purelib.canonicalFile, status.purelib)
            assertEquals("26.3.1", status.pipVersion)
            assertFalse(status.bootstrapped)
            assertFalse(networkOpened)
            assertEquals(2, probeCount)
        } finally {
            session.close()
            root.deleteRecursively()
        }
    }

    private fun extractPort(source: String): Int =
        Regex("""create_connection\\(\\("127\\.0\\.0\\.1", (\\d+)\\)""")
            .find(source)?.groupValues?.get(1)?.toInt()
            ?: error("Could not find the session port in generated Python bootstrap")

    private fun writeOutput(output: DataOutputStream, value: String) {
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        output.writeByte('O'.code)
        output.writeInt(bytes.size)
        output.write(bytes)
        output.flush()
    }
}
