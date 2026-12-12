package org.droidpy.next.runtime

import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/** Runs the staged official interpreter to obtain its real version, machine and SOABI. */
class OfficialPythonRuntimeProbe(private val timeoutSeconds: Long = 20L) {
    data class Result(val executable: File, val version: String, val machine: String, val soabi: String)

    init { require(timeoutSeconds in 1..60) { "Probe timeout is outside the permitted range" } }

    fun probe(runtimePrefix: File, expectedVersion: String): Result {
        val prefix = runtimePrefix.canonicalFile
        require(prefix.isDirectory && !Files.isSymbolicLink(runtimePrefix.toPath())) {
            "Official Python staging prefix is missing or unsafe"
        }
        require(expectedVersion.matches(Regex("^3\\.(14|15)\\.\\d+$"))) {
            "Unsupported official CPython version: " + expectedVersion
        }
        val executable = File(prefix, "bin/python3")
        require(executable.isFile && executable.canExecute()) {
            "Official Python interpreter is missing or not executable"
        }
        val resolved = executable.canonicalFile
        require(resolved.toPath().startsWith(prefix.toPath()) && !Files.isSymbolicLink(resolved.toPath())) {
            "Official Python interpreter resolves outside its runtime prefix"
        }

        val script = """
            import json, platform, sys, sysconfig
            print(json.dumps({
                "version": ".".join(str(part) for part in sys.version_info[:3]),
                "machine": platform.machine().lower(),
                "soabi": sysconfig.get_config_var("SOABI") or ""
            }, separators=(",", ":")))
        """.trimIndent()
        val process = ProcessBuilder(executable.absolutePath, "-c", script)
            .directory(prefix).redirectErrorStream(true).apply {
                val env = environment()
                env["PYTHONHOME"] = prefix.absolutePath
                env["PYTHONNOUSERSITE"] = "1"
                env["PYTHONDONTWRITEBYTECODE"] = "1"
                env["PYTHONPATH"] = ""
                env["LD_LIBRARY_PATH"] = File(prefix, "lib").absolutePath
                env["PATH"] = listOf(File(prefix, "bin").absolutePath, env["PATH"].orEmpty())
                    .filter { it.isNotBlank() }.joinToString(File.pathSeparator)
            }.start()

        if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            process.waitFor(2, TimeUnit.SECONDS)
            throw IOException("Official Python runtime probe timed out")
        }
        val output = process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        if (process.exitValue() != 0) {
            throw IOException("Official Python runtime probe failed with exit " +
                process.exitValue() + ": " + output.take(4000))
        }
        val payload = output.lineSequence().lastOrNull { it.trim().startsWith("{") }
            ?: throw IOException("Official Python runtime probe returned no JSON metadata")
        val metadata = try { JSONObject(payload) } catch (error: Exception) {
            throw IOException("Official Python runtime probe returned invalid metadata", error)
        }
        val version = metadata.optString("version")
        val machine = metadata.optString("machine").lowercase()
        val soabi = metadata.optString("soabi")
        if (version != expectedVersion) {
            throw IOException("Official Python version mismatch: expected " + expectedVersion + ", got " + version)
        }
        if (machine != "aarch64") throw IOException("Official Python interpreter is not Android ARM64: " + machine)
        if (!soabi.matches(Regex("^cpython-\\d{3,}-aarch64-linux-android$"))) {
            throw IOException("Official Python interpreter returned an unsupported Android SOABI: " + soabi)
        }
        return Result(resolved, version, machine, soabi)
    }
}
