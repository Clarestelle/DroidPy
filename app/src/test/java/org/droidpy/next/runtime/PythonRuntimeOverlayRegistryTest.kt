package org.droidpy.next.runtime

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.json.JSONArray
import org.json.JSONObject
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
    fun replacesOwnedFilesAndCommitsNewVersion() = withOverlay { overlay ->
        val oldModule = File(overlay, "demo.py").apply { writeText("OLD = True\\n") }
        val oldMetadata = File(overlay, "demo-1.0.dist-info/RECORD").apply {
            parentFile?.mkdirs()
            writeText("old record")
        }
        val registry = PythonRuntimeOverlayRegistry(overlay)
        registry.registerInstalled(
            plan("demo", listOf(oldModule, oldMetadata), listOf("demo.py", "demo-1.0.dist-info/RECORD")),
            listOf(oldModule, oldMetadata)
        )

        val staging = File(overlay.parentFile, "staging").apply { mkdirs() }
        val newModule = File(staging, "demo.py").apply { writeText("NEW = True\\n") }
        val newRecord = File(staging, "demo-2.0.dist-info/RECORD").apply {
            parentFile?.mkdirs()
            writeText("new record")
        }
        val newPlan = PythonStagedDistributionPlanner.DistributionPlan(
            distribution = "demo",
            version = "2.0",
            placement = PythonStagedDistributionPlanner.Placement.RUNTIME_OVERLAY,
            reason = "Runtime-specific wheel",
            files = listOf(
                PythonStagedDistributionPlanner.PlannedFile(
                    newModule, "demo.py", sha256RecordHash(newModule), newModule.length()
                ),
                PythonStagedDistributionPlanner.PlannedFile(
                    newRecord, "demo-2.0.dist-info/RECORD", null, null
                )
            )
        )

        val replaced = registry.replaceInstalled(staging, newPlan)

        assertEquals("2.0", replaced.version)
        assertEquals(listOf("demo-2.0.dist-info/RECORD", "demo.py"), replaced.files)
        assertEquals("NEW = True\\n", File(overlay, "demo.py").readText())
        assertFalse(oldMetadata.exists())
        assertEquals(listOf(replaced), registry.installedDistributions())
    }

    @Test
    fun recoversInterruptedReplacementAfterProcessRestart() = withOverlay { overlay ->
        val oldModule = File(overlay, "demo.py").apply { writeText("OLD = True\\n") }
        val registry = PythonRuntimeOverlayRegistry(overlay)
        registry.registerInstalled(
            plan("demo", listOf(oldModule), listOf("demo.py")), listOf(oldModule)
        )

        val staging = File(overlay.parentFile, "staging").apply { mkdirs() }
        val newModule = File(staging, "demo.py").apply { writeText("NEW = True\\n") }
        val newPlan = PythonStagedDistributionPlanner.DistributionPlan(
            distribution = "demo",
            version = "2.0",
            placement = PythonStagedDistributionPlanner.Placement.RUNTIME_OVERLAY,
            reason = "Runtime-specific wheel",
            files = listOf(
                PythonStagedDistributionPlanner.PlannedFile(
                    newModule, "demo.py", sha256RecordHash(newModule), newModule.length()
                )
            )
        )

        assertThrows(AssertionError::class.java) {
            registry.replaceInstalled(staging, newPlan) { _, _, runtimeRoot ->
                Files.copy(newModule.toPath(), File(runtimeRoot, "demo.py").toPath())
                throw AssertionError("Simulated process termination")
            }
        }

        assertEquals("NEW = True\\n", File(overlay, "demo.py").readText())

        // Constructing a fresh registry models the next app process starting up.
        val recoveredRegistry = PythonRuntimeOverlayRegistry(overlay)

        assertEquals("OLD = True\\n", File(overlay, "demo.py").readText())
        assertEquals("1.0", recoveredRegistry.installedDistributions().single().version)
        assertTrue(overlay.listFiles().orEmpty().none {
            it.name.startsWith(".droidpy-overlay-upgrade-")
        })
    }

    @Test
    fun recoveryPreservesChangedReplacementOnlyFileAndBackup() = withOverlay { overlay ->
        val oldModule = File(overlay, "demo.py").apply { writeText("OLD = True\\n") }
        val registry = PythonRuntimeOverlayRegistry(overlay)
        registry.registerInstalled(
            plan("demo", listOf(oldModule), listOf("demo.py")), listOf(oldModule)
        )
        val staging = File(overlay.parentFile, "staging").apply { mkdirs() }
        val newOnly = File(staging, "demo_extra.py").apply { writeText("NEW = True\\n") }
        val replacementPlan = PythonStagedDistributionPlanner.DistributionPlan(
            distribution = "demo",
            version = "2.0",
            placement = PythonStagedDistributionPlanner.Placement.RUNTIME_OVERLAY,
            reason = "Runtime-specific wheel",
            files = listOf(
                PythonStagedDistributionPlanner.PlannedFile(
                    newOnly, "demo_extra.py", sha256RecordHash(newOnly), newOnly.length()
                )
            )
        )

        assertThrows(AssertionError::class.java) {
            registry.replaceInstalled(staging, replacementPlan) { _, _, runtimeRoot ->
                Files.copy(newOnly.toPath(), File(runtimeRoot, "demo_extra.py").toPath())
                throw AssertionError("Simulated process termination after publication")
            }
        }
        val unrelated = File(overlay, "demo_extra.py").apply { writeText("UNRELATED = True\\n") }
        val transaction = overlay.listFiles().orEmpty().single {
            it.name.startsWith(".droidpy-overlay-upgrade-")
        }

        assertThrows(IllegalArgumentException::class.java) {
            PythonRuntimeOverlayRegistry(overlay)
        }

        assertEquals("UNRELATED = True\\n", unrelated.readText())
        assertEquals("OLD = True\\n", File(transaction, "backup/demo.py").readText())
        assertTrue(transaction.isDirectory)
    }

    @Test
    fun replacementPublisherPartialFailureRemovesResidualFilesAndRestoresPreviousFiles() = withOverlay { overlay ->
        val oldModule = File(overlay, "demo.py").apply { writeText("OLD = True\\n") }
        val registry = PythonRuntimeOverlayRegistry(overlay)
        registry.registerInstalled(
            plan("demo", listOf(oldModule), listOf("demo.py")), listOf(oldModule)
        )

        val staging = File(overlay.parentFile, "staging").apply { mkdirs() }
        val newModule = File(staging, "demo.py").apply { writeText("NEW = True\\n") }
        val newPlan = PythonStagedDistributionPlanner.DistributionPlan(
            distribution = "demo",
            version = "2.0",
            placement = PythonStagedDistributionPlanner.Placement.RUNTIME_OVERLAY,
            reason = "Runtime-specific wheel",
            files = listOf(
                PythonStagedDistributionPlanner.PlannedFile(
                    newModule, "demo.py", sha256RecordHash(newModule), newModule.length()
                )
            )
        )

        var residualFile: File? = null
        assertThrows(PythonRuntimeOverlayPromotionException::class.java) {
            registry.replaceInstalled(staging, newPlan) { _, _, runtimeRoot ->
                residualFile = File(runtimeRoot, "demo.py").apply {
                    writeText("PARTIAL = True\\n")
                }
                throw PythonRuntimeOverlayPromotionException(
                    message = "Simulated partial publisher rollback failure",
                    residualFiles = listOf(residualFile!!),
                    cause = IllegalStateException("Simulated publish failure")
                )
            }
        }

        assertEquals("OLD = True\\n", residualFile!!.readText())
        assertEquals("OLD = True\\n", oldModule.readText())
        assertEquals("1.0", registry.installedDistributions().single().version)
    }

    @Test
    fun replacementRejectsFilesOwnedByAnotherDistributionBeforeMutation() = withOverlay { overlay ->
        val oldModule = File(overlay, "demo.py").apply { writeText("OLD = True\\n") }
        val otherModule = File(overlay, "other.py").apply { writeText("OTHER = True\\n") }
        val registry = PythonRuntimeOverlayRegistry(overlay)
        registry.registerInstalled(
            plan("demo", listOf(oldModule), listOf("demo.py")), listOf(oldModule)
        )
        registry.registerInstalled(
            plan("other", listOf(otherModule), listOf("other.py")), listOf(otherModule)
        )

        val staging = File(overlay.parentFile, "staging").apply { mkdirs() }
        val replacement = File(staging, "other.py").apply { writeText("REPLACEMENT = True\\n") }
        val replacementPlan = PythonStagedDistributionPlanner.DistributionPlan(
            distribution = "demo",
            version = "2.0",
            placement = PythonStagedDistributionPlanner.Placement.RUNTIME_OVERLAY,
            reason = "Runtime-specific wheel",
            files = listOf(
                PythonStagedDistributionPlanner.PlannedFile(
                    replacement, "other.py", sha256RecordHash(replacement), replacement.length()
                )
            )
        )

        assertThrows(IllegalArgumentException::class.java) {
            registry.replaceInstalled(staging, replacementPlan)
        }

        assertEquals("OLD = True\\n", oldModule.readText())
        assertEquals("OTHER = True\\n", otherModule.readText())
        assertEquals(
            listOf("demo", "other"),
            registry.installedDistributions().map { it.name }
        )
    }

    @Test
    fun replacementRejectsUnownedExistingDestinationBeforeMutation() = withOverlay { overlay ->
        val oldModule = File(overlay, "demo.py").apply { writeText("OLD = True\\n") }
        val unrelated = File(overlay, "unowned.py").apply { writeText("KEEP = True\\n") }
        val registry = PythonRuntimeOverlayRegistry(overlay)
        registry.registerInstalled(
            plan("demo", listOf(oldModule), listOf("demo.py")), listOf(oldModule)
        )

        val staging = File(overlay.parentFile, "staging").apply { mkdirs() }
        val replacement = File(staging, "unowned.py").apply { writeText("REPLACEMENT = True\\n") }
        val replacementPlan = PythonStagedDistributionPlanner.DistributionPlan(
            distribution = "demo",
            version = "2.0",
            placement = PythonStagedDistributionPlanner.Placement.RUNTIME_OVERLAY,
            reason = "Runtime-specific wheel",
            files = listOf(
                PythonStagedDistributionPlanner.PlannedFile(
                    replacement, "unowned.py", sha256RecordHash(replacement), replacement.length()
                )
            )
        )

        assertThrows(IllegalArgumentException::class.java) {
            registry.replaceInstalled(staging, replacementPlan)
        }

        assertEquals("OLD = True\\n", oldModule.readText())
        assertEquals("KEEP = True\\n", unrelated.readText())
        assertEquals("1.0", registry.installedDistributions().single().version)
    }

    @Test
    fun replacementRollbackFailurePreservesRecoveryBackup() = withOverlay { overlay ->
        val oldModule = File(overlay, "demo.py").apply { writeText("OLD = True\\n") }
        val registry = PythonRuntimeOverlayRegistry(overlay)
        registry.registerInstalled(
            plan("demo", listOf(oldModule), listOf("demo.py")), listOf(oldModule)
        )

        val staging = File(overlay.parentFile, "staging").apply { mkdirs() }
        val newModule = File(staging, "demo.py").apply { writeText("NEW = True\\n") }
        val newPlan = PythonStagedDistributionPlanner.DistributionPlan(
            distribution = "demo",
            version = "2.0",
            placement = PythonStagedDistributionPlanner.Placement.RUNTIME_OVERLAY,
            reason = "Runtime-specific wheel",
            files = listOf(
                PythonStagedDistributionPlanner.PlannedFile(
                    newModule, "demo.py", sha256RecordHash(newModule), newModule.length()
                )
            )
        )

        val error = assertThrows(IllegalStateException::class.java) {
            registry.replaceInstalled(staging, newPlan) { _, _, runtimeRoot ->
                File(runtimeRoot, "demo.py").writeText("CONCURRENT = True\\n")
                throw IllegalStateException("Simulated concurrent path collision")
            }
        }

        assertTrue(error.message.orEmpty().contains("rollback was incomplete"))
        val transactionPath = error.message.orEmpty().substringAfter("remain at ")
        assertTrue(transactionPath.isNotBlank())
        val backup = File(transactionPath, "backup/demo.py")
        assertTrue(backup.isFile)
        assertEquals("OLD = True\\n", backup.readText())
        assertEquals("CONCURRENT = True\\n", File(overlay, "demo.py").readText())
        assertEquals("1.0", registry.installedDistributions().single().version)
    }

    @Test
    fun replacementInventoryFailureRestoresPreviousFiles() = withOverlay { overlay ->
        val oldModule = File(overlay, "demo.py").apply { writeText("OLD = True\\n") }
        val oldRecord = File(overlay, "demo-1.0.dist-info/RECORD").apply {
            parentFile?.mkdirs()
            writeText("old record")
        }
        val registry = PythonRuntimeOverlayRegistry(overlay)
        registry.registerInstalled(
            plan("demo", listOf(oldModule, oldRecord), listOf("demo.py", "demo-1.0.dist-info/RECORD")),
            listOf(oldModule, oldRecord)
        )

        val staging = File(overlay.parentFile, "staging").apply { mkdirs() }
        val newModule = File(staging, "demo.py").apply { writeText("NEW = True\\n") }
        val newRecord = File(staging, "demo-2.0.dist-info/RECORD").apply {
            parentFile?.mkdirs()
            writeText("new record")
        }
        val newPlan = PythonStagedDistributionPlanner.DistributionPlan(
            distribution = "demo",
            version = "2.0",
            placement = PythonStagedDistributionPlanner.Placement.RUNTIME_OVERLAY,
            reason = "Runtime-specific wheel",
            files = listOf(
                PythonStagedDistributionPlanner.PlannedFile(
                    newModule, "demo.py", sha256RecordHash(newModule), newModule.length()
                ),
                PythonStagedDistributionPlanner.PlannedFile(
                    newRecord, "demo-2.0.dist-info/RECORD", null, null
                )
            )
        )
        val outside = Files.createTempFile("droidpy-upgrade-registry-target", ".tmp")
        val temporaryRegistry = File(
            overlay.parentFile,
            ".droidpy-runtime-overlay-packages.json.tmp"
        )
        try {
            Files.createSymbolicLink(temporaryRegistry.toPath(), outside)
            assertThrows(IllegalArgumentException::class.java) {
                registry.replaceInstalled(staging, newPlan)
            }
            assertEquals("OLD = True\\n", oldModule.readText())
            assertTrue(oldRecord.isFile)
            assertFalse(File(overlay, "demo-2.0.dist-info/RECORD").exists())
            assertEquals("1.0", registry.installedDistributions().single().version)
        } finally {
            Files.deleteIfExists(temporaryRegistry.toPath())
            Files.deleteIfExists(outside)
        }
    }

    @Test
    fun upgradeRecoveryCanResumeAfterAnEarlierRecoveryWasInterrupted() = withOverlay { overlay ->
        val oldModule = File(overlay, "demo.py").apply { writeText("OLD = True\\n") }
        val oldHelper = File(overlay, "demo/helper.py").apply {
            parentFile?.mkdirs()
            writeText("HELPER = True\\n")
        }
        val registry = PythonRuntimeOverlayRegistry(overlay)
        val previous = registry.registerInstalled(
            plan("demo", listOf(oldModule, oldHelper), listOf("demo.py", "demo/helper.py")),
            listOf(oldModule, oldHelper)
        )
        val transaction = Files.createTempDirectory(
            overlay.toPath(), ".droidpy-overlay-upgrade-"
        ).toFile()
        val backupHelper = File(transaction, "backup/demo/helper.py").apply {
            parentFile?.mkdirs()
        }
        Files.move(oldHelper.toPath(), backupHelper.toPath())

        val replacementSource = File(overlay.parentFile, "replacement-source.py").apply {
            writeText("NEW = True\\n")
        }
        val extraSource = File(overlay.parentFile, "replacement-extra.py").apply {
            writeText("EXTRA = True\\n")
        }
        val replacement = PythonRuntimeOverlayRegistry.InstalledDistribution(
            "demo", "2.0", listOf("demo.py", "demo_extra.py")
        )
        val journal = JSONObject()
            .put("schema_version", 2)
            .put("operation", "replace")
            .put(
                "previous",
                JSONObject()
                    .put("name", previous.name)
                    .put("version", previous.version)
                    .put("files", JSONArray().put("demo.py").put("demo/helper.py"))
            )
            .put(
                "replacement",
                JSONObject()
                    .put("name", replacement.name)
                    .put("version", replacement.version)
                    .put("files", JSONArray().put("demo.py").put("demo_extra.py"))
            )
            .put(
                "replacement_files",
                JSONArray()
                    .put(
                        JSONObject()
                            .put("path", "demo.py")
                            .put("size", replacementSource.length())
                            .put("sha256", sha256RecordHash(replacementSource).substringAfter('='))
                    )
                    .put(
                        JSONObject()
                            .put("path", "demo_extra.py")
                            .put("size", extraSource.length())
                            .put("sha256", sha256RecordHash(extraSource).substringAfter('='))
                    )
            )
        File(transaction, "journal.json").writeText(journal.toString(), Charsets.UTF_8)

        // Model a crash halfway through recovery: one previous file is already restored,
        // while another still resides in the transaction backup.
        assertTrue(oldModule.isFile)
        assertTrue(backupHelper.isFile)
        assertFalse(File(overlay, "demo_extra.py").exists())

        val recovered = PythonRuntimeOverlayRegistry(overlay)

        assertEquals("OLD = True\\n", oldModule.readText())
        assertEquals("HELPER = True\\n", File(overlay, "demo/helper.py").readText())
        assertEquals(listOf(previous), recovered.installedDistributions())
        assertFalse(transaction.exists())
    }

    @Test
    fun upgradeRecoveryCleansBackupsAfterInventoryCommit() = withOverlay { overlay ->
        val oldModule = File(overlay, "demo.py").apply { writeText("OLD = True\\n") }
        val registry = PythonRuntimeOverlayRegistry(overlay)
        val previous = registry.registerInstalled(
            plan("demo", listOf(oldModule), listOf("demo.py")), listOf(oldModule)
        )
        val transaction = Files.createTempDirectory(
            overlay.toPath(), ".droidpy-overlay-upgrade-"
        ).toFile()
        val oldBackup = File(transaction, "backup/demo.py").apply {
            parentFile?.mkdirs()
        }
        Files.move(oldModule.toPath(), oldBackup.toPath())
        val newModule = File(overlay, "demo.py").apply { writeText("NEW = True\\n") }
        val newExtra = File(overlay, "demo_extra.py").apply { writeText("EXTRA = True\\n") }
        val replacement = PythonRuntimeOverlayRegistry.InstalledDistribution(
            "demo", "2.0", listOf("demo.py", "demo_extra.py")
        )
        val journal = JSONObject()
            .put("schema_version", 2)
            .put("operation", "replace")
            .put(
                "previous",
                JSONObject()
                    .put("name", previous.name)
                    .put("version", previous.version)
                    .put("files", JSONArray().put("demo.py"))
            )
            .put(
                "replacement",
                JSONObject()
                    .put("name", replacement.name)
                    .put("version", replacement.version)
                    .put("files", JSONArray().put("demo.py").put("demo_extra.py"))
            )
            .put(
                "replacement_files",
                JSONArray()
                    .put(
                        JSONObject()
                            .put("path", "demo.py")
                            .put("size", newModule.length())
                            .put("sha256", sha256RecordHash(newModule).substringAfter('='))
                    )
                    .put(
                        JSONObject()
                            .put("path", "demo_extra.py")
                            .put("size", newExtra.length())
                            .put("sha256", sha256RecordHash(newExtra).substringAfter('='))
                    )
            )
        File(transaction, "journal.json").writeText(journal.toString(), Charsets.UTF_8)
        val registryRows = JSONArray().put(
            JSONObject()
                .put("name", replacement.name)
                .put("version", replacement.version)
                .put("files", JSONArray().put("demo.py").put("demo_extra.py"))
        )
        File(overlay.parentFile, ".droidpy-runtime-overlay-packages.json").writeText(
            JSONObject().put("schema_version", 1).put("packages", registryRows).toString(),
            Charsets.UTF_8
        )

        val recovered = PythonRuntimeOverlayRegistry(overlay)

        assertEquals("NEW = True\\n", newModule.readText())
        assertEquals("EXTRA = True\\n", newExtra.readText())
        assertFalse(oldBackup.exists())
        assertFalse(transaction.exists())
        assertEquals(listOf(replacement), recovered.installedDistributions())
    }

    @Test
    fun recoversInterruptedUninstallAfterProcessRestart() = withOverlay { overlay ->
        val module = File(overlay, "demo.py").apply { writeText("DEMO = True\\n") }
        val metadata = File(overlay, "demo.dist-info/RECORD").apply {
            parentFile?.mkdirs()
            writeText("demo.py,,\\n")
        }
        val registry = PythonRuntimeOverlayRegistry(overlay)
        val installed = registry.registerInstalled(
            plan("demo", listOf(module, metadata), listOf("demo.py", "demo.dist-info/RECORD")),
            listOf(module, metadata)
        )

        val transaction = Files.createTempDirectory(
            overlay.toPath(), ".droidpy-overlay-uninstall-"
        ).toFile()
        val backup = File(transaction, "backup/demo.py").apply {
            parentFile?.mkdirs()
        }
        Files.move(module.toPath(), backup.toPath())
        val journal = JSONObject()
            .put("schema_version", 1)
            .put("operation", "uninstall")
            .put(
                "previous",
                JSONObject()
                    .put("name", installed.name)
                    .put("version", installed.version)
                    .put("files", JSONArray().put("demo.py").put("demo.dist-info/RECORD"))
            )
        File(transaction, "journal.json").writeText(journal.toString(), Charsets.UTF_8)

        val recovered = PythonRuntimeOverlayRegistry(overlay)

        assertTrue(module.isFile)
        assertTrue(metadata.isFile)
        assertEquals("DEMO = True\\n", module.readText())
        assertEquals(listOf(installed), recovered.installedDistributions())
        assertTrue(overlay.listFiles().orEmpty().none {
            it.name.startsWith(".droidpy-overlay-uninstall-")
        })
    }

    @Test
    fun removesQuarantineWhenUninstallInventoryWasAlreadyCommitted() = withOverlay { overlay ->
        val module = File(overlay, "demo.py").apply { writeText("DEMO = True\\n") }
        val registry = PythonRuntimeOverlayRegistry(overlay)
        val installed = registry.registerInstalled(
            plan("demo", listOf(module), listOf("demo.py")), listOf(module)
        )
        val transaction = Files.createTempDirectory(
            overlay.toPath(), ".droidpy-overlay-uninstall-"
        ).toFile()
        val backup = File(transaction, "backup/demo.py").apply {
            parentFile?.mkdirs()
        }
        Files.move(module.toPath(), backup.toPath())
        val journal = JSONObject()
            .put("schema_version", 1)
            .put("operation", "uninstall")
            .put(
                "previous",
                JSONObject()
                    .put("name", installed.name)
                    .put("version", installed.version)
                    .put("files", JSONArray().put("demo.py"))
            )
        File(transaction, "journal.json").writeText(journal.toString(), Charsets.UTF_8)
        File(overlay.parentFile, ".droidpy-runtime-overlay-packages.json").writeText(
            JSONObject().put("schema_version", 1).put("packages", JSONArray()).toString(),
            Charsets.UTF_8
        )

        val recovered = PythonRuntimeOverlayRegistry(overlay)

        assertTrue(!module.exists())
        assertTrue(!transaction.exists())
        assertTrue(recovered.installedDistributions().isEmpty())
    }

    private fun sha256RecordHash(file: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(file.readBytes())
        return "sha256=" + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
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