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
    fun missingSharedRuntimeInventoryFailsClosedEvenWhenRequiresPythonIsAbsent() {
        val root = Files.createTempDirectory("droidpy-package-fail-closed").toFile()
        try {
            val overlay = File(root, "overlay").apply { mkdirs() }
            val stagingRoot = File(root, "staging").apply { mkdirs() }
            var publishedPlan: PythonStagedDistributionPlanner.DistributionPlan? = null
            val transaction = OfficialPythonPackageTransaction(
                runtimeSitePackages = overlay,
                stagingRoot = stagingRoot,
                installToStaging = { _, staging, _, _, _, _ ->
                    File(staging, "sample_pkg/__init__.py").apply {
                        parentFile?.mkdirs()
                        writeText("value = 1")
                    }
                    File(staging, "sample-1.0.dist-info/RECORD").apply {
                        parentFile?.mkdirs()
                        writeText("sample_pkg/__init__.py,,\nsample-1.0.dist-info/RECORD,,")
                    }
                    0
                },
                discover = { staging ->
                    val record = File(staging, "sample-1.0.dist-info/RECORD")
                    listOf(
                        PythonStagedDistributionPlanner.StagedDistribution(
                            PythonWheelCompatibilityInspector.Inspection(
                                "sample", "1.0", null,
                                PythonWheelCompatibilityInspector.Placement.SHARED_PURE_PYTHON_CANDIDATE,
                                null
                            ),
                            PythonInstalledDistributionRecord.read(staging, record)
                        )
                    )
                },
                publish = { _, plan, _ -> publishedPlan = plan }
            )

            val result = transaction.install("sample", false, false, {})

            assertEquals(0, result.exitCode)
            assertEquals(PythonStagedDistributionPlanner.Placement.RUNTIME_OVERLAY, publishedPlan?.placement)
            assertTrue(publishedPlan?.reason.orEmpty().contains("inventory or publisher"))
            assertTrue(publishedPlan?.runtimeSpecificFiles.orEmpty().isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun sharedOwnedPackageWithConsoleScriptRemainsSharedOnUpgrade() {
        val root = Files.createTempDirectory("droidpy-package-shared-console-script").toFile()
        try {
            val overlay = File(root, "overlay").apply { mkdirs() }
            val existingStage = File(root, "existing-stage").apply { mkdirs() }
            val oldScript = File(existingStage, "bin/httpx").apply {
                parentFile?.mkdirs()
                writeText("#!/system/bin/sh\n")
            }
            val oldScriptHash = "sha256=" + java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString(java.security.MessageDigest.getInstance("SHA-256").digest(oldScript.readBytes()))
            PythonRuntimeOverlayInstaller.install(
                stagingDirectory = existingStage,
                plan = PythonStagedDistributionPlanner.DistributionPlan(
                    distribution = "httpx",
                    version = "0.27.0",
                    placement = PythonStagedDistributionPlanner.Placement.RUNTIME_OVERLAY,
                    reason = "legacy console script",
                    files = listOf(
                        PythonStagedDistributionPlanner.PlannedFile(
                            oldScript, "bin/httpx", oldScriptHash, oldScript.length()
                        )
                    )
                ),
                runtimeSitePackages = overlay
            )

            val stagingRoot = File(root, "staging").apply { mkdirs() }
            var sharedPlan: PythonStagedDistributionPlanner.DistributionPlan? = null
            var overlayPlan: PythonStagedDistributionPlanner.DistributionPlan? = null
            val transaction = OfficialPythonPackageTransaction(
                runtimeSitePackages = overlay,
                stagingRoot = stagingRoot,
                installToStaging = { _, staging, _, _, _, _ ->
                    File(staging, "httpx/__init__.py").apply {
                        parentFile?.mkdirs()
                        writeText("__version__ = '0.28.1'\n")
                    }
                    File(staging, "bin/httpx").apply {
                        parentFile?.mkdirs()
                        writeText("#!/system/bin/sh\n")
                    }
                    File(staging, "httpx-0.28.1.dist-info/RECORD").apply {
                        parentFile?.mkdirs()
                        writeText(
                            "httpx/__init__.py,,\nbin/httpx,,\nhttpx-0.28.1.dist-info/RECORD,,"
                        )
                    }
                    0
                },
                discover = { staging ->
                    listOf(
                        PythonStagedDistributionPlanner.StagedDistribution(
                            PythonWheelCompatibilityInspector.Inspection(
                                "httpx", "0.28.1", null,
                                PythonWheelCompatibilityInspector.Placement.SHARED_PURE_PYTHON_CANDIDATE,
                                null
                            ),
                            PythonInstalledDistributionRecord.read(
                                staging, File(staging, "httpx-0.28.1.dist-info/RECORD")
                            )
                        )
                    )
                },
                runtimePythonVersions = setOf("3.14.10", "3.15.3"),
                evaluateRequiresPython = { _, versions -> versions.associateWith { true } },
                publishShared = { _, plan -> sharedPlan = plan },
                publish = { _, plan, _ -> overlayPlan = plan }
            )

            val result = transaction.install("httpx", true, false, {})

            assertEquals(0, result.exitCode)
            assertEquals(PythonStagedDistributionPlanner.Placement.SHARED_PURE_PYTHON, sharedPlan?.placement)
            assertEquals(
                listOf("httpx-0.28.1.dist-info/RECORD", "httpx/__init__.py"),
                sharedPlan?.files?.map { it.relativePath }
            )
            assertEquals(listOf("bin/httpx"), sharedPlan?.runtimeSpecificFiles?.map { it.relativePath })
            assertEquals(null, overlayPlan)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun existingRegisteredOverlayCanBeMigratedToSharedByPublisher() {
        val root = Files.createTempDirectory("droidpy-package-overlay-to-shared").toFile()
        try {
            val overlay = File(root, "overlay").apply { mkdirs() }
            val oldPackageFile = File(overlay, "demo/__init__.py").apply {
                parentFile?.mkdirs()
                writeText("value = 1\\n")
            }
            val oldRecordFile = File(overlay, "demo-1.0.dist-info/RECORD").apply {
                parentFile?.mkdirs()
                writeText("demo/__init__.py,,\\ndemo-1.0.dist-info/RECORD,,")
            }
            val oldPlan = PythonStagedDistributionPlanner.DistributionPlan(
                distribution = "demo",
                version = "1.0",
                placement = PythonStagedDistributionPlanner.Placement.RUNTIME_OVERLAY,
                reason = "previous runtime-specific installation",
                files = listOf(
                    PythonStagedDistributionPlanner.PlannedFile(oldPackageFile, "demo/__init__.py", null, null),
                    PythonStagedDistributionPlanner.PlannedFile(
                        oldRecordFile, "demo-1.0.dist-info/RECORD", null, null
                    )
                )
            )
            PythonRuntimeOverlayRegistry(overlay).registerInstalled(
                plan = oldPlan,
                promotedFiles = listOf(oldPackageFile, oldRecordFile)
            )

            val stagingRoot = File(root, "staging").apply { mkdirs() }
            var sharedPlan: PythonStagedDistributionPlanner.DistributionPlan? = null
            var overlayPublicationAttempted = false
            val transaction = OfficialPythonPackageTransaction(
                runtimeSitePackages = overlay,
                stagingRoot = stagingRoot,
                installToStaging = { _, staging, _, _, _, _ ->
                    File(staging, "demo/__init__.py").apply {
                        parentFile?.mkdirs()
                        writeText("value = 2\\n")
                    }
                    File(staging, "demo-2.0.dist-info/RECORD").apply {
                        parentFile?.mkdirs()
                        writeText("demo/__init__.py,,\\ndemo-2.0.dist-info/RECORD,,")
                    }
                    0
                },
                discover = { staging ->
                    val record = File(staging, "demo-2.0.dist-info/RECORD")
                    listOf(
                        PythonStagedDistributionPlanner.StagedDistribution(
                            inspection = PythonWheelCompatibilityInspector.Inspection(
                                "demo",
                                "2.0",
                                null,
                                PythonWheelCompatibilityInspector.Placement.SHARED_PURE_PYTHON_CANDIDATE,
                                null
                            ),
                            manifest = PythonInstalledDistributionRecord.read(staging, record)
                        )
                    )
                },
                runtimePythonVersions = setOf("3.14.10", "3.15.3"),
                evaluateRequiresPython = { _, versions -> versions.associateWith { true } },
                publishShared = { _, plan ->
                    sharedPlan = plan
                    PythonRuntimeOverlayRegistry(overlay).uninstall(plan.distribution)
                },
                publish = { _, _, _ -> overlayPublicationAttempted = true }
            )

            val result = transaction.install("demo", true, false, {})

            assertEquals(0, result.exitCode)
            assertEquals(PythonStagedDistributionPlanner.Placement.SHARED_PURE_PYTHON, sharedPlan?.placement)
            assertEquals(
                emptyList<PythonRuntimeOverlayRegistry.InstalledDistribution>(),
                PythonRuntimeOverlayRegistry(overlay).installedDistributions()
            )
            assertFalse(oldPackageFile.exists())
            assertFalse(overlayPublicationAttempted)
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
