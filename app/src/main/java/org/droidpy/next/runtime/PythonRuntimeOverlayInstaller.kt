package org.droidpy.next.runtime

import java.io.File
import java.nio.file.Files

/**
 * Coordinates runtime-overlay publication with its durable ownership inventory.
 *
 * The promoter validates and publishes files first. If inventory registration fails, only
 * files published by this invocation are rolled back; pre-existing overlay content is untouched.
 */
internal object PythonRuntimeOverlayInstaller {
    fun install(
        stagingDirectory: File,
        plan: PythonStagedDistributionPlanner.DistributionPlan,
        runtimeSitePackages: File
    ): PythonRuntimeOverlayRegistry.InstalledDistribution {
        val promotedFiles = PythonRuntimeOverlayPromoter.promote(
            stagingDirectory = stagingDirectory,
            plan = plan,
            runtimeSitePackages = runtimeSitePackages
        )
        return try {
            PythonRuntimeOverlayRegistry(runtimeSitePackages).registerInstalled(
                plan = plan,
                promotedFiles = promotedFiles
            )
        } catch (error: Exception) {
            promotedFiles.asReversed().forEach { file ->
                runCatching { Files.deleteIfExists(file.toPath()) }
            }
            throw error
        }
    }
}
