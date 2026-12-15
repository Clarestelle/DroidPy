package org.droidpy.next.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PythonSharedRuntimeOwnerVersionResolverTest {
    @Test
    fun resolvesEveryOfficialOwnerToItsExactInstalledPatchVersions() {
        val requesting = officialId("3.14", "arm64-v8a", "android_arm64-v8a_api24")
        val other = officialId("3.15", "arm64-v8a", "android_arm64-v8a_api24")

        val versions = PythonSharedRuntimeOwnerVersionResolver.resolve(
            ownerEnvironmentIds = setOf(other),
            requestingEnvironmentId = requesting,
            runtimeVersionsByEnvironmentId = mapOf(
                requesting to setOf("3.14.10"),
                other to setOf("3.15.1")
            )
        )

        assertEquals(setOf("3.14.10", "3.15.1"), versions)
    }

    @Test
    fun includesEveryPatchVersionWhenTwoSlotsShareOneEnvironmentIdentity() {
        val requesting = officialId("3.15", "arm64-v8a", "android_arm64-v8a_api24")

        val versions = PythonSharedRuntimeOwnerVersionResolver.resolve(
            ownerEnvironmentIds = emptySet(),
            requestingEnvironmentId = requesting,
            runtimeVersionsByEnvironmentId = mapOf(
                requesting to setOf("3.15.3", "3.15.4")
            )
        )

        assertEquals(setOf("3.15.3", "3.15.4"), versions)
    }

    @Test
    fun resolvesTermuxOwnerUsingItsExactProbedVersion() {
        val termuxOwner = "termux:3.14:cpython-314-aarch64-linux-android:linux-aarch64"
        val official = officialId("3.15", "arm64-v8a", "android_arm64-v8a_api24")

        val versions = PythonSharedRuntimeOwnerVersionResolver.resolve(
            ownerEnvironmentIds = setOf(termuxOwner),
            requestingEnvironmentId = official,
            runtimeVersionsByEnvironmentId = mapOf(
                termuxOwner to setOf("3.14.10"),
                official to setOf("3.15.3")
            )
        )

        assertEquals(setOf("3.14.10", "3.15.3"), versions)
    }

    @Test
    fun unknownOfficialOwnerFailsClosed() {
        val requesting = officialId("3.14", "arm64-v8a", "android_arm64-v8a_api24")
        val uninstalled = officialId("3.13", "arm64-v8a", "android_arm64-v8a_api24")

        val versions = PythonSharedRuntimeOwnerVersionResolver.resolve(
            ownerEnvironmentIds = setOf(uninstalled),
            requestingEnvironmentId = requesting,
            runtimeVersionsByEnvironmentId = mapOf(requesting to setOf("3.14.10"))
        )

        assertNull(versions)
    }

    @Test
    fun ownerVersionThatDoesNotMatchItsEnvironmentIdentityFailsClosed() {
        val requesting = officialId("3.14", "arm64-v8a", "android_arm64-v8a_api24")

        val versions = PythonSharedRuntimeOwnerVersionResolver.resolve(
            ownerEnvironmentIds = emptySet(),
            requestingEnvironmentId = requesting,
            runtimeVersionsByEnvironmentId = mapOf(requesting to setOf("3.15.3"))
        )

        assertNull(versions)
    }

    @Test
    fun emptyRuntimeInventoryFailsClosed() {
        val requesting = officialId("3.14", "arm64-v8a", "android_arm64-v8a_api24")

        val versions = PythonSharedRuntimeOwnerVersionResolver.resolve(
            ownerEnvironmentIds = emptySet(),
            requestingEnvironmentId = requesting,
            runtimeVersionsByEnvironmentId = mapOf(requesting to emptySet())
        )

        assertNull(versions)
    }

    @Test
    fun malformedOrUnsupportedOwnerFailsClosed() {
        val requesting = officialId("3.14", "arm64-v8a", "android_arm64-v8a_api24")
        val validInventory = mapOf(requesting to setOf("3.14.10"))

        val malformed = PythonSharedRuntimeOwnerVersionResolver.resolve(
            ownerEnvironmentIds = setOf("termux:3.14"),
            requestingEnvironmentId = requesting,
            runtimeVersionsByEnvironmentId = validInventory
        )
        val unsupportedProvider = PythonSharedRuntimeOwnerVersionResolver.resolve(
            ownerEnvironmentIds = setOf("chaquopy:3.14:abi:platform"),
            requestingEnvironmentId = requesting,
            runtimeVersionsByEnvironmentId = validInventory
        )

        assertNull(malformed)
        assertNull(unsupportedProvider)
    }

    private fun officialId(version: String, abi: String, platform: String) =
        "official-jni:$version:$abi:$platform"
}
