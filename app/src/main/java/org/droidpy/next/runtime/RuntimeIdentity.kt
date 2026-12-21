package org.droidpy.next.runtime

import android.os.Build
import android.os.Process
import org.json.JSONArray
import org.json.JSONObject

/**
 * Interpreter facts collected from the running Python process.
 * Tags are populated only by a full diagnostic probe.
 */
internal data class PythonRuntimeProbe(
    val status: String,
    val implementation: String?,
    val version: String?,
    val platform: String?,
    val executable: String?,
    val prefix: String?,
    val basePrefix: String?,
    val soAbi: String?,
    val extSuffix: String?,
    val multiarch: String?,
    val pipVersion: String?,
    val pipStatus: String,
    val tagsStatus: String,
    val supportedTags: List<String>,
    val supportedTagCount: Int?,
) {
    val abiStatus: String
        get() = when {
            !soAbi.isNullOrBlank() && !extSuffix.isNullOrBlank() -> "complete"
            !soAbi.isNullOrBlank() || !extSuffix.isNullOrBlank() -> "partial"
            else -> "unavailable"
        }

    fun toJson(): JSONObject = JSONObject()
        .put("probeStatus", status)
        .put("implementation", implementation ?: JSONObject.NULL)
        .put("version", version ?: JSONObject.NULL)
        .put("platform", platform ?: JSONObject.NULL)
        .put("executable", executable ?: JSONObject.NULL)
        .put("prefix", prefix ?: JSONObject.NULL)
        .put("basePrefix", basePrefix ?: JSONObject.NULL)
        .put("soabi", soAbi ?: JSONObject.NULL)
        .put("extSuffix", extSuffix ?: JSONObject.NULL)
        .put("multiarch", multiarch ?: JSONObject.NULL)
        .put("abiStatus", abiStatus)
        .put("pip", JSONObject()
            .put("status", pipStatus)
            .put("version", pipVersion ?: JSONObject.NULL))
        .put("tags", JSONObject()
            .put("status", tagsStatus)
            .put("count", supportedTagCount ?: JSONObject.NULL)
            .put("supported", JSONArray(supportedTags)))

    companion object {
        fun fromJson(json: JSONObject): PythonRuntimeProbe {
            val tags = json.optJSONArray("supportedTags")
            val supportedTags = buildList {
                if (tags != null) {
                    for (index in 0 until tags.length()) {
                        val tag = tags.optString(index).trim()
                        if (tag.isNotEmpty()) add(tag)
                    }
                }
            }
            val count = if (json.has("supportedTagCount") && !json.isNull("supportedTagCount")) {
                json.optInt("supportedTagCount").takeIf { it >= 0 }
            } else {
                null
            }
            return PythonRuntimeProbe(
                status = json.optString("status", "partial"),
                implementation = json.optNullableString("implementation"),
                version = json.optNullableString("version"),
                platform = json.optNullableString("platform"),
                executable = json.optNullableString("executable"),
                prefix = json.optNullableString("prefix"),
                basePrefix = json.optNullableString("basePrefix"),
                soAbi = json.optNullableString("soabi"),
                extSuffix = json.optNullableString("extSuffix"),
                multiarch = json.optNullableString("multiarch"),
                pipVersion = json.optNullableString("pipVersion"),
                pipStatus = json.optString("pipStatus", "unknown"),
                tagsStatus = json.optString("tagsStatus", "not_requested"),
                supportedTags = supportedTags,
                supportedTagCount = count,
            )
        }

        private fun JSONObject.optNullableString(name: String): String? =
            if (!has(name) || isNull(name)) null else optString(name).takeIf { it.isNotBlank() }
    }
}

/**
 * Describes the Android process hosting DroidPy and the Python runtime.
 * Android API level and Python's Android platform baseline remain separate.
 */
internal data class RuntimeIdentity(
    val pythonProbe: PythonRuntimeProbe?,
    val androidApiLevel: Int,
    val supportedAbis: List<String>,
    val processIs64Bit: Boolean,
    val processArch: String?,
    val processAbi: String?,
) {
    fun toJson(): JSONObject {
        val python = pythonProbe?.toJson() ?: JSONObject()
            .put("probeStatus", "not_probed")
            .put("implementation", JSONObject.NULL)
            .put("version", JSONObject.NULL)
            .put("platform", JSONObject.NULL)
            .put("executable", JSONObject.NULL)
            .put("prefix", JSONObject.NULL)
            .put("basePrefix", JSONObject.NULL)
            .put("soabi", JSONObject.NULL)
            .put("extSuffix", JSONObject.NULL)
            .put("multiarch", JSONObject.NULL)
            .put("abiStatus", "not_probed")
            .put("pip", JSONObject().put("status", "not_probed").put("version", JSONObject.NULL))
            .put("tags", JSONObject().put("status", "not_requested").put("count", JSONObject.NULL).put("supported", JSONArray()))
        return JSONObject()
            .put("schemaVersion", SCHEMA_VERSION)
            .put("runtimeDistribution", "termux")
            .put("python", python)
            .put(
                "android",
                JSONObject()
                    .put("apiLevel", androidApiLevel)
                    .put("supportedAbis", JSONArray(supportedAbis))
                    .put("processIs64Bit", processIs64Bit)
                    .put("processArch", processArch ?: JSONObject.NULL)
                    .put("processAbi", processAbi ?: JSONObject.NULL)
            )
            .put("native", JSONObject().put("linker", "bionic"))
    }

    companion object {
        private const val SCHEMA_VERSION = 1

        fun capture(pythonProbe: PythonRuntimeProbe?): RuntimeIdentity {
            val arch = currentProcessArch()
            return RuntimeIdentity(
                pythonProbe = pythonProbe,
                androidApiLevel = Build.VERSION.SDK_INT,
                supportedAbis = Build.SUPPORTED_ABIS.toList(),
                processIs64Bit = Process.is64Bit(),
                processArch = arch,
                processAbi = processAbiFromArch(arch),
            )
        }

        internal fun currentProcessArch(): String? =
            System.getProperty("os.arch")?.trim()?.takeIf { it.isNotEmpty() }

        internal fun processAbiFromArch(arch: String?): String? =
            when (arch?.lowercase()) {
                "aarch64", "arm64" -> "arm64-v8a"
                "arm", "armv7l", "armv8l" -> "armeabi-v7a"
                "x86_64", "amd64" -> "x86_64"
                "x86", "i686" -> "x86"
                else -> null
            }
    }
}
