package org.droidpy.next.runtime

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun serializesAndroidApiSeparatelyFromPythonPlatformBaseline() {
        val probe = PythonRuntimeProbe.fromJson(JSONObject()
            .put("status", "complete")
            .put("implementation", "CPython")
            .put("version", "3.14.10")
            .put("platform", "android-24-arm64_v8a")
            .put("soabi", "cpython-314-aarch64-linux-android")
            .put("extSuffix", ".cpython-314-aarch64-linux-android.so")
            .put("pipStatus", "available")
            .put("pipVersion", "26.3.1")
            .put("tagsStatus", "not_requested"))
        val identity = RuntimeIdentity(
            pythonProbe = probe,
            androidApiLevel = 30,
            supportedAbis = listOf("arm64-v8a"),
            processIs64Bit = true,
            processArch = "aarch64",
            processAbi = "arm64-v8a",
        )

        val json = identity.toJson()
        val python = json.getJSONObject("python")
        assertEquals(30, json.getJSONObject("android").getInt("apiLevel"))
        assertEquals("android-24-arm64_v8a", python.getString("platform"))
        assertEquals("complete", python.getString("abiStatus"))
        assertEquals("26.3.1", python.getJSONObject("pip").getString("version"))
        assertEquals("not_requested", python.getJSONObject("tags").getString("status"))
        assertEquals("arm64-v8a", json.getJSONObject("android").getString("processAbi"))
    }

    @Test
    fun preservesMissingPipAndUnavailableTagsWithoutInventingValues() {
        val probe = PythonRuntimeProbe.fromJson(JSONObject()
            .put("status", "partial")
            .put("version", "3.14.10")
            .put("pipStatus", "missing")
            .put("tagsStatus", "unavailable")
            .put("supportedTagCount", JSONObject.NULL))
        assertEquals("partial", probe.status)
        assertEquals("missing", probe.pipStatus)
        assertEquals("unavailable", probe.tagsStatus)
        assertNull(probe.pipVersion)
        assertNull(probe.supportedTagCount)
        assertEquals("unavailable", probe.abiStatus)
    }

    @Test
    fun parsesCompleteTagsWithoutTruncatingAndIgnoresUnknownFields() {
        val tagValues = listOf(
            "cp314-cp314t-android_24_arm64_v8a",
            "cp314-abi3-android_24_arm64_v8a",
            "py3-none-any"
        )
        val json = JSONObject()
            .put("status", "complete")
            .put("pipStatus", "available")
            .put("tagsStatus", "available")
            .put("supportedTagCount", tagValues.size)
            .put("supportedTags", org.json.JSONArray(tagValues))
            .put("futureField", "ignored")
        val probe = PythonRuntimeProbe.fromJson(json)
        assertEquals(tagValues, probe.supportedTags)
        assertEquals(3, probe.supportedTagCount)
        assertTrue(probe.toJson().getJSONObject("tags").getJSONArray("supported").length() == 3)
        assertFalse(probe.supportedTags.any { it.isBlank() })
    }

    @Test
    fun identityWithoutProbeKeepsExplicitNotProbedState() {
        val identity = RuntimeIdentity(
            pythonProbe = null,
            androidApiLevel = 35,
            supportedAbis = listOf("arm64-v8a"),
            processIs64Bit = true,
            processArch = "aarch64",
            processAbi = "arm64-v8a",
        )
        val python = identity.toJson().getJSONObject("python")
        assertEquals("not_probed", python.getString("abiStatus"))
        assertEquals(JSONObject.NULL, python.get("version"))
        assertEquals("not_requested", python.getJSONObject("tags").getString("status"))
    }
}
