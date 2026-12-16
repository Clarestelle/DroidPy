package org.droidpy.next.runtime

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PythonSharedPackageOwnerReconcilerTest {
    @Test
    fun removesStaleOwnerAndDeletesPackageAfterItsFinalOwnerIsGone() {
        val root = Files.createTempDirectory("droidpy-shared-owner-reconcile").toFile()
        try {
            val sharedRoot = File(root, "shared").apply { mkdirs() }
            val directory = packageDirectory(sharedRoot, "httpx", "0.28.1", "a".repeat(64))
            File(directory, "httpx.py").writeText("VALUE = 1")
            val registry = SharedPythonPackageRegistry(sharedRoot)
            registry.register("httpx", "0.28.1", directory, staleTermuxOwner, "a".repeat(64))

            val result = PythonSharedPackageOwnerReconciler(registry).reconcile(
                validEnvironmentIds = setOf(validOfficialOwner)
            )

            assertEquals(setOf(staleTermuxOwner), result.prunedOwnerIds)
            assertEquals(1, result.releasedPackageCount)
            assertEquals(listOf(directory), result.deletedDirectories)
            assertTrue(result.cleanupPending.isEmpty())
            assertTrue(result.failures.isEmpty())
            assertFalse(directory.exists())
            assertTrue(registry.ownerEnvironmentIds().isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun staleOwnerReleasePreservesPackageStillOwnedByAnInstalledRuntime() {
        val root = Files.createTempDirectory("droidpy-shared-owner-reconcile").toFile()
        try {
            val sharedRoot = File(root, "shared").apply { mkdirs() }
            val directory = packageDirectory(sharedRoot, "idna", "3.10", "b".repeat(64))
            File(directory, "idna.py").writeText("VALUE = 1")
            val registry = SharedPythonPackageRegistry(sharedRoot)
            registry.register("idna", "3.10", directory, staleTermuxOwner, "b".repeat(64))
            registry.register("idna", "3.10", directory, validOfficialOwner, "b".repeat(64))

            val result = PythonSharedPackageOwnerReconciler(registry).reconcile(
                validEnvironmentIds = setOf(validOfficialOwner)
            )

            assertEquals(setOf(staleTermuxOwner), result.prunedOwnerIds)
            assertEquals(1, result.releasedPackageCount)
            assertTrue(result.deletedDirectories.isEmpty())
            assertTrue(result.cleanupPending.isEmpty())
            assertTrue(directory.isDirectory)
            assertEquals(1, registry.packagesFor(validOfficialOwner).size)
            assertTrue(registry.packagesFor(staleTermuxOwner).isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun preservesProviderOwnersWhenItsLiveRuntimeCouldNotBeProbed() {
        val root = Files.createTempDirectory("droidpy-shared-owner-reconcile").toFile()
        try {
            val sharedRoot = File(root, "shared").apply { mkdirs() }
            val directory = packageDirectory(sharedRoot, "sniffio", "1.3.1", "c".repeat(64))
            File(directory, "sniffio.py").writeText("VALUE = 1")
            val registry = SharedPythonPackageRegistry(sharedRoot)
            registry.register("sniffio", "1.3.1", directory, staleTermuxOwner, "c".repeat(64))

            val result = PythonSharedPackageOwnerReconciler(registry).reconcile(
                validEnvironmentIds = setOf(validOfficialOwner),
                preserveProviders = setOf("termux")
            )

            assertTrue(result.prunedOwnerIds.isEmpty())
            assertEquals(0, result.releasedPackageCount)
            assertTrue(directory.isDirectory)
            assertEquals(1, registry.packagesFor(staleTermuxOwner).size)
        } finally {
            root.deleteRecursively()
        }
    }

    private fun packageDirectory(root: File, name: String, version: String, key: String): File =
        File(root, "$name/$version/$key/site-packages").apply { mkdirs() }

    private companion object {
        const val staleTermuxOwner =
            "termux:3.14:cpython-314-aarch64-linux-android:linux-aarch64"
        const val validOfficialOwner =
            "official-jni:3.15:arm64-v8a:android_arm64-v8a_api24"
    }
}
