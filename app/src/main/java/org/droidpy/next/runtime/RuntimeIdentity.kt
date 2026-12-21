package org.droidpy.next.runtime

import android.os.Build
import android.os.Process
import org.json.JSONArray
import org.json.JSONObject

/**
 * Describes the Android process hosting DroidPy and the Python runtime probe.
 *
 * Python ABI details are deliberately marked pending until they are collected
 * from the interpreter itself; Android device API level is not a substitute.
 */
internal data class RuntimeIdentity(
    val pythonVersion: String?,
    val androidApiLevel: Int,
    val supportedAbis: List<String>,
    val processIs64Bit: Boolean,
    val processArch: String?,
    val processAbi: String?,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("schemaVersion", SCHEMA_VERSION)
        .put("runtimeDistribution", "termux")
        .put(
            "python",
            JSONObject()
                .put("implementation", "CPython")
                .put("version", pythonVersion ?: JSONObject.NULL)
                .put("abiStatus", "not_probed")
        )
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

    companion object {
        private const val SCHEMA_VERSION = 1

        fun capture(pythonVersion: String?): RuntimeIdentity {
            val arch = currentProcessArch()
            return RuntimeIdentity(
                pythonVersion = pythonVersion,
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
