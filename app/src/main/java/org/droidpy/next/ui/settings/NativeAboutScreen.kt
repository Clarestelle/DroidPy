package org.droidpy.next.ui.settings

import org.droidpy.next.ui.interaction.WorkspaceBackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
fun NativeAboutScreen(
    versionName: String,
    internalVersionCode: Long,
    locale: String,
    onClose: () -> Unit,
    onOpenUpdater: () -> Unit,
    onShareCrashReport: () -> Unit,
    showDiagnostics: Boolean = false,
    modifier: Modifier = Modifier
) {
    val zh = locale.startsWith("zh")
    WorkspaceBackHandler(onBack = onClose)
    Surface(
        modifier = modifier.fillMaxSize(),
        color = settingsContainerColor(),
        contentColor = MaterialTheme.colorScheme.onSurface
    ) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(if (zh) "關於 DroidPy" else "About DroidPy", style = MaterialTheme.typography.titleLarge)
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = settingsContainerColor(),
                    contentColor = MaterialTheme.colorScheme.onSurface
                )
            ) {
                Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("DroidPy", style = MaterialTheme.typography.headlineSmall)
                    Text((if (zh) "版本 " else "Version ") + versionName)
                    Text((if (zh) "內部版本號：" else "Build number: ") + internalVersionCode)
                    Text((if (zh) "應用程式識別碼：" else "Application ID: ") + "org.droidpy.next", style = MaterialTheme.typography.bodySmall)
                    Text(
                        if (zh) "原生 Android 介面與管理模組正在逐步取代舊版網頁介面；Python 執行核心與爬蟲瀏覽器維持獨立。"
                        else "Native Android UI and management modules are progressively replacing the legacy web interface. The Python runtime and crawler browser remain independent.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Text(if (zh) "更新管理" else "Update management", style = MaterialTheme.typography.titleMedium)
            Text(
                if (zh) "檢查正式版本、查看更新內容，並透過 Android 系統安裝器完成更新。下載後會先驗證 APK 完整性、應用程式識別碼與簽章。"
                else "Check stable releases, review changes, and install through Android. APK integrity, application identity, and signing certificate are verified before installation.",
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            TextButton(onClick = onOpenUpdater, modifier = Modifier.fillMaxWidth()) {
                Text(if (zh) "開啟更新器" else "Open updater")
            }
            if (showDiagnostics) {
                Text(if (zh) "診斷與疑難排解" else "Diagnostics", style = MaterialTheme.typography.titleMedium)
                Text(
                    if (zh) "若應用程式曾意外關閉，可分享系統提供的歷史閃退資訊，協助定位平板啟動問題。紀錄只會在你點擊分享後交給你選擇的應用程式。"
                    else "If the app closed unexpectedly, share Android's historical crash information to help diagnose startup issues. The report is shared only after you tap the button.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                TextButton(onClick = onShareCrashReport, modifier = Modifier.fillMaxWidth()) {
                    Text(if (zh) "分享閃退診斷紀錄" else "Share crash report")
                }
    
            }
        }
    }
}
