package org.droidpy.next.runtime

import java.io.File
import java.nio.file.Files

/**
 * Publishes one pip install/upgrade only after the complete pip target has been inspected.
 *
 * Shared placement is enabled only when the coordinator supplies a complete runtime-owner
 * version inventory and a PEP 440 evaluator. Missing or unresolved owner context fails closed
 * to the requesting runtime overlay.
 */
internal class OfficialPythonPackageTransaction(
    private val runtimeSitePackages: File,
    private val stagingRoot: File,
    private val installToStaging: (
        packageName: String,
        stagingDirectory: File,
        upgrade: Boolean,
        trustedHost: Boolean,
        preferBinary: Boolean,
        onOutput: (String) -> Unit
    ) -> Int,
    private val discover: (File) -> List<PythonStagedDistributionPlanner.StagedDistribution>,
    private val runtimePythonVersions: Set<String> = emptySet(),
    private val evaluateRequiresPython: ((specifier: String, versions: Set<String>) -> Map<String, Boolean>)? = null,
    private val existingSharedPaths: ((replacingPackageNames: Set<String>) -> Set<String>)? = null,
    private val sharedOwnerPackageNames: (() -> Set<String>)? = null,
    private val publishShared: ((
        stagingDirectory: File,
        plan: PythonStagedDistributionPlanner.DistributionPlan
    ) -> Unit)? = null,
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
        onOutput: (String) -> Unit,
        preferBinary: Boolean = false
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
                preferBinary,
                onOutput
            )
            if (pipExitCode != 0) {
                return Result(pipExitCode, emptyList(), "pip staging failed (exit=$pipExitCode)")
            }

            val discovered = discover(stage)
            require(discovered.isNotEmpty()) {
                "pip completed without producing any installed distribution metadata"
            }

            val replacingPackageNames = discovered.map { normalizeName(it.inspection.distribution) }.toSet()
            val installedSharedPaths = existingSharedPaths?.invoke(replacingPackageNames).orEmpty()
            val sharedPublishingAvailable =
                runtimePythonVersions.isNotEmpty() &&
                    evaluateRequiresPython != null &&
                    publishShared != null
            val plans = if (sharedPublishingAvailable) {
                PythonStagedDistributionPlanner.planWithRequiresPythonEvaluator(
                    stagingDirectory = stage,
                    distributions = discovered,
                    existingSharedPaths = installedSharedPaths,
                    runtimePythonVersions = runtimePythonVersions,
                    evaluateRequiresPython = requireNotNull(evaluateRequiresPython)
                )
            } else {
                // Missing owner inventory, evaluator, or shared publisher must fail closed,
                // including distributions without an explicit Requires-Python field.
                PythonStagedDistributionPlanner.plan(
                    stagingDirectory = stage,
                    distributions = discovered,
                    existingSharedPaths = installedSharedPaths,
                    runtimePythonVersions = emptySet()
                ).map { plan ->
                    if (plan.placement == PythonStagedDistributionPlanner.Placement.SHARED_PURE_PYTHON) {
                        plan.copy(
                            placement = PythonStagedDistributionPlanner.Placement.RUNTIME_OVERLAY,
                            reason = "Complete shared runtime inventory or publisher is unavailable",
                            files = plan.files + plan.runtimeSpecificFiles,
                            runtimeSpecificFiles = emptyList()
                        )
                    } else plan
                }
            }
            require(plans.isNotEmpty()) { "No installable distributions were discovered" }

            val registry = PythonRuntimeOverlayRegistry(runtimeSitePackages)
            val sharedOwnedNames = sharedOwnerPackageNames?.invoke()
                .orEmpty()
                .map(::normalizeName)
                .toSet()
            val overlayRegisteredNames = registry.installedDistributions()
                .map { normalizeName(it.name) }
                .toSet()
            val blockingRegisteredNames = overlayRegisteredNames - sharedOwnedNames

            plans.forEach { originalPlan ->
                // Keep an existing overlay package in that overlay. Moving it to shared storage
                // before safely releasing its old RECORD-owned files could shadow the new copy.
                val plan = if (
                    originalPlan.placement == PythonStagedDistributionPlanner.Placement.SHARED_PURE_PYTHON &&
                    normalizeName(originalPlan.distribution) in blockingRegisteredNames
                ) {
                    originalPlan.copy(
                        placement = PythonStagedDistributionPlanner.Placement.RUNTIME_OVERLAY,
                        reason = "Existing runtime overlay retained to prevent stale import shadowing",
                        files = originalPlan.files + originalPlan.runtimeSpecificFiles,
                        runtimeSpecificFiles = emptyList()
                    )
                } else originalPlan

                if (
                    plan.placement == PythonStagedDistributionPlanner.Placement.SHARED_PURE_PYTHON &&
                    publishShared != null
                ) {
                    publishShared.invoke(stage, plan)
                } else {
                    publish(
                        stage,
                        plan,
                        normalizeName(plan.distribution) in overlayRegisteredNames
                    )
                }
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

    /**
     * Upgrades packages one at a time through the same isolated staging and ownership checks
     * used by single-package upgrades. A failure stops the batch and reports prior publications.
     */
    fun upgradeAll(
        packageNames: List<String>,
        trustedHost: Boolean,
        onOutput: (String) -> Unit
    ): Result {
        val protectedPackages = setOf("pip", "setuptools", "wheel")
        val targets = packageNames
            .map(String::trim)
            .filter(String::isNotEmpty)
            .filterNot { normalizeName(it) in protectedPackages }
            .distinctBy(::normalizeName)
        val published = mutableListOf<String>()

        targets.forEach { packageName ->
            val result = install(
                packageName = packageName,
                upgrade = true,
                trustedHost = trustedHost,
                onOutput = onOutput,
                preferBinary = false
            )
            published += result.installedDistributions
            if (result.exitCode != 0) {
                val detail = result.failure ?: "pip upgrade failed (exit=${result.exitCode})"
                return Result(
                    exitCode = result.exitCode,
                    installedDistributions = published.toList(),
                    failure = "Batch upgrade stopped at $packageName after ${published.size} distribution(s): $detail"
                )
            }
        }
        return Result(0, published.toList())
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
