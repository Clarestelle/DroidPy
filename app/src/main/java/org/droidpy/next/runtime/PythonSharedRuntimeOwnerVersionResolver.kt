package org.droidpy.next.runtime

/**
 * Resolves every exact Python version represented by durable shared-package owners.
 *
 * Environment IDs intentionally describe provider, minor version, ABI, and platform rather
 * than a patch-specific slot. Multiple installed slots can therefore map to one owner ID.
 * Missing, stale, malformed, or unsupported owner identities fail closed.
 */
internal object PythonSharedRuntimeOwnerVersionResolver {
    fun resolve(
        ownerEnvironmentIds: Set<String>,
        requestingEnvironmentId: String,
        runtimeVersionsByEnvironmentId: Map<String, Set<String>>
    ): Set<String>? {
        if (requestingEnvironmentId.isBlank()) return null

        val allOwners = (ownerEnvironmentIds + requestingEnvironmentId).toSortedSet()
        if (allOwners.isEmpty()) return null

        val resolved = sortedSetOf<String>()
        for (environmentId in allOwners) {
            val identity = parseIdentity(environmentId) ?: return null
            if (identity.provider !in SUPPORTED_PROVIDERS) return null

            val versions = runtimeVersionsByEnvironmentId[environmentId]
                ?.takeIf { it.isNotEmpty() }
                ?: return null

            for (version in versions) {
                if (!EXACT_PYTHON_VERSION.matches(version)) return null
                if (!matchesRecordedVersion(identity.pythonVersion, version)) return null
                resolved += version
            }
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

    private val SUPPORTED_PROVIDERS = setOf("official-jni", "termux")
    private val IDENTITY_SEGMENT = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
    private val RECORDED_PYTHON_VERSION = Regex("3\\.\\d+(?:\\.\\d+)?")
    private val EXACT_PYTHON_VERSION = Regex("3\\.\\d+\\.\\d+")
}
