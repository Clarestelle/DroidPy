package org.droidpy.next.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OfficialPythonPackageManagerTest {

    @Test
    fun acceptsExtrasAndVersionConstraintsAsSafePackageRequirements() {
        val arguments = OfficialPythonPackageManager.buildInstallArguments(
            packageNames = listOf("httpx[socks]>=0.27"),
            upgrade = false,
            trustedHost = false
        )
        assertEquals("httpx[socks]>=0.27", arguments.last())
    }

    @Test
    fun forwardsPreferBinaryToPipInstallArguments() {
        val arguments = OfficialPythonPackageManager.buildInstallArguments(
            packageNames = listOf("sample-package"),
            upgrade = false,
            trustedHost = false,
            preferBinary = true
        )
        assertTrue(arguments.contains("--prefer-binary"))
    }
    @Test
    fun addsRuntimeOverlayAsThePipTarget() {
        val target = java.io.File("/data/user/0/org.droidpy/files/py_user/lib/python/runtimes/official-jni/3.15/cp315/android_aarch64/site-packages")
        val arguments = OfficialPythonPackageManager.buildInstallArguments(
            packageNames = listOf("httpx"),
            upgrade = false,
            trustedHost = false,
            targetDirectory = target
        )

        assertEquals(
            listOf(
                "install",
                "--no-cache-dir",
                "--index-url",
                "https://pypi.org/simple",
                "--target",
                target.canonicalPath,
                "httpx"
            ),
            arguments
        )
    }

    @Test
    fun buildsPipRunnerWithTheSelectedRuntimeOverlayOnSysPath() {
        val session = OfficialPythonRuntimeSession(
            initializeRuntime = { "3.15.3" },
            executeCode = { 0 },
            interruptRuntime = {}
        )
        val target = java.io.File("/data/user/0/org.droidpy/files/py_user/runtime-site-packages")
        val source = session.buildModuleRunnerSource(
            module = "pip",
            arguments = listOf("list", "--format=json"),
            moduleSearchPaths = listOf(target)
        )

        assertTrue(source.contains("sys.path[:0] = ['${target.canonicalPath}']"))
        assertTrue(source.contains("from pip._internal.cli.main import main as _droidpy_pip_main"))
        assertTrue(source.contains("_droidpy_pip_main(sys.argv[1:])"))
        assertFalse(source.contains("runpy.run_module('pip', run_name=\"__main__\")"))
        session.close()
    }


    @Test
    fun keepsRuntimeOverlayAheadOfRegisteredSharedPathsForPip() {
        val root = java.nio.file.Files.createTempDirectory("droidpy-pip-paths").toFile()
        try {
            val overlay = java.io.File(root, "overlay").apply { mkdirs() }
            val sharedA = java.io.File(root, "shared-a").apply { mkdirs() }
            val sharedB = java.io.File(root, "shared-b").apply { mkdirs() }
            val session = OfficialPythonRuntimeSession(
                initializeRuntime = { "3.15.3" },
                executeCode = { 0 },
                interruptRuntime = {}
            )
            val manager = OfficialPythonPackageManager(
                session = session,
                workingDirectory = root,
                targetDirectory = overlay,
                additionalModuleSearchPaths = listOf(sharedA, overlay, sharedB)
            )

            assertEquals(
                listOf(overlay.canonicalFile, sharedA.canonicalFile, sharedB.canonicalFile),
                manager.moduleSearchPathsForPip()
            )
            session.close()
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun validatesAnEmptyStagingDirectorySeparateFromTheRuntimeOverlay() {
        val root = java.nio.file.Files.createTempDirectory("droidpy-pip-stage").toFile()
        try {
            val staging = java.io.File(root, "staging").apply { mkdirs() }
            val overlay = java.io.File(root, "overlay").apply { mkdirs() }

            assertEquals(
                staging.canonicalFile,
                OfficialPythonPackageManager.validateStagingDirectory(staging, overlay)
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsStagingDirectoryThatOverlapsRuntimeOverlay() {
        val root = java.nio.file.Files.createTempDirectory("droidpy-pip-stage").toFile()
        try {
            val staging = java.io.File(root, "packages").apply { mkdirs() }
            val overlay = java.io.File(staging, "overlay").apply { mkdirs() }

            assertThrows(IllegalArgumentException::class.java) {
                OfficialPythonPackageManager.validateStagingDirectory(staging, overlay)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsNonEmptyStagingDirectoryBeforePipCanMergeFiles() {
        val root = java.nio.file.Files.createTempDirectory("droidpy-pip-stage").toFile()
        try {
            val staging = java.io.File(root, "staging").apply { mkdirs() }
            java.io.File(staging, "stale.py").writeText("stale = True")

            assertThrows(IllegalArgumentException::class.java) {
                OfficialPythonPackageManager.validateStagingDirectory(staging, null)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun buildsInstallArgumentsWithoutShellInterpolation() {
        val arguments = OfficialPythonPackageManager.buildInstallArguments(
            packageNames = listOf("httpx", "beautifulsoup4"),
            upgrade = true,
            trustedHost = true
        )

        assertEquals(
            listOf(
                "install",
                "--no-cache-dir",
                "--index-url",
                "https://pypi.org/simple",
                "--upgrade",
                "--trusted-host", "pypi.org",
                "--trusted-host", "files.pythonhosted.org",
                "httpx",
                "beautifulsoup4"
            ),
            arguments
        )
    }

    @Test
    fun buildsMetadataInventoryProbeForEachSelectedPackageDirectory() {
        val root = java.nio.file.Files.createTempDirectory("droidpy-package-list-paths").toFile()
        try {
            val overlay = java.io.File(root, "overlay with spaces").apply { mkdirs() }
            val source = OfficialPythonPackageManager.buildInstalledInventorySource(overlay)

            assertTrue(source.contains("import importlib.metadata"))
            assertTrue(source.contains(overlay.canonicalPath))
            assertTrue(source.contains("importlib.metadata.distributions"))
            assertTrue(source.contains("DROIDPY_PACKAGE_INVENTORY="))
            assertFalse(source.contains("pip list"))
            assertFalse(source.contains("--format=json"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun parsesMetadataInventoryMarkerAndPackageVersions() {
        val packages = OfficialPythonPackageManager.parseInstalledPackageInventory(
            """startup output
            DROIDPY_PACKAGE_INVENTORY=[{"name":"HTTPX","version":"0.28.1"},{"name":"idna","version":"3.10"}]
            """.trimIndent()
        )

        assertEquals(listOf("HTTPX", "idna"), packages.map { it.name })
        assertEquals("0.28.1", packages.first().version)
    }

    @Test
    fun buildsOutdatedPackageQueryForEveryOwnedSharedDirectory() {
        val root = java.nio.file.Files.createTempDirectory("droidpy-package-list-paths").toFile()
        try {
            val overlay = java.io.File(root, "overlay").apply { mkdirs() }
            val sharedA = java.io.File(root, "shared-a").apply { mkdirs() }
            val sharedB = java.io.File(root, "shared-b").apply { mkdirs() }

            assertEquals(
                listOf(
                    "list", "--outdated", "--format=json",
                    "--path", overlay.canonicalPath,
                    "--path", sharedA.canonicalPath,
                    "--path", sharedB.canonicalPath,
                    "--trusted-host", "pypi.org",
                    "--trusted-host", "files.pythonhosted.org"
                ),
                OfficialPythonPackageManager.buildListOutdatedArguments(
                    listOf(overlay, sharedA, sharedB), trustedHost = true
                )
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsShellSyntaxInPackageNames() {
        assertThrows(IllegalArgumentException::class.java) {
            OfficialPythonPackageManager.buildInstallArguments(
                listOf("httpx; rm -rf /"),
                upgrade = false,
                trustedHost = false
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            OfficialPythonPackageManager.buildUninstallArguments("../pip")
        }
    }

    @Test
    fun protectsCorePipToolingFromUninstall() {
        listOf("pip", "Setuptools", "wheel").forEach { packageName ->
            assertThrows(IllegalArgumentException::class.java) {
                OfficialPythonPackageManager.buildUninstallArguments(packageName)
            }
        }
    }

    @Test
    fun bulkUpgradeFiltersProtectedPackagesAndDeduplicatesTargets() {
        val arguments = OfficialPythonPackageManager.buildUpgradeAllArguments(
            packageNames = listOf("httpx", "HTTPX", "pip", "setuptools", "wheel", "idna"),
            trustedHost = false
        )

        assertEquals(
            listOf(
                "install",
                "--no-cache-dir",
                "--index-url",
                "https://pypi.org/simple",
                "--upgrade",
                "httpx",
                "idna"
            ),
            arguments
        )
    }

    @Test
    fun bulkUpgradeFallsBackToPipWhenNoEligiblePackagesExist() {
        val arguments = OfficialPythonPackageManager.buildUpgradeAllArguments(
            packageNames = listOf("pip", "setuptools", "wheel"),
            trustedHost = false
        )

        assertTrue(arguments.contains("--upgrade"))
        assertEquals("pip", arguments.last())
    }

    @Test
    fun packageInventoryPrefersRuntimeOverlayWhenSharedCopyHasSameName() {
        val selected = OfficialPythonPackageManager.prioritizeInstalledPackagesBySearchPath(
            listOf(
                listOf(
                    OfficialPythonPackageManager.InstalledPackage("HTTPX", "0.28.1"),
                    OfficialPythonPackageManager.InstalledPackage("idna", "3.10")
                ),
                listOf(
                    OfficialPythonPackageManager.InstalledPackage("httpx", "0.27.0"),
                    OfficialPythonPackageManager.InstalledPackage("certifi", "2025.1.1")
                )
            )
        )
        assertEquals(listOf("certifi", "HTTPX", "idna"), selected.map { it.name })
        assertEquals(
            "0.28.1",
            selected.single { it.name.equals("httpx", ignoreCase = true) }.version
        )
    }

    @Test
    fun outdatedInventoryUsesTheVersionFromTheFirstImportPath() {
        val selected = OfficialPythonPackageManager.prioritizeOutdatedPackagesBySearchPath(
            listOf(
                listOf(OfficialPythonPackageManager.OutdatedPackage("HTTPX", "0.28.1", "0.28.2")),
                listOf(OfficialPythonPackageManager.OutdatedPackage("httpx", "0.27.0", "0.28.2"))
            )
        )
        assertEquals(1, selected.size)
        assertEquals("0.28.1", selected.single().currentVersion)
    }

    @Test
    fun parsesAndSortsInstalledPackageInventory() {
        val packages = OfficialPythonPackageManager.parseInstalledPackages(
            """
            [
              {"name":"zstandard","version":"0.24.0"},
              {"name":"HTTPX","version":"0.28.1"},
              {"name":"idna","version":"3.10"}
            ]
            """.trimIndent()
        )

        assertEquals(
            listOf("HTTPX", "idna", "zstandard"),
            packages.map { it.name }
        )
        assertEquals("0.28.1", packages.first().version)
    }

    @Test
    fun parsesOutdatedVersionsAndIgnoresMalformedEntries() {
        val packages = OfficialPythonPackageManager.parseOutdatedPackages(
            """
            [
              {"name":"httpx","version":"0.27.0","latest_version":"0.28.1"},
              {"name":"idna","version":"3.10","latest_version":"3.10"},
              {"name":"invalid","version":"1.0"}
            ]
            """.trimIndent()
        )

        assertEquals(1, packages.size)
        assertEquals("httpx", packages.single().name)
        assertEquals("0.27.0", packages.single().currentVersion)
        assertEquals("0.28.1", packages.single().latestVersion)
    }

    @Test
    fun rejectsNonJsonInventoryOutput() {
        assertThrows(Exception::class.java) {
            OfficialPythonPackageManager.parseInstalledPackages("pip: command not found")
        }
    }
}
