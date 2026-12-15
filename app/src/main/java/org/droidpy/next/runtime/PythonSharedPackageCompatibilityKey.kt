package org.droidpy.next.runtime

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Produces the storage compatibility key for a shared pure-Python distribution.
 *
 * The key describes the acceptance policy, not a package's contents. Package bytes are
 * independently verified against the installed distribution's RECORD before promotion.
 * Bump POLICY_VERSION whenever the set of runtimes or files eligible for sharing changes.
 */
internal object PythonSharedPackageCompatibilityKey {
    const val POLICY_VERSION = 1

    private const val POLICY_DESCRIPTOR = """
        droidpy-shared-python-distribution
        policy-version=1
        wheel-tags=py3-none-any,py2-none-any
        abi=none
        platform=any
        root-is-purelib=true
        requires-python=all-current-runtime-owners
        files=record-sha256-verified
        runtime-specific-files=denied
    """

    fun universalPurePython(): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(POLICY_DESCRIPTOR.trimIndent().toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString(separator = "") { byte ->
            "%02x".format(byte.toInt() and 0xff)
        }
    }
}
