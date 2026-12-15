package org.droidpy.next.runtime

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PythonRuntimeOverlayRegistryTest {
    @Test
    fun registersPromotedRecordFilesAndPersistsInventory() = withOverlay { overlay ->
        val module = File(overlay, "demo/__init__.py").apply {
            parentFile?.mkdirs()
            writeText("VALUE = 42\n")
        }
        val record = File(overlay, "demo-1.0.dist-info/RECORD").apply {
            parentFile?.mkdirs()
            writeText("demo/__init__.py,,\ndemo-1.0.dist-info/RECORD,,\n")
        }
        val plan = plan(listOf(module, record), listOf("demo/__init__.py", "demo-1.0.dist-info/RECORD"))

        val registered = PythonRuntimeOverlayRegistry(overlay).registerInstalled(plan, listOf(module, record))
        val reloaded = PythonRuntimeOverlayRegistry(overlay).installedDistributions()

        assertEquals("demo", registered.name)
        assertEquals("1.0", registered.version)
        assertEquals(listOf("demo-1.0.dist-info/RECORD", "demo/__init__.py"), registered.files)
        assertEquals(listOf(registered), reloaded)
    }

    @Test
    fun refusesDuplicateDistributionWithoutChangingExistingInventory() = withOverlay { overlay ->
        val first = File(overlay, "demo.py").apply { writeText("FIRST = True\n") }
        val registry = PythonRuntimeOverlayRegistry(overlay)
        registry.registerInstalled(plan(listOf(first), listOf("demo.py")), listOf(first))

        val second = File(overlay, "demo_v2.py").apply { writeText("SECOND = True\n") }
        assertThrows(IllegalArgumentException::class.java) {
            registry.registerInstalled(plan(listOf(second), listOf("demo_v2.py")), listOf(second))
        }

        assertEquals(listOf("demo.py"), registry.installedDistributions().single().files)
    }

    @Test
    fun refusesOverlappingFileClaimsFromDifferentDistributions() = withOverlay { overlay ->
        val first = File(overlay, "shared.py").apply { writeText("FIRST = True\n") }
        val second = File(overlay, "other.py").apply { writeText("SECOND = True\n") }
        val registry = PythonRuntimeOverlayRegistry(overlay)
        registry.registerInstalled(plan("alpha", listOf(first), listOf("shared.py")), listOf(first))

        val conflictingPlan = plan("beta", listOf(second), listOf("shared.py"))
        assertThrows(IllegalArgumentException::class.java) {
            registry.registerInstalled(conflictingPlan, listOf(second))
        }

        assertEquals(listOf("alpha"), registry.installedDistributions().map { it.name })
    }

    @Test
    fun rejectsPromotedFilesOutsideOverlay() = withOverlay { overlay ->
        val outside = Files.createTempFile("droidpy-overlay-outside", ".py").toFile()
        try {
            val plan = plan(listOf(outside), listOf("outside.py"))
            assertThrows(IllegalArgumentException::class.java) {
                PythonRuntimeOverlayRegistry(overlay).registerInstalled(plan, listOf(outside))
            }
            assertTrue(PythonRuntimeOverlayRegistry(overlay).installedDistributions().isEmpty())
        } finally {
            outside.delete()
        }
    }

    @Test
    fun uninstallRemovesOnlyOwnedFilesAndPersistsInventory() = withOverlay { overlay ->
        val owned = File(overlay, "demo.py").apply { writeText("DEMO = True\\n") }
        val unrelated = File(overlay, "unrelated.py").apply { writeText("KEEP = True\\n") }
        val registry = PythonRuntimeOverlayRegistry(overlay)
        registry.registerInstalled(
            plan("demo", listOf(owned), listOf("demo.py")), listOf(owned)
        )
        registry.registerInstalled(
            plan("other", listOf(unrelated), listOf("unrelated.py")), listOf(unrelated)
        )

        val removed = registry.uninstall("DEMO")

        assertEquals("demo", removed?.name)
        assertTrue(!owned.exists())
        assertTrue(unrelated.isFile)
        assertEquals(listOf("other"), registry.installedDistributions().map { it.name })
    }

    @Test
    fun uninstallRestoresOwnedFilesWhenInventoryCommitFails() = withOverlay { overlay ->
        val module = File(overlay, "demo.py").apply { writeText("DEMO = True\\n") }
        val registry = PythonRuntimeOverlayRegistry(overlay)
        registry.registerInstalled(
            plan("demo", listOf(module), listOf("demo.py")), listOf(module)
        )
        val outside = Files.createTempFile("droidpy-overlay-registry-target", ".tmp")
        val temporaryRegistry = File(
            overlay.parentFile,
            ".droidpy-runtime-overlay-packages.json.tmp"
        )
        try {
            Files.createSymbolicLink(temporaryRegistry.toPath(), outside)
            assertThrows(IllegalArgumentException::class.java) {
                registry.uninstall("demo")
            }
            assertTrue(module.isFile)
            assertEquals(listOf("demo"), registry.installedDistributions().map { it.name })
        } finally {
            Files.deleteIfExists(temporaryRegistry.toPath())
            Files.deleteIfExists(outside)
        }
    }

    @Test
    fun uninstallOfUnknownDistributionDoesNotChangeInventory() = withOverlay { overlay ->
        val module = File(overlay, "demo.py").apply { writeText("DEMO = True\\n") }
        val registry = PythonRuntimeOverlayRegistry(overlay)
        registry.registerInstalled(
            plan("demo", listOf(module), listOf("demo.py")), listOf(module)
        )

        assertEquals(null, registry.uninstall("missing"))
        assertTrue(module.isFile)
        assertEquals(listOf("demo"), registry.installedDistributions().map { it.name })
    }

    private fun plan(
        files: List<File>,
        paths: List<String>
    ): PythonStagedDistributionPlanner.DistributionPlan =
        plan("demo", files, paths)

    private fun plan(
        name: String,
        files: List<File>,
        paths: List<String>
    ) = PythonStagedDistributionPlanner.DistributionPlan(
        distribution = name,
        version = "1.0",
        placement = PythonStagedDistributionPlanner.Placement.RUNTIME_OVERLAY,
        reason = "Runtime-specific wheel",
        files = files.mapIndexed { index, file ->
            PythonStagedDistributionPlanner.PlannedFile(
                source = file,
                relativePath = paths[index],
                expectedHash = null,
                expectedSize = null
            )
        }
    )

    private fun withOverlay(block: (File) -> Unit) {
        val root = Files.createTempDirectory("droidpy-overlay-registry-test").toFile()
        val overlay = File(root, "site-packages").apply { mkdirs() }
        try {
            block(overlay)
        } finally {
            root.deleteRecursively()
        }
    }
}
