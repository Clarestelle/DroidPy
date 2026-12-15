package org.droidpy.next.runtime

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PythonSharedPackagePromoterTest {
    @Test
    fun promotesOnlyManifestFilesIntoAnIsolatedImportRoot() {
        withStaging { staging ->
            val module = File(staging, "httpx/__init__.py").apply {
                parentFile.mkdirs()
                writeText("VERSION = '0.28.1'\n")
            }
            val metadata = File(staging, "httpx-0.28.1.dist-info/METADATA").apply {
                parentFile.mkdirs()
                writeText("Name: httpx\nVersion: 0.28.1\n")
            }
            val unrelated = File(staging, "pip-selfcheck.json").apply { writeText("{}") }
            val plan = sharedPlan(
                listOf(
                    plannedFile(module, "httpx/__init__.py"),
                    plannedFile(metadata, "httpx-0.28.1.dist-info/METADATA")
                )
            )
            val sharedRoot = File(staging, "shared-packages")

            val promoted = PythonSharedPackagePromoter.promote(
                staging, plan, sharedRoot, compatibilityKey()
            )

            assertEquals("site-packages", promoted.name)
            assertEquals("0.28.1", promoted.parentFile.parentFile.name)
            assertEquals("VERSION = '0.28.1'\n", File(promoted, "httpx/__init__.py").readText())
            assertTrue(File(promoted, "httpx-0.28.1.dist-info/METADATA").isFile)
            assertFalse(java.nio.file.Files.isWritable(promoted.toPath()))
            assertFalse(java.nio.file.Files.isWritable(File(promoted, "httpx/__init__.py").toPath()))
            assertFalse(File(promoted, unrelated.name).exists())
            assertTrue(unrelated.isFile)
        }
    }

    @Test
    fun promotesDistributionRecordSelfEntryWithoutHashOrSize() {
        withStaging { staging ->
            val module = File(staging, "httpx/__init__.py").apply {
                parentFile.mkdirs()
                writeText("VERSION = '0.28.1'\\n")
            }
            val record = File(staging, "httpx-0.28.1.dist-info/RECORD").apply {
                parentFile.mkdirs()
                writeText("httpx/__init__.py,sha256=placeholder,1\\nhttpx-0.28.1.dist-info/RECORD,,\\n")
            }
            val plan = sharedPlan(
                listOf(
                    plannedFile(module, "httpx/__init__.py"),
                    PythonStagedDistributionPlanner.PlannedFile(
                        record,
                        "httpx-0.28.1.dist-info/RECORD",
                        expectedHash = null,
                        expectedSize = null
                    )
                )
            )

            val promoted = PythonSharedPackagePromoter.promote(
                staging, plan, File(staging, "shared-packages"), compatibilityKey()
            )

            assertTrue(File(promoted, "httpx-0.28.1.dist-info/RECORD").isFile)
        }
    }

    @Test
    fun refusesToOverwriteAnExistingSharedDistribution() {
        withStaging { staging ->
            val module = File(staging, "idna/__init__.py").apply {
                parentFile.mkdirs()
                writeText("VERSION = '3.10'\n")
            }
            val plan = sharedPlan(
                listOf(plannedFile(module, "idna/__init__.py")),
                name = "idna",
                version = "3.10"
            )
            val sharedRoot = File(staging, "shared-packages")
            val destination = File(sharedRoot, "idna/3.10/${compatibilityKey()}/site-packages")
            assertTrue(destination.mkdirs())

            assertThrows(IllegalArgumentException::class.java) {
                PythonSharedPackagePromoter.promote(staging, plan, sharedRoot, compatibilityKey())
            }
        }
    }

    @Test
    fun rejectsUnsafeManifestPathsBeforeCopying() {
        withStaging { staging ->
            val module = File(staging, "module.py").apply { writeText("safe = True\n") }
            val plan = sharedPlan(
                listOf(plannedFile(module, "../escape.py"))
            )

            assertThrows(IllegalArgumentException::class.java) {
                PythonSharedPackagePromoter.promote(
                    staging, plan, File(staging, "shared-packages"), compatibilityKey()
                )
            }
        }
    }

    @Test
    fun rejectsFilesWhoseContentsDoNotMatchTheRecordHash() {
        withStaging { staging ->
            val module = File(staging, "sample.py").apply { writeText("original = True\\n") }
            val plan = sharedPlan(listOf(plannedFile(module, "sample.py")))
            module.writeText("tampered = True\\n")

            assertThrows(IllegalArgumentException::class.java) {
                PythonSharedPackagePromoter.promote(
                    staging, plan, File(staging, "shared-packages"), compatibilityKey()
                )
            }
        }
    }

    @Test
    fun rejectsFilesMissingRecordIntegrityMetadata() {
        withStaging { staging ->
            val module = File(staging, "sample.py").apply { writeText("safe = True\\n") }
            val plan = sharedPlan(
                listOf(PythonStagedDistributionPlanner.PlannedFile(module, "sample.py", null, null))
            )

            assertThrows(IllegalArgumentException::class.java) {
                PythonSharedPackagePromoter.promote(
                    staging, plan, File(staging, "shared-packages"), compatibilityKey()
                )
            }
        }
    }

    @Test
    fun rejectsNativeOrOverlayPlans() {
        withStaging { staging ->
            val module = File(staging, "native.so").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val plan = sharedPlan(
                listOf(plannedFile(module, "native.so")),
                placement = PythonStagedDistributionPlanner.Placement.RUNTIME_OVERLAY
            )

            assertThrows(IllegalArgumentException::class.java) {
                PythonSharedPackagePromoter.promote(
                    staging, plan, File(staging, "shared-packages"), compatibilityKey()
                )
            }
        }
    }

    private fun plannedFile(file: File, relativePath: String) =
        PythonStagedDistributionPlanner.PlannedFile(
            source = file,
            relativePath = relativePath,
            expectedHash = "sha256=" + java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString(java.security.MessageDigest.getInstance("SHA-256").digest(file.readBytes())),
            expectedSize = file.length()
        )

    private fun sharedPlan(
        files: List<PythonStagedDistributionPlanner.PlannedFile>,
        name: String = "httpx",
        version: String = "0.28.1",
        placement: PythonStagedDistributionPlanner.Placement =
            PythonStagedDistributionPlanner.Placement.SHARED_PURE_PYTHON
    ) = PythonStagedDistributionPlanner.DistributionPlan(
        distribution = name,
        version = version,
        placement = placement,
        reason = null,
        files = files
    )

    private fun compatibilityKey() = "a".repeat(64)

    private fun withStaging(block: (File) -> Unit) {
        val staging = Files.createTempDirectory("droidpy-shared-promotion-test").toFile()
        try {
            block(staging)
        } finally {
            staging.deleteRecursively()
        }
    }
}
