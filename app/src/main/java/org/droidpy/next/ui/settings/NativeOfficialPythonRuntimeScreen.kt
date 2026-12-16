package org.droidpy.next.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.droidpy.next.runtime.OfficialPythonRuntimeCatalog
import org.droidpy.next.runtime.OfficialPythonRuntimeInstaller
import org.droidpy.next.runtime.PythonRuntimeSlotRegistry
import org.droidpy.next.ui.interaction.WorkspaceBackHandler
import java.io.File
import java.util.concurrent.CancellationException

@Composable
fun NativeOfficialPythonRuntimeScreen(
    filesRoot: File,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val scope = rememberCoroutineScope()
    var snapshot by remember { mutableStateOf<PythonRuntimeSlotRegistry.Snapshot?>(null) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var refreshing by remember { mutableStateOf(false) }
    var installingVersion by remember { mutableStateOf<String?>(null) }
    var installProgress by remember { mutableStateOf<OfficialPythonRuntimeInstaller.Progress?>(null) }
    var installMessage by remember { mutableStateOf<String?>(null) }
    var cancelRequested by remember { mutableStateOf(false) }
    var showRuntimeSwitchDialog by remember { mutableStateOf(false) }
    var requestedRuntimeSlot by remember { mutableStateOf<PythonRuntimeSlotRegistry.Slot?>(null) }

    suspend fun refresh() {
        refreshing = true
        try {
            snapshot = withContext(Dispatchers.IO) {
                PythonRuntimeSlotRegistry(filesRoot).snapshot()
            }
            loadError = null
        } catch (error: Exception) {
            loadError = error.message ?: "無法讀取官方 Python 安裝狀態"
        } finally {
            refreshing = false
        }
    }

    fun startInstall(release: OfficialPythonRuntimeCatalog.Release) {
        if (installingVersion != null) return
        scope.launch {
            installingVersion = release.version
            installProgress = null
            installMessage = null
            cancelRequested = false
            val coroutineContext = currentCoroutineContext()
            try {
                val registry = PythonRuntimeSlotRegistry(filesRoot)
                val targetSlot = withContext(Dispatchers.IO) {
                    val current = registry.snapshot()
                    PythonRuntimeSlotRegistry.Slot.entries.firstOrNull { slot ->
                        current.runtimeIn(slot) == null && current.activeSlot != slot
                    }
                } ?: throw IllegalStateException("兩個官方 Python 安裝槽都已使用；請先釋出未啟用的槽位。")

                val installed = withContext(Dispatchers.IO) {
                    OfficialPythonRuntimeInstaller(filesRoot, registry).install(
                        version = release.version,
                        slot = targetSlot,
                        isCancelled = { cancelRequested || !coroutineContext.isActive },
                        onProgress = { installProgress = it }
                    )
                }
                installMessage = "Python ${installed.version} 已完成下載、SHA-256、ARM64 libpython 與標準庫驗證，安裝於槽位 ${installed.slot.key.uppercase()}。可設為預設版本供編輯器執行。"
                refresh()
            } catch (_: CancellationException) {
                installMessage = "已取消官方 Python 安裝。"
                refresh()
            } catch (error: Exception) {
                installMessage = "安裝失敗：${error.message ?: error.javaClass.simpleName}"
                refresh()
            } finally {
                installingVersion = null
                installProgress = null
                cancelRequested = false
            }
        }
    }

    fun requestRuntimeSwitch(slot: PythonRuntimeSlotRegistry.Slot?) {
        if (installingVersion != null || refreshing) return
        requestedRuntimeSlot = slot
        showRuntimeSwitchDialog = true
    }

    fun applyRuntimeSelection(slot: PythonRuntimeSlotRegistry.Slot?) {
        if (installingVersion != null || refreshing) return
        scope.launch {
            installMessage = null
            try {
                val registry = PythonRuntimeSlotRegistry(filesRoot)
                val updated = withContext(Dispatchers.IO) {
                    if (slot == null) registry.deactivate() else registry.activate(slot)
                }
                snapshot = updated
                installMessage = if (slot == null) {
                    "已切回 Termux Python。請完全停止 DroidPy，再重新開啟，切換才會生效。"
                } else {
                    "已將槽位 ${slot.key.uppercase()} 設為預設 Python。請完全停止 DroidPy，再重新開啟，切換才會生效。"
                }
            } catch (error: Exception) {
                installMessage = "切換 Python 環境失敗：${error.message ?: error.javaClass.simpleName}"
            }
        }
    }

    LaunchedEffect(filesRoot.absolutePath) { refresh() }
    WorkspaceBackHandler(onBack = onClose)

    if (showRuntimeSwitchDialog) {
        AlertDialog(
            onDismissRequest = { showRuntimeSwitchDialog = false },
            title = { Text("切換 Python 環境") },
            text = {
                Text(
                    "目前執行中的 Python 可能已載入記憶體，無法在同一個 App 程序內安全替換。確認切換後，必須完全停止 DroidPy，再重新開啟，新的環境才會生效。切換前請先儲存程式並停止執行中的工作。"
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val target = requestedRuntimeSlot
                        showRuntimeSwitchDialog = false
                        applyRuntimeSelection(target)
                    }
                ) { Text("確認切換") }
            },
            dismissButton = {
                TextButton(onClick = { showRuntimeSwitchDialog = false }) { Text("取消") }
            }
        )
    }

    Surface(modifier.fillMaxSize(), color = settingsContainerColor()) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text("官方 Python 安裝", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
            Text(
                "官方 python.org Android ARM64 CPython。此環境與舊版 Termux Python 分開保存；Python 3.14 以上的原生套件由 Frostwork 提供相容 wheels。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("主要版本", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                    Text("Python 3.14.11", style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.onSurface)
                    Text("建議作為 DroidPy 的主要官方執行環境。", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    HorizontalDivider()
                    Text("可選版本：Python 3.15.3", style = MaterialTheme.typography.titleSmall)
                    Text("保留獨立安裝槽，不會覆蓋 3.14。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("安裝狀態", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                    if (snapshot == null && loadError == null) {
                        Text("正在讀取…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else if (loadError != null) {
                        Text("讀取失敗：$loadError", color = MaterialTheme.colorScheme.error)
                    } else {
                        val current = snapshot!!
                        val active = current.activeRuntime()
                        Text(
                            active?.let { "目前使用：官方 CPython ${it.version}（槽位 ${it.slot.key.uppercase()}）" }
                                ?: "目前使用：Termux Python（舊版環境）",
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        if (active != null) {
                            TextButton(
                                enabled = installingVersion == null && !refreshing,
                                onClick = { requestRuntimeSwitch(null) }
                            ) {
                                Text("切回 Termux Python")
                            }
                        }
                        OfficialPythonRuntimeCatalog.available().forEach { release ->
                            val installed = current.installed.firstOrNull { it.version.toString() == release.version }
                            val isInstalling = installingVersion == release.version
                            val freeSlot = current.installed.size < PythonRuntimeSlotRegistry.Slot.entries.size
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text("Python ${release.version}", style = MaterialTheme.typography.bodyLarge)
                                        Text(
                                            if (release.channel == OfficialPythonRuntimeCatalog.Channel.PRIMARY) "主要版本" else "測試／可選版本",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    Text(
                                        installed?.let { "已安裝（槽位 ${it.slot.key.uppercase()}）" } ?: "尚未安裝",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (installed != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                if (installed == null) {
                                    Button(
                                        enabled = installingVersion == null && freeSlot && snapshot != null,
                                        onClick = { startInstall(release) }
                                    ) {
                                        Text(if (isInstalling) "正在安裝…" else "安裝 Python ${release.version}")
                                    }
                                } else if (current.activeSlot != installed.slot) {
                                    Button(
                                        enabled = installingVersion == null && !refreshing,
                                        onClick = { requestRuntimeSwitch(installed.slot) }
                                    ) {
                                        Text("設為預設執行版本")
                                    }
                                } else {
                                    Text("目前預設執行版本", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                                }
                                if (isInstalling) {
                                    LinearProgressIndicator(Modifier.fillMaxWidth())
                                    val progress = installProgress
                                    Text(
                                        when (progress?.stage) {
                                            OfficialPythonRuntimeInstaller.Stage.DOWNLOADING -> "正在下載並驗證官方封存檔…"
                                            OfficialPythonRuntimeInstaller.Stage.EXTRACTING -> "正在安全解壓 Python 執行環境…"
                                            OfficialPythonRuntimeInstaller.Stage.PROBING -> "正在驗證 ARM64 libpython 與 Python 標準庫…"
                                            OfficialPythonRuntimeInstaller.Stage.PROMOTING -> "正在寫入獨立安裝槽…"
                                            null -> "正在準備安裝…"
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    TextButton(onClick = { cancelRequested = true }) { Text("取消安裝") }
                                }
                                HorizontalDivider()
                            }
                        }
                    }
                    TextButton(enabled = !refreshing && installingVersion == null, onClick = { scope.launch { refresh() } }) {
                        Text(if (refreshing) "正在重新整理…" else "重新整理")
                    }
                    installMessage?.let {
                        Text(it, color = if (it.startsWith("安裝失敗")) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (snapshot?.installed?.size == PythonRuntimeSlotRegistry.Slot.entries.size) {
                        Text(
                            "兩個安裝槽都已使用。此畫面不會覆寫既有或目前啟用的 Python 環境。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("安裝流程", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                    Text("安裝器會下載固定版本的官方 Android ARM64 CPython，驗證 SHA-256，安全解壓至暫存目錄，核實 libpython 的 ARM64 ELF 與必要標準庫檔案，最後才提交至空的安裝槽。")
                    Text(
                        "啟用官方版本後，編輯器會透過 JNI 在 App 內執行 CPython，不需要 bin/python3 可執行檔；未啟用官方版本時仍保留舊版 Termux Python。官方版本切換後若程序已載入另一版本，需重新啟動 DroidPy。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}
