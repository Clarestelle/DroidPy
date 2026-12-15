package org.droidpy.next.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PythonSharedPackageCompatibilityKeyTest {
    @Test
    fun universalPurePythonKeyIsStableSha256() {
        val first = PythonSharedPackageCompatibilityKey.universalPurePython()
        val second = PythonSharedPackageCompatibilityKey.universalPurePython()

        assertEquals(first, second)
        assertEquals(64, first.length)
        assertTrue(first.matches(Regex("[a-f0-9]{64}")))
    }

    @Test
    fun policyVersionIsExplicitAndPositive() {
        assertTrue(PythonSharedPackageCompatibilityKey.POLICY_VERSION > 0)
    }
}
