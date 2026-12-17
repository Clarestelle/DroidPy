package org.droidpy.next.runtime

import org.junit.Assert.assertEquals
import org.junit.Test

class PythonSharedPackageOwnerEligibilityTest {
    @Test
    fun defersOtherRuntimesWithOverlayCopiesButKeepsRequestingRuntime() {
        val requesting = "official-jni:3.15:arm64:android_api30"
        val overlayOwner = "official-jni:3.14:arm64:android_api30"
        val cleanOwner = "termux:3.14:cpython314:linux_aarch64"
        val unknownOwner = "official-jni:3.13:arm64:android_api30"

        val result = PythonSharedPackageOwnerEligibility.resolve(
            requestingEnvironmentId = requesting,
            compatibleEnvironmentIds = setOf(requesting, overlayOwner, cleanOwner, unknownOwner),
            overlayPackageNamesByEnvironmentId = mapOf(
                requesting to setOf("other-package"),
                overlayOwner to setOf("BeautifulSoup4"),
                cleanOwner to setOf("httpx")
            ),
            packageName = "beautifulsoup4"
        )

        assertEquals(setOf(requesting, cleanOwner), result)
    }

    @Test
    fun normalizesPackageNamesAndAlwaysIncludesRequestingRuntime() {
        val requesting = "termux:3.14:cpython314:linux_aarch64"
        val result = PythonSharedPackageOwnerEligibility.resolve(
            requestingEnvironmentId = requesting,
            compatibleEnvironmentIds = emptySet(),
            overlayPackageNamesByEnvironmentId = emptyMap(),
            packageName = "BeautifulSoup_4"
        )

        assertEquals(setOf(requesting), result)
    }
}
