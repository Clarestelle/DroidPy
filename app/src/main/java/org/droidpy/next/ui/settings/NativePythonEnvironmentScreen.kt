package org.droidpy.next.ui.settings

import org.droidpy.next.ui.interaction.WorkspaceBackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

private suspend fun pythonManagerRequest(endpoint: String, token: String, path: String, method: String = "GET", body: JSONObject? = null): JSONObject =
    withContext(Dispatchers.IO) {
        val c = (URL(endpoint.trimEnd('/') + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 10000
            readTimeout = 60000
            setRequestProperty("X-DroidPy-Token", token)
            if (body != null) {
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                doOutput = true
            }
        }
        try {
            if (body != null) c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val raw = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: "{}"
            if (code !in 200..299) {
                val detail = try {
                    JSONObject(raw).optString("error").takeIf { it.isNotBlank() }
                } catch (_: Exception) {
                    null
                } ?: raw.takeIf { it.isNotBlank() } ?: "Request failed"
                error("HTTP $code: $detail")
            }
            JSONObject(raw)
        } finally { c.disconnect() }
    }

@Composable
fun NativePythonEnvironmentScreen(
    endpoint: String, token: String, locale: String, onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val zh = locale.startsWith("zh")
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(false) }
    var hasPython by remember { mutableStateOf(false) }
    var version by remember { mutableStateOf("—") }
    var arch by remember { mutableStateOf("—") }
    var clang by remember { mutableStateOf(false) }
    var ffmpeg by remember { mutableStateOf(false) }
    var workspace by remember { mutableStateOf("—") }
    var output by remember { mutableStateOf("") }

    suspend fun refresh() {
        loading = true
        try {
            val data = pythonManagerRequest(endpoint, token, "/health")
            hasPython = data.optBoolean("hasPython")
            version = data.optString("pythonVersion", "—")
            arch = data.optString("arch", "—")
            clang = data.optBoolean("hasClang")
            ffmpeg = data.optBoolean("hasFfmpeg")
            workspace = data.optString("workspaceDir", "—")
            output = data.toString(2)
        } catch (e: Exception) {
            output = (if (zh) "讀取失敗：" else "Read failed: ") + (e.message ?: "Unknown error")
        } finally { loading = false }
    }

    LaunchedEffect(endpoint, token) { refresh() }
    WorkspaceBackHandler(onBack = onClose)

    Surface(modifier.fillMaxSize(), color = settingsContainerColor()) {
        Column(Modifier.fillMaxSize().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(if (zh) "Termux Python 狀態" else "Termux Python status", style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface)
            Text(
                if (zh) "查看 DroidPy 內嵌 Termux Python 的執行狀態與診斷資訊。"
                else "View the status and diagnostics for DroidPy's embedded Termux Python runtime.",
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = settingsContainerColor(),
                    contentColor = MaterialTheme.colorScheme.onSurface
                ),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f))
            ) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                    Text(if (zh) "執行環境狀態" else "Runtime status", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                    EnvironmentInfoLine(if (zh) "Python 版本" else "Python version", version, emphasized = true)
                    EnvironmentInfoLine(if (zh) "CPU 架構" else "Architecture", arch, emphasized = true)
                    EnvironmentInfoLine(
                        if (zh) "Python 可執行" else "Python executable",
                        if (hasPython) (if (zh) "已就緒" else "Ready") else (if (zh) "未就緒" else "Not ready"),
                        status = hasPython
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    EnvironmentInfoLine("Clang", if (clang) (if (zh) "可用" else "Available") else (if (zh) "未安裝" else "Not installed"), status = clang)
                    EnvironmentInfoLine("FFmpeg", if (ffmpeg) (if (zh) "可用" else "Available") else (if (zh) "未安裝" else "Not installed"), status = ffmpeg)
                    Text((if (zh) "工作目錄：" else "Workspace: ") + workspace, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    TextButton(enabled = !loading, onClick = { scope.launch { refresh() } }) {
                        Text(if (zh) "重新檢查環境" else "Refresh environment")
                    }
                }
            }
            TextButton(enabled = !loading, onClick = {
                scope.launch {
                    loading = true
                    try {
                        val result = pythonManagerRequest(
                            endpoint, token, "/maintenance/cleanup-processes", "POST",
                            JSONObject().put("manual", true)
                        )
                        output = result.toString(2)
                    } catch (e: Exception) {
                        output = (e.message ?: "Cleanup failed")
                    } finally { loading = false }
                }
            }) { Text(if (zh) "檢查並清理卡住的 Python 程序" else "Check and clean stuck Python processes") }
            Text(if (zh) "診斷輸出" else "Diagnostics", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
            Surface(
                color = settingsContainerColor(),
                contentColor = MaterialTheme.colorScheme.onSurface,
                shape = MaterialTheme.shapes.medium,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f))
            ) {
                Text(
                    output.ifBlank { if (zh) "尚無診斷資料。" else "No diagnostics yet." },
                    Modifier.fillMaxWidth().padding(12.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        }
    }
}

 
@Composable
private fun EnvironmentInfoLine(
    label: String,
    value: String,
    emphasized: Boolean = false,
    status: Boolean? = null
) {
    val valueColor = when {
        status == true -> MaterialTheme.colorScheme.primary
        status == false -> MaterialTheme.colorScheme.error
        emphasized -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurface
    }
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyMedium, color = valueColor)
    }
}
