package org.droidpy.next.runtime

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PythonPackageStoreLayoutTest {
    @Test
    fun resolvesSharedAndRuntimeSpecificPackageDirectories() {
        val root = Files.createTempDirectory("droidpy-package-store").toFile()
        try {
            val layout = PythonPackageStoreLayout(root)
            val official = layout.directoriesFor(identity())
            val termux = layout.directoriesFor(identity(provider = PythonPackageStoreLayout.Provider.TERMUX))

            assertEquals(
                File(root, "py_user/lib/python/site-packages").canonicalFile,
                official.sharedPurePython
            )
            assertEquals(official.sharedPurePython, termux.sharedPurePython)
            assertNotEquals(official.runtimeSitePackages, termux.runtimeSitePackages)
            assertTrue(official.runtimeSitePackages.path.contains("official-jni"))
            assertTrue(termux.runtimeSitePackages.path.contains("termux"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun isolatesRuntimeOverlaysByVersionAbiAndPlatform() {
        val root = Files.createTempDirectory("droidpy-package-store").toFile()
        try {
            val layout = PythonPackageStoreLayout(root)
            val baseline = layout.directoriesFor(identity()).runtimeSitePackages
            val otherVersion = layout.directoriesFor(identity(pythonVersion = "3.15")).runtimeSitePackages
            val otherAbi = layout.directoriesFor(identity(abiTag = "cpython-315")).runtimeSitePackages
            val otherPlatform = layout.directoriesFor(identity(platformTag = "android_35_arm64")).runtimeSitePackages

            assertNotEquals(baseline, otherVersion)
            assertNotEquals(baseline, otherAbi)
            assertNotEquals(baseline, otherPlatform)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun runtimeImportPathsIncludeOverlayAndOnlyOwnedSharedPackages() {
        val root = Files.createTempDirectory("droidpy-package-store").toFile()
        try {
            val layout = PythonPackageStoreLayout(root)
            val selectedIdentity = identity()
            val selectedDirectories = layout.directoriesFor(selectedIdentity)
            val selectedEnvironment = layout.environmentIdFor(selectedIdentity)
            val otherEnvironment = layout.environmentIdFor(
                identity(pythonVersion = "3.15", abiTag = "cpython-315")
            )
            val registry = SharedPythonPackageRegistry(selectedDirectories.sharedPurePython)
            val selectedPackage = File(
                selectedDirectories.sharedPurePython,
                "shared/1.0/pure-python"
            ).apply { mkdirs() }
            val otherPackage = File(
                selectedDirectories.sharedPurePython,
                "other/1.0/pure-python"
            ).apply { mkdirs() }
            val key = "a".repeat(64)

            registry.register("shared", "1.0", selectedPackage, selectedEnvironment, key)
            registry.register("other", "1.0", otherPackage, otherEnvironment, key)

            val paths = layout.importPathsFor(selectedIdentity)

            assertEquals(
                listOf(selectedDirectories.runtimeSitePackages, selectedPackage.canonicalFile),
                paths
            )
            assertTrue(otherPackage.canonicalFile !in paths)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun environmentIdsSeparateProviderVersionAbiAndPlatform() {
        val root = Files.createTempDirectory("droidpy-package-store").toFile()
        try {
            val layout = PythonPackageStoreLayout(root)
            val baseline = layout.environmentIdFor(identity())

            assertEquals(
                "official-jni:3.14:cpython-314:android_29_arm64",
                baseline
            )
            assertNotEquals(baseline, layout.environmentIdFor(identity(pythonVersion = "3.15")))
            assertNotEquals(baseline, layout.environmentIdFor(identity(abiTag = "cpython-315")))
            assertNotEquals(baseline, layout.environmentIdFor(identity(platformTag = "android_35_arm64")))
            assertNotEquals(
                baseline,
                layout.environmentIdFor(identity(provider = PythonPackageStoreLayout.Provider.TERMUX))
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsPathTraversalInRuntimeIdentity() {
        val root = Files.createTempDirectory("droidpy-package-store").toFile()
        try {
            val layout = PythonPackageStoreLayout(root)
            assertThrows(IllegalArgumentException::class.java) {
                layout.directoriesFor(identity(pythonVersion = "../escape"))
            }
            assertThrows(IllegalArgumentException::class.java) {
                layout.directoriesFor(identity(abiTag = "abi/../../escape"))
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsSymbolicLinksInsidePackageStorageRoot() {
        val root = Files.createTempDirectory("droidpy-package-store").toFile()
        val outside = Files.createTempDirectory("droidpy-package-store-outside").toFile()
        try {
            Files.createSymbolicLink(File(root, "py_user").toPath(), outside.toPath())

            val layout = PythonPackageStoreLayout(root)
            assertThrows(IllegalArgumentException::class.java) {
                layout.directoriesFor(identity())
            }
            assertTrue(outside.list().isNullOrEmpty())
        } finally {
            Files.deleteIfExists(File(root, "py_user").toPath())
            root.deleteRecursively()
            outside.deleteRecursively()
        }
    }

    @Test
    fun resolvesStablePathsForTheSameRuntimeIdentity() {
        val root = Files.createTempDirectory("droidpy-package-store").toFile()
        try {
            val layout = PythonPackageStoreLayout(root)
            val first = layout.directoriesFor(identity())
            val second = layout.directoriesFor(identity())

            assertEquals(first, second)
            assertTrue(first.sharedPurePython.isDirectory)
            assertTrue(first.runtimeSitePackages.isDirectory)
        } finally {
            root.deleteRecursively()
        }
    }

    private fun identity(
        provider: PythonPackageStoreLayout.Provider = PythonPackageStoreLayout.Provider.OFFICIAL_JNI,
        pythonVersion: String = "3.14",
        abiTag: String = "cpython-314",
        platformTag: String = "android_29_arm64"
    ) = PythonPackageStoreLayout.RuntimeIdentity(
        provider = provider,
        pythonVersion = pythonVersion,
        abiTag = abiTag,
        platformTag = platformTag
    )
}
