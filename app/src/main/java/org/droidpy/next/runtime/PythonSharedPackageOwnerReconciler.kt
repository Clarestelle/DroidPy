package org.droidpy.next.runtime

import java.io.File

/**
 * Removes ownership left behind by Python runtimes that are no longer installed.
 *
 * Runtime inventory is authoritative only for providers that were successfully probed.
 * Callers can preserve an entire provider while its live identity is temporarily unavailable.
 */
internal class PythonSharedPackageOwnerReconciler(
    private val registry: SharedPythonPackageRegistry
) {
    data class Result(
        val prunedOwnerIds: Set<String>,
        val releasedPackageCount: Int,
        val deletedDirectories: List<File>,
        val cleanupPending: List<File>,
        val failures: List<String>
    )

    fun reconcile(
        validEnvironmentIds: Set<String>,
        preserveProviders: Set<String> = emptySet()
    ): Result {
        val staleOwners = registry.ownerEnvironmentIds()
            .filter { owner ->
                owner !in validEnvironmentIds && owner.substringBefore(':') !in preserveProviders
            }
            .toSortedSet()
        val uninstaller = PythonSharedPackageUninstaller(registry)
        var releasedCount = 0
        val deleted = mutableListOf<File>()
        val pending = mutableListOf<File>()
        val failures = mutableListOf<String>()

        staleOwners.forEach { owner ->
            try {
                val packageNames = registry.packagesFor(owner).map { it.name }.distinct()
                packageNames.forEach { packageName ->
                    val result = uninstaller.uninstall(packageName, owner)
                    releasedCount += result.releasedPackageCount
                    deleted += result.deletedDirectories
                    pending += result.cleanupPending
                }
            } catch (error: Exception) {
                // Keep unresolved ownership intact. The caller's compatibility resolver will
                // fail closed rather than publishing packages to an unverified runtime.
                failures += "${owner.substringBefore(':')}:${error.javaClass.simpleName}"
            }
        }

        return Result(
            prunedOwnerIds = staleOwners,
            releasedPackageCount = releasedCount,
            deletedDirectories = deleted.distinct(),
            cleanupPending = pending.distinct(),
            failures = failures
        )
    }
}
