package org.droidpy.next.runtime

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OfficialPythonPipBootstrapperTest {
    @Test
    fun refusesPurelibOutsideSelectedRuntimePrefixBeforeNetwork() {
        val root = Files.createTempDirectory("droidpy-pip-prefix").toFile()
        val prefix = File(root, "runtime/prefix").apply { mkdirs() }
        val outside = File(root, "other/site-packages").apply { mkdirs() }
        var opened = false
        val bootstrapper = OfficialPythonPipBootstrapper(root) {
            opened = true
            error("network must not be opened")
        }
        try {
            assertThrows(IllegalArgumentException::class.java) {
                bootstrapper.install(prefix, outside)
            }
            assertFalse(opened)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsChecksumMismatchAndRemovesPartialWheel() {
        val root = Files.createTempDirectory("droidpy-pip-checksum").toFile()
        val prefix = File(root, "runtime/prefix").apply { mkdirs() }
        val purelib = File(prefix, "lib/python3.14/site-packages")
        val bootstrapper = OfficialPythonPipBootstrapper(root) { url ->
            FakeConnection(url, "not a pip wheel".toByteArray())
        }
        try {
            assertThrows(java.io.IOException::class.java) {
                bootstrapper.install(prefix, purelib)
            }
            val temp = File(root, "tmp/droidpy-pip-bootstrap")
            assertTrue(temp.listFiles().orEmpty().isEmpty())
            assertFalse(File(purelib, "pip").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsWheelPathTraversalWithoutWritingOutsideStagingDirectory() {
        val root = Files.createTempDirectory("droidpy-pip-traversal").toFile()
        val prefix = File(root, "runtime/prefix").apply { mkdirs() }
        val purelib = File(prefix, "lib/python3.14/site-packages").apply { mkdirs() }
        val stage = Files.createTempDirectory(purelib.parentFile.toPath(), ".stage-").toFile()
        val wheel = File(root, "malicious.whl")
        try {
            writeWheel(wheel, includeTraversal = true)
            val bootstrapper = OfficialPythonPipBootstrapper(root)
            assertThrows(java.io.IOException::class.java) {
                bootstrapper.extractAndValidate(wheel, stage)
            }
            assertFalse(File(stage.parentFile, "escaped.txt").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsIncorrectWheelMetadata() {
        val root = Files.createTempDirectory("droidpy-pip-metadata").toFile()
        val prefix = File(root, "runtime/prefix").apply { mkdirs() }
        val purelib = File(prefix, "lib/python3.14/site-packages").apply { mkdirs() }
        val stage = Files.createTempDirectory(purelib.parentFile.toPath(), ".stage-").toFile()
        val wheel = File(root, "invalid.whl")
        try {
            writeWheel(wheel, version = "0.0")
            val bootstrapper = OfficialPythonPipBootstrapper(root)
            assertThrows(java.io.IOException::class.java) {
                bootstrapper.extractAndValidate(wheel, stage)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun extractsPinnedPurePythonWheelIntoStagingDirectory() {
        val root = Files.createTempDirectory("droidpy-pip-extract").toFile()
        val prefix = File(root, "runtime/prefix").apply { mkdirs() }
        val purelib = File(prefix, "lib/python3.14/site-packages").apply { mkdirs() }
        val stage = Files.createTempDirectory(purelib.parentFile.toPath(), ".stage-").toFile()
        val wheel = File(root, "pip-test.whl")
        try {
            writeWheel(wheel)
            val count = OfficialPythonPipBootstrapper(root).extractAndValidate(wheel, stage)
            assertTrue(count >= 3)
            assertTrue(File(stage, "pip/__init__.py").isFile)
            assertTrue(File(stage, "pip-26.3.1.dist-info/METADATA").isFile)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun existingPipInstallationIsNotOverwrittenOrDownloadedAgain() {
        val root = Files.createTempDirectory("droidpy-pip-existing").toFile()
        val prefix = File(root, "runtime/prefix").apply { mkdirs() }
        val purelib = File(prefix, "lib/python3.14/site-packages").apply { mkdirs() }
        val existing = File(purelib, "pip").apply { mkdirs() }
        File(existing, "__init__.py").writeText("existing")
        var opened = false
        val bootstrapper = OfficialPythonPipBootstrapper(root) {
            opened = true
            error("existing pip must not be overwritten")
        }
        try {
            assertThrows(IllegalArgumentException::class.java) {
                bootstrapper.install(prefix, purelib)
            }
            assertFalse(opened)
            assertTrue(File(existing, "__init__.py").readText() == "existing")
        } finally {
            root.deleteRecursively()
        }
    }

    private fun writeWheel(file: File, includeTraversal: Boolean = false, version: String = "26.3.1") {
        ZipOutputStream(file.outputStream()).use { zip ->
            fun add(name: String, content: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray())
                zip.closeEntry()
            }
            add("pip/__init__.py", "__version__ = '$version'\n")
            add("pip-26.3.1.dist-info/METADATA", "Name: pip\nVersion: $version\n")
            add("pip-26.3.1.dist-info/WHEEL", "Wheel-Version: 1.0\nTag: py3-none-any\n")
            if (includeTraversal) add("../escaped.txt", "bad")
        }
    }

    private class FakeConnection(url: URL, private val bytes: ByteArray) : HttpURLConnection(url) {
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy(): Boolean = false
        override fun getResponseCode(): Int = HTTP_OK
        override fun getInputStream() = ByteArrayInputStream(bytes)
        override fun getHeaderFieldLong(name: String?, default: Long): Long =
            if (name.equals("Content-Length", ignoreCase = true)) bytes.size.toLong() else default
    }
}
