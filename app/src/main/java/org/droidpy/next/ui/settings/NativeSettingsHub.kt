package org.droidpy.next.ui.settings

import android.content.res.Configuration
import org.droidpy.next.ui.interaction.WorkspaceBackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

private data class SettingsCategory(val title: String, val summary: String)

private val settingsCategories = listOf(
    SettingsCategory("外觀與背景", "主題、動態背景與工作區透明度"),
    SettingsCategory("編輯器", "字體大小、縮排與程式碼輔助"),
    SettingsCategory("Termux Python 環境", "舊版執行環境診斷與爬蟲登入 Session"),
    SettingsCategory("套件管理", "Termux APT 與 Python PyPI 套件"),
    SettingsCategory("暫存清理", "安全回收暫存檔與套件快取"),
    SettingsCategory("日誌管理", "查看、匯出及清理診斷日誌"),
    SettingsCategory("關於 DroidPy", "版本資訊與更新"),
    SettingsCategory("退出 DroidPy", "結束主程式並清除內嵌瀏覽器資料")
)
private val settingsCategoryTitles = settingsCategories.map { it.title }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NativeSettingsHub(
    initialCategory: String? = null,
    themeOptions: List<String>, selectedTheme: String, onThemeChange: (String) -> Unit,
    sceneOptions: List<String>, selectedScene: String, onSceneChange: (String) -> Unit,
    opacity: Float, onOpacityChange: (Float) -> Unit,
    editorFontSize: Int, onEditorFontSizeChange: (Int) -> Unit,
    editorTabSize: Int, onEditorTabSizeChange: (Int) -> Unit,
    editorSymbolBar: Boolean, onEditorSymbolBarChange: (Boolean) -> Unit,
    onOpenPackageManager: () -> Unit,
    onOpenPythonEnvironment: () -> Unit,
    storageCleanupBusy: Boolean, storageCleanupMessage: String,
    onCleanupStorage: (String) -> Unit,
    onOpenLogs: () -> Unit,
    onOpenAbout: () -> Unit, onCrawlerSessions: () -> Unit, onExitApp: () -> Unit, onClose: () -> Unit,
    onCategoryChange: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    // Keep the last visited category for the lifetime of this settings session.
    // MainActivity persists it across closing and reopening the settings surface.
    // Single-purpose categories open their actual screen directly from the Settings index.
    // The content pane still opens on Appearance by default, but that default
    // must not look like a user-selected category.
    val directCategories = setOf("套件管理", "日誌管理", "關於 DroidPy", "退出 DroidPy")
    var category by remember {
        mutableStateOf(initialCategory
            ?.takeIf { it in settingsCategoryTitles && it !in directCategories }
            ?: settingsCategoryTitles.first())
    }
    // Keep the visual selection separate from the default content category.
    // MainActivity retains this value while a direct screen (About/Logs/Packages) is open.
    var selectedCategory by remember {
        mutableStateOf(initialCategory?.takeIf { it in settingsCategoryTitles })
    }
    // Phones and portrait tablets enter the category index first.
    var detailVisible by remember { mutableStateOf(false) }
    var showExitConfirmation by remember { mutableStateOf(false) }
    val configuration = LocalConfiguration.current
    val isTablet = configuration.smallestScreenWidthDp >= 600
    // Only a landscape tablet gets the persistent two-pane settings layout.
    // Phones and tablet portrait use the focused, single-column navigation.
    val isWideLayout = isTablet &&
        configuration.orientation == Configuration.ORIENTATION_LANDSCAPE &&
        configuration.screenWidthDp >= 720

    fun selectCategory(selected: String) {
        // Keep the selected category highlighted when returning from a directly opened screen.
        category = selected
        selectedCategory = selected
        onCategoryChange(selected)
        when (selected) {
            "套件管理" -> onOpenPackageManager()
            "日誌管理" -> onOpenLogs()
            "關於 DroidPy" -> onOpenAbout()
            "退出 DroidPy" -> showExitConfirmation = true
            else -> if (!isWideLayout) detailVisible = true
        }
    }

    WorkspaceBackHandler {
        if (!isWideLayout && detailVisible) detailVisible = false else onClose()
    }

    if (showExitConfirmation) {
        AlertDialog(
            onDismissRequest = { showExitConfirmation = false },
            title = { Text("退出 DroidPy？") },
            text = {
                Text("將結束 DroidPy 主程式，並清除內嵌瀏覽器的 Cookie、網站儲存資料與快取。回到桌面或切換其他 App 不會觸發清理。")
            },
            confirmButton = {
                TextButton(onClick = {
                    showExitConfirmation = false
                    onExitApp()
                }) { Text("退出並清理") }
            },
            dismissButton = {
                TextButton(onClick = { showExitConfirmation = false }) { Text("取消") }
            }
        )
    }

    Surface(
        modifier.fillMaxSize(),
        // Settings is isolated from workspace transparency and the 3D scene.
        color = settingsContainerColor(),
        contentColor = MaterialTheme.colorScheme.onSurface
    ) {
        Column(Modifier.fillMaxSize()) {
            TopAppBar(
                title = {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(if (!isWideLayout && detailVisible) category else "設定")
                        if (!isWideLayout && !detailVisible) {
                            Text(
                                "依 Android 原生設定習慣分類整理",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            BoxWithConstraints(Modifier.fillMaxSize()) {
                if (isWideLayout && maxWidth >= 720.dp) {
                    Row(Modifier.fillMaxSize()) {
                        CategoryList(selectedCategory, { selectCategory(it) }, Modifier.width(300.dp).fillMaxHeight())
                        SettingsContent(
                            category, themeOptions, selectedTheme, onThemeChange,
                            sceneOptions, selectedScene, onSceneChange, opacity, onOpacityChange,
                            editorFontSize, onEditorFontSizeChange, editorTabSize, onEditorTabSizeChange,
                            editorSymbolBar, onEditorSymbolBarChange,
                            onOpenPythonEnvironment,
                            storageCleanupBusy, storageCleanupMessage, onCleanupStorage, onCrawlerSessions,
                            Modifier.weight(1f).fillMaxHeight().padding(horizontal = 24.dp, vertical = 16.dp)
                        )
                    }
                } else if (!detailVisible) {
                    CategoryList(selectedCategory, { selectCategory(it) }, Modifier.fillMaxSize())
                } else {
                    Column(Modifier.fillMaxSize()) {
                        SettingsContent(
                            category, themeOptions, selectedTheme, onThemeChange,
                            sceneOptions, selectedScene, onSceneChange, opacity, onOpacityChange,
                            editorFontSize, onEditorFontSizeChange, editorTabSize, onEditorTabSizeChange,
                            editorSymbolBar, onEditorSymbolBarChange,
                            onOpenPythonEnvironment,
                            storageCleanupBusy, storageCleanupMessage, onCleanupStorage, onCrawlerSessions,
                            Modifier.weight(1f).fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp)
                        )
                    }
                }
            }
        }
    }


}

@Composable
private fun CategoryList(selected: String?, onSelect: (String) -> Unit, modifier: Modifier = Modifier) {
    Column(modifier.verticalScroll(rememberScrollState())) {
        settingsCategories.forEach { item ->
            val active = selected == item.title
            Surface(
                // Unselected rows stay fully transparent; only the active category gets a fill.
                color = if (active) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
                modifier = Modifier.fillMaxWidth().clickable { onSelect(item.title) }
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(
                            item.title,
                            style = MaterialTheme.typography.titleMedium,
                            color = if (active) MaterialTheme.colorScheme.onSecondaryContainer
                                else MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            item.summary,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Text(if (active) "✓" else "›", style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            HorizontalDivider(
                Modifier.padding(start = 20.dp),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
            )
        }
    }
}

@Composable
private fun SettingsContent(
    category: String,
    themes: List<String>, selectedTheme: String, onTheme: (String) -> Unit,
    scenes: List<String>, selectedScene: String, onScene: (String) -> Unit,
    opacity: Float, onOpacity: (Float) -> Unit,
    fontSize: Int, onFontSize: (Int) -> Unit, tabSize: Int, onTabSize: (Int) -> Unit,
    symbolBar: Boolean, onSymbolBar: (Boolean) -> Unit,
    onPython: () -> Unit,
    storageCleanupBusy: Boolean, storageCleanupMessage: String,
    onCleanupStorage: (String) -> Unit,
    onCrawlerSessions: () -> Unit, modifier: Modifier = Modifier
) {
    Column(modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when (category) {
            "外觀與背景" -> {
                Section("介面主題")
                themes.forEach { label ->
                    RadioChoice(label, selectedTheme == label) { onTheme(label) }
                }
                Section("動態背景")
                scenes.forEach { label -> RadioChoice(label, selectedScene == label) { onScene(label) } }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Section("工作區透明度")
                    Spacer(Modifier.weight(1f))
                    Text(
                        "${opacity.toInt()}%",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.padding(top = 12.dp),
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Slider(opacity, onOpacity, valueRange = 0f..100f)
                Hint("調整編輯器與終端機表面的透光程度，讓動態背景保持可見。")
            }
            "編輯器" -> {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Section("字體大小")
                    Spacer(Modifier.weight(1f))
                    Text(
                        "${fontSize} sp",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.padding(top = 12.dp),
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Slider(fontSize.toFloat(), { onFontSize(it.toInt().coerceIn(11, 22)) }, valueRange = 11f..22f, steps = 10)
                Section("縮排空格")
                listOf(2, 4).forEach { size ->
                    RadioChoice("$size 格", tabSize == size) { onTabSize(size) }
                }
                ToggleRow("符號快捷列", "顯示常用 Python 符號選擇列；不是 Android 輸入法開關。", symbolBar, onSymbolBar)
            }
            "Termux Python 環境" -> {
                Action("檢查 Python 執行狀態", "查看 Python、pip 與目前執行環境診斷", onPython)
                Action("管理腳本登入 Session", "查看已保存網站、Cookie 數量與保存時間；刪除單一網站或全部腳本登入資料", onCrawlerSessions)
                Hint("只清除交給 Python 的加密 Session；內嵌瀏覽器網站資料需在爬蟲工作台另外清除。")
            }
            "暫存清理" -> {
                Action("應用程式快取", "清理 Android 可重新生成的應用程式快取與舊更新安裝包；保留最新更新包", { onCleanupStorage("app") }, enabled = !storageCleanupBusy)
                Action("pip／PyPI 快取", "清理 pip、uv、wheel 等下載快取；不會移除已安裝套件", { onCleanupStorage("pip") }, enabled = !storageCleanupBusy)
                Action("編譯快取", "清理 ccache、Meson、Ninja、CMake 等建置快取；下次建置可能需要重新編譯", { onCleanupStorage("build") }, enabled = !storageCleanupBusy)
                Action("APT 下載套件", "刪除已下載的 .deb 與 APT partial 暫存；需要時可重新下載", { onCleanupStorage("apt-archives") }, enabled = !storageCleanupBusy)
                Action("APT 套件索引", "刪除 APT 套件清單；下次使用套件管理時需要重新更新索引", { onCleanupStorage("apt-indexes") }, enabled = !storageCleanupBusy)
                if (storageCleanupBusy) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Hint("正在清理所選項目…")
                }
                if (storageCleanupMessage.isNotBlank()) Hint(storageCleanupMessage)
                Hint("安裝中暫存與失敗安裝復原材料不提供手動清除，避免破壞安裝流程。")
            }
            // 套件管理、日誌管理與關於 DroidPy 由設定分類索引直接導向各自畫面。
            else -> Unit
        }
        Spacer(Modifier.height(12.dp))
    }
}

@Composable private fun Section(value: String) {
    Text(
        value,
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.primary,
        fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
        modifier = Modifier.padding(top = 12.dp)
    )
}
@Composable private fun Hint(value: String) {
    Text(value, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
@Composable private fun RadioChoice(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 10.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            label,
            Modifier.weight(1f),
            style = MaterialTheme.typography.bodyLarge,
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            fontWeight = if (selected) androidx.compose.ui.text.font.FontWeight.SemiBold else androidx.compose.ui.text.font.FontWeight.Normal
        )
        RadioButton(selected = selected, onClick = null)
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
}
@Composable private fun ToggleRow(title: String, summary: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { onChange(!checked) }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) { Text(title); Hint(summary) }
        Switch(checked = checked, onCheckedChange = null)
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
}
@Composable private fun Action(title: String, summary: String, onClick: () -> Unit, enabled: Boolean = true) {
    Row(Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onClick).padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(title, color = MaterialTheme.colorScheme.primary)
            Hint(summary)
        }
        Text("›", style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
}
