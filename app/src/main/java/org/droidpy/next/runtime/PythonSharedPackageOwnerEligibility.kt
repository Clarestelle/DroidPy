package org.droidpy.next.runtime

/** Selects compatible owners that will not have an older runtime-overlay copy shadow the shared copy. */
internal object PythonSharedPackageOwnerEligibility {
    fun resolve(
        requestingEnvironmentId: String,
        compatibleEnvironmentIds: Set<String>,
        overlayPackageNamesByEnvironmentId: Map<String, Set<String>>,
        packageName: String
    ): Set<String> {
        require(requestingEnvironmentId.isNotBlank()) {
            "Requesting Python runtime identity is required"
        }
        val normalizedName = normalizeName(packageName)
        return (compatibleEnvironmentIds + requestingEnvironmentId)
            .filter { environmentId ->
                environmentId == requestingEnvironmentId ||
                    (
                        environmentId in overlayPackageNamesByEnvironmentId &&
                            overlayPackageNamesByEnvironmentId[environmentId]
                                .orEmpty()
                                .none { normalizeName(it) == normalizedName }
                    )
            }
            .toSortedSet()
    }

    private fun normalizeName(value: String): String =
        value.lowercase().replace(Regex("[-_.]+"), "-")
}
