package org.droidpy.next.runtime

import java.io.File

/** Releases one runtime's shared-package ownership and deletes files only after the last owner. */
internal class PythonSharedPackageUninstaller(
    private val registry: SharedPythonPackageRegistry
) {
    data class Result(
        val releasedPackageCount: Int,
        val deletedDirectories: List<File>,
        val cleanupPending: List<File>
    )

    fun uninstall(packageName: String, environmentId: String): Result {
        OfficialPythonPackageManager.buildUninstallArguments(packageName)
        val normalizedName = packageName.lowercase().replace(Regex("[-_.]+"), "-")
        val ownedPackages = registry.packagesFor(environmentId)
            .filter { it.name == normalizedName }
        val deleted = mutableListOf<File>()
        val pending = mutableListOf<File>()
        var releasedCount = 0

        ownedPackages.forEach { installed ->
            val release = registry.release(
                packageName = installed.name,
                version = installed.version,
                environmentId = environmentId,
                compatibilityKey = installed.compatibilityKey
            )
            if (!release.removedOwner) return@forEach
            releasedCount += 1
            if (!release.safeToDelete) return@forEach

            val directory = release.packageDirectory
                ?: throw IllegalStateException("Released shared package has no directory")
            val removed = runCatching {
                SharedPythonPackageFileAccess.deleteRecursively(directory)
            }.getOrDefault(false)
            if (removed && !directory.exists()) {
                val forgotten = runCatching {
                    registry.forgetDeletedPackage(
                        packageName = installed.name,
                        version = installed.version,
                        compatibilityKey = installed.compatibilityKey
                    )
                }.getOrDefault(false)
                if (forgotten) deleted += directory else pending += directory
            } else {
                pending += directory
            }
        }

        return Result(releasedCount, deleted, pending)
    }
}
