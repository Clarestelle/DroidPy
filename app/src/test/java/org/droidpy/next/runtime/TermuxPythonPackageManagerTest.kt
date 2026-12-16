package org.droidpy.next.runtime

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class TermuxPythonPackageManagerTest {
    @Test
    fun installUsesAnEmptyIsolatedTargetAndDisablesPipConfiguration() {
        val root = Files.createTempDirectory("droidpy-termux-pip").toFile()
        try {
            val overlay = File(root, "overlay").apply { mkdirs() }
            val staging = File(root, "staging").apply { mkdirs() }
            var command = emptyList<String>()
            var environment = emptyMap<String, String>()
            val manager = TermuxPythonPackageManager(
                pythonExecutable = File(root, "python"),
                workingDirectory = root,
                baseEnvironment = mapOf(
                    "PIP_CONFIG_FILE" to "/custom/pip.conf",
                    "PIP_CERT" to "/private/cacert.pem",
                    "PYTHONPATH" to "/managed/site-packages"
                )
            ) { args, _, env, _ ->
                command = args
                environment = env
                0
            }

            assertEquals(
                0,
                manager.installToStaging(
                    packageName = "httpx>=0.27",
                    stagingDirectory = staging,
                    runtimeSitePackages = overlay,
                    upgrade = true,
                    trustedHost = true,
                    preferBinary = true,
                    onOutput = {}
                )
            )

            assertEquals(File(root, "python").absolutePath, command.first())
            assertEquals("-m", command[1])
            assertEquals("pip", command[2])
            assertTrue(command.contains("--ignore-installed"))
            assertTrue(command.contains("--target"))
            assertTrue(command.contains(staging.canonicalPath))
            assertTrue(command.contains("--upgrade"))
            assertTrue(command.contains("--prefer-binary"))
            assertTrue(command.contains("--trusted-host"))
            assertTrue(command.contains("httpx>=0.27"))
            assertEquals("/dev/null", environment["PIP_CONFIG_FILE"])
            assertEquals("/private/cacert.pem", environment["PIP_CERT"])
            assertEquals("/managed/site-packages", environment["PYTHONPATH"])
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsStagingInsideRuntimeOverlayBeforeStartingPip() {
        val root = Files.createTempDirectory("droidpy-termux-pip").toFile()
        try {
            val overlay = File(root, "overlay").apply { mkdirs() }
            val staging = File(overlay, "staging").apply { mkdirs() }
            var executed = false
            val manager = TermuxPythonPackageManager(
                pythonExecutable = File(root, "python"),
                workingDirectory = root,
                baseEnvironment = emptyMap()
            ) { _, _, _, _ ->
                executed = true
                0
            }

            assertThrows(IllegalArgumentException::class.java) {
                manager.installToStaging(
                    packageName = "httpx",
                    stagingDirectory = staging,
                    runtimeSitePackages = overlay,
                    upgrade = false,
                    trustedHost = false,
                    preferBinary = false,
                    onOutput = {}
                )
            }
            assertFalse(executed)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun evaluatesRequiresPythonUsingTermuxPipsVendoredPackaging() {
        val root = Files.createTempDirectory("droidpy-termux-pip").toFile()
        try {
            var command = emptyList<String>()
            val manager = TermuxPythonPackageManager(
                pythonExecutable = File(root, "python"),
                workingDirectory = root,
                baseEnvironment = emptyMap()
            ) { args, _, _, output ->
                command = args
                output(
                    TermuxPythonPackageManager.REQUIRES_PYTHON_RESULT_PREFIX +
                        """{"3.14.10":true,"3.15.3":false}""" + "\n"
                )
                0
            }

            val result = manager.evaluateRequiresPython(
                ">=3.14,<3.15",
                setOf("3.14.10", "3.15.3")
            )

            assertEquals(mapOf("3.14.10" to true, "3.15.3" to false), result)
            assertEquals(File(root, "python").absolutePath, command.first())
            assertEquals("-c", command[1])
            assertTrue(command[2].contains("pip._vendor.packaging.specifiers"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun legacyUninstallUsesOnlyTheUserBaseSiteAndValidatesItsRoot() {
        val root = Files.createTempDirectory("droidpy-termux-userbase").toFile()
        try {
            val site = File(root, "lib/python3.14/site-packages").apply { mkdirs() }
            var command = emptyList<String>()
            val manager = TermuxPythonPackageManager(
                pythonExecutable = File(root, "python"),
                workingDirectory = root,
                baseEnvironment = emptyMap()
            ) { args, _, _, output ->
                command = args
                output(
                    TermuxPythonPackageManager.LEGACY_UNINSTALL_RESULT_PREFIX +
                        """{"removed":true}""" + "\n"
                )
                0
            }

            assertTrue(manager.uninstallLegacyUserDistribution("httpx", root, site))
            assertEquals("-c", command[1])
            assertTrue(command[2].contains("metadata.distributions(path=[str(_site)])"))
            assertTrue(command[2].contains("RECORD escapes PYTHONUSERBASE"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun legacyUninstallRejectsSiteOutsideUserBaseBeforeRunningPython() {
        val root = Files.createTempDirectory("droidpy-termux-userbase").toFile()
        val outside = Files.createTempDirectory("droidpy-termux-userbase-outside").toFile()
        try {
            var executed = false
            val manager = TermuxPythonPackageManager(
                pythonExecutable = File(root, "python"),
                workingDirectory = root,
                baseEnvironment = emptyMap()
            ) { _, _, _, _ ->
                executed = true
                0
            }

            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                manager.uninstallLegacyUserDistribution(
                    "httpx",
                    root,
                    File(outside, "site-packages").apply { mkdirs() }
                )
            }
            org.junit.Assert.assertFalse(executed)
        } finally {
            root.deleteRecursively()
            outside.deleteRecursively()
        }
    }

    @Test
    fun missingEvaluatorResultFailsClosed() {
        val root = Files.createTempDirectory("droidpy-termux-pip").toFile()
        try {
            val manager = TermuxPythonPackageManager(
                pythonExecutable = File(root, "python"),
                workingDirectory = root,
                baseEnvironment = emptyMap()
            ) { _, _, _, output ->
                output(TermuxPythonPackageManager.REQUIRES_PYTHON_RESULT_PREFIX + """{"3.14.10":true}""")
                0
            }

            assertThrows(IllegalArgumentException::class.java) {
                manager.evaluateRequiresPython(">=3.14", setOf("3.14.10", "3.15.3"))
            }
        } finally {
            root.deleteRecursively()
        }
    }
}
