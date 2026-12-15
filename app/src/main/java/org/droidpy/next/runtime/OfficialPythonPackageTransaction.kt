package org.droidpy.next.runtime

import java.io.File
import java.nio.file.Files

/**
 * Publishes one pip install/upgrade only after the complete pip target has been inspected.
 *
 * Shared placement is intentionally disabled here: until the coordinator can enumerate every
 * installed runtime owner's exact Python version, every staged distribution is routed to the
 * requesting runtime overlay. This is conservative but prevents an incomplete owner check from
 * creating an unsafe shared package.
 */
internal class OfficialPythonPackageTransaction(
    private val runtimeSitePackages: File,
    private val stagingRoot: File,
    private val installToStaging: (
        packageName: String,
        stagingDirectory: File,
        upgrade: Boolean,
        trustedHost: Boolean,
        onOutput: (String) -> Unit
    ) -> Int,
    private val discover: (File) -> List<PythonStagedDistributionPlanner.StagedDistribution>,
    private val publish: (
        stagingDirectory: File,
        plan: PythonStagedDistributionPlanner.DistributionPlan,
        replacingRegisteredPackage: Boolean
    ) -> Unit = { staging, plan, replacing ->
        if (replacing) {
            PythonRuntimeOverlayInstaller.upgrade(staging, plan, runtimeSitePackages)
        } else {
            PythonRuntimeOverlayInstaller.install(staging, plan, runtimeSitePackages)
        }
    }
) {
    data class Result(
        val exitCode: Int,
        val installedDistributions: List<String>,
        val failure: String? = null
    )

    fun install(
        packageName: String,
        upgrade: Boolean,
        trustedHost: Boolean,
        onOutput: (String) -> Unit
    ): Result {
        var staging: File? = null
        val published = mutableListOf<String>()
        try {
            val stage = createStagingDirectory()
            staging = stage
            val pipExitCode = installToStaging(
                packageName,
                stage,
                upgrade,
                trustedHost,
                onOutput
            )
            if (pipExitCode != 0) {
                return Result(pipExitCode, emptyList(), "pip staging failed (exit=$pipExitCode)")
            }

            val discovered = discover(stage)
            require(discovered.isNotEmpty()) {
                "pip completed without producing any installed distribution metadata"
            }

            // An empty runtime set deliberately makes every shared candidate fail closed.
            val plans = PythonStagedDistributionPlanner.plan(
                stagingDirectory = stage,
                distributions = discovered,
                runtimePythonVersions = emptySet()
            )
            require(plans.isNotEmpty()) { "No installable distributions were discovered" }

            val registry = PythonRuntimeOverlayRegistry(runtimeSitePackages)
            val registeredNames = registry.installedDistributions()
                .map { normalizeName(it.name) }
                .toSet()

            plans.forEach { plan ->
                publish(
                    stage,
                    plan,
                    replacingRegisteredPackage = normalizeName(plan.distribution) in registeredNames
                )
                published += "${plan.distribution}==${plan.version}"
            }
            return Result(0, published.toList())
        } catch (error: Exception) {
            val detail = error.message ?: error.javaClass.simpleName
            val failure = if (published.isEmpty()) {
                detail
            } else {
                "Stopped after publishing ${published.size} distribution(s): ${published.joinToString()}. $detail"
            }
            return Result(1, published.toList(), failure)
        } finally {
            staging?.deleteRecursively()
        }
    }

    private fun createStagingDirectory(): File {
        require(!Files.isSymbolicLink(stagingRoot.toPath())) {
            "Python package staging root cannot be a symbolic link"
        }
        require(stagingRoot.isDirectory || stagingRoot.mkdirs()) {
            "Python package staging root is unavailable"
        }
        val stagingParent = stagingRoot.canonicalFile
        val overlay = runtimeSitePackages.canonicalFile
        require(stagingParent.toPath() != overlay.toPath() &&
            !stagingParent.toPath().startsWith(overlay.toPath()) &&
            !overlay.toPath().startsWith(stagingParent.toPath())
        ) { "Python package staging root must be isolated from the runtime overlay" }
        return Files.createTempDirectory(stagingParent.toPath(), "droidpy-pip-stage-").toFile()
    }

    private fun normalizeName(value: String): String =
        value.lowercase().replace(Regex("[-_.]+"), "-")
}
