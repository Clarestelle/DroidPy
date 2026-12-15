package org.droidpy.next.runtime

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PythonSharedPackageUninstallerTest {
    @Test
    fun uninstallReleasesOnlyCurrentOwnerAndDeletesAfterFinalOwner() {
        val root = Files.createTempDirectory("droidpy-shared-uninstall").toFile()
        try {
            val sharedRoot = File(root, "shared").apply { mkdirs() }
            val directory = File(sharedRoot, "httpx/0.28.1/key/site-packages").apply { mkdirs() }
            File(directory, "httpx.py").writeText("VALUE = 1")
            val registry = SharedPythonPackageRegistry(sharedRoot)
            val key = "a".repeat(64)
            registry.register("httpx", "0.28.1", directory, "official-jni:3.14", key)
            registry.register("httpx", "0.28.1", directory, "termux:3.14", key)
            SharedPythonPackageFileAccess.sealReadOnly(directory)
            val uninstaller = PythonSharedPackageUninstaller(registry)

            val first = uninstaller.uninstall("HTTPX", "official-jni:3.14")

            assertEquals(1, first.releasedPackageCount)
            assertTrue(first.deletedDirectories.isEmpty())
            assertTrue(first.cleanupPending.isEmpty())
            assertTrue(directory.isDirectory)
            assertEquals(1, registry.packagesFor("termux:3.14").size)

            val last = uninstaller.uninstall("httpx", "termux:3.14")

            assertEquals(1, last.releasedPackageCount)
            assertEquals(listOf(directory), last.deletedDirectories)
            assertTrue(last.cleanupPending.isEmpty())
            assertFalse(directory.exists())
            assertTrue(registry.packagesFor("termux:3.14").isEmpty())
            assertTrue(registry.packagesFor("official-jni:3.14").isEmpty())
            assertTrue(registry.find("httpx", "0.28.1", key) == null)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun uninstallDoesNotDeleteDirectoryStillOwnedByAnotherCompatibleRuntime() {
        val root = Files.createTempDirectory("droidpy-shared-uninstall").toFile()
        try {
            val sharedRoot = File(root, "shared").apply { mkdirs() }
            val directory = File(sharedRoot, "idna/3.10/key/site-packages").apply { mkdirs() }
            File(directory, "idna.py").writeText("VALUE = 1")
            val registry = SharedPythonPackageRegistry(sharedRoot)
            val key = "b".repeat(64)
            registry.register("idna", "3.10", directory, "official-jni:3.14", key)
            registry.register("idna", "3.10", directory, "official-jni:3.15", key)
            SharedPythonPackageFileAccess.sealReadOnly(directory)

            val result = PythonSharedPackageUninstaller(registry)
                .uninstall("idna", "official-jni:3.14")

            assertEquals(1, result.releasedPackageCount)
            assertTrue(result.deletedDirectories.isEmpty())
            assertTrue(directory.isDirectory)
            assertEquals(1, registry.packagesFor("official-jni:3.15").size)
        } finally {
            root.deleteRecursively()
        }
    }
}
