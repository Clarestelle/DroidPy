package org.droidpy.next.runtime

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PythonStagedDistributionPlannerTest {
    @Test
    fun plansVerifiedPurePythonDistributionAsSharedCandidate() = withStaging { root ->
        val manifest = createManifest(root, "sample_pkg/__init__.py")
        val result = plannerResult(root, manifest)

        assertEquals(PythonStagedDistributionPlanner.Placement.SHARED_PURE_PYTHON, result.placement)
        assertEquals(listOf("sample-1.0.dist-info/RECORD", "sample_pkg/__init__.py"), result.files.map { it.relativePath })
        assertTrue(result.reason == null)
    }

    @Test
    fun requiresPythonMustBeSatisfiedByEveryRuntimeOwner() = withStaging { root ->
        val manifest = createManifest(root, "sample_pkg/__init__.py")
        val result = PythonStagedDistributionPlanner.plan(
            root,
            listOf(staged(manifest, requiresPython = ">=3.10,<3.14")),
            runtimePythonVersions = setOf("3.11.8", "3.12.4", "3.13.1"),
            satisfiesRequiresPython = { specifier, version ->
                specifier == ">=3.10,<3.14" && version != "3.13.1"
            }
        ).single()

        assertEquals(PythonStagedDistributionPlanner.Placement.RUNTIME_OVERLAY, result.placement)
        assertTrue(result.reason.orEmpty().contains("every runtime owner"))
    }

    @Test
    fun compatibleRequiresPythonConstraintCanRemainSharedCandidate() = withStaging { root ->
        val manifest = createManifest(root, "sample_pkg/__init__.py")
        val checkedVersions = mutableSetOf<String>()
        val result = PythonStagedDistributionPlanner.plan(
            root,
            listOf(staged(manifest, requiresPython = ">=3.10,<3.14")),
            runtimePythonVersions = setOf("3.11.8", "3.12.4"),
            satisfiesRequiresPython = { specifier, version ->
                checkedVersions += version
                specifier == ">=3.10,<3.14"
            }
        ).single()

        assertEquals(PythonStagedDistributionPlanner.Placement.SHARED_PURE_PYTHON, result.placement)
        assertEquals(setOf("3.11.8", "3.12.4"), checkedVersions)
    }

    @Test
    fun batchEvaluatorChecksAllOwnersOncePerDistinctSpecifier() = withStaging { root ->
        val manifest = createManifest(root, "sample_pkg/__init__.py")
        val checked = mutableListOf<Pair<String, Set<String>>>()
        val versions = setOf("3.11.8", "3.12.4", "3.13.1")
        val result = PythonStagedDistributionPlanner.planWithRequiresPythonEvaluator(
            root,
            listOf(
                staged(manifest, requiresPython = ">=3.10,<3.14"),
                staged(createManifest(root, "other_pkg/__init__.py", "other-2.0.dist-info"), "other", "2.0", requiresPython = ">=3.10,<3.14")
            ),
            runtimePythonVersions = versions,
            evaluateRequiresPython = { specifier, owners ->
                checked += specifier to owners
                owners.associateWith { specifier == ">=3.10,<3.14" }
            }
        )

        assertEquals(2, result.size)
        assertTrue(result.all { it.placement == PythonStagedDistributionPlanner.Placement.SHARED_PURE_PYTHON })
        assertEquals(listOf(">=3.10,<3.14" to versions), checked)
    }

    @Test
    fun batchEvaluatorFailureOrMissingOwnerResultKeepsDistributionInOverlay() = withStaging { root ->
        val manifest = createManifest(root, "sample_pkg/__init__.py")
        val versions = setOf("3.11.8", "3.12.4")
        val failed = PythonStagedDistributionPlanner.planWithRequiresPythonEvaluator(
            root,
            listOf(staged(manifest, requiresPython = ">=3.10")),
            runtimePythonVersions = versions,
            evaluateRequiresPython = { _, _ -> error("pip packaging unavailable") }
        ).single()
        val incomplete = PythonStagedDistributionPlanner.planWithRequiresPythonEvaluator(
            root,
            listOf(staged(manifest, requiresPython = ">=3.10")),
            runtimePythonVersions = versions,
            evaluateRequiresPython = { _, _ -> mapOf("3.11.8" to true) }
        ).single()

        assertEquals(PythonStagedDistributionPlanner.Placement.RUNTIME_OVERLAY, failed.placement)
        assertEquals(PythonStagedDistributionPlanner.Placement.RUNTIME_OVERLAY, incomplete.placement)
    }

    @Test
    fun missingOwnerVersionContextKeepsRequiresPythonDistributionInOverlay() = withStaging { root ->
        val manifest = createManifest(root, "sample_pkg/__init__.py")
        val result = PythonStagedDistributionPlanner.plan(
            root,
            listOf(staged(manifest, requiresPython = ">=3.10")),
            runtimePythonVersions = emptySet(),
            satisfiesRequiresPython = { _, _ -> true }
        ).single()

        assertEquals(PythonStagedDistributionPlanner.Placement.RUNTIME_OVERLAY, result.placement)
        assertTrue(result.reason.orEmpty().contains("cannot be evaluated"))
    }

    @Test
    fun evaluatorFailureKeepsRequiresPythonDistributionInOverlay() = withStaging { root ->
        val manifest = createManifest(root, "sample_pkg/__init__.py")
        val result = PythonStagedDistributionPlanner.plan(
            root,
            listOf(staged(manifest, requiresPython = ">=3.10")),
            runtimePythonVersions = setOf("3.12.4"),
            satisfiesRequiresPython = { _, _ -> error("invalid specifier") }
        ).single()

        assertEquals(PythonStagedDistributionPlanner.Placement.RUNTIME_OVERLAY, result.placement)
        assertTrue(result.reason.orEmpty().contains("cannot be evaluated"))
    }

    @Test
    fun preservesWheelInspectorOverlayDecision() = withStaging { root ->
        val manifest = createManifest(root, "sample_pkg/native.so")
        val result = plannerResult(
            root,
            manifest,
            placement = PythonWheelCompatibilityInspector.Placement.RUNTIME_OVERLAY,
            reason = "Wheel tags are not universal"
        )

        assertEquals(PythonStagedDistributionPlanner.Placement.RUNTIME_OVERLAY, result.placement)
        assertEquals("Wheel tags are not universal", result.reason)
    }

    @Test
    fun sendsBothDistributionsToOverlayWhenTheirFilesCollide() = withStaging { root ->
        val first = createManifest(root, "shared_namespace/module.py")
        val second = createManifest(root, "shared_namespace/module.py", "other-2.0.dist-info")
        val plans = PythonStagedDistributionPlanner.plan(
            root,
            listOf(staged(first, "first", "1.0"), staged(second, "other", "2.0"))
        )

        assertEquals(2, plans.size)
        assertTrue(plans.all { it.placement == PythonStagedDistributionPlanner.Placement.RUNTIME_OVERLAY })
        assertTrue(plans.all { it.reason.orEmpty().contains("same installed file") })
    }

    @Test
    fun sendsDistributionToOverlayWhenSharedFileAlreadyExists() = withStaging { root ->
        val manifest = createManifest(root, "sample_pkg/__init__.py")
        val result = PythonStagedDistributionPlanner.plan(
            root,
            listOf(staged(manifest)),
            existingSharedPaths = setOf("sample_pkg/__init__.py")
        ).single()

        assertEquals(PythonStagedDistributionPlanner.Placement.RUNTIME_OVERLAY, result.placement)
        assertTrue(result.reason.orEmpty().contains("already exists"))
    }

    @Test
    fun rejectsRuntimeSpecificFilesEvenIfManifestWasSupplied() = withStaging { root ->
        val manifest = createManifest(root, "sample_pkg/startup.pth")
        val result = plannerResult(root, manifest)

        assertEquals(PythonStagedDistributionPlanner.Placement.RUNTIME_OVERLAY, result.placement)
        assertTrue(result.reason.orEmpty().contains("runtime-specific"))
    }

    @Test
    fun sharesPurePythonFilesWhileKeepingConsoleScriptsRuntimeSpecific() = withStaging { root ->
        val initial = createManifest(root, "httpx/__init__.py", "httpx-0.28.1.dist-info")
        File(root, "bin/httpx").apply {
            parentFile?.mkdirs()
            writeText("#!/usr/bin/env python3\n")
        }
        initial.recordFile.appendText("\nbin/httpx,,")
        val manifest = PythonInstalledDistributionRecord.read(root, initial.recordFile)
        val result = PythonStagedDistributionPlanner.plan(
            root, listOf(staged(manifest, "httpx", "0.28.1"))
        ).single()

        assertEquals(PythonStagedDistributionPlanner.Placement.SHARED_PURE_PYTHON, result.placement)
        assertEquals(
            listOf("httpx-0.28.1.dist-info/RECORD", "httpx/__init__.py"),
            result.files.map { it.relativePath }
        )
        assertEquals(listOf("bin/httpx"), result.runtimeSpecificFiles.map { it.relativePath })
        assertNull(result.reason)
    }

    @Test
    fun consoleScriptWithoutPortablePackageFilesStaysInRuntimeOverlay() = withStaging { root ->
        val manifest = createManifest(root, "bin/httpx")
        val result = plannerResult(root, manifest)

        assertEquals(PythonStagedDistributionPlanner.Placement.RUNTIME_OVERLAY, result.placement)
        assertTrue(result.reason.orEmpty().contains("portable package files"))
    }

    @Test
    fun derivesIntegrityForPipGeneratedRootConsoleScriptsWithBlankRecordFields() = withStaging { root ->
        val initial = createManifest(root, "httpx/__init__.py", "httpx-0.28.1.dist-info")
        File(root, "bin/httpx").apply {
            parentFile?.mkdirs()
            writeText("#!/usr/bin/env python3\n")
        }
        initial.recordFile.appendText("\nbin/httpx,,")
        val manifest = PythonInstalledDistributionRecord.read(root, initial.recordFile)
        val result = PythonStagedDistributionPlanner.plan(
            root, listOf(staged(manifest, "httpx", "0.28.1"))
        ).single()
        val script = File(root, "bin/httpx")
        val planned = result.runtimeSpecificFiles.single { it.relativePath == "bin/httpx" }

        assertEquals(PythonStagedDistributionPlanner.Placement.SHARED_PURE_PYTHON, result.placement)
        assertTrue(planned.expectedHash.orEmpty().startsWith("sha256="))
        assertEquals(script.length(), planned.expectedSize)
    }

    @Test
    fun doesNotSynthesizeIntegrityForOrdinaryFilesWithBlankRecordFields() = withStaging { root ->
        val manifest = createManifest(root, "sample_pkg/__init__.py")
        val result = plannerResult(root, manifest)
        val planned = result.files.single { it.relativePath == "sample_pkg/__init__.py" }

        assertNull(planned.expectedHash)
        assertNull(planned.expectedSize)
    }

    @Test
    fun duplicateDistributionIdentitiesAreNotPromoted() = withStaging { root ->
        val first = createManifest(root, "first.py")
        val second = createManifest(root, "second.py", "sample-1.0.dist-info")
        val plans = PythonStagedDistributionPlanner.plan(
            root,
            listOf(staged(first), staged(second))
        )

        assertEquals(2, plans.size)
        assertTrue(plans.all { it.placement == PythonStagedDistributionPlanner.Placement.RUNTIME_OVERLAY })
        assertTrue(plans.all { it.reason.orEmpty().contains("duplicate distribution identities") })
    }

    @Test
    fun excludesGeneratedBytecodeCachesFromDistributionPlans() = withStaging { root ->
        val initial = createManifest(root, "httpx/__init__.py", "httpx-0.28.1.dist-info")
        val generatedPaths = listOf(
            "httpx/__pycache__/client.cpython-315.pyc",
            "httpx/client.pyc",
            "httpx/client.pyo"
        )
        generatedPaths.forEach { path ->
            File(root, path).apply {
                parentFile?.mkdirs()
                writeBytes(byteArrayOf(1, 2, 3))
            }
            initial.recordFile.appendText("\n" + path + ",,")
        }
        val manifest = PythonInstalledDistributionRecord.read(root, initial.recordFile)

        val result = plannerResult(root, manifest)

        assertEquals(PythonStagedDistributionPlanner.Placement.SHARED_PURE_PYTHON, result.placement)
        assertEquals(
            listOf("httpx-0.28.1.dist-info/RECORD", "httpx/__init__.py"),
            result.files.map { it.relativePath }
        )
        assertTrue(result.runtimeSpecificFiles.isEmpty())
        assertFalse(result.files.any { it.relativePath.contains("__pycache__") })
        assertFalse(result.files.any { it.relativePath.endsWith(".pyc") || it.relativePath.endsWith(".pyo") })
    }

    private fun plannerResult(
        root: File,
        manifest: PythonInstalledDistributionRecord.Manifest,
        placement: PythonWheelCompatibilityInspector.Placement = PythonWheelCompatibilityInspector.Placement.SHARED_PURE_PYTHON_CANDIDATE,
        reason: String? = null
    ) = PythonStagedDistributionPlanner.plan(
        root,
        listOf(staged(manifest, placement = placement, reason = reason))
    ).single()

    private fun staged(
        manifest: PythonInstalledDistributionRecord.Manifest,
        name: String = "sample",
        version: String = "1.0",
        placement: PythonWheelCompatibilityInspector.Placement = PythonWheelCompatibilityInspector.Placement.SHARED_PURE_PYTHON_CANDIDATE,
        reason: String? = null,
        requiresPython: String? = null
    ) = PythonStagedDistributionPlanner.StagedDistribution(
        PythonWheelCompatibilityInspector.Inspection(name, version, requiresPython, placement, reason),
        manifest
    )

    private fun createManifest(
        root: File,
        packagePath: String,
        distInfo: String = "sample-1.0.dist-info"
    ): PythonInstalledDistributionRecord.Manifest {
        File(root, packagePath).apply {
            parentFile?.mkdirs()
            writeText("value = 1")
        }
        val record = File(root, "$distInfo/RECORD").apply {
            parentFile?.mkdirs()
            writeText("$packagePath,,\n$distInfo/RECORD,,")
        }
        return PythonInstalledDistributionRecord.read(root, record)
    }

    private fun withStaging(block: (File) -> Unit) {
        val root = Files.createTempDirectory("droidpy-staged-plan").toFile()
        try {
            block(root)
        } finally {
            root.deleteRecursively()
        }
    }
}
