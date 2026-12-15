package org.droidpy.next.runtime

import org.json.JSONObject

/**
 * Exact runtime facts probed from the legacy Termux interpreter.
 *
 * SOABI and sysconfig platform are captured from the running Python process;
 * they are never guessed from the Android ABI or Python version alone.
 */
internal data class PythonLegacyRuntimeInfo(
    val version: String,
    val soabi: String,
    val platform: String
) {
    val minorVersion: String
        get() = version.substringBeforeLast('.')

    fun toPackageStoreIdentity() = PythonPackageStoreLayout.RuntimeIdentity(
        provider = PythonPackageStoreLayout.Provider.TERMUX,
        pythonVersion = minorVersion,
        abiTag = soabi,
        platformTag = platform
    )

    companion object {
        private val VERSION = Regex("3\\.\\d+\\.\\d+")
        private val TAG = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")

        fun parse(output: String): PythonLegacyRuntimeInfo? {
            val payload = output.lineSequence()
                .map(String::trim)
                .lastOrNull { it.startsWith("{") && it.endsWith("}") }
                ?: return null
            return runCatching {
                val json = JSONObject(payload)
                val version = json.optString("version")
                val soabi = json.optString("soabi")
                val platform = json.optString("platform")
                if (VERSION.matches(version) &&
                    TAG.matches(soabi) &&
                    TAG.matches(platform)
                ) {
                    PythonLegacyRuntimeInfo(version, soabi, platform)
                } else {
                    null
                }
            }.getOrNull()
        }
    }
}
