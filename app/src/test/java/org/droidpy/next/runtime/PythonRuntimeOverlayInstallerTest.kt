package org.droidpy.next.runtime

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PythonRuntimeOverlayInstallerTest {
    @Test
    fun publishesFilesAndRegistersOwnership() = withDirectories { staging, overlay ->
        val record = File(staging, "demo-1.0.dist-info/RECORD").apply {
            parentFile?.mkdirs()
            writeText("demo-1.0.dist-info/RECORD,,\n")
        }
        val plan = plan("demo", "demo-1.0.dist-info/RECORD", record)

        val installed = PythonRuntimeOverlayInstaller.install(staging, plan, overlay)

        assertEquals("demo", installed.name)
        assertTrue(File(overlay, "demo-1.0.dist-info/RECORD").isFile)
        assertEquals(listOf(installed), PythonRuntimeOverlayRegistry(overlay).installedDistributions())
    }

    @Test
    fun rollsBackNewFilesWhenOwnershipRegistrationFails() = withDirectories { staging, overlay ->
        val registry = PythonRuntimeOverlayRegistry(overlay)
        val existingRecord = File(overlay, "demo-1.0.dist-info/RECORD").apply {
            parentFile?.mkdirs()
            writeText("demo-1.0.dist-info/RECORD,,\n")
        }
        registry.registerInstalled(
            plan("demo", "demo-1.0.dist-info/RECORD", existingRecord),
            listOf(existingRecord)
        )

        val conflictingRecord = File(staging, "replacement.dist-info/RECORD").apply {
            parentFile?.mkdirs()
            writeText("replacement.dist-info/RECORD,,\n")
        }
        val conflictingPlan = plan("demo", "replacement.dist-info/RECORD", conflictingRecord)

        assertThrows(IllegalArgumentException::class.java) {
            PythonRuntimeOverlayInstaller.install(staging, conflictingPlan, overlay)
        }

        assertFalse(File(overlay, "replacement.dist-info/RECORD").exists())
        assertTrue(existingRecord.isFile)
        assertEquals(listOf("demo"), registry.installedDistributions().map { it.name })
    }

    @Test
    fun rejectsSharedPlacementBeforeWritingFiles() = withDirectories { staging, overlay ->
        val record = File(staging, "demo-1.0.dist-info/RECORD").apply {
            parentFile?.mkdirs()
            writeText("demo-1.0.dist-info/RECORD,,\n")
        }
        val plan = plan(
            "demo",
            "demo-1.0.dist-info/RECORD",
            record,
            PythonStagedDistributionPlanner.Placement.SHARED_PURE_PYTHON
        )

        assertThrows(IllegalArgumentException::class.java) {
            PythonRuntimeOverlayInstaller.install(staging, plan, overlay)
        }

        assertFalse(File(overlay, "demo-1.0.dist-info/RECORD").exists())
        assertTrue(PythonRuntimeOverlayRegistry(overlay).installedDistributions().isEmpty())
    }

    private fun plan(
        name: String,
        relativePath: String,
        source: File,
        placement: PythonStagedDistributionPlanner.Placement =
            PythonStagedDistributionPlanner.Placement.RUNTIME_OVERLAY
    ) = PythonStagedDistributionPlanner.DistributionPlan(
        distribution = name,
        version = "1.0",
        placement = placement,
        reason = "Runtime-specific wheel",
        files = listOf(
            PythonStagedDistributionPlanner.PlannedFile(
                source = source,
                relativePath = relativePath,
                expectedHash = null,
                expectedSize = null
            )
        )
    )

    private fun withDirectories(block: (File, File) -> Unit) {
        val root = Files.createTempDirectory("droidpy-overlay-installer-test").toFile()
        val staging = File(root, "staging").apply { mkdirs() }
        val overlay = File(root, "runtime/site-packages").apply { mkdirs() }
        try {
            block(staging, overlay)
        } finally {
            root.deleteRecursively()
        }
    }
}
