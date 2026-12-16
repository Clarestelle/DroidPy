package org.droidpy.next.runtime

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PythonInstalledDistributionRecordTest {
    @Test
    fun readsThreeColumnRecordAndQuotedCommaPaths() = withStaging { root ->
        val packageFile = File(root, "sample_pkg/module,name.py").apply {
            parentFile?.mkdirs()
            writeText("VALUE = 1")
        }
        val record = File(root, "sample_pkg-1.2.0.dist-info/RECORD").apply {
            parentFile?.mkdirs()
            writeText(
                "\"sample_pkg/module,name.py\",sha256=abc,9\n" +
                    "sample_pkg-1.2.0.dist-info/RECORD,,"
            )
        }

        val manifest = PythonInstalledDistributionRecord.read(root, record)

        assertEquals(2, manifest.entries.size)
        assertEquals("sample_pkg/module,name.py", manifest.entries.first().relativePath)
        assertEquals("sha256=abc", manifest.entries.first().hash)
        assertEquals(9L, manifest.entries.first().size)
        assertTrue(manifest.entries.any { it.relativePath.endsWith(".dist-info/RECORD") })
        assertTrue(packageFile.isFile)
    }

    @Test
    fun normalizesHarmlessDotSegmentsWhileKeepingResolvedPathsInsideStaging() = withStaging { root ->
        File(root, "present.py").writeText("safe")
        val record = createRecord(root, "nested/../present.py,,4\n")

        val manifest = PythonInstalledDistributionRecord.read(root, record)

        assertTrue(manifest.entries.any { it.relativePath == "present.py" })
    }

    @Test
    fun rejectsParentTraversal() = withStaging { root ->
        val outside = File(root.parentFile, "outside.py").apply { writeText("unsafe") }
        val record = createRecord(root, "../outside.py,,\n")
        try {
            val error = assertThrows(IllegalArgumentException::class.java) {
                PythonInstalledDistributionRecord.read(root, record)
            }
            assertTrue(error.message.orEmpty().contains("../outside.py"))
        } finally {
            outside.delete()
        }
    }

    @Test
    fun mapsPipTargetConsoleScriptRecordPathToStagingBin() = withStaging { root ->
        val script = File(root, "bin/httpx").apply {
            parentFile?.mkdirs()
            writeText("#!/usr/bin/env python3\n")
        }
        val record = createRecord(root, "../../bin/httpx,,\n")

        val manifest = PythonInstalledDistributionRecord.read(root, record)

        assertTrue(manifest.entries.any { it.relativePath == "bin/httpx" })
        assertTrue(script.isFile)
    }

    @Test
    fun mapsPipTargetShareSchemeRecordPathToStagingShare() = withStaging { root ->
        val relative = "share/bash-completion/completions/yt-dlp"
        val completion = File(root, relative).apply {
            parentFile?.mkdirs()
            writeText("# yt-dlp completion\\n")
        }
        val record = createRecord(root, "../../$relative,,${completion.length()}\\n")

        val manifest = PythonInstalledDistributionRecord.read(root, record)

        assertTrue(manifest.entries.any { it.relativePath == relative })
        assertTrue(completion.isFile)
    }

    @Test
    fun rejectsUnknownPipTargetSchemeParentRelativePaths() = withStaging { root ->
        val record = createRecord(root, "../../etc/untrusted.conf,,\\n")

        assertThrows(IllegalArgumentException::class.java) {
            PythonInstalledDistributionRecord.read(root, record)
        }
    }

    @Test
    fun rejectsUnsupportedParentRelativePipScriptPaths() = withStaging { root ->
        File(root, "bin/httpx").apply {
            parentFile?.mkdirs()
            writeText("#!/usr/bin/env python3\n")
        }
        val record = createRecord(root, "../../../bin/httpx,,\n")

        assertThrows(IllegalArgumentException::class.java) {
            PythonInstalledDistributionRecord.read(root, record)
        }
    }

    @Test
    fun rejectsMissingFilesAndDuplicateEntries() = withStaging { root ->
        val missing = createRecord(root, "missing.py,,\n")
        assertThrows(IllegalArgumentException::class.java) {
            PythonInstalledDistributionRecord.read(root, missing)
        }

        File(root, "present.py").writeText("ok")
        val duplicate = createRecord(
            root,
            "present.py,,2\npresent.py,,2\n"
        )
        assertThrows(IllegalArgumentException::class.java) {
            PythonInstalledDistributionRecord.read(root, duplicate)
        }
    }

    @Test
    fun rejectsMalformedCsvAndRecordThatDoesNotListItself() = withStaging { root ->
        val malformed = createRecord(root, "\"unterminated,,\n")
        assertThrows(IllegalArgumentException::class.java) {
            PythonInstalledDistributionRecord.read(root, malformed)
        }

        val record = File(root, "sample-1.0.dist-info/RECORD").apply {
            parentFile?.mkdirs()
            writeText("present.py,,2\n")
        }
        File(root, "present.py").writeText("ok")
        assertThrows(IllegalArgumentException::class.java) {
            PythonInstalledDistributionRecord.read(root, record)
        }
    }

    @Test
    fun rejectsSymlinkedStagingFilesAndParentDirectories() = withStaging { root ->
        val target = File(root, "target.py").apply { writeText("ok") }
        val link = File(root, "linked.py")
        Files.createSymbolicLink(link.toPath(), target.toPath())
        val directLinkRecord = createRecord(root, "linked.py,,2\n")
        assertThrows(IllegalArgumentException::class.java) {
            PythonInstalledDistributionRecord.read(root, directLinkRecord)
        }

        val realDirectory = File(root, "real").apply { mkdirs() }
        File(realDirectory, "module.py").writeText("ok")
        val linkedDirectory = File(root, "linked-dir")
        Files.createSymbolicLink(linkedDirectory.toPath(), realDirectory.toPath())
        val parentLinkRecord = createRecord(root, "linked-dir/module.py,,2\n")
        assertThrows(IllegalArgumentException::class.java) {
            PythonInstalledDistributionRecord.read(root, parentLinkRecord)
        }
    }

    private fun createRecord(root: File, body: String): File =
        File(root, "sample-1.0.dist-info/RECORD").apply {
            parentFile?.mkdirs()
            writeText(body + "sample-1.0.dist-info/RECORD,,")
        }

    private fun withStaging(block: (File) -> Unit) {
        val root = Files.createTempDirectory("droidpy-record-stage").toFile()
        try {
            block(root)
        } finally {
            root.deleteRecursively()
        }
    }
}
