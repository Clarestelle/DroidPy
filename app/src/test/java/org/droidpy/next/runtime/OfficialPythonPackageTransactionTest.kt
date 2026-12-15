package org.droidpy.next.runtime

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OfficialPythonPackageTransactionTest {
    @Test
    fun batchUpgradeStopsOnFirstFailureAndKeepsEarlierSuccessfulPublications() {
        val root = Files.createTempDirectory("droidpy-package-batch-upgrade").toFile()
        try {
            val overlay = File(root, "overlay").apply { mkdirs() }
            val stagingRoot = File(root, "staging").apply { mkdirs() }
            val requested = mutableListOf<String>()
            val published = mutableListOf<String>()
            var currentPackage = ""
            val transaction = OfficialPythonPackageTransaction(
                runtimeSitePackages = overlay,
                stagingRoot = stagingRoot,
                installToStaging = { name, staging, _, _, _, _ ->
                    requested += name
                    currentPackage = name
                    if (name == "beta") return@OfficialPythonPackageTransaction 19
                    val metadata = File(staging, "$name-1.0.dist-info").apply { mkdirs() }
                    File(staging, "$name.py").writeText("value = 1")
                    File(metadata, "RECORD").writeText("")
                    0
                },
                discover = { staging ->
                    val name = currentPackage
                    val metadata = File(staging, "$name-1.0.dist-info/RECORD")
                    listOf(
                        PythonStagedDistributionPlanner.StagedDistribution(
                            inspection = PythonWheelCompatibilityInspector.Inspection(
                                distribution = name,
                                version = "1.0",
                                requiresPython = null,
                                placement = PythonWheelCompatibilityInspector.Placement.RUNTIME_OVERLAY,
                                reason = "test runtime overlay"
                            ),
                            manifest = PythonInstalledDistributionRecord.Manifest(
                                recordFile = metadata,
                                entries = listOf(
                                    PythonInstalledDistributionRecord.Entry("$name.py", null, null),
                                    PythonInstalledDistributionRecord.Entry("$name-1.0.dist-info/RECORD", null, null)
                                )
                            )
                        )
                    )
                },
                publish = { _, plan, _ -> published += plan.distribution }
            )

            val result = transaction.upgradeAll(listOf("alpha", "beta", "gamma"), false, {})

            assertEquals(listOf("alpha", "beta"), requested)
            assertEquals(listOf("alpha"), published)
            assertEquals(19, result.exitCode)
            assertEquals(listOf("alpha==1.0"), result.installedDistributions)
            assertTrue(result.failure.orEmpty().contains("stopped at beta"))
            assertTrue(stagingRoot.listFiles().orEmpty().isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun pipFailureDoesNotDiscoverOrPublishAndCleansStaging() {
        val root = Files.createTempDirectory("droidpy-package-transaction").toFile()
        try {
            val overlay = File(root, "overlay").apply { mkdirs() }
            val stagingRoot = File(root, "staging").apply { mkdirs() }
            var discovered = false
            var published = false
            val transaction = OfficialPythonPackageTransaction(
                runtimeSitePackages = overlay,
                stagingRoot = stagingRoot,
                installToStaging = { _, staging, _, _, _, _ ->
                    assertTrue(staging.isDirectory)
                    File(staging, "partial.py").writeText("partial = True")
                    23
                },
                discover = {
                    discovered = true
                    emptyList()
                },
                publish = { _, _, _ -> published = true }
            )

            val result = transaction.install("httpx", false, false, {})

            assertEquals(23, result.exitCode)
            assertTrue(result.installedDistributions.isEmpty())
            assertFalse(discovered)
            assertFalse(published)
            assertTrue(stagingRoot.listFiles().orEmpty().isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun invalidStagingInventoryDoesNotPublishAnyDistribution() {
        val root = Files.createTempDirectory("droidpy-package-transaction").toFile()
        try {
            val overlay = File(root, "overlay").apply { mkdirs() }
            val stagingRoot = File(root, "staging").apply { mkdirs() }
            var published = false
            val transaction = OfficialPythonPackageTransaction(
                runtimeSitePackages = overlay,
                stagingRoot = stagingRoot,
                installToStaging = { _, _, _, _, _, _ -> 0 },
                discover = { emptyList() },
                publish = { _, _, _ -> published = true }
            )

            val result = transaction.install("httpx", true, false, {})

            assertEquals(1, result.exitCode)
            assertTrue(result.installedDistributions.isEmpty())
            assertTrue(result.failure.orEmpty().contains("metadata"))
            assertFalse(published)
            assertTrue(stagingRoot.listFiles().orEmpty().isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsStagingRootInsideRuntimeOverlay() {
        val root = Files.createTempDirectory("droidpy-package-transaction").toFile()
        try {
            val overlay = File(root, "overlay").apply { mkdirs() }
            val stagingRoot = File(overlay, "staging").apply { mkdirs() }
            val transaction = OfficialPythonPackageTransaction(
                runtimeSitePackages = overlay,
                stagingRoot = stagingRoot,
                installToStaging = { _, _, _, _, _, _ -> error("must not run") },
                discover = { emptyList() }
            )

            val result = transaction.install("httpx", false, false, {})

            assertEquals(1, result.exitCode)
            assertTrue(result.failure.orEmpty().contains("isolated"))
        } finally {
            root.deleteRecursively()
        }
    }
}
