package org.droidpy.next.runtime

/**
 * Resolves the exact Python versions represented by durable shared-package owners.
 *
 * Official runtime identities are matched against the complete installed slot inventory.
 * The legacy Termux prefix is a single runtime, so its current probed version may satisfy an
 * owner identity that records only major.minor. Unknown, stale, or malformed owners fail closed.
 */
internal object PythonSharedRuntimeOwnerVersionResolver {
    fun resolve(
        ownerEnvironmentIds: Set<String>,
        requestingEnvironmentId: String,
        officialRuntimeVersions: Map<String, String>,
        legacyTermuxPythonVersion: String?
    ): Set<String>? {
        if (requestingEnvironmentId.isBlank()) return null

        val allOwners = (ownerEnvironmentIds + requestingEnvironmentId).toSortedSet()
        if (allOwners.isEmpty()) return null

        val resolved = sortedSetOf<String>()
        for (environmentId in allOwners) {
            val identity = parseIdentity(environmentId) ?: return null
            val officialVersion = officialRuntimeVersions[environmentId]
            if (officialVersion != null) {
                if (!EXACT_PYTHON_VERSION.matches(officialVersion)) return null
                resolved += officialVersion
                continue
            }

            if (identity.provider != TERMUX_PROVIDER) return null
            val termuxVersion = legacyTermuxPythonVersion ?: return null
            if (!EXACT_PYTHON_VERSION.matches(termuxVersion)) return null
            if (!matchesRecordedVersion(identity.pythonVersion, termuxVersion)) return null
            resolved += termuxVersion
        }
        return resolved.takeIf { it.isNotEmpty() }
    }

    private data class EnvironmentIdentity(
        val provider: String,
        val pythonVersion: String
    )

    private fun parseIdentity(value: String): EnvironmentIdentity? {
        val parts = value.split(':')
        if (parts.size != 4 || parts.any { !IDENTITY_SEGMENT.matches(it) }) return null
        if (!RECORDED_PYTHON_VERSION.matches(parts[1])) return null
        return EnvironmentIdentity(parts[0], parts[1])
    }

    private fun matchesRecordedVersion(recorded: String, actual: String): Boolean {
        if (recorded == actual) return true
        val actualParts = actual.split('.')
        return actualParts.size == 3 && recorded == "${actualParts[0]}.${actualParts[1]}"
    }

    private const val TERMUX_PROVIDER = "termux"
    private val IDENTITY_SEGMENT = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
    private val RECORDED_PYTHON_VERSION = Regex("3\\.\\d+(?:\\.\\d+)?")
    private val EXACT_PYTHON_VERSION = Regex("3\\.\\d+\\.\\d+")
}
