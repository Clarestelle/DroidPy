package org.droidpy.next.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeIdentityTest {
    @Test
    fun mapsKnownProcessArchitecturesWithoutInventingUnknownAbi() {
        assertEquals("arm64-v8a", RuntimeIdentity.processAbiFromArch("aarch64"))
        assertEquals("arm64-v8a", RuntimeIdentity.processAbiFromArch("arm64"))
        assertEquals("armeabi-v7a", RuntimeIdentity.processAbiFromArch("armv7l"))
        assertEquals("x86_64", RuntimeIdentity.processAbiFromArch("x86_64"))
        assertEquals("x86", RuntimeIdentity.processAbiFromArch("i686"))
        assertNull(RuntimeIdentity.processAbiFromArch(null))
        assertNull(RuntimeIdentity.processAbiFromArch("mystery"))
    }

    @Test
    fun serializesAndroidApiSeparatelyFromUnprobedPythonAbi() {
        val identity = RuntimeIdentity(
            pythonVersion = "3.14.10",
            androidApiLevel = 35,
            supportedAbis = listOf("arm64-v8a"),
            processIs64Bit = true,
            processArch = "aarch64",
            processAbi = "arm64-v8a",
        )

        val json = identity.toJson()
        assertEquals(35, json.getJSONObject("android").getInt("apiLevel"))
        assertEquals("3.14.10", json.getJSONObject("python").getString("version"))
        assertEquals("not_probed", json.getJSONObject("python").getString("abiStatus"))
        assertEquals("arm64-v8a", json.getJSONObject("android").getString("processAbi"))
        assertTrue(json.getJSONObject("android").getBoolean("processIs64Bit"))
    }
}
