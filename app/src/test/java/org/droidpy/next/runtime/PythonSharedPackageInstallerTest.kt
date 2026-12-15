package org.droidpy.next.runtime

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class PythonSharedPackageInstallerTest {
    @Test
    fun promotesAndRegistersSharedDistribution() {
        withStore { staging, sharedRoot ->
            val module = stagedModule(staging, "demo", "1.0")
            val installer = PythonSharedPackageInstaller(SharedPythonPackageRegistry(sharedRoot))
            val result = installer.install(
                staging, sharedPlan(module), sharedRoot, "official:3.14", compatibilityKey()
            )

            assertTrue(File(result.installedPackage.directory, "demo.py").isFile)
            assertEquals(setOf("official:3.14"), result.installedPackage.owners)
            assertTrue(result.releasedPackages.isEmpty())
            assertTrue(result.cleanupPending.isEmpty())
        }
    }

    @Test
    fun reusesExistingCopyForAnotherCompatibleRuntime() {
        withStore { staging, sharedRoot ->
            val module = stagedModule(staging, "demo", "1.0")
            val registry = SharedPythonPackageRegistry(sharedRoot)
            val installer = PythonSharedPackageInstaller(registry)
            val first = installer.install(
                staging, sharedPlan(module), sharedRoot, "official:3.14", compatibilityKey()
            )
            val second = installer.install(
                staging, sharedPlan(module), sharedRoot, "termux:3.14", compatibilityKey()
            )

            assertEquals(first.installedPackage.directory, second.installedPackage.directory)
            assertEquals(setOf("official:3.14", "termux:3.14"), second.installedPackage.owners)
        }
    }

    @Test
    fun installRegistersEveryCompatibleRuntimeOwnerInOneTransaction() {
        withStore { staging, sharedRoot ->
            val module = stagedModule(staging, "demo", "1.0")
            val registry = SharedPythonPackageRegistry(sharedRoot)
            val installer = PythonSharedPackageInstaller(registry)

            val result = installer.install(
                stagingDirectory = staging,
                plan = sharedPlan(module),
                sharedSitePackages = sharedRoot,
                environmentId = "official-jni:3.15",
                compatibilityKey = compatibilityKey(),
                additionalEnvironmentIds = setOf("termux:3.14", "official-jni:3.14")
            )

            assertEquals(
                setOf("official-jni:3.15", "official-jni:3.14", "termux:3.14"),
                result.installedPackage.owners
            )
            assertEquals(1, registry.packagesFor("termux:3.14").size)
            assertEquals(1, registry.packagesFor("official-jni:3.14").size)
        }
    }

    @Test
    fun replacingLastOwnedVersionDeletesOldDirectoryAfterRegistryUpdate() {
        withStore { staging, sharedRoot ->
            val registry = SharedPythonPackageRegistry(sharedRoot)
            val installer = PythonSharedPackageInstaller(registry)
            val oldModule = stagedModule(staging, "demo", "1.0")
            val old = installer.install(
                staging, sharedPlan(oldModule, "1.0"), sharedRoot, "official:3.14", compatibilityKey()
            )
            val newModule = stagedModule(staging, "demo", "2.0")
            val updated = installer.install(
                staging, sharedPlan(newModule, "2.0"), sharedRoot, "official:3.14", compatibilityKey()
            )

            assertEquals(1, updated.releasedPackages.size)
            assertTrue(updated.releasedPackages.single().safeToDelete)
            assertFalse(old.installedPackage.directory.exists())
            assertEquals(listOf(old.installedPackage.directory), updated.deletedDirectories)
            assertEquals(listOf("2.0"), registry.packagesFor("official:3.14").map { it.version })
            assertTrue(updated.cleanupPending.isEmpty())
        }
    }

    @Test
    fun replacingVersionDoesNotDeleteDirectoryStillOwnedByAnotherRuntime() {
        withStore { staging, sharedRoot ->
            val registry = SharedPythonPackageRegistry(sharedRoot)
            val installer = PythonSharedPackageInstaller(registry)
            val first = stagedModule(staging, "demo", "1.0")
            val old = installer.install(
                staging, sharedPlan(first, "1.0"), sharedRoot, "official:3.14", compatibilityKey()
            )
            installer.install(
                staging, sharedPlan(first, "1.0"), sharedRoot, "termux:3.14", compatibilityKey()
            )
            val next = stagedModule(staging, "demo", "2.0")
            val updated = installer.install(
                staging, sharedPlan(next, "2.0"), sharedRoot, "official:3.14", compatibilityKey()
            )

            assertFalse(updated.releasedPackages.single().safeToDelete)
            assertTrue(old.installedPackage.directory.isDirectory)
            assertTrue(updated.deletedDirectories.isEmpty())
            assertTrue(updated.cleanupPending.isEmpty())
            assertEquals(listOf("2.0"), registry.packagesFor("official:3.14").map { it.version })
            assertEquals(listOf("1.0"), registry.packagesFor("termux:3.14").map { it.version })
            assertEquals(setOf("termux:3.14"), registry.find("demo", "1.0", compatibilityKey())!!.owners)
        }
    }

    @Test
    fun failedOwnershipRegistrationRemovesNewlyPromotedDirectory() {
        withStore { staging, sharedRoot ->
            val module = stagedModule(staging, "demo", "1.0")
            val installer = PythonSharedPackageInstaller(SharedPythonPackageRegistry(sharedRoot))

            assertThrows(IllegalArgumentException::class.java) {
                installer.install(
                    staging, sharedPlan(module), sharedRoot, "../invalid", compatibilityKey()
                )
            }

            assertFalse(File(sharedRoot, "demo/1.0/${compatibilityKey()}/site-packages").exists())
        }
    }

    @Test
    fun refusesOverlayPlanBeforeChangingStorage() {
        withStore { staging, sharedRoot ->
            val module = stagedModule(staging, "demo", "1.0")
            val installer = PythonSharedPackageInstaller(SharedPythonPackageRegistry(sharedRoot))
            assertThrows(IllegalArgumentException::class.java) {
                installer.install(
                    staging,
                    sharedPlan(module).copy(placement = PythonStagedDistributionPlanner.Placement.RUNTIME_OVERLAY),
                    sharedRoot,
                    "official:3.14",
                    compatibilityKey()
                )
            }
            assertFalse(File(sharedRoot, "demo").exists())
        }
    }

    private fun stagedModule(staging: File, name: String, version: String): File =
        File(staging, "$name.py").apply { writeText("VERSION = '$version'\n") }

    private fun sharedPlan(
        module: File,
        version: String = "1.0"
    ) = PythonStagedDistributionPlanner.DistributionPlan(
        distribution = "demo",
        version = version,
        placement = PythonStagedDistributionPlanner.Placement.SHARED_PURE_PYTHON,
        reason = null,
        files = listOf(
            PythonStagedDistributionPlanner.PlannedFile(
                source = module,
                relativePath = module.name,
                expectedHash = "sha256=" + java.util.Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(java.security.MessageDigest.getInstance("SHA-256").digest(module.readBytes())),
                expectedSize = module.length()
            )
        )
    )

    private fun compatibilityKey() = "b".repeat(64)

    private fun withStore(block: (File, File) -> Unit) {
        val root = Files.createTempDirectory("droidpy-shared-installer-test").toFile()
        val staging = File(root, "staging").apply { mkdirs() }
        val shared = File(root, "shared").apply { mkdirs() }
        try {
            block(staging, shared)
        } finally {
            root.deleteRecursively()
        }
    }
}
