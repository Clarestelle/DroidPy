package org.droidpy.next.runtime

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Compatibility adapter for the existing loopback bridge.
 *
 * This is the sole owner of the bridge HTTP protocol for the first migration
 * stage. The bridge routes and payload formats intentionally remain unchanged.
 */
class BridgeRuntimeGateway(
    private val endpointProvider: () -> String,
    private val token: String
) : RuntimeGateway {
    override suspend fun post(path: String) = withContext(Dispatchers.IO) {
        val connection = openConnection(path, "POST", 12000).apply {
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            doOutput = true
        }
        try {
            connection.outputStream.use {
                it.write(JSONObject().toString().toByteArray(Charsets.UTF_8))
            }
            val code = connection.responseCode
            if (code !in 200..299) {
                val detail = connection.errorStream?.bufferedReader(Charsets.UTF_8)
                    ?.use { it.readText() }.orEmpty()
                error("Bridge HTTP $code: $detail")
            }
        } finally {
            connection.disconnect()
        }
    }

    // Startup and Run preflight need readiness only; package inventories are
    // fetched separately by Package Manager and backup-status workflows.
    override suspend fun pythonHealth(): JSONObject = getJson(
        "/health?quick=1", 12000, "Python 環境檢查失敗"
    )

    override suspend fun packageBackupStatus(): JSONObject = getJson(
        "/backup/status", 15000, "套件備份檢查失敗"
    )

    override suspend fun runPython(
        entry: String,
        files: JSONArray,
        columns: Int,
        rows: Int,
        onOutput: (String) -> Unit,
        onBrowserRequest: (JSONObject) -> Unit
    ): Int = withContext(Dispatchers.IO) {
        val connection = openConnection("/run-stream", "POST", 0).apply {
            connectTimeout = 10000
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            doOutput = true
        }
        try {
            val payload = JSONObject().put("entry", entry).put("files", files)
                .put("columns", columns.coerceIn(20, 300))
                .put("rows", rows.coerceIn(5, 200))
            connection.outputStream.use {
                it.write(payload.toString().toByteArray(Charsets.UTF_8))
            }
            val code = connection.responseCode
            if (code !in 200..299) {
                val detail = connection.errorStream?.bufferedReader(Charsets.UTF_8)
                    ?.use { it.readText() }.orEmpty()
                error("Python 執行請求失敗（HTTP $code）：$detail")
            }
            var exitCode = -1
            connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isBlank()) continue
                    val event = runCatching { JSONObject(line) }.getOrNull() ?: continue
                    if (event.optString("type") == "stdout") {
                        val output = event.optString("data")
                        if (output.isNotEmpty()) {
                            withContext(Dispatchers.Main) { onOutput(output) }
                        }
                    } else if (event.optString("type") == "browser_request") {
                        withContext(Dispatchers.Main) { onBrowserRequest(event) }
                    } else if (event.optString("type") == "done") {
                        exitCode = event.optInt("exitCode", -1)
                    }
                }
            }
            exitCode
        } finally {
            connection.disconnect()
        }
    }

    override suspend fun respondCrawlerIntervention(requestId: String, session: JSONObject?): JSONObject =
        postJson(
            "/crawler/intervention/respond",
            JSONObject().put("requestId", requestId).put("approved", session != null)
                .put("session", session ?: JSONObject())
                .put("reason", if (session == null) "user_cancelled" else "")
        )

    private suspend fun postJson(path: String, payload: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val connection = openConnection(path, "POST", 12000).apply {
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            doOutput = true
        }
        try {
            connection.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val raw = (if (code in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) error("瀏覽器工作階段交接失敗（HTTP $code）：$raw")
            JSONObject(raw)
        } finally {
            connection.disconnect()
        }
    }

    override suspend fun logs(): JSONObject = getJson(
        "/logs", 15000, "讀取日誌失敗"
    )

    override suspend fun savePackageBackup() = postWithBody(
        "/backup/save", 90000, "套件自動備份失敗"
    ) { result ->
        if (!result.optBoolean("ok")) error("套件清單尚未完整，保留既有備份")
    }

    override suspend fun restorePackageBackup(onOutput: (String) -> Unit): Pair<String, Int> =
        streamPost("/backup/restore", JSONObject(), "套件備份恢復失敗", onOutput)

    override suspend fun initializePython(onOutput: (String) -> Unit): Int =
        streamPost(
            "/initialize-python",
            JSONObject().put("entry", "").put("files", JSONArray()),
            "Python 初始化請求失敗",
            onOutput
        ).second

    private suspend fun postWithBody(
        path: String,
        timeoutMs: Int,
        errorLabel: String,
        validate: (JSONObject) -> Unit
    ) = withContext(Dispatchers.IO) {
        val connection = openConnection(path, "POST", timeoutMs).apply {
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            doOutput = true
        }
        try {
            connection.outputStream.use { it.write(JSONObject().toString().toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val raw = (if (code in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) error("$errorLabel（HTTP $code）：$raw")
            validate(JSONObject(raw))
        } finally {
            connection.disconnect()
        }
    }

    private suspend fun streamPost(
        path: String,
        payload: JSONObject,
        errorLabel: String,
        onOutput: ((String) -> Unit)? = null
    ): Pair<String, Int> = withContext(Dispatchers.IO) {
        val connection = openConnection(path, "POST", 0).apply {
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            doOutput = true
        }
        try {
            connection.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            if (code !in 200..299) {
                val detail = connection.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                error("$errorLabel（HTTP $code）：$detail")
            }
            val output = StringBuilder()
            var exitCode = -1
            connection.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                lines.forEach { line ->
                    if (line.isBlank()) return@forEach
                    val event = runCatching { JSONObject(line) }.getOrNull() ?: return@forEach
                    when (event.optString("type")) {
                        "stdout" -> {
                            val chunk = event.optString("data")
                            output.append(chunk)
                            if (chunk.isNotEmpty() && onOutput != null) {
                                withContext(Dispatchers.Main) { onOutput(chunk) }
                            }
                        }
                        "done" -> exitCode = event.optInt("exitCode", -1)
                    }
                }
            }
            output.toString() to exitCode
        } finally {
            connection.disconnect()
        }
    }

    private suspend fun getJson(
        path: String,
        timeoutMs: Int,
        errorLabel: String
    ): JSONObject = withContext(Dispatchers.IO) {
        val connection = openConnection(path, "GET", timeoutMs)
        try {
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val raw = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) error("$errorLabel（HTTP $code）：$raw")
            JSONObject(raw)
        } finally {
            connection.disconnect()
        }
    }

    private fun openConnection(
        path: String,
        method: String,
        readTimeoutMs: Int
    ): HttpURLConnection =
        (URL(endpointProvider().trimEnd('/') + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 8000
            readTimeout = readTimeoutMs
            setRequestProperty("X-DroidPy-Token", token)
        }
}
