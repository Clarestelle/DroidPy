package org.droidpy.next.runtime

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedPythonPackageRegistryTest {
    @Test
    fun enumeratesEveryEnvironmentThatOwnsARegisteredSharedPackage() {
        withStore { sharedRoot ->
            val packageDirectory = File(sharedRoot, "shared/1.0/pure-python").apply { mkdirs() }
            val registry = SharedPythonPackageRegistry(sharedRoot)
            val key = compatibilityKey()

            registry.register("shared", "1.0", packageDirectory, "official-jni:3.14.10", key)
            registry.register("shared", "1.0", packageDirectory, "termux:3.14.12", key)

            assertEquals(
                setOf("official-jni:3.14.10", "termux:3.14.12"),
                registry.ownerEnvironmentIds()
            )
        }
    }

    @Test
    fun oneVerifiedCopyCanBeOwnedByMultipleEnvironments() {
        withStore { sharedRoot ->
            val packageDirectory = File(sharedRoot, "httpx/0.28.1/pure-python").apply { mkdirs() }
            val registry = SharedPythonPackageRegistry(sharedRoot)

            val official = registry.register(
                "HTTPX", "0.28.1", packageDirectory, "official-jni:3.14.11", compatibilityKey()
            )
            val termux = registry.register(
                "httpx", "0.28.1", packageDirectory, "termux:3.14.10", compatibilityKey()
            )

            assertEquals(official.directory, termux.directory)
            assertEquals(setOf("official-jni:3.14.11", "termux:3.14.10"), termux.owners)
            assertEquals(1, registry.packagesFor("official-jni:3.14.11").size)
            assertEquals(1, registry.packagesFor("termux:3.14.10").size)
        }
    }

    @Test
    fun existingInstalledPathsProtectOtherOwnersAndUnownedDirectories() {
        withStore { sharedRoot ->
            val registry = SharedPythonPackageRegistry(sharedRoot)
            val key = compatibilityKey()
            val requesting = "official-jni:3.14"
            val other = "termux:3.14"
            val replacing = File(sharedRoot, "alpha/1.0/key/site-packages").apply { mkdirs() }
            File(replacing, "alpha.py").writeText("value = 1")
            val sharedByTwo = File(sharedRoot, "beta/1.0/key/site-packages").apply { mkdirs() }
            File(sharedByTwo, "beta.py").writeText("value = 2")
            val unowned = File(sharedRoot, "stale/1.0/key/site-packages").apply { mkdirs() }
            File(unowned, "stale.py").writeText("value = 3")

            registry.register("alpha", "1.0", replacing, requesting, key)
            registry.register("alpha", "1.0", replacing, other, key)
            registry.register("beta", "1.0", sharedByTwo, requesting, key)
            registry.register("beta", "1.0", sharedByTwo, other, key)
            registry.register("stale", "1.0", unowned, requesting, key)
            assertTrue(registry.release("stale", "1.0", requesting, key).safeToDelete)

            val paths = registry.existingInstalledPaths(
                excludingEnvironmentId = requesting,
                replacingPackageNames = setOf("ALPHA")
            )

            assertFalse("alpha.py" in paths)
            assertTrue("beta.py" in paths)
            assertTrue("stale.py" in paths)
        }
    }

    @Test
    fun packageNameNormalizationFindsTheSameSharedIdentity() {
        withStore { sharedRoot ->
            val packageDirectory = File(sharedRoot, "beautifulsoup4/4.13.0/pure-python").apply { mkdirs() }
            val registry = SharedPythonPackageRegistry(sharedRoot)
            registry.register(
                "Beautiful_Soup4", "4.13.0", packageDirectory, "official-jni:3.14.11", compatibilityKey()
            )

            val found = registry.find("beautiful-soup4", "4.13.0", compatibilityKey())

            assertNotNull(found)
            assertEquals("beautiful-soup4", found!!.name)
        }
    }

    @Test
    fun differentVersionsAndCompatibilityKeysRemainSeparate() {
        withStore { sharedRoot ->
            val registry = SharedPythonPackageRegistry(sharedRoot)
            val keyA = compatibilityKey('a')
            val keyB = compatibilityKey('b')
            val first = File(sharedRoot, "demo/1.0/key-a").apply { mkdirs() }
            val second = File(sharedRoot, "demo/1.0/key-b").apply { mkdirs() }
            val third = File(sharedRoot, "demo/2.0/key-a").apply { mkdirs() }

            registry.register("demo", "1.0", first, "official:3.14", keyA)
            registry.register("demo", "1.0", second, "termux:3.14", keyB)
            registry.register("demo", "2.0", third, "chaquopy:3.14", keyA)

            assertEquals(first.canonicalFile, registry.find("demo", "1.0", keyA)!!.directory)
            assertEquals(second.canonicalFile, registry.find("demo", "1.0", keyB)!!.directory)
            assertEquals(third.canonicalFile, registry.find("demo", "2.0", keyA)!!.directory)
        }
    }

    @Test
    fun releasingOneOwnerCannotDeleteCopyStillUsedByAnotherEnvironment() {
        withStore { sharedRoot ->
            val packageDirectory = File(sharedRoot, "shared/1.0/pure-python").apply { mkdirs() }
            val registry = SharedPythonPackageRegistry(sharedRoot)
            val key = compatibilityKey()
            registry.register("shared", "1.0", packageDirectory, "official:3.14", key)
            registry.register("shared", "1.0", packageDirectory, "termux:3.14", key)

            val release = registry.release("shared", "1.0", "official:3.14", key)

            assertTrue(release.removedOwner)
            assertFalse(release.safeToDelete)
            assertEquals(setOf("termux:3.14"), release.remainingOwners)
            assertTrue(packageDirectory.isDirectory)
            assertEquals(1, registry.packagesFor("termux:3.14").size)
        }
    }

    @Test
    fun lastOwnerReleaseRequiresSuccessfulDeletionBeforeForgettingRecord() {
        withStore { sharedRoot ->
            val packageDirectory = File(sharedRoot, "last/1.0/pure-python").apply { mkdirs() }
            val registry = SharedPythonPackageRegistry(sharedRoot)
            val key = compatibilityKey()
            registry.register("last", "1.0", packageDirectory, "official:3.14", key)

            val release = registry.release("last", "1.0", "official:3.14", key)

            assertTrue(release.safeToDelete)
            assertEquals(packageDirectory.canonicalFile, release.packageDirectory)
            assertThrows(IllegalArgumentException::class.java) {
                registry.forgetDeletedPackage("last", "1.0", key)
            }
            packageDirectory.deleteRecursively()
            assertTrue(registry.forgetDeletedPackage("last", "1.0", key))
            assertNull(registry.find("last", "1.0", key))
        }
    }

    @Test
    fun replacingOwnerVersionReleasesOldVersionInOneRegistryUpdate() {
        withStore { sharedRoot ->
            val registry = SharedPythonPackageRegistry(sharedRoot)
            val key = compatibilityKey()
            val oldDirectory = File(sharedRoot, "httpx/0.27.0/key/site-packages").apply { mkdirs() }
            val newDirectory = File(sharedRoot, "httpx/0.28.1/key/site-packages").apply { mkdirs() }
            registry.register("httpx", "0.27.0", oldDirectory, "official-jni:3.14", key)
            registry.register("httpx", "0.27.0", oldDirectory, "official-jni:3.13", key)

            val result = registry.replaceOwnerPackage(
                "HTTPX", "0.28.1", newDirectory, "official-jni:3.14", key
            )

            assertEquals(newDirectory.canonicalFile, result.installedPackage.directory)
            assertEquals(1, result.releasedPackages.size)
            assertTrue(result.releasedPackages.single().removedOwner)
            assertFalse(result.releasedPackages.single().safeToDelete)
            assertEquals(setOf("official-jni:3.13"), result.releasedPackages.single().remainingOwners)
            assertEquals(listOf("0.28.1"), registry.packagesFor("official-jni:3.14").map { it.version })
            assertEquals(listOf("0.27.0"), registry.packagesFor("official-jni:3.13").map { it.version })
        }
    }

        @Test
    fun replacingOneOwnerVersionLeavesOtherRuntimeSelectionsUnchanged() {
        withStore { sharedRoot ->
            val registry = SharedPythonPackageRegistry(sharedRoot)
            val key = compatibilityKey()
            val oldDirectory = File(sharedRoot, "demo/1.0/key/site-packages").apply { mkdirs() }
            val newDirectory = File(sharedRoot, "demo/2.0/key/site-packages").apply { mkdirs() }
            registry.register("demo", "1.0", oldDirectory, "official-jni:3.14", key)
            registry.register("demo", "1.0", oldDirectory, "termux:3.14", key)
            registry.register("demo", "1.0", oldDirectory, "official-jni:3.15", key)

            val result = registry.replaceOwnerPackage(
                packageName = "demo",
                version = "2.0",
                packageDirectory = newDirectory,
                environmentId = "official-jni:3.14",
                compatibilityKey = key
            )

            assertEquals(setOf("official-jni:3.14"), result.installedPackage.owners)
            assertEquals(1, result.releasedPackages.size)
            assertFalse(result.releasedPackages.single().safeToDelete)
            assertEquals(
                setOf("termux:3.14", "official-jni:3.15"),
                result.releasedPackages.single().remainingOwners
            )
            assertEquals(listOf("2.0"), registry.packagesFor("official-jni:3.14").map { it.version })
            assertEquals(listOf("1.0"), registry.packagesFor("termux:3.14").map { it.version })
            assertEquals(listOf("1.0"), registry.packagesFor("official-jni:3.15").map { it.version })
        }
    }

    @Test
    fun replacingMultipleRuntimeOwnersChangesTheirVersionInOneRegistryUpdate() {
        withStore { sharedRoot ->
            val registry = SharedPythonPackageRegistry(sharedRoot)
            val key = compatibilityKey()
            val oldDirectory = File(sharedRoot, "httpx/0.27.0/key/site-packages").apply { mkdirs() }
            val newDirectory = File(sharedRoot, "httpx/0.28.1/key/site-packages").apply { mkdirs() }
            registry.register("httpx", "0.27.0", oldDirectory, "official-jni:3.15", key)
            registry.register("httpx", "0.27.0", oldDirectory, "termux:3.14", key)
            registry.register("httpx", "0.27.0", oldDirectory, "official-jni:3.13", key)

            val result = registry.replaceOwnerPackages(
                packageName = "httpx",
                version = "0.28.1",
                packageDirectory = newDirectory,
                environmentIds = setOf("official-jni:3.15", "termux:3.14"),
                compatibilityKey = key
            )

            assertEquals(
                setOf("official-jni:3.15", "termux:3.14"),
                result.installedPackage.owners
            )
            assertEquals(1, result.releasedPackages.size)
            assertEquals(setOf("official-jni:3.13"), result.releasedPackages.single().remainingOwners)
            assertFalse(result.releasedPackages.single().safeToDelete)
            assertEquals(listOf("0.28.1"), registry.packagesFor("official-jni:3.15").map { it.version })
            assertEquals(listOf("0.28.1"), registry.packagesFor("termux:3.14").map { it.version })
            assertEquals(listOf("0.27.0"), registry.packagesFor("official-jni:3.13").map { it.version })
        }
    }

    @Test
    fun replacingOwnerWithSameVersionIsIdempotent() {
        withStore { sharedRoot ->
            val registry = SharedPythonPackageRegistry(sharedRoot)
            val key = compatibilityKey()
            val directory = File(sharedRoot, "idna/3.10/key/site-packages").apply { mkdirs() }
            registry.register("idna", "3.10", directory, "official-jni:3.14", key)

            val result = registry.replaceOwnerPackage(
                "idna", "3.10", directory, "official-jni:3.14", key
            )

            assertTrue(result.releasedPackages.isEmpty())
            assertEquals(1, registry.packagesFor("official-jni:3.14").size)
            assertEquals(setOf("official-jni:3.14"), result.installedPackage.owners)
        }
    }

    @Test
    fun duplicateOwnerRegistrationIsIdempotent() {
        withStore { sharedRoot ->
            val packageDirectory = File(sharedRoot, "repeat/1.0/pure-python").apply { mkdirs() }
            val registry = SharedPythonPackageRegistry(sharedRoot)
            val key = compatibilityKey()

            registry.register("repeat", "1.0", packageDirectory, "official:3.14", key)
            registry.register("repeat", "1.0", packageDirectory, "official:3.14", key)

            assertEquals(1, registry.packagesFor("official:3.14").size)
            assertEquals(setOf("official:3.14"), registry.find("repeat", "1.0", key)!!.owners)
        }
    }

    @Test
    fun rejectsDirectoriesOutsideSharedRootAndSymbolicLinks() {
        withStore { sharedRoot ->
            val outside = Files.createTempDirectory("droidpy-shared-outside").toFile()
            val registry = SharedPythonPackageRegistry(sharedRoot)
            val externalPackage = File(outside, "external").apply { mkdirs() }
            val linked = File(sharedRoot, "linked")
            try {
                assertThrows(IllegalArgumentException::class.java) {
                    registry.register("external", "1.0", externalPackage, "official:3.14", compatibilityKey())
                }
                Files.createSymbolicLink(linked.toPath(), externalPackage.toPath())
                assertThrows(IllegalArgumentException::class.java) {
                    registry.register("linked", "1.0", linked, "official:3.14", compatibilityKey())
                }
            } finally {
                outside.deleteRecursively()
            }
        }
    }

    @Test
    fun rejectsInvalidCompatibilityKeysAndEnvironmentIds() {
        withStore { sharedRoot ->
            val packageDirectory = File(sharedRoot, "demo/1.0/pure-python").apply { mkdirs() }
            val registry = SharedPythonPackageRegistry(sharedRoot)

            assertThrows(IllegalArgumentException::class.java) {
                registry.register("demo", "1.0", packageDirectory, "official:3.14", "not-a-digest")
            }
            assertThrows(IllegalArgumentException::class.java) {
                registry.register("demo", "1.0", packageDirectory, "../outside", compatibilityKey())
            }
        }
    }

    @Test
    fun runtimeImportPathsContainOnlyPackagesOwnedBySelectedEnvironment() {
        withStore { sharedRoot ->
            val registry = SharedPythonPackageRegistry(sharedRoot)
            val common = File(sharedRoot, "common/1.0/pure-python").apply { mkdirs() }
            val officialOnly = File(sharedRoot, "official-only/1.0/pure-python").apply { mkdirs() }
            val termuxOnly = File(sharedRoot, "termux-only/1.0/pure-python").apply { mkdirs() }
            val key = compatibilityKey()

            registry.register("common", "1.0", common, "official-jni:3.14", key)
            registry.register("common", "1.0", common, "termux:3.14", key)
            registry.register("official-only", "1.0", officialOnly, "official-jni:3.14", key)
            registry.register("termux-only", "1.0", termuxOnly, "termux:3.14", key)

            val officialPaths = registry.runtimeImportPathsFor("official-jni:3.14")
            val termuxPaths = registry.runtimeImportPathsFor("termux:3.14")

            assertEquals(setOf(common.canonicalFile, officialOnly.canonicalFile), officialPaths.toSet())
            assertEquals(setOf(common.canonicalFile, termuxOnly.canonicalFile), termuxPaths.toSet())
            assertFalse(termuxOnly.canonicalFile in officialPaths)
            assertFalse(officialOnly.canonicalFile in termuxPaths)
        }
    }

    private fun compatibilityKey(char: Char = 'a'): String = char.toString().repeat(64)

    private fun withStore(block: (File) -> Unit) {
        val root = Files.createTempDirectory("droidpy-shared-store").toFile()
        try {
            val shared = File(root, "site-packages").apply { mkdirs() }
            block(shared)
        } finally {
            root.deleteRecursively()
        }
    }
}
