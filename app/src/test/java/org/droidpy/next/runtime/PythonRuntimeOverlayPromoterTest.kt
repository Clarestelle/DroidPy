package org.droidpy.next.runtime

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PythonRuntimeOverlayPromoterTest {
    @Test
    fun promotesVerifiedFilesAndPreservesUnrelatedOverlayContent() = withDirectories { staging, overlay ->
        val module = File(staging, "demo/__init__.py").apply {
            parentFile?.mkdirs()
            writeText("VALUE = 42\n")
        }
        val unrelated = File(overlay, "unrelated.py").apply { writeText("KEEP = True\n") }

        val promoted = PythonRuntimeOverlayPromoter.promote(
            staging,
            overlayPlan(module, "demo/__init__.py"),
            overlay
        )

        assertEquals(listOf(File(overlay, "demo/__init__.py").canonicalFile), promoted)
        assertEquals("VALUE = 42\n", File(overlay, "demo/__init__.py").readText())
        assertEquals("KEEP = True\n", unrelated.readText())
    }

    @Test
    fun refusesExistingFileWithoutChangingItOrOtherOverlayFiles() = withDirectories { staging, overlay ->
        val module = File(staging, "demo.py").apply { writeText("NEW = True\n") }
        val existing = File(overlay, "demo.py").apply { writeText("OLD = True\n") }
        val unrelated = File(overlay, "unrelated.py").apply { writeText("KEEP = True\n") }

        assertThrows(IllegalArgumentException::class.java) {
            PythonRuntimeOverlayPromoter.promote(
                staging, overlayPlan(module, "demo.py"), overlay
            )
        }

        assertEquals("OLD = True\n", existing.readText())
        assertEquals("KEEP = True\n", unrelated.readText())
    }

    @Test
    fun reportsTheExactPathWhenRecordIntegrityMetadataIsMissing() = withDirectories { staging, overlay ->
        val module = File(staging, "demo.py").apply { writeText("VALUE = 1\n") }
        val plan = overlayPlan(module, "demo.py").copy(
            files = listOf(
                PythonStagedDistributionPlanner.PlannedFile(
                    source = module,
                    relativePath = "demo.py",
                    expectedHash = null,
                    expectedSize = null
                )
            )
        )

        val error = assertThrows(IllegalArgumentException::class.java) {
            PythonRuntimeOverlayPromoter.promote(staging, plan, overlay)
        }

        assertTrue(error.message.orEmpty().contains("demo.py"))
        assertTrue(error.message.orEmpty().contains("hashPresent=false"))
    }

    @Test
    fun rejectsRecordHashMismatchBeforeWritingAnyOverlayFile() = withDirectories { staging, overlay ->
        val module = File(staging, "demo.py").apply { writeText("TAMPERED = True\n") }
        val plan = overlayPlan(module, "demo.py").copy(
            files = overlayPlan(module, "demo.py").files.map {
                it.copy(expectedHash = sha256("ORIGINAL = True\n"))
            }
        )

        assertThrows(IllegalArgumentException::class.java) {
            PythonRuntimeOverlayPromoter.promote(staging, plan, overlay)
        }

        assertFalse(File(overlay, "demo.py").exists())
        assertTrue(overlay.listFiles().orEmpty().isEmpty())
    }

    private fun overlayPlan(file: File, relativePath: String) =
        PythonStagedDistributionPlanner.DistributionPlan(
            distribution = "demo",
            version = "1.0",
            placement = PythonStagedDistributionPlanner.Placement.RUNTIME_OVERLAY,
            reason = "Wheel is runtime-specific",
            files = listOf(
                PythonStagedDistributionPlanner.PlannedFile(
                    source = file,
                    relativePath = relativePath,
                    expectedHash = sha256(file.readText()),
                    expectedSize = file.length()
                )
            )
        )

    private fun sha256(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
        return "sha256=" + Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }

    private fun withDirectories(block: (File, File) -> Unit) {
        val root = Files.createTempDirectory("droidpy-overlay-promoter-test").toFile()
        val staging = File(root, "staging").apply { mkdirs() }
        val overlay = File(root, "overlay").apply { mkdirs() }
        try {
            block(staging, overlay)
        } finally {
            root.deleteRecursively()
        }
    }
}
