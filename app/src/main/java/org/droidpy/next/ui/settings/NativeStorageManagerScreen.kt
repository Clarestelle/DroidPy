package org.droidpy.next.ui.settings

import org.droidpy.next.ui.interaction.WorkspaceBackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.json.JSONArray
import org.droidpy.next.data.files.NativePythonFile
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

private data class StorageEntry(val name: String, val path: String, val directory: Boolean, val size: Long)

internal suspend fun storageRequest(
    endpoint: String, token: String, path: String, method: String = "GET", body: JSONObject? = null
): JSONObject = withContext(Dispatchers.IO) {
    val c = (URL(endpoint.trimEnd('/') + path).openConnection() as HttpURLConnection).apply {
        requestMethod = method
        connectTimeout = 10000
        readTimeout = 30000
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

internal suspend fun performNativeStorageCleanup(
    endpoint: String, token: String, category: String
): JSONObject = storageRequest(
    endpoint, token, "/storage/cleanup", "POST", JSONObject().put("category", category)
)

private fun storageBytes(value: Long): String {
    if (value < 1024) return "$value B"
    val units = listOf("KB", "MB", "GB", "TB")
    var amount = value.toDouble()
    var index = -1
    do { amount /= 1024.0; index++ } while (amount >= 1024 && index < units.lastIndex)
    return String.format(java.util.Locale.US, "%.1f %s", amount, units[index])
}

private fun currentPathIsInsideDroidPy(path: String): Boolean {
    // Storage bridge paths are relative to the shared-storage root. Treat only
    // DroidPy itself and descendants as writable; similarly named folders do not qualify.
    val normalized = path.trim().trim('/')
    if (normalized.isBlank()) return false
    return normalized.substringBefore('/').equals("DroidPy", ignoreCase = false)
}

@Composable
fun NativeStorageManagerScreen(
    endpoint: String, token: String, locale: String, onClose: () -> Unit,
    onRequestPermission: () -> Unit, refreshKey: Int,
    initialPath: String = "",
    screenTitle: String? = null,
    showStorageTools: Boolean = true,
    onOpenPythonFile: ((NativePythonFile) -> Unit)? = null,
    workspaceFiles: List<NativePythonFile> = emptyList(),
    modifier: Modifier = Modifier
) {
    val zh = locale.startsWith("zh")
    val scope = rememberCoroutineScope()
    var currentPath by remember(initialPath) { mutableStateOf(initialPath) }
    val canMutateCurrentPath = currentPathIsInsideDroidPy(currentPath)
    var entries by remember { mutableStateOf(emptyList<StorageEntry>()) }
    var rootPath by remember { mutableStateOf("") }
    var granted by remember { mutableStateOf(false) }
    var totalBytes by remember { mutableStateOf(0L) }
    var freeBytes by remember { mutableStateOf(0L) }
    var appUsage by remember { mutableStateOf("—") }
    var editorPath by remember { mutableStateOf<String?>(null) }
    var editorText by remember { mutableStateOf("") }
    var newFolder by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var deleteTarget by remember { mutableStateOf<StorageEntry?>(null) }

    suspend fun refresh() {
        busy = true
        try {
            val status = storageRequest(endpoint, token, "/sdcard/status")
            granted = status.optBoolean("granted")
            rootPath = status.optString("rootPath", "")
            totalBytes = status.optLong("totalBytes")
            freeBytes = status.optLong("freeBytes")
            if (showStorageTools) {
                val usage = storageRequest(endpoint, token, "/storage/app-usage")
                appUsage = usage.toString(2)
            }
            val encoded = URLEncoder.encode(currentPath, "UTF-8")
            val listing = storageRequest(endpoint, token, "/sdcard/list?path=$encoded")
            entries = (0 until (listing.optJSONArray("entries")?.length() ?: 0)).mapNotNull { i ->
                val item = listing.optJSONArray("entries")?.optJSONObject(i) ?: return@mapNotNull null
                StorageEntry(item.optString("name"), item.optString("relPath"), item.optBoolean("isDir"), item.optLong("size"))
            }
            message = if (granted) "" else if (zh) "尚未取得完整儲存空間權限；部分目錄可能無法存取。" else "Storage access is limited; some folders may be unavailable."
        } catch (e: Exception) {
            message = e.message ?: "Request failed"
        } finally { busy = false }
    }

    suspend fun perform(path: String, body: JSONObject, success: String) {
        if (busy) return
        busy = true
        try {
            storageRequest(endpoint, token, path, "POST", body)
            message = success
            refresh()
        } catch (e: Exception) { message = e.message ?: "Operation failed" }
        finally { busy = false }
    }

    LaunchedEffect(endpoint, token, refreshKey) { refresh() }
    WorkspaceBackHandler(enabled = true) {
        if (editorPath != null) { editorPath = null; editorText = "" }
        else if (currentPath != initialPath && currentPath.isNotBlank()) {
            currentPath = currentPath.substringBeforeLast('/', "")
            scope.launch { refresh() }
        } else onClose()
    }

    Surface(modifier.fillMaxSize(), color = settingsContainerColor()) {
        Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(screenTitle ?: if (zh) "原生儲存管理" else "Native storage manager", style = MaterialTheme.typography.titleLarge)
            Text(rootPath + if (currentPath.isBlank()) "" else "/$currentPath", style = MaterialTheme.typography.bodySmall)
            if (currentPath.isNotBlank()) {
                TextButton(enabled = !busy, onClick = {
                    currentPath = currentPath.substringBeforeLast('/', "")
                    scope.launch { refresh() }
                }) { Text(if (zh) "上一層資料夾" else "Parent folder") }
            }
            Text(
                (if (zh) "可用空間 " else "Free ") + storageBytes(freeBytes) + " / " + storageBytes(totalBytes),
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (!granted) {
                Text(message, color = MaterialTheme.colorScheme.error)
                TextButton(enabled = !busy, onClick = onRequestPermission) {
                    Text(if (zh) "授予儲存空間權限" else "Grant storage access")
                }
            }
            if (editorPath == null) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(enabled = !busy, onClick = { scope.launch { refresh() } }) { Text(if (zh) "重新整理" else "Refresh") }
                }
                if (canMutateCurrentPath) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(newFolder, { newFolder = it }, Modifier.weight(1f), singleLine = true, label = { Text(if (zh) "新資料夾名稱" else "New folder") })
                        TextButton(enabled = !busy && newFolder.isNotBlank() && !newFolder.contains('/') && !newFolder.contains(".."), onClick = {
                            val target = listOf(currentPath, newFolder.trim()).filter(String::isNotBlank).joinToString("/")
                            scope.launch { perform("/sdcard/mkdir", JSONObject().put("path", target), if (zh) "資料夾已建立" else "Folder created"); newFolder = "" }
                        }) { Text(if (zh) "建立" else "Create") }
                    }
                }
                LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    items(entries, key = { it.path }) { entry ->
                        Row(Modifier.fillMaxWidth().clickable(enabled = !busy) {
                            if (entry.directory) { currentPath = entry.path; scope.launch { refresh() } }
                            else scope.launch {
                                busy = true
                                try {
                                    val data = storageRequest(endpoint, token, "/sdcard/read", "POST", JSONObject().put("path", entry.path))
                                    val content = data.optString("content", "")
                                    if (entry.name.endsWith(".py", ignoreCase = true) && onOpenPythonFile != null) {
                                        onOpenPythonFile(NativePythonFile(
                                            id = "external:${entry.path}",
                                            name = entry.name,
                                            content = content,
                                            updatedAt = System.currentTimeMillis(),
                                            externalPath = entry.path
                                        ))
                                    } else {
                                        editorPath = entry.path
                                        editorText = content
                                    }
                                } catch (e: Exception) { message = e.message ?: "Read failed" }
                                finally { busy = false }
                            }
                        }.padding(vertical = 8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                            Column(Modifier.weight(1f)) {
                                Text((if (entry.directory) "📁 " else "📄 ") + entry.name)
                                if (!entry.directory) Text(storageBytes(entry.size), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (canMutateCurrentPath) {
                                TextButton(
                                    enabled = !busy && entry.path.isNotBlank(),
                                    onClick = { deleteTarget = entry }
                                ) { Text(if (zh) "刪除" else "Delete") }
                            }
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                }
                if (showStorageTools) {
                    Text(if (zh) "暫存與快取清理入口已移至「設定 → 儲存空間」。" else "Cache cleanup is now available in Settings → Storage.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(if (zh) "應用程式儲存用量" else "App storage usage", style = MaterialTheme.typography.titleSmall)
                    Text(appUsage, style = MaterialTheme.typography.bodySmall)
                    TextButton(
                        enabled = !busy && granted && workspaceFiles.isNotEmpty(),
                        onClick = {
                            scope.launch {
                                busy = true
                                try {
                                    val folder = "DroidPy/Backups/Backup-${System.currentTimeMillis()}"
                                    storageRequest(endpoint, token, "/sdcard/mkdir", "POST", JSONObject().put("path", "DroidPy/Backups"))
                                    storageRequest(endpoint, token, "/sdcard/mkdir", "POST", JSONObject().put("path", folder))
                                    val batch = JSONArray().apply {
                                        workspaceFiles.forEach { file ->
                                            put(JSONObject().put("name", file.name).put("content", file.content))
                                        }
                                    }
                                    val result = storageRequest(
                                        endpoint, token, "/sdcard/write", "POST",
                                        JSONObject().put("dir", folder).put("files", batch)
                                    )
                                    message = (if (zh) "工作區備份完成：" else "Workspace backup completed: ") +
                                        result.optInt("count") + (if (zh) " 個檔案，位置 " else " files at ") + folder
                                    refresh()
                                } catch (error: Exception) {
                                    message = error.message ?: if (zh) "備份失敗" else "Backup failed"
                                } finally { busy = false }
                            }
                        }
                    ) { Text(if (zh) "備份目前工作區" else "Back up current workspace") }
                }
            } else {
                val canSaveEditorFile = currentPathIsInsideDroidPy(editorPath.orEmpty())
                Text(editorPath ?: "", style = MaterialTheme.typography.titleSmall)
                if (!canSaveEditorFile) {
                    Text(
                        if (zh) "外部儲存空間的檔案目前僅供瀏覽；請將檔案存入 DroidPy 資料夾後再編輯。"
                        else "Files outside DroidPy are read-only here. Move the file into the DroidPy folder to edit it.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                OutlinedTextField(editorText, { editorText = it }, Modifier.weight(1f).fillMaxWidth(), minLines = 8)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(enabled = !busy && canSaveEditorFile, onClick = {
                        val path = editorPath ?: return@TextButton
                        scope.launch { perform("/sdcard/write", JSONObject().put("path", path).put("content", editorText), if (zh) "檔案已儲存" else "File saved") }
                    }) { Text(if (zh) "儲存" else "Save") }
                    TextButton(onClick = { editorPath = null; editorText = "" }) { Text(if (zh) "關閉" else "Close") }
                }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (message.isNotBlank()) Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }

    if (deleteTarget != null) {
        val target = deleteTarget ?: return
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            containerColor = settingsContainerColor(),
            title = { Text(if (zh) "確認刪除" else "Confirm deletion") },
            text = { Text(if (zh) "確定刪除「" + target.name + "」嗎？資料夾內的內容也會一併刪除。" else "Delete '" + target.name + "'? Folder contents will also be deleted.") },
            confirmButton = {
                TextButton(onClick = {
                    deleteTarget = null
                    scope.launch { perform("/sdcard/delete", JSONObject().put("path", target.path), if (zh) "已刪除" else "Deleted") }
                }) { Text(if (zh) "刪除" else "Delete") }
            },
            dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text(if (zh) "取消" else "Cancel") } }
        )
    }
}
