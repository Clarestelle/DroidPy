package org.droidpy.next.runtime

import java.io.File

/**
 * Coordinates one shared pure-Python distribution promotion with durable ownership replacement.
 *
 * The promoter creates a complete isolated directory before registry state changes. Ownership is
 * then replaced in one registry write. If that write fails, a newly-created unregistered copy is
 * removed. Old directories are deleted only after the registry confirms that no runtime owns them.
 */
internal class PythonSharedPackageInstaller(
    private val registry: SharedPythonPackageRegistry
) {
    data class InstallResult(
        val installedPackage: SharedPythonPackageRegistry.SharedPackage,
        val releasedPackages: List<SharedPythonPackageRegistry.ReleaseResult>,
        val deletedDirectories: List<File>,
        val cleanupPending: List<File>
    )

    fun install(
        stagingDirectory: File,
        plan: PythonStagedDistributionPlanner.DistributionPlan,
        sharedSitePackages: File,
        environmentId: String,
        compatibilityKey: String,
        additionalOwnerEnvironmentIds: Set<String> = emptySet()
    ): InstallResult {
        require(plan.placement == PythonStagedDistributionPlanner.Placement.SHARED_PURE_PYTHON) {
            "Runtime-overlay distributions cannot be installed in shared storage"
        }
        require(compatibilityKey.matches(Regex("[a-f0-9]{64}"))) {
            "Shared package compatibility key must be a SHA-256 digest"
        }
        require(environmentId.isNotBlank()) { "Python runtime environment identity is required" }

        val existing = registry.find(plan.distribution, plan.version, compatibilityKey)
        val reusedDirectory = existing?.directory
        if (reusedDirectory != null) {
            require(reusedDirectory.isDirectory) {
                "Registered shared package directory is missing"
            }
        }
        val promotedDirectory = reusedDirectory ?: PythonSharedPackagePromoter.promote(
            stagingDirectory = stagingDirectory,
            plan = plan,
            sharedSitePackages = sharedSitePackages,
            compatibilityKey = compatibilityKey
        )

        val replacement = try {
            registry.replaceOwnerPackage(
                packageName = plan.distribution,
                version = plan.version,
                packageDirectory = promotedDirectory,
                environmentId = environmentId,
                compatibilityKey = compatibilityKey,
                additionalOwnerEnvironmentIds = additionalOwnerEnvironmentIds
            )
        } catch (error: Exception) {
            // A failed registry write must not leave an unowned directory created by this call.
            if (reusedDirectory == null) {
                val registered = runCatching {
                    registry.find(plan.distribution, plan.version, compatibilityKey)
                }.getOrNull()
                if (registered?.directory?.canonicalFile != promotedDirectory.canonicalFile) {
                    SharedPythonPackageFileAccess.deleteRecursively(promotedDirectory)
                }
            }
            throw error
        }

        val deleted = mutableListOf<File>()
        val pending = mutableListOf<File>()
        replacement.releasedPackages.filter { it.safeToDelete }.forEach { release ->
            val directory = release.packageDirectory ?: return@forEach
            val removed = !directory.exists() || SharedPythonPackageFileAccess.deleteRecursively(directory)
            if (removed && !directory.exists()) {
                val forgotten = runCatching {
                    registry.forgetDeletedPackage(
                        packageName = plan.distribution,
                        version = releaseVersionForDirectory(plan, directory),
                        compatibilityKey = compatibilityKey
                    )
                }.getOrDefault(false)
                if (forgotten) deleted += directory
                else pending += directory
            } else {
                pending += directory
            }
        }

        return InstallResult(
            installedPackage = replacement.installedPackage,
            releasedPackages = replacement.releasedPackages,
            deletedDirectories = deleted,
            cleanupPending = pending
        )
    }

    /**
     * The registry release result intentionally exposes paths, not mutable records. The isolated
     * store path is <name>/<version>/<compatibility-key>/site-packages; extract and verify the
     * version segment before asking the registry to forget the deleted record.
     */
    private fun releaseVersionForDirectory(
        plan: PythonStagedDistributionPlanner.DistributionPlan,
        directory: File
    ): String {
        val versionDirectory = directory.parentFile?.parentFile
            ?: throw IllegalStateException("Released shared package directory has no version path")
        val nameDirectory = versionDirectory.parentFile
            ?: throw IllegalStateException("Released shared package directory has no package path")
        val expectedName = plan.distribution.lowercase().replace(Regex("[-_.]+"), "-")
        require(nameDirectory.name == expectedName) {
            "Released shared package directory does not match the distribution"
        }
        return versionDirectory.name
    }
}
