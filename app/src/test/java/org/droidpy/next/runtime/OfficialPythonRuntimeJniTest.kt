package org.droidpy.next.runtime

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test

class OfficialPythonRuntimeJniTest {
    private lateinit var root: File
    private lateinit var filesRoot: File
    private lateinit var runtime: OfficialPythonRuntimeJni

    @Before fun setUp() {
        root = Files.createTempDirectory("droidpy-runtime-jni").toFile()
        filesRoot = File(root, "files").apply { mkdirs() }
        runtime = OfficialPythonRuntimeJni(filesRoot)
    }

    @Test fun acceptsRuntimePrefixInsidePrivateFiles() {
        val prefix = File(filesRoot, "python-runtimes/staging/prefix").apply {
            File(this, "lib").mkdirs()
        }
        assertEquals(prefix.canonicalFile, runtime.validatePrefix(prefix))
    }

    @Test fun rejectsRuntimePrefixOutsidePrivateFiles() {
        val outside = File(root, "outside").apply {
            File(this, "lib").mkdirs()
        }
        assertThrows(IllegalArgumentException::class.java) {
            runtime.validatePrefix(outside)
        }
    }

    @Test fun rejectsSymbolicLinkRuntimePrefix() {
        val target = File(filesRoot, "real-prefix").apply {
            File(this, "lib").mkdirs()
        }
        val link = File(filesRoot, "linked-prefix")
        Files.createSymbolicLink(link.toPath(), target.toPath())
        assertThrows(IllegalArgumentException::class.java) {
            runtime.validatePrefix(link)
        }
    }
}
