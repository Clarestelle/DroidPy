package org.droidpy.next.ui.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.droidpy.next.data.session.CrawlerSessionStore
import org.droidpy.next.data.session.CrawlerSessionSummary
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NativeCrawlerSessionManagerScreen(onClose: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var sessions by remember { mutableStateOf<List<CrawlerSessionSummary>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("正在讀取已保存的腳本登入資料…") }
    var confirmClearAll by remember { mutableStateOf(false) }

    suspend fun refresh() {
        loading = true
        try {
            sessions = withContext(Dispatchers.IO) { CrawlerSessionStore.list(context) }
            message = if (sessions.isEmpty()) "目前沒有保存的 Python 腳本 Session。" else ""
        } catch (error: Exception) {
            message = "讀取失敗：${error.message ?: error.javaClass.simpleName}"
        } finally { loading = false }
    }
    LaunchedEffect(Unit) { refresh() }

    Surface(modifier.fillMaxSize(), color = settingsContainerColor()) {
        Column(Modifier.fillMaxSize()) {
            TopAppBar(
                title = { Text("腳本登入工作階段") },
                navigationIcon = {
                    IconButton(onClick = onClose) {
                        Icon(Icons.Outlined.ArrowBack, contentDescription = "返回設定")
                    }
                },
                actions = {
                    IconButton(onClick = { scope.launch { refresh() } }, enabled = !loading && !busy) {
                        Icon(Icons.Outlined.Refresh, contentDescription = "重新整理")
                    }
                }
            )
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    "登入工作階段會加密保存 7 天，到期自動刪除；退出 DroidPy 或清理瀏覽器資料不會提前刪除。此處只顯示網站網域、保存時間與 Cookie 數量，不會顯示 Cookie、Token 或網頁儲存內容。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    "刪除後，執行中的 Python 程序會在下一次網路請求前檢查版本並丟棄舊快取。已經送出的請求不會被中途撤回。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (sessions.isNotEmpty()) {
                    Button(
                        onClick = { confirmClearAll = true },
                        enabled = !loading && !busy,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Outlined.DeleteSweep, contentDescription = null)
                        Text("清除全部腳本 Session", modifier = Modifier.padding(start = 8.dp))
                    }
                }
                sessions.forEach { item ->
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(item.host, style = MaterialTheme.typography.titleMedium)
                            val saved = if (item.savedAtMillis > 0L) {
                                SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(item.savedAtMillis))
                            } else "保存時間未知（舊版資料）"
                            val expires = if (item.expiresAtMillis > 0L) {
                                SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(item.expiresAtMillis))
                            } else "未知"
                            Text(
                                "${item.cookieCount} 筆 Cookie · 保存：$saved",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                "到期自動刪除：$expires",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        IconButton(
                            enabled = !busy,
                            onClick = {
                                scope.launch {
                                    busy = true
                                    try {
                                        withContext(Dispatchers.IO) { CrawlerSessionStore.delete(context, item.host) }
                                        message = "已刪除 ${item.host} 的腳本 Session。"
                                        refresh()
                                    } catch (error: Exception) {
                                        message = "刪除失敗：${error.message ?: error.javaClass.simpleName}"
                                    } finally { busy = false }
                                }
                            }
                        ) { Icon(Icons.Outlined.Delete, contentDescription = "刪除 ${item.host} 的腳本 Session") }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
                }
                if (message.isNotBlank()) Text(message, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(12.dp))
            }
        }
        if (confirmClearAll) {
            AlertDialog(
                onDismissRequest = { if (!busy) confirmClearAll = false },
                title = { Text("清除全部腳本 Session？") },
                text = {
                    Text("將刪除所有已加密保存的 Python 腳本登入工作階段，並使執行中程序的舊快取失效。內嵌瀏覽器 Cookie、網站儲存資料與快取不會被清除；Chrome 也不受影響。")
                },
                confirmButton = {
                    TextButton(
                        enabled = !busy,
                        onClick = {
                            confirmClearAll = false
                            scope.launch {
                                busy = true
                                try {
                                    val ok = withContext(Dispatchers.IO) { CrawlerSessionStore.clearAll(context) }
                                    message = if (ok) "已清除全部 Python 腳本 Session。" else "清除未能完整提交，請重試。"
                                    refresh()
                                } catch (error: Exception) {
                                    message = "清除失敗：${error.message ?: error.javaClass.simpleName}"
                                } finally { busy = false }
                            }
                        }
                    ) { Text("清除全部") }
                },
                dismissButton = {
                    TextButton(onClick = { confirmClearAll = false }, enabled = !busy) { Text("取消") }
                }
            )
        }
    }
}
