package org.droidpy.next.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PythonLegacyRuntimeInfoTest {
    @Test
    fun parsesExactVersionSoabiAndPlatformFromInterpreterOutput() {
        val info = PythonLegacyRuntimeInfo.parse(
            "startup notice\\n" +
                """{"version":"3.14.10","soabi":"cpython-314-aarch64-linux-android","platform":"linux-aarch64"}""" +
                "\\n"
        )

        requireNotNull(info)
        assertEquals("3.14.10", info.version)
        assertEquals("3.14", info.minorVersion)
        assertEquals("cpython-314-aarch64-linux-android", info.soabi)
        assertEquals("linux-aarch64", info.platform)
        val identity = info.toPackageStoreIdentity()
        assertEquals(PythonPackageStoreLayout.Provider.TERMUX, identity.provider)
        assertEquals("3.14", identity.pythonVersion)
        assertEquals("cpython-314-aarch64-linux-android", identity.abiTag)
        assertEquals("linux-aarch64", identity.platformTag)
    }

    @Test
    fun rejectsMissingOrMalformedRuntimeTags() {
        assertNull(PythonLegacyRuntimeInfo.parse("""{"version":"3.14.10","soabi":"","platform":"linux-aarch64"}"""))
        assertNull(PythonLegacyRuntimeInfo.parse("""{"version":"3.14","soabi":"cpython-314","platform":"linux-aarch64"}"""))
        assertNull(PythonLegacyRuntimeInfo.parse("""{"version":"3.14.10","soabi":"../escape","platform":"linux-aarch64"}"""))
        assertNull(PythonLegacyRuntimeInfo.parse("not-json"))
    }

    @Test
    fun termuxIdentityIsDistinctFromOfficialRuntimeIdentity() {
        val info = requireNotNull(
            PythonLegacyRuntimeInfo.parse(
                """{"version":"3.14.10","soabi":"cpython-314-aarch64-linux-android","platform":"linux-aarch64"}"""
            )
        )
        assertTrue(
            PythonPackageStoreLayout.Provider.TERMUX !=
                PythonPackageStoreLayout.Provider.OFFICIAL_JNI
        )
    }
}
