package org.droidpy.next.runtime

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class PythonStagedDistributionDiscoveryTest {
    @Test
    fun discoversUniversalPurePythonDistributionAndItsRecord() = withStaging { root ->
        createDistribution(root)

        val discovered = PythonStagedDistributionDiscovery.discover(root, "3.14") { specifier, version ->
            specifier == ">=3.10" && version == "3.14"
        }

        assertEquals(1, discovered.size)
        val staged = discovered.single()
        assertEquals("sample-pkg", staged.inspection.distribution)
        assertEquals("1.2.0", staged.inspection.version)
        assertEquals(">=3.10", staged.inspection.requiresPython)
        assertEquals(
            PythonWheelCompatibilityInspector.Placement.SHARED_PURE_PYTHON_CANDIDATE,
            staged.inspection.placement
        )
        assertEquals(4, staged.manifest.entries.size)
    }

    @Test
    fun keepsNativeOrStartupPathDistributionInRuntimeOverlay() = withStaging { root ->
        createDistribution(root, extraFiles = mapOf(
            "sample_pkg/native.so" to "native",
            "sample_pkg/startup.pth" to "import startup"
        ))

        val staged = PythonStagedDistributionDiscovery.discover(root, "3.14") { _, _ -> true }.single()

        assertEquals(
            PythonWheelCompatibilityInspector.Placement.RUNTIME_OVERLAY,
            staged.inspection.placement
        )
        assertTrue(staged.inspection.reason.orEmpty().contains("runtime-specific"))
    }

    @Test
    fun keepsPipConsoleScriptsInRuntimeOverlay() = withStaging { root ->
        createDistribution(
            root,
            extraFiles = mapOf("bin/httpx" to "#!/usr/bin/env python3\n"),
            extraRecordEntries = listOf("../../bin/httpx")
        )

        val staged = PythonStagedDistributionDiscovery.discover(root, "3.15") { _, _ -> true }.single()

        assertEquals(
            PythonWheelCompatibilityInspector.Placement.RUNTIME_OVERLAY,
            staged.inspection.placement
        )
        assertTrue(staged.inspection.reason.orEmpty().contains("runtime-specific"))
        assertTrue(staged.manifest.entries.any { it.relativePath == "bin/httpx" })
    }

    @Test
    fun keepsDistributionInOverlayWhenRequiresPythonDoesNotMatch() = withStaging { root ->
        createDistribution(root)

        val staged = PythonStagedDistributionDiscovery.discover(root, "3.14") { _, _ -> false }.single()

        assertEquals(
            PythonWheelCompatibilityInspector.Placement.RUNTIME_OVERLAY,
            staged.inspection.placement
        )
        assertTrue(staged.inspection.reason.orEmpty().contains("Requires-Python"))
    }

    @Test
    fun rejectsStagingFilesNotClaimedByAnyRecord() = withStaging { root ->
        createDistribution(root)
        File(root, "unclaimed.py").writeText("value = 1")

        assertThrows(IllegalArgumentException::class.java) {
            PythonStagedDistributionDiscovery.discover(root, "3.14") { _, _ -> true }
        }
    }

    @Test
    fun rejectsFilesClaimedByMultipleDistributionRecords() = withStaging { root ->
        createDistribution(root)
        createSecondDistributionClaimingSharedModule(root)

        assertThrows(IllegalArgumentException::class.java) {
            PythonStagedDistributionDiscovery.discover(root, "3.14") { _, _ -> true }
        }
    }

    @Test
    fun rejectsMissingOrAmbiguousDistributionMetadata() = withStaging { root ->
        createDistribution(root)
        File(root, "sample-1.2.0.dist-info/METADATA").appendText("\nName: duplicate\n")

        assertThrows(IllegalArgumentException::class.java) {
            PythonStagedDistributionDiscovery.discover(root, "3.14") { _, _ -> true }
        }
    }

    private fun createSecondDistributionClaimingSharedModule(root: File) {
        val distInfo = "other-2.0.dist-info"
        val files = linkedMapOf(
            "other_pkg/__init__.py" to "VALUE = 2",
            "$distInfo/WHEEL" to "Wheel-Version: 1.0\nRoot-Is-Purelib: true\nTag: py3-none-any\n",
            "$distInfo/METADATA" to "Metadata-Version: 2.1\nName: other\nVersion: 2.0\n"
        )
        files.forEach { (relative, content) ->
            File(root, relative).apply {
                parentFile?.mkdirs()
                writeText(content)
            }
        }
        File(root, "$distInfo/RECORD").apply {
            parentFile?.mkdirs()
            writeText((files.keys + "sample_pkg/__init__.py" + "$distInfo/RECORD")
                .joinToString("\n") { "$it,," })
        }
    }

    private fun createDistribution(
        root: File,
        extraFiles: Map<String, String> = emptyMap(),
        extraRecordEntries: List<String> = emptyList()
    ) {
        val distInfo = "sample-1.2.0.dist-info"
        val files = linkedMapOf(
            "sample_pkg/__init__.py" to "VALUE = 1",
            "$distInfo/WHEEL" to "Wheel-Version: 1.0\nRoot-Is-Purelib: true\nTag: py3-none-any\n",
            "$distInfo/METADATA" to "Metadata-Version: 2.1\nName: sample-pkg\nVersion: 1.2.0\nRequires-Python: >=3.10\n"
        )
        files.putAll(extraFiles)
        files.forEach { (relative, content) ->
            File(root, relative).apply {
                parentFile?.mkdirs()
                writeText(content)
            }
        }
        File(root, "$distInfo/RECORD").apply {
            parentFile?.mkdirs()
            writeText((files.keys.filterNot { it == "bin/httpx" } + extraRecordEntries + "$distInfo/RECORD").joinToString("\n") { "$it,," })
        }
    }

    private fun withStaging(block: (File) -> Unit) {
        val root = Files.createTempDirectory("droidpy-staged-discovery").toFile()
        try {
            block(root)
        } finally {
            root.deleteRecursively()
        }
    }
}
