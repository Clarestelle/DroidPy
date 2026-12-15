package org.droidpy.next.runtime

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OfficialPythonPackageTransactionTest {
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
                installToStaging = { _, staging, _, _, _ ->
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
                installToStaging = { _, _, _, _, _ -> 0 },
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
                installToStaging = { _, _, _, _, _ -> error("must not run") },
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
