package org.droidpy.next.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PythonSharedRuntimeOwnerVersionResolverTest {
    @Test
    fun resolvesEveryOfficialOwnerToItsExactInstalledPatchVersion() {
        val requesting = officialId("3.14", "arm64-v8a", "android_arm64-v8a_api24")
        val other = officialId("3.15", "arm64-v8a", "android_arm64-v8a_api24")

        val versions = PythonSharedRuntimeOwnerVersionResolver.resolve(
            ownerEnvironmentIds = setOf(other),
            requestingEnvironmentId = requesting,
            officialRuntimeVersions = mapOf(
                requesting to "3.14.10",
                other to "3.15.1"
            ),
            legacyTermuxPythonVersion = null
        )

        assertEquals(setOf("3.14.10", "3.15.1"), versions)
    }

    @Test
    fun resolvesTermuxMajorMinorOwnerUsingTheCurrentExactProbe() {
        val termuxOwner = "termux:3.14:cpython-314:android_aarch64"

        val versions = PythonSharedRuntimeOwnerVersionResolver.resolve(
            ownerEnvironmentIds = setOf(termuxOwner),
            requestingEnvironmentId = officialId("3.14", "arm64-v8a", "android_arm64-v8a_api24"),
            officialRuntimeVersions = mapOf(
                officialId("3.14", "arm64-v8a", "android_arm64-v8a_api24") to "3.14.10"
            ),
            legacyTermuxPythonVersion = "3.14.12"
        )

        assertEquals(setOf("3.14.10", "3.14.12"), versions)
    }

    @Test
    fun unknownOfficialOwnerFailsClosed() {
        val requesting = officialId("3.14", "arm64-v8a", "android_arm64-v8a_api24")
        val uninstalled = officialId("3.13", "arm64-v8a", "android_arm64-v8a_api24")

        val versions = PythonSharedRuntimeOwnerVersionResolver.resolve(
            ownerEnvironmentIds = setOf(uninstalled),
            requestingEnvironmentId = requesting,
            officialRuntimeVersions = mapOf(requesting to "3.14.10"),
            legacyTermuxPythonVersion = null
        )

        assertNull(versions)
    }

    @Test
    fun termuxVersionMismatchFailsClosed() {
        val requesting = officialId("3.14", "arm64-v8a", "android_arm64-v8a_api24")

        val versions = PythonSharedRuntimeOwnerVersionResolver.resolve(
            ownerEnvironmentIds = setOf("termux:3.13:cpython-313:android_aarch64"),
            requestingEnvironmentId = requesting,
            officialRuntimeVersions = mapOf(requesting to "3.14.10"),
            legacyTermuxPythonVersion = "3.14.12"
        )

        assertNull(versions)
    }

    @Test
    fun malformedOrUnsupportedOwnerFailsClosed() {
        val requesting = officialId("3.14", "arm64-v8a", "android_arm64-v8a_api24")

        val malformed = PythonSharedRuntimeOwnerVersionResolver.resolve(
            ownerEnvironmentIds = setOf("termux:3.14"),
            requestingEnvironmentId = requesting,
            officialRuntimeVersions = mapOf(requesting to "3.14.10"),
            legacyTermuxPythonVersion = "3.14.12"
        )
        val unsupportedProvider = PythonSharedRuntimeOwnerVersionResolver.resolve(
            ownerEnvironmentIds = setOf("chaquopy:3.14:abi:platform"),
            requestingEnvironmentId = requesting,
            officialRuntimeVersions = mapOf(requesting to "3.14.10"),
            legacyTermuxPythonVersion = "3.14.12"
        )

        assertNull(malformed)
        assertNull(unsupportedProvider)
    }

    private fun officialId(version: String, abi: String, platform: String) =
        "official-jni:$version:$abi:$platform"
}
