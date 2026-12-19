package org.droidpy.next

import android.os.Bundle
import android.view.ViewTreeObserver
import android.util.Log
import android.os.SystemClock
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import android.os.Build
import android.os.Environment
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import org.droidpy.next.ui.settings.settingsContainerColor
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.geometry.Rect
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.TextButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.ViewColumn
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Brush
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Redo
import androidx.compose.material.icons.filled.Undo
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Pause
import androidx.compose.foundation.layout.RowScope
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.droidpy.next.data.files.NativeWorkspaceSession
import org.droidpy.next.data.files.LegacyWorkspaceStorageKeys
import org.droidpy.next.runtime.TermuxRuntimeManager
import org.droidpy.next.ui.DroidPyTypography
import org.droidpy.next.ui.theme.workspaceSurfaceColor
import org.droidpy.next.ui.settings.NativeTerminalScreen
import org.droidpy.next.ui.settings.NativeSettingsHub
import org.droidpy.next.ui.settings.NativeWorkspaceFilesScreen
import org.droidpy.next.ui.settings.NativePackageManagerScreen
import org.droidpy.next.ui.settings.NativePythonEnvironmentScreen
import org.droidpy.next.ui.settings.NativeStorageManagerScreen
import org.droidpy.next.ui.settings.performNativeStorageCleanup
import org.droidpy.next.ui.settings.storageRequest
import org.droidpy.next.ui.settings.NativeAboutScreen
import org.droidpy.next.ui.settings.NativeLogManagerScreen
import org.droidpy.next.ui.settings.NativeUpdaterScreen
import org.droidpy.next.ui.settings.NativeUpdaterDownloadState
import org.droidpy.next.ui.browser.NativeCrawlerBrowserScreen
import org.droidpy.next.ui.browser.CrawlerBrowserProfile
import org.droidpy.next.ui.settings.NativeCrawlerSessionManagerScreen
import org.droidpy.next.data.session.CrawlerSessionStore
import org.droidpy.next.ui.examples.NativeExamplesScreen
import org.droidpy.next.ui.examples.BookOpenMark
import org.droidpy.next.ui.scene.NativeAtmosphereSurface
import org.droidpy.next.ui.layout.DroidPyAdaptiveWorkspace
import org.droidpy.next.ui.layout.DroidPyWorkspacePane
import org.droidpy.next.ui.layout.shouldUseLandscapeSplit
import org.droidpy.next.ui.layout.shouldEnableTerminalInput
import org.droidpy.next.ui.interaction.GestureCoordinator
import org.droidpy.next.ui.interaction.WorkspaceBackHandler
import org.droidpy.next.ui.interaction.DoubleBackExitGate
import org.droidpy.next.ui.interaction.GestureOwner
import org.droidpy.next.ui.interaction.GesturePolicy
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalConfiguration
import android.content.res.Configuration
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.LocalDateTime
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.delay



private fun traceEditorInput(context: Context, event: String, details: String = "") {
    val elapsed = SystemClock.elapsedRealtime()
    DroidPyLogStore.append(
        context,
        "EditorInput",
        "INFO",
        "event=$event elapsedRealtimeMs=$elapsed ${details.take(900)}"
    )
}

private fun traceAppExit(context: Context, event: String, details: String = "") {
    val elapsed = SystemClock.elapsedRealtime()
    val message = "event=$event elapsedRealtimeMs=$elapsed ${details.take(900)}"
    DroidPyLogStore.append(context, "AppExit", "INFO", message)
    Log.i("DroidPyAppExit", message)
}

private fun requestDroidPyExit(activity: ComponentActivity?, context: Context, source: String) {
    if (activity == null) {
        traceAppExit(context, "exit_request_rejected", "source=$source reason=host_activity_null")
        return
    }
    val journalSaved = CrawlerBrowserProfile.prepareForAppExit(context)
    if (!journalSaved) {
        traceAppExit(context, "exit_request_rejected", "source=$source reason=browser_cleanup_journal_write_failed")
        android.widget.Toast.makeText(
            context,
            "瀏覽資料清理任務寫入失敗，DroidPy 尚未退出。請稍後重試。",
            android.widget.Toast.LENGTH_LONG
        ).show()
        return
    }
    traceAppExit(context, "exit_requested", "source=$source browserCleanupJournalSaved=true")
    if (activity is MainActivity) {
        activity.stopRuntimeBeforeExit(source)
    } else {
        activity.finishAndRemoveTask()
    }
}

private fun hasDroidPySharedStorageAccess(context: Context): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
        context.applicationInfo.targetSdkVersion >= Build.VERSION_CODES.R
    ) {
        Environment.isExternalStorageManager()
    } else {
        androidx.core.content.ContextCompat.checkSelfPermission(
            context, android.Manifest.permission.READ_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED &&
            androidx.core.content.ContextCompat.checkSelfPermission(
                context, android.Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
    }
}

private const val DROIDPY_SIGNING_CERT_SHA256 = "353F581792A659420EAF1E8EC278E7F5F78C8B13F767EA0A9E3DDEA682AEB818"

private suspend fun downloadNativeApk(
    downloadUrl: String, fileName: String, expectedSha256: String?, expectedSize: Long,
    targetDirectory: File, onProgress: (Int, Long, Long) -> Unit
): File = withContext(Dispatchers.IO) {
    val uri = Uri.parse(downloadUrl)
    require(uri.scheme == "https" && uri.host == "github.com") { "更新下載來源不受信任" }
    val safeName = fileName.substringAfterLast('/').replace(Regex("[^A-Za-z0-9._-]"), "_")
    require(safeName.endsWith(".apk", ignoreCase = true)) { "更新檔案不是 APK" }
    targetDirectory.mkdirs()
    val target = File(targetDirectory, safeName)
    val connection = (URL(downloadUrl).openConnection() as HttpURLConnection).apply {
        connectTimeout = 20000
        readTimeout = 30000
        instanceFollowRedirects = true
        setRequestProperty("User-Agent", "DroidPy-Android-Updater")
        setRequestProperty("Accept", "application/octet-stream")
    }
    try {
        val code = connection.responseCode
        if (code !in 200..299) error("APK 下載失敗（HTTP $code）")
        val total = connection.contentLengthLong.takeIf { it > 0L } ?: expectedSize
        val digest = MessageDigest.getInstance("SHA-256")
        var received = 0L
        connection.inputStream.use { input ->
            FileOutputStream(target).use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                    digest.update(buffer, 0, count)
                    received += count
                    val progress = if (total > 0L) ((received * 100L) / total).toInt().coerceIn(0, 100) else -1
                    withContext(Dispatchers.Main) { onProgress(progress, received, total) }
                }
                output.fd.sync()
            }
        }
        if (expectedSize > 0L && received != expectedSize) error("APK 檔案大小驗證失敗")
        val actualSha = digest.digest().joinToString("") { "%02X".format(it) }
        if (!expectedSha256.isNullOrBlank() && !actualSha.equals(expectedSha256, ignoreCase = true)) error("APK SHA-256 驗證失敗")
        target
    } catch (error: Exception) {
        target.delete()
        throw error
    } finally { connection.disconnect() }
}

private fun launchVerifiedApkInstaller(context: Context, apk: File): Boolean {
    require(apk.isFile && apk.length() > 0L) { "找不到已下載的 APK" }
    val info = context.packageManager.getPackageArchiveInfo(apk.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)
        ?: error("APK 格式或簽名無效")
    require(info.packageName == context.packageName) { "更新 APK 與目前 Beta 套件不相符" }
    val fingerprints = (info.signingInfo?.apkContentsSigners ?: emptyArray()).map { signature ->
        MessageDigest.getInstance("SHA-256").digest(signature.toByteArray()).joinToString("") { "%02X".format(it) }
    }
    require(fingerprints.any { it.equals(DROIDPY_SIGNING_CERT_SHA256, ignoreCase = true) }) {
        "APK 簽名與原始 DroidPy 簽名不一致，已阻止安裝"
    }
    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
        context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return false
    }
    val contentUri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
    context.startActivity(Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(contentUri, "application/vnd.android.package-archive")
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
    })
    return true
}

class MainActivity : ComponentActivity() {
    private val termuxRuntimeManager by lazy { TermuxRuntimeManager(applicationContext) }
    private var runtimeReady by mutableStateOf(false)
    private var runtimeStartupComplete by mutableStateOf(false)
    private var termuxRuntimeStatus by mutableStateOf("正在準備 Termux…")

    /**
     * Stop the bridge-owned Python runner or native PTY before finishing the
     * Activity. This runs only for an explicit app-exit gesture; backgrounding
     * and ordinary lifecycle transitions never reach this method.
     */
    internal fun stopRuntimeBeforeExit(source: String) {
        lifecycleScope.launch {
            if (runtimeStartupComplete) {
                try {
                    withTimeout(10_000L) {
                        termuxRuntimeManager.gateway.post("/stop")
                    }
                    traceAppExit(applicationContext, "runtime_exit_stop_finished", "source=${source} result=stopped_or_idle")
                } catch (error: Exception) {
                    val detail = error.message.orEmpty()
                    val result = if (detail.contains("停止逾時")) "stop_timeout" else "stop_failed"
                    traceAppExit(
                        applicationContext,
                        "runtime_exit_stop_failed",
                        "source=${source} result=${result} error=${error.javaClass.simpleName}"
                    )
                }
            } else {
                traceAppExit(applicationContext, "runtime_exit_stop_skipped", "source=${source} reason=runtime_not_ready")
            }
            if (!isFinishing) finishAndRemoveTask()
        }
    }

    private fun shareCrashReport() {
        val report = File(filesDir, "crash-reports/latest.txt")
        if (!report.isFile) {
            android.widget.Toast.makeText(this, "目前沒有可分享的閃退診斷紀錄", android.widget.Toast.LENGTH_LONG).show()
            return
        }
        try {
            val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", report)
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "DroidPy Beta 閃退診斷紀錄")
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(sendIntent, "分享診斷紀錄"))
        } catch (error: Exception) {
            android.widget.Toast.makeText(this, "無法分享診斷紀錄：${error.message}", android.widget.Toast.LENGTH_LONG).show()
        }
    }

    override fun onPause() {
        traceAppExit(applicationContext, "activity_on_pause", "isFinishing=$isFinishing isChangingConfigurations=$isChangingConfigurations")
        super.onPause()
    }

    override fun onStop() {
        traceAppExit(applicationContext, "activity_on_stop", "isFinishing=$isFinishing isChangingConfigurations=$isChangingConfigurations")
        super.onStop()
    }

    override fun onDestroy() {
        val shouldTerminateProcess = isFinishing && !isChangingConfigurations
        traceAppExit(applicationContext, "activity_on_destroy_enter", "isFinishing=$isFinishing isChangingConfigurations=$isChangingConfigurations")
        // Backgrounding and configuration recreation never schedule cleanup.
        // A real exit journals the profile deletion, then terminates this process.
        // AndroidX ProfileStore cannot delete a profile already loaded in this process,
        // even after its WebView is destroyed. The next app launch must be a fresh process.
        if (shouldTerminateProcess) {
            val journalSaved = CrawlerBrowserProfile.prepareForAppExit(applicationContext)
            traceAppExit(
                applicationContext,
                "browser_cleanup_deferred_to_next_process",
                "journalSaved=$journalSaved"
            )
        } else {
            traceAppExit(applicationContext, "browser_exit_cleanup_skipped", "reason=activity_not_finishing")
        }
        if (!isChangingConfigurations) termuxRuntimeManager.clearSessionLogs()
        super.onDestroy()
        traceAppExit(applicationContext, "activity_on_destroy_complete", "isFinishing=$isFinishing")
        if (shouldTerminateProcess) {
            traceAppExit(applicationContext, "process_termination_requested", "reason=true_app_exit")
            android.os.Process.killProcess(android.os.Process.myPid())
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Recover a previously interrupted browser-profile deletion before
        // any screen can recreate the persistent crawler profile.
        CrawlerBrowserProfile.recoverPendingCleanup(applicationContext)
        enableEdgeToEdge()
        setContent {
            val preferences = remember { getSharedPreferences("droidpy_appearance", MODE_PRIVATE) }
            var selectedTheme by remember {
                mutableStateOf(ThemePreset.entries.firstOrNull {
                    it.name == preferences.getString("theme_preset", ThemePreset.DARK.name)
                } ?: ThemePreset.DARK)
            }
            var scenePreset by remember {
                mutableStateOf(ScenePreset.entries.firstOrNull {
                    it.name == preferences.getString("scene_preset", ScenePreset.AUTO.name)
                } ?: ScenePreset.AUTO)
            }
            var paneOpacity by remember { mutableStateOf(preferences.getFloat("paper_opacity_percent", 18f)) }
            var sceneLightingColors by remember(scenePreset) {
                mutableStateOf(sceneColorsForSolarTime(scenePreset, LocalDateTime.now()))
            }
            LaunchedEffect(scenePreset) {
                while (true) {
                    sceneLightingColors = sceneColorsForSolarTime(scenePreset, LocalDateTime.now())
                    delay(60_000L)
                }
            }
            WorkspaceTheme(selectedTheme, paneOpacity, sceneLightingColors) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = Color.Transparent,
                    // Inherit the foreground resolved against the current 3D scene
                    // and workspace opacity by WorkspaceTheme.
                    contentColor = MaterialTheme.colorScheme.onBackground
                ) {
                    WorkspaceFoundation(
                        preset = selectedTheme,
                        onPresetChange = {
                            selectedTheme = it
                            preferences.edit().putString("theme_preset", it.name).apply()
                        },
                        scenePreset = scenePreset,
                        sceneColors = sceneLightingColors,
                        onSceneChange = {
                            scenePreset = it
                            preferences.edit().putString("scene_preset", it.name).apply()
                        },
                        paneOpacity = paneOpacity,
                        onPaneOpacityChange = {
                            paneOpacity = it
                            preferences.edit().putFloat("paper_opacity_percent", it).apply()
                        },
                        runtimeReady = runtimeReady,
                        runtimeStartupComplete = runtimeStartupComplete,
                        termuxRuntimeManager = termuxRuntimeManager,
                        termuxRuntimeStatus = termuxRuntimeStatus,
                        onShareCrashReport = { shareCrashReport() }
                    )
                }
            }
        }
        lifecycleScope.launch {
            val startupStartedAt = SystemClock.elapsedRealtime()
            runtimeStartupComplete = false
            runtimeReady = false
            termuxRuntimeStatus = "正在準備 Termux 環境…"
            Log.i("DroidPyRuntimeStartup", "startup_started")
            try {
                withContext(Dispatchers.IO) {
                    termuxRuntimeManager.initializeAndStart()
                }
                // The runtime manager retains the concrete bridge; the interface
                // observes readiness only and talks through RuntimeGateway/Host.
                runtimeReady = true
                runtimeStartupComplete = true
                termuxRuntimeStatus = "Termux 已就緒；首次 Python 初始化會直接顯示在終端機"
                val elapsedMs = (SystemClock.elapsedRealtime() - startupStartedAt).coerceAtLeast(0L)
                termuxRuntimeManager.terminalHostOrNull()?.logDiagnostic(
                    "RuntimeStartup",
                    "startup_ready elapsedMs=$elapsedMs"
                )
                Log.i("DroidPyRuntimeStartup", "startup_ready elapsedMs=$elapsedMs")
            } catch (error: Exception) {
                runtimeReady = false
                runtimeStartupComplete = true
                termuxRuntimeStatus = "Termux／Python 初始化失敗：${error.message ?: error.javaClass.simpleName}"
                val elapsedMs = (SystemClock.elapsedRealtime() - startupStartedAt).coerceAtLeast(0L)
                val reason = error.javaClass.simpleName
                Log.e("DroidPyRuntimeStartup", "startup_failed elapsedMs=$elapsedMs type=$reason", error)
                DroidPyLogStore.append(
                    applicationContext,
                    "RuntimeStartup",
                    "ERROR",
                    "startup_failed elapsedMs=$elapsedMs type=$reason"
                )
            }
        }
    }
}


@Composable
private fun DroidPyActionButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentPadding: PaddingValues = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
    colors: ButtonColors? = null,
    content: @Composable RowScope.() -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    TextButton(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        contentPadding = contentPadding,
        colors = colors ?: ButtonDefaults.textButtonColors(
            containerColor = Color.Transparent,
            contentColor = scheme.primary,
            disabledContainerColor = Color.Transparent,
            disabledContentColor = scheme.onSurfaceVariant.copy(alpha = 0.55f)
        ),
        content = content
    )
}

private fun colorLuminance(color: Color): Float {
    fun channel(value: Float): Float = if (value <= 0.04045f) value / 12.92f else Math.pow(((value + 0.055f) / 1.055f).toDouble(), 2.4).toFloat()
    return 0.2126f * channel(color.red) + 0.7152f * channel(color.green) + 0.0722f * channel(color.blue)
}

private fun compositeColor(foreground: Color, background: Color, alpha: Float): Color {
    val a = alpha.coerceIn(0f, 1f)
    return Color(
        red = foreground.red * a + background.red * (1f - a),
        green = foreground.green * a + background.green * (1f - a),
        blue = foreground.blue * a + background.blue * (1f - a),
        alpha = 1f
    )
}

private fun contrastRatio(a: Color, b: Color): Float {
    val first = colorLuminance(a)
    val second = colorLuminance(b)
    val lighter = maxOf(first, second)
    val darker = minOf(first, second)
    return (lighter + 0.05f) / (darker + 0.05f)
}

private fun bestReadableForeground(background: Color): Color =
    if (contrastRatio(Color.White, background) >= contrastRatio(Color.Black, background)) Color.White else Color(0xFF101318)

/**
 * Keep the active theme's own foreground hue instead of switching every label
 * to generic black/white. Only move toward a neutral endpoint when the actual
 * glass-composited scene would otherwise make the text fail WCAG contrast.
 */
private fun readableThemeColor(
    preferred: Color,
    background: Color,
    minimumRatio: Float = 4.5f
): Color {
    if (contrastRatio(preferred, background) >= minimumRatio) return preferred
    val target = bestReadableForeground(background)
    if (contrastRatio(target, background) < minimumRatio) return target
    var low = 0f
    var high = 1f
    repeat(18) {
        val amount = (low + high) / 2f
        val candidate = compositeColor(target, preferred, amount)
        if (contrastRatio(candidate, background) >= minimumRatio) high = amount else low = amount
    }
    return compositeColor(target, preferred, high)
}

private fun readableThemeForeground(preferred: Color, background: Color): Color =
    readableThemeColor(preferred, background, 4.5f)

private fun ensureReadableAccent(accent: Color, background: Color, themeForeground: Color): Color {
    if (contrastRatio(accent, background) >= 4.5f) return accent
    val target = readableThemeForeground(themeForeground, background)
    var low = 0f
    var high = 1f
    repeat(18) {
        val amount = (low + high) / 2f
        val candidate = compositeColor(target, accent, amount)
        if (contrastRatio(candidate, background) >= 4.5f) high = amount else low = amount
    }
    return compositeColor(target, accent, high)
}

/** Composite every representative scene region with the actual translucent paper opacity. */
private fun workspaceBackgroundSamples(
    preset: ThemePreset,
    sceneColors: List<Color>,
    paneOpacity: Float
): List<Color> {
    val opacity = workspaceSurfaceColor(preset.surface, paneOpacity.toInt(), true).alpha
    val backdrops = sceneColors.ifEmpty { listOf(preset.background) }
    return backdrops.map { compositeColor(preset.surface, it, opacity) }
}

/** Select a theme-hued foreground that maximizes its worst contrast across all sampled regions. */
private fun readableThemeForegroundAcross(
    preferred: Color,
    backgrounds: List<Color>,
    minimumRatio: Float = 4.5f
): Color {
    if (backgrounds.isEmpty()) return preferred
    fun worst(candidate: Color) = backgrounds.minOf { contrastRatio(candidate, it) }
    if (worst(preferred) >= minimumRatio) return preferred
    val black = Color(0xFF101318)
    val white = Color.White
    val target = if (worst(white) >= worst(black)) white else black
    if (worst(target) < minimumRatio) return target
    var low = 0f
    var high = 1f
    repeat(20) {
        val amount = (low + high) / 2f
        val candidate = compositeColor(target, preferred, amount)
        if (worst(candidate) >= minimumRatio) high = amount else low = amount
    }
    return compositeColor(target, preferred, high)
}

/** Keep selected accents distinct from unselected text while meeting contrast in the target region. */
private fun ensureReadableAccentAcross(
    accent: Color,
    backgrounds: List<Color>,
    themeForeground: Color
): Color {
    if (backgrounds.isEmpty()) return accent
    fun worst(candidate: Color) = backgrounds.minOf { contrastRatio(candidate, it) }
    if (worst(accent) >= 4.5f) return accent
    val target = readableThemeForegroundAcross(themeForeground, backgrounds)
    if (worst(target) < 4.5f) return target
    var low = 0f
    var high = 1f
    repeat(20) {
        val amount = (low + high) / 2f
        val candidate = compositeColor(target, accent, amount)
        if (worst(candidate) >= 4.5f) high = amount else low = amount
    }
    return compositeColor(target, accent, high)
}

/**
 * Samples the same four velvet palette stops used by Gemini's GLES renderer.
 * These values also drive Compose contrast calculations, so text remains
 * readable against the actual rendered backdrop rather than the retired sky scene.
 */
private fun sceneColorsForSolarTime(scenePreset: ScenePreset, now: LocalDateTime): List<Color> {
    val hour = now.hour + now.minute / 60f + now.second / 3600f
    fun mix(a: Color, b: Color, amount: Float): Color {
        val t = amount.coerceIn(0f, 1f)
        return Color(
            red = a.red + (b.red - a.red) * t,
            green = a.green + (b.green - a.green) * t,
            blue = a.blue + (b.blue - a.blue) * t,
            alpha = 1f
        )
    }
    return when {
        hour in 5f..8f -> {
            val t = (hour - 5f) / 3f
            listOf(
                mix(Color(0xFF0D0514), Color(0xFF240A1C), t),
                mix(Color(0xFF29081A), Color(0xFF520B24), t),
                mix(Color(0xFF14050D), Color(0xFF380F17), t),
                Color(0xFFF2B89E)
            )
        }
        hour in 8f..16.5f -> listOf(
            Color(0xFF1F081A), Color(0xFF420D21),
            Color(0xFF1C0512), Color(0xFFFFE0CC)
        )
        hour in 16.5f..19.5f -> {
            val t = (hour - 16.5f) / 3f
            listOf(
                mix(Color(0xFF1F081A), Color(0xFF100517), t),
                mix(Color(0xFF570F1F), Color(0xFF31081C), t),
                mix(Color(0xFF3D0F0F), Color(0xFF12030D), t),
                Color(0xFFFAA685)
            )
        }
        else -> listOf(
            Color(0xFF080314), Color(0xFF1C0517),
            Color(0xFF0D030A), Color(0xFFD1D6FA)
        )
    }
}

private fun adaptiveWorkspaceBackground(preset: ThemePreset, sceneColors: List<Color>, paneOpacity: Float): Color {
    val backdrop = when {
        sceneColors.isEmpty() -> preset.background
        sceneColors.size == 1 -> sceneColors.first()
        else -> {
            val weights = floatArrayOf(0.38f, 0.22f, 0.24f, 0.16f)
            val total = weights.take(sceneColors.size.coerceAtMost(weights.size)).sum()
            Color(
                red = sceneColors.take(4).mapIndexed { index, color -> color.red * weights[index] }.sum() / total,
                green = sceneColors.take(4).mapIndexed { index, color -> color.green * weights[index] }.sum() / total,
                blue = sceneColors.take(4).mapIndexed { index, color -> color.blue * weights[index] }.sum() / total,
                alpha = 1f
            )
        }
    }
    val paperOpacity = workspaceSurfaceColor(preset.surface, paneOpacity.toInt(), true).alpha
    return compositeColor(preset.surface, backdrop, paperOpacity)
}

@Composable
private fun WorkspaceTheme(
    preset: ThemePreset,
    paneTransparency: Float,
    sceneColors: List<Color>,
    content: @Composable () -> Unit
) {
    val backgroundSamples = workspaceBackgroundSamples(preset, sceneColors, paneTransparency)
    val foreground = readableThemeForegroundAcross(preset.onBackground, backgroundSamples)
    val adaptiveSurface = preset.surface
    val adaptiveSurfaceVariant = preset.surfaceVariant
    // Standard native screens use opaque theme surfaces; their semantic text colors
    // must be contrasted against their own containers, not the changing scenic backdrop.
    val surfaceForeground = readableThemeForeground(preset.onSurface, adaptiveSurface)
    val surfaceMuted = readableThemeForegroundAcross(
        preset.onSurfaceVariant,
        listOf(adaptiveSurface, adaptiveSurfaceVariant)
    )
    val surfaceOutline = readableThemeColor(preset.outline, adaptiveSurface, 3f)
    val surfaceOutlineVariant = readableThemeColor(
        compositeColor(preset.outline, adaptiveSurface, 0.65f),
        adaptiveSurface,
        1.5f
    )
    val primary = ensureReadableAccentAcross(preset.primary, listOf(adaptiveSurface), surfaceForeground)
    val secondary = ensureReadableAccentAcross(preset.secondary, listOf(adaptiveSurface), surfaceForeground)
    val primaryContainerColor = compositeColor(primary, adaptiveSurface, if (!preset.light) 0.28f else 0.16f)
    val secondaryContainerColor = compositeColor(secondary, adaptiveSurface, if (!preset.light) 0.30f else 0.20f)
    val onPrimaryContainerColor = readableThemeForegroundAcross(preset.onSurface, listOf(primaryContainerColor))
    val onSecondaryContainerColor = readableThemeForegroundAcross(preset.onSurface, listOf(secondaryContainerColor))
    // Preserve each preset's own border colors while enforcing visible contrast.
    val outline = surfaceOutline
    val outlineVariant = surfaceOutlineVariant
    val onAccent = bestReadableForeground(primary)
    // Error text appears on opaque settings/dialog surfaces as well as in the workspace.
    // Resolve its light/dark variant from the actual opaque surface, never the 3D scene.
    val surfaceIsLight = colorLuminance(adaptiveSurface) >= 0.179f
    val errorColor = if (surfaceIsLight) Color(0xFFB3261E) else Color(0xFFFFB4AB)
    val common = if (surfaceIsLight) {
        lightColorScheme(
            primary = primary,
            onPrimary = onAccent,
            primaryContainer = primaryContainerColor,
            onPrimaryContainer = onPrimaryContainerColor,
            secondary = secondary,
            onSecondary = bestReadableForeground(secondary),
            secondaryContainer = secondaryContainerColor,
            onSecondaryContainer = onSecondaryContainerColor,
            tertiary = secondary,
            onTertiary = bestReadableForeground(secondary),
            // Semantic Material surfaces stay opaque. Workspace transparency is
            // rendered only by the explicit paper layer, never inherited by dialogs.
            background = preset.background,
            onBackground = foreground,
            surface = adaptiveSurface,
            onSurface = surfaceForeground,
            surfaceVariant = adaptiveSurfaceVariant,
            onSurfaceVariant = surfaceMuted,
            surfaceTint = primary,
            inverseSurface = surfaceForeground,
            inverseOnSurface = adaptiveSurface,
            error = errorColor,
            onError = Color.White,
            outline = outline,
            outlineVariant = outlineVariant
        )
    } else {
        darkColorScheme(
            primary = primary,
            onPrimary = onAccent,
            primaryContainer = primaryContainerColor,
            onPrimaryContainer = onPrimaryContainerColor,
            secondary = secondary,
            onSecondary = bestReadableForeground(secondary),
            secondaryContainer = secondaryContainerColor,
            onSecondaryContainer = onSecondaryContainerColor,
            tertiary = secondary,
            onTertiary = bestReadableForeground(secondary),
            // Semantic Material surfaces stay opaque. Workspace transparency is
            // rendered only by the explicit paper layer, never inherited by dialogs.
            background = preset.background,
            onBackground = foreground,
            surface = adaptiveSurface,
            onSurface = surfaceForeground,
            surfaceVariant = adaptiveSurfaceVariant,
            onSurfaceVariant = surfaceMuted,
            surfaceTint = primary,
            inverseSurface = surfaceForeground,
            inverseOnSurface = adaptiveSurface,
            error = errorColor,
            onError = Color.White,
            outline = outline,
            outlineVariant = outlineVariant
        )
    }
    MaterialTheme(colorScheme = common, typography = DroidPyTypography.ui, content = content)
}

@Composable
private fun WorkspaceFoundation(
    preset: ThemePreset,
    onPresetChange: (ThemePreset) -> Unit,
    scenePreset: ScenePreset,
    sceneColors: List<Color>,
    onSceneChange: (ScenePreset) -> Unit,
    paneOpacity: Float,
    onPaneOpacityChange: (Float) -> Unit,
    runtimeReady: Boolean,
    runtimeStartupComplete: Boolean,
    termuxRuntimeManager: TermuxRuntimeManager,
    termuxRuntimeStatus: String,
    onShareCrashReport: () -> Unit
) {
    val effectiveLight = colorLuminance(adaptiveWorkspaceBackground(preset, sceneColors, paneOpacity)) >= 0.179f
    // The renderer exposes separate scene palette stops. Give the editor and
    // terminal their own regional foreground/accent profile instead of making
    // both panes inherit one averaged screen-wide foreground.
    val editorSceneColor = sceneColors.getOrNull(1) ?: preset.background
    val terminalSceneColor = sceneColors.getOrNull(2) ?: preset.background
    val editorEffectiveBackground = adaptiveWorkspaceBackground(preset, listOf(editorSceneColor), paneOpacity)
    val terminalEffectiveBackground = adaptiveWorkspaceBackground(preset, listOf(terminalSceneColor), paneOpacity)
    val editorSamples = workspaceBackgroundSamples(preset, listOf(editorSceneColor), paneOpacity)
    val terminalSamples = workspaceBackgroundSamples(preset, listOf(terminalSceneColor), paneOpacity)
    val editorForeground = readableThemeForegroundAcross(preset.onBackground, editorSamples)
    val terminalForeground = readableThemeForegroundAcross(preset.onBackground, terminalSamples)
    val editorMuted = readableThemeForegroundAcross(preset.onSurfaceVariant, editorSamples)
    val terminalMuted = readableThemeForegroundAcross(preset.onSurfaceVariant, terminalSamples)
    val baseColorScheme = MaterialTheme.colorScheme
    val editorPrimary = ensureReadableAccentAcross(preset.primary, editorSamples, editorForeground)
    val terminalPrimary = ensureReadableAccentAcross(preset.primary, terminalSamples, terminalForeground)
    val editorColors = baseColorScheme.copy(
        primary = editorPrimary,
        onPrimary = bestReadableForeground(editorPrimary),
        secondary = ensureReadableAccent(preset.secondary, editorEffectiveBackground, preset.onBackground),
        onBackground = editorForeground,
        onSurface = editorForeground,
        onSurfaceVariant = editorMuted,
        error = ensureReadableAccentAcross(baseColorScheme.error, editorSamples, editorForeground),
        // Workspace paper is rendered separately; editor dialogs must inherit an opaque theme.
        background = preset.surface,
        outline = compositeColor(editorForeground, editorEffectiveBackground, 0.30f),
        outlineVariant = compositeColor(editorForeground, editorEffectiveBackground, 0.17f)
    )
    val terminalColors = baseColorScheme.copy(
        primary = terminalPrimary,
        onPrimary = bestReadableForeground(terminalPrimary),
        secondary = ensureReadableAccent(preset.secondary, terminalEffectiveBackground, preset.onBackground),
        onBackground = terminalForeground,
        onSurface = terminalForeground,
        onSurfaceVariant = terminalMuted,
        error = ensureReadableAccentAcross(baseColorScheme.error, terminalSamples, terminalForeground),
        // Terminal transparency belongs to the renderer, not MaterialTheme surfaces.
        background = preset.surface,
        outline = compositeColor(terminalForeground, terminalEffectiveBackground, 0.30f),
        outlineVariant = compositeColor(terminalForeground, terminalEffectiveBackground, 0.17f)
    )
    val defaultSource = "# 歡迎使用 DroidPy ${org.droidpy.next.BuildConfig.VERSION_NAME}\n\nprint(\"Hello, DroidPy!\")"
    val appContext = LocalContext.current
    val workspaceSession = remember(appContext) { NativeWorkspaceSession(appContext) }
    var workspaceState by remember { mutableStateOf<NativeWorkspaceSession.State?>(null) }
    var workspaceLoadComplete by remember { mutableStateOf(false) }
    var source by remember { mutableStateOf(defaultSource) }
    val editorPreferences = remember(appContext) { appContext.getSharedPreferences("droidpy_editor", android.content.Context.MODE_PRIVATE) }
    var editorFontSize by remember { mutableStateOf(editorPreferences.getInt("font_size", 14)) }
    var editorTabSize by remember { mutableStateOf(editorPreferences.getInt("tab_size", 4)) }
    var editorSymbolBar by remember { mutableStateOf(editorPreferences.getBoolean("symbol_bar", true)) }
    var editorStatus by remember { mutableStateOf("正在載入本機工作區…") }
    LaunchedEffect(workspaceSession) {
        try {
            val opened = withContext(Dispatchers.IO) {
                workspaceSession.open(defaultSource)
            }
            when (opened) {
                is NativeWorkspaceSession.OpenResult.Ready -> {
                    workspaceState = opened.state
                    source = opened.state.draft.content
                    editorStatus = when {
                        opened.state.recoveredUnsavedDraft -> "已復原草稿"
                        opened.state.recoveryConflict -> "草稿已保留，待確認"
                        else -> "已載入"
                    }
                }
                is NativeWorkspaceSession.OpenResult.Failed -> {
                    editorStatus = "本機保存初始化失敗：${opened.reason}"
                }
            }
        } catch (error: Exception) {
            editorStatus = "本機保存初始化失敗：${error.message ?: error.javaClass.simpleName}"
            Log.e("DroidPyWorkspace", "workspace_open_failed type=${error.javaClass.simpleName}", error)
        } finally {
            workspaceLoadComplete = true
        }
    }
    val saveScope = rememberCoroutineScope()
    val autosaveDraft = workspaceState?.draft?.withContent(source)
    val lifecycleOwner = LocalLifecycleOwner.current
    val latestAutosaveDraft = rememberUpdatedState(autosaveDraft)
    var settingsTool by remember { mutableStateOf<String?>(null) }
    val latestSettingsTool = rememberUpdatedState(settingsTool)
    var showNewFileDialog by remember { mutableStateOf(false) }
    var showSaveDialog by remember { mutableStateOf(false) }
    var showOverwriteSaveDialog by remember { mutableStateOf(false) }
    var saveFileName by remember { mutableStateOf("main.py") }
    var pendingSavePath by remember { mutableStateOf("") }
    var saveDialogBusy by remember { mutableStateOf(false) }
    var saveDialogMessage by remember { mutableStateOf("") }
    var showCrawlerBrowser by remember { mutableStateOf(false) }
    var pendingCrawlerInterventionId by remember { mutableStateOf<String?>(null) }
    var crawlerBrowserInitialUrl by remember { mutableStateOf<String?>(null) }
    var crawlerBrowserReason by remember { mutableStateOf<String?>(null) }
    val closeCrawlerBrowser: () -> Unit = {
        val requestId = pendingCrawlerInterventionId
        if (requestId != null) {
            saveScope.launch {
                runCatching { termuxRuntimeManager.gateway.respondCrawlerIntervention(requestId, null) }
            }
        }
        pendingCrawlerInterventionId = null
        crawlerBrowserInitialUrl = null
        crawlerBrowserReason = null
        showCrawlerBrowser = false
    }
    var showExamples by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var showProjectFiles by remember { mutableStateOf(false) }
    var settingsInitialCategory by remember { mutableStateOf<String?>(null) }
    var storageRefreshKey by remember { mutableStateOf(0) }
    var lastSharedStorageAccess by remember(appContext) {
        mutableStateOf(hasDroidPySharedStorageAccess(appContext))
    }
    var storageCleanupBusy by remember { mutableStateOf(false) }
    var storageCleanupMessage by remember { mutableStateOf("") }
    val storagePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        lastSharedStorageAccess = hasDroidPySharedStorageAccess(appContext)
        storageRefreshKey++
    }

    // Ask for shared-storage access on first launch instead of silently leaving
    // the file manager without the permission it needs.
    var storagePermissionPrompted by remember {
        mutableStateOf(appContext.getSharedPreferences("droidpy_storage", Context.MODE_PRIVATE)
            .getBoolean("permission_prompted", false))
    }
    LaunchedEffect(storagePermissionPrompted) {
        if (!storagePermissionPrompted) {
            val readGranted = androidx.core.content.ContextCompat.checkSelfPermission(
                appContext, android.Manifest.permission.READ_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
            val writeGranted = androidx.core.content.ContextCompat.checkSelfPermission(
                appContext, android.Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
            if (!readGranted || !writeGranted) {
                appContext.getSharedPreferences("droidpy_storage", Context.MODE_PRIVATE)
                    .edit().putBoolean("permission_prompted", true).apply()
                storagePermissionPrompted = true
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                    appContext.applicationInfo.targetSdkVersion >= Build.VERSION_CODES.R) {
                    val permissionIntent = Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:${appContext.packageName}")
                    )
                    try { appContext.startActivity(permissionIntent) }
                    catch (_: Exception) {
                        appContext.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                    }
                } else {
                    storagePermissionLauncher.launch(
                        arrayOf(
                            android.Manifest.permission.READ_EXTERNAL_STORAGE,
                            android.Manifest.permission.WRITE_EXTERNAL_STORAGE
                        )
                    )
                }
            } else {
                storagePermissionPrompted = true
            }
        }
    }
    var updaterDownloadState by remember { mutableStateOf(NativeUpdaterDownloadState()) }
    var downloadedApkName by remember { mutableStateOf<String?>(null) }
    var newFileName by remember { mutableStateOf("") }
    // Keep startup on the editor; recovery prompts are shown only after terminal runtime health checks.
    var showEditor by remember { mutableStateOf(true) }

    val openPythonDocumentLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            saveScope.launch {
                editorStatus = "正在載入外部 Python 檔案…"
                try {
                    val imported = withContext(Dispatchers.IO) {
                        val displayName = appContext.contentResolver.query(
                            uri,
                            arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                            null, null, null
                        )?.use { cursor ->
                            if (cursor.moveToFirst()) cursor.getString(0) else null
                        } ?: "imported.py"
                        require(displayName.endsWith(".py", ignoreCase = true)) {
                            "請選擇副檔名為 .py 的 Python 檔案"
                        }
                        val content = appContext.contentResolver.openInputStream(uri)?.use { input ->
                            String(input.readBytes(), Charsets.UTF_8).removePrefix("\uFEFF")
                        } ?: error("無法讀取所選檔案")
                        displayName to content
                    }
                    val currentDraft = autosaveDraft ?: error("編輯工作區尚未就緒")
                    val currentState = workspaceState ?: error("編輯工作區尚未就緒")
                    val stem = imported.first.removeSuffix(".py")
                    var candidate = imported.first
                    var suffix = 1
                    while (currentState.snapshot.files.any { it.name.equals(candidate, ignoreCase = true) }) {
                        candidate = "${stem}_${suffix++}.py"
                    }
                    termuxRuntimeManager.terminalHostOrNull()?.logDiagnostic(
                        "EditorFileOpen",
                        "import_started name=${candidate} contentChars=${imported.second.length}"
                    )
                    when (val created = withContext(Dispatchers.IO) {
                        workspaceSession.createFile(
                            requestedName = candidate,
                            currentDraft = currentDraft,
                            savedAtMillis = System.currentTimeMillis(),
                            initialContent = imported.second
                        )
                    }) {
                        is NativeWorkspaceSession.OpenResult.Ready -> {
                            workspaceState = created.state
                            source = created.state.draft.content
                            editorStatus = "已載入 ${candidate}（原始檔案未修改）"
                            showEditor = true
                            showSettings = false
                            showProjectFiles = false
                            termuxRuntimeManager.terminalHostOrNull()?.logDiagnostic(
                                "EditorFileOpen",
                                "import_committed fileId=${created.state.draft.fileId} name=${created.state.draft.fileName} contentChars=${created.state.draft.content.length}"
                            )
                        }
                        is NativeWorkspaceSession.OpenResult.Failed -> {
                            editorStatus = "匯入失敗：${created.reason}"
                            termuxRuntimeManager.terminalHostOrNull()?.logDiagnostic(
                                "EditorFileOpen",
                                "import_failed reason=${created.reason}"
                            )
                        }
                    }
                } catch (error: Exception) {
                    editorStatus = "開啟 Python 檔案失敗：${error.message ?: error.javaClass.simpleName}"
                }
            }
        }
    }

    LaunchedEffect(autosaveDraft) {
        val draft = autosaveDraft ?: return@LaunchedEffect
        if (!draft.isDirty) return@LaunchedEffect
        delay(350)
        val persisted = withContext(Dispatchers.IO) {
            workspaceSession.persistDraft(draft)
        }
        editorStatus = if (persisted) "草稿已暫存" else "草稿暫存失敗"
    }

    DisposableEffect(lifecycleOwner, workspaceSession) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                latestAutosaveDraft.value?.let { draft ->
                    saveScope.launch(Dispatchers.IO) {
                        workspaceSession.persistDraft(draft)
                    }
                }
            } else if (event == Lifecycle.Event.ON_RESUME) {
                val currentStorageAccess = hasDroidPySharedStorageAccess(appContext)
                if (currentStorageAccess != lastSharedStorageAccess) {
                    lastSharedStorageAccess = currentStorageAccess
                    storageRefreshKey++
                }
                if (latestSettingsTool.value == "storage") storageRefreshKey++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    // Keep startup/version diagnostics out of the user's interactive terminal.
    var terminal by remember { mutableStateOf("") }
    var terminalColumns by remember { mutableStateOf(80) }
    var terminalRows by remember { mutableStateOf(24) }
    var isRunning by remember { mutableStateOf(false) }
    // Keep elapsed time in the workspace owner so switching Editor/Terminal
    // cannot restart the timer when the terminal pane is recreated.
    var scriptStartedAtElapsedMs by remember { mutableStateOf<Long?>(null) }
    var completedScriptDurationMs by remember { mutableStateOf<Long?>(null) }
    // All non-script terminal work shares an activity clock owned by the workspace.
    // The clock survives NativeTerminalScreen disposal when users switch panes.
    var terminalActivityStartedAtElapsedMs by remember { mutableStateOf<Long?>(null) }
    var completedTerminalActivityDurationMs by remember { mutableStateOf<Long?>(null) }
    val onTerminalActivityStarted: (Long) -> Unit = { startedAt ->
        if (scriptStartedAtElapsedMs == null && terminalActivityStartedAtElapsedMs == null) {
            terminalActivityStartedAtElapsedMs = startedAt
            completedTerminalActivityDurationMs = null
        }
    }
    val onTerminalActivityFinished: (Long) -> Unit = { startedAt ->
        if (terminalActivityStartedAtElapsedMs == startedAt) {
            completedTerminalActivityDurationMs =
                (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0L)
            terminalActivityStartedAtElapsedMs = null
        }
    }
    val onTerminalActivityDurationCleared: () -> Unit = {
        if (terminalActivityStartedAtElapsedMs == null) {
            completedTerminalActivityDurationMs = null
        }
    }
    // The run request owns the whole check -> initialize -> execute sequence.
    // It lives in the workspace composition, not the disposable terminal pane.
    var isRunRequestPending by remember { mutableStateOf(false) }
    var isWaitingForRuntimeRun by remember { mutableStateOf(false) }
    var queuedRunAtElapsedMs by remember { mutableStateOf<Long?>(null) }
    var activeRunRequestStartedAtElapsedMs by remember { mutableStateOf<Long?>(null) }
    var isInitializingPython by remember { mutableStateOf(false) }
    var isRunStopRequested by remember { mutableStateOf(false) }
    var pythonHealthRefreshKey by remember { mutableStateOf(0) }
    var isPaused by remember { mutableStateOf(false) }
    var runNavigationRequestedAtElapsedMs by remember { mutableStateOf<Long?>(null) }

    // Measure the first rendered frame after Run requests the terminal pane.
    // The pane switch itself must never wait for draft persistence or runtime health checks.
    LaunchedEffect(showEditor, runNavigationRequestedAtElapsedMs) {
        val requestedAt = runNavigationRequestedAtElapsedMs ?: return@LaunchedEffect
        if (showEditor) {
            runNavigationRequestedAtElapsedMs = null
            return@LaunchedEffect
        }
        withFrameNanos { }
        val elapsedMs = (SystemClock.elapsedRealtime() - requestedAt).coerceAtLeast(0L)
        Log.i("DroidPyNavigation", "runToTerminalFirstFrameMs=$elapsedMs")
        runNavigationRequestedAtElapsedMs = null
    }

    var command by remember { mutableStateOf("") }
    var tabletSplitEnabled by remember { mutableStateOf(true) }
    var splitRatio by remember { mutableStateOf(0.58f) }

    // Every run is a single queued operation: save the exact draft, verify the
    // runtime, initialize if needed, then continue with this same saved snapshot.
    val onRunOrStopScript: () -> Unit = {
        if (isRunRequestPending && !isRunning) {
            isRunStopRequested = true
            if (isWaitingForRuntimeRun) {
                isWaitingForRuntimeRun = false
                queuedRunAtElapsedMs = null
                isRunRequestPending = false
                isRunStopRequested = false
                activeRunRequestStartedAtElapsedMs = null
                terminal += "\\nDroidPy 已取消等待中的執行要求。\\n"
                termuxRuntimeManager.terminalHostOrNull()?.logDiagnostic(
                    "RunAction", "request_cancelled phase=startup_wait"
                )
            } else {
                terminal += "\\nDroidPy 正在取消執行要求…\\n"
                termuxRuntimeManager.terminalHostOrNull()?.logDiagnostic(
                    "RunAction", "request_cancelled phase=preflight"
                )
            }
        } else if (isRunning) {
            if (!isRunStopRequested) {
                isRunStopRequested = true
                termuxRuntimeManager.terminalHostOrNull()?.logDiagnostic(
                    "RunAction", "stop_requested phase=execution"
                )
                saveScope.launch {
                    try {
                        termuxRuntimeManager.gateway.post("/stop")
                        terminal += "DroidPy 已送出停止要求。\n"
                    } catch (error: Exception) {
                        terminal += "\\nDroidPy 停止失敗：${error.message}\\n"
                    }
                }
            }
        } else if (!isRunRequestPending) {
            val requestStartedAt = SystemClock.elapsedRealtime()
            activeRunRequestStartedAtElapsedMs = requestStartedAt
            isRunStopRequested = false
            isRunRequestPending = true
            val draft = autosaveDraft
            termuxRuntimeManager.terminalHostOrNull()?.logDiagnostic(
                "RunAction",
                "request_accepted runtimeReady=$runtimeReady workspaceReady=${draft != null}"
            )
            if (draft == null || !runtimeReady) {
                // Do not discard a valid tap during app startup. Hold exactly one
                // request until both the workspace snapshot and native runtime exist.
                isWaitingForRuntimeRun = true
                queuedRunAtElapsedMs = requestStartedAt
                runNavigationRequestedAtElapsedMs = queuedRunAtElapsedMs
                showEditor = false
                val message = "request_queued runtimeReady=$runtimeReady runtimeStartupComplete=$runtimeStartupComplete workspaceReady=${draft != null} workspaceLoadComplete=$workspaceLoadComplete"
                Log.i("DroidPyRunQueue", message)
                terminal += "\nDroidPy 正在等待工作區與 Termux 環境就緒，準備接續執行…\n"
            } else {
                // The pending state renders Stop immediately; persistence and runtime
                // checks continue asynchronously without delaying the first UI response.
                runNavigationRequestedAtElapsedMs = requestStartedAt
                showEditor = false
                saveScope.launch {
                    try {
                        val saved = withContext(Dispatchers.IO) {
                            workspaceSession.saveDraft(draft, System.currentTimeMillis())
                        }
                        val committed = when (saved) {
                            is NativeWorkspaceSession.SaveResult.Saved -> saved.state
                            NativeWorkspaceSession.SaveResult.Conflict -> error("檔案版本衝突，草稿已保留；請先處理衝突再執行。")
                            is NativeWorkspaceSession.SaveResult.Failed -> error(saved.reason)
                        }
                        val draftSavedMs = (SystemClock.elapsedRealtime() - requestStartedAt).coerceAtLeast(0L)
                        termuxRuntimeManager.terminalHostOrNull()?.logDiagnostic(
                            "RunAction", "phase=draft_saved elapsedMs=$draftSavedMs"
                        )
                        if (isRunStopRequested) {
                            terminal += "DroidPy 執行要求已取消。\\n"
                            return@launch
                        }
                        workspaceState = committed
                        source = committed.draft.content
                        val staged = JSONArray()
                        committed.snapshot.files.forEach { file ->
                            staged.put(JSONObject().put("name", file.name).put("content", file.content))
                        }

                        val health = termuxRuntimeManager.gateway.pythonHealth()
                        val healthCompletedMs = (SystemClock.elapsedRealtime() - requestStartedAt).coerceAtLeast(0L)
                        termuxRuntimeManager.terminalHostOrNull()?.logDiagnostic(
                            "RunAction",
                            "phase=python_health_complete elapsedMs=$healthCompletedMs hasPython=${health.optBoolean("hasPython")}"
                        )
                        if (isRunStopRequested) {
                            terminal += "DroidPy 執行要求已取消。\\n"
                            return@launch
                        }
                        // The button already shows Stop from request acceptance.
                        // isRunning now marks the actual runtime/initialization phase.
                        scriptStartedAtElapsedMs = SystemClock.elapsedRealtime()
                        completedScriptDurationMs = null
                        isRunning = true
                        isPaused = false
                        if (!health.optBoolean("hasPython")) {
                            isInitializingPython = true
                            terminal = (terminal +
                                "\nDroidPy 正在準備執行 ${committed.draft.fileName}。\n" +
                                "Python 環境尚未就緒，開始自動初始化…\n").takeLast(120000)
                            Log.i("DroidPyInit", "Run queued; starting bridge-managed Python initialization")
                            val initExitCode = termuxRuntimeManager.gateway.initializePython { output ->
                                terminal = (terminal + output).takeLast(120000)
                            }
                            if (isRunStopRequested || initExitCode == -1) {
                                terminal = (terminal + "\nDroidPy 程式已停止。\n").takeLast(120000)
                                return@launch
                            }
                            if (initExitCode != 0) {
                                error("Python 初始化失敗（exit code $initExitCode），原腳本尚未執行。")
                            }
                            val verifiedHealth = termuxRuntimeManager.gateway.pythonHealth()
                            if (!verifiedHealth.optBoolean("hasPython")) {
                                error("初始化指令已結束，但 Python／pip／初始化標記尚未通過健康檢查；原腳本尚未執行。")
                            }
                            val version = verifiedHealth.optString("pythonVersion").takeIf { it.isNotBlank() }
                                ?: "Python"
                            isInitializingPython = false
                            pythonHealthRefreshKey++
                            terminal = (terminal +
                                "\nDroidPy $version 已就緒，現在接續執行 ${committed.draft.fileName}。\n").takeLast(120000)
                        }

                        if (isRunStopRequested) {
                            terminal = (terminal + "\nDroidPy 程式已停止。\n").takeLast(120000)
                            return@launch
                        }
                        isInitializingPython = false
                        terminal = (terminal +
                            "\nDroidPy ${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())} 正在執行 ${committed.draft.fileName}…\n").takeLast(120000)
                        val exitCode = termuxRuntimeManager.gateway.runPython(
                            committed.draft.fileName,
                            staged,
                            columns = terminalColumns,
                            rows = terminalRows,
                            onOutput = { output -> terminal = (terminal + output).takeLast(120000) },
                            onBrowserRequest = { request ->
                                val requestId = request.optString("requestId")
                                if (requestId.isNotBlank()) {
                                    pendingCrawlerInterventionId = requestId
                                    crawlerBrowserInitialUrl = request.optString("url").takeIf { it.isNotBlank() }
                                    crawlerBrowserReason = request.optString("reason").takeIf { it.isNotBlank() }
                                    termuxRuntimeManager.terminalHostOrNull()?.logDiagnostic(
                                        "CrawlerFlow",
                                        "browser_ui_opened host=" + request.optString("host").replace(Regex("[^A-Za-z0-9.-]"), "").take(253) +
                                            " status=" + request.optInt("status", 0)
                                    )
                                    showCrawlerBrowser = true
                                    terminal = (terminal + "\nDroidPy 偵測到網站需要人工登入或驗證，已暫停等待並開啟爬蟲工作台。\n").takeLast(120000)
                                }
                            }
                        )
                        val resultLabel = when (exitCode) {
                            -1 -> "程式已停止"
                            0 -> "程式執行完成"
                            else -> "程式執行失敗（exit code $exitCode）"
                        }
                        terminal = (terminal +
                            "\nDroidPy ${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())} $resultLabel\n").takeLast(120000)
                    } catch (error: Exception) {
                        val failureLabel = if (isInitializingPython) "Python 初始化失敗" else "執行失敗"
                        terminal = (terminal +
                            "\nDroidPy $failureLabel：${error.message ?: error.javaClass.simpleName}\n").takeLast(120000)
                    } finally {
                        isInitializingPython = false
                        completedScriptDurationMs = scriptStartedAtElapsedMs?.let {
                            (SystemClock.elapsedRealtime() - it).coerceAtLeast(0L)
                        } ?: completedScriptDurationMs
                        scriptStartedAtElapsedMs = null
                        isRunning = false
                        isPaused = false
                        isRunStopRequested = false
                        isRunRequestPending = false
                        activeRunRequestStartedAtElapsedMs = null
                    }
                }
            }
        }
    }

    LaunchedEffect(
        isWaitingForRuntimeRun,
        runtimeReady,
        runtimeStartupComplete,
        workspaceLoadComplete,
        autosaveDraft
    ) {
        if (!isWaitingForRuntimeRun) return@LaunchedEffect
        when (org.droidpy.next.runtime.evaluateRunStartup(
            runtimeReady = runtimeReady,
            runtimeStartupComplete = runtimeStartupComplete,
            workspaceReady = autosaveDraft != null,
            workspaceLoadComplete = workspaceLoadComplete
        )) {
            org.droidpy.next.runtime.RunStartupDecision.WAIT -> Unit
            org.droidpy.next.runtime.RunStartupDecision.START -> {
                val waitMs = queuedRunAtElapsedMs?.let {
                    (SystemClock.elapsedRealtime() - it).coerceAtLeast(0L)
                } ?: 0L
                isWaitingForRuntimeRun = false
                queuedRunAtElapsedMs = null
                isRunRequestPending = false
                val message = "request_resumed waitMs=$waitMs"
                termuxRuntimeManager.terminalHostOrNull()?.logDiagnostic("RunQueue", message)
                Log.i("DroidPyRunQueue", message)
                terminal += "\nDroidPy 環境已就緒，接續執行原程式…\n"
                onRunOrStopScript()
            }
            org.droidpy.next.runtime.RunStartupDecision.RUNTIME_FAILED -> {
                val waitMs = queuedRunAtElapsedMs?.let {
                    (SystemClock.elapsedRealtime() - it).coerceAtLeast(0L)
                } ?: 0L
                isWaitingForRuntimeRun = false
                queuedRunAtElapsedMs = null
                isRunRequestPending = false
                val message = "request_aborted reason=runtime_startup_failed waitMs=$waitMs"
                termuxRuntimeManager.terminalHostOrNull()?.logDiagnostic("RunQueue", message)
                Log.e("DroidPyRunQueue", message)
                DroidPyLogStore.append(appContext, "RunQueue", "ERROR", message)
                terminal += "\nDroidPy Termux 初始化失敗，原程式尚未執行。請確認環境狀態後再試。\n"
            }
            org.droidpy.next.runtime.RunStartupDecision.WORKSPACE_FAILED -> {
                val waitMs = queuedRunAtElapsedMs?.let {
                    (SystemClock.elapsedRealtime() - it).coerceAtLeast(0L)
                } ?: 0L
                isWaitingForRuntimeRun = false
                queuedRunAtElapsedMs = null
                isRunRequestPending = false
                val message = "request_aborted reason=workspace_open_failed waitMs=$waitMs"
                termuxRuntimeManager.terminalHostOrNull()?.logDiagnostic("RunQueue", message)
                Log.e("DroidPyRunQueue", message)
                DroidPyLogStore.append(appContext, "RunQueue", "ERROR", message)
                terminal += "\nDroidPy 工作區載入失敗，原程式尚未執行。請重新開啟工作區後再試。\n"
            }
        }
    }

    val onPauseOrResumeScript: () -> Unit = {
        if (isRunning) saveScope.launch {
            try {
                val nextPaused = !isPaused
                termuxRuntimeManager.gateway.post(
                    if (nextPaused) "/pause" else "/resume"
                )
                isPaused = nextPaused
                terminal += if (nextPaused) "\nDroidPy 已暫停執行。\n" else "\nDroidPy 已繼續執行。\n"
            } catch (error: Exception) {
                terminal += "\nDroidPy 暫停／繼續失敗：${error.message}\n"
            }
        }
    }
    val openSaveDialog: () -> Unit = {
        saveFileName = workspaceState?.draft?.fileName?.takeIf { it.isNotBlank() } ?: "main.py"
        saveDialogMessage = ""
        showSaveDialog = true
    }
    val writeEditorCode: suspend (String) -> Unit = { requestedPath ->
            try {
                // Save only the editor source to shared internal storage /DroidPy.
                // The workspace snapshot and terminal transcript are deliberately untouched.
                val rootListing = storageRequest(
                    termuxRuntimeManager.endpoint, termuxRuntimeManager.token,
                    "/sdcard/list?path="
                )
                val rootEntries = rootListing.optJSONArray("entries")
                val projectFolderExists = (0 until (rootEntries?.length() ?: 0)).any { index ->
                    rootEntries?.optJSONObject(index)?.let {
                        it.optBoolean("isDir") && it.optString("name") == "DroidPy"
                    } == true
                }
                if (!projectFolderExists) {
                    storageRequest(
                        termuxRuntimeManager.endpoint, termuxRuntimeManager.token,
                        "/sdcard/mkdir", "POST", JSONObject().put("path", "DroidPy")
                    )
                }
                storageRequest(
                    termuxRuntimeManager.endpoint, termuxRuntimeManager.token,
                    "/sdcard/write", "POST",
                    JSONObject().put("path", requestedPath).put("content", source)
                )
                editorStatus = "已儲存至 $requestedPath"
                showSaveDialog = false
                showOverwriteSaveDialog = false
                pendingSavePath = ""
            } catch (error: Exception) {
                saveDialogMessage = "儲存失敗：${error.message ?: error.javaClass.simpleName}"
                editorStatus = saveDialogMessage
            }
    }
    val confirmSaveDialog: () -> Unit = confirmSaveDialog@{
        val rawName = saveFileName.trim()
        if (rawName.isBlank()) {
            saveDialogMessage = "請輸入檔案名稱"
            return@confirmSaveDialog
        }
        if (rawName.contains('/') || rawName.contains('\\') || rawName.contains("..") ||
            rawName.any { it.isISOControl() }) {
            saveDialogMessage = "檔名不可包含路徑或特殊控制字元"
            return@confirmSaveDialog
        }
        val safeName = if (rawName.endsWith(".py", ignoreCase = true)) rawName else "$rawName.py"
        val targetPath = "DroidPy/$safeName"
        saveScope.launch {
            saveDialogBusy = true
            saveDialogMessage = ""
            try {
                val rootListing = storageRequest(
                    termuxRuntimeManager.endpoint, termuxRuntimeManager.token,
                    "/sdcard/list?path="
                )
                val rootEntries = rootListing.optJSONArray("entries")
                val projectFolderExists = (0 until (rootEntries?.length() ?: 0)).any { index ->
                    rootEntries?.optJSONObject(index)?.let {
                        it.optBoolean("isDir") && it.optString("name") == "DroidPy"
                    } == true
                }
                if (!projectFolderExists) {
                    storageRequest(
                        termuxRuntimeManager.endpoint, termuxRuntimeManager.token,
                        "/sdcard/mkdir", "POST", JSONObject().put("path", "DroidPy")
                    )
                }
                val listing = storageRequest(
                    termuxRuntimeManager.endpoint, termuxRuntimeManager.token,
                    "/sdcard/list?path=DroidPy"
                )
                val entries = listing.optJSONArray("entries")
                val exists = (0 until (entries?.length() ?: 0)).any { index ->
                    entries?.optJSONObject(index)?.optString("name") == safeName
                }
                if (exists) {
                    pendingSavePath = targetPath
                    showOverwriteSaveDialog = true
                } else {
                    writeEditorCode(targetPath)
                }
            } catch (error: Exception) {
                saveDialogMessage = "無法檢查儲存位置：${error.message ?: error.javaClass.simpleName}"
            } finally {
                saveDialogBusy = false
            }
        }
    }

    // One coordinator arbitrates gestures across the workspace and every settings surface.
    val gestureCoordinator = remember { GestureCoordinator() }
    DisposableEffect(lifecycleOwner, gestureCoordinator) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) gestureCoordinator.cancelAll()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            gestureCoordinator.cancelAll()
        }
    }

    BoxWithAdaptiveLayout { isWide ->
        val systemBackEdgeWidthPx = with(LocalDensity.current) {
            GesturePolicy.EDGE_BACK_WIDTH_DP.dp.toPx()
        }
        // Resolve the hosting Activity from the current Android context. This
        // composable is a top-level function, not a MainActivity member.
        val hostActivity = LocalContext.current as? ComponentActivity
        val appContext = LocalContext.current
        val rootExitGate = remember { DoubleBackExitGate() }
        val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
        val useLandscapeSplit = shouldUseLandscapeSplit(isWide, tabletSplitEnabled, isLandscape)
        LaunchedEffect(showNewFileDialog, showExamples, showCrawlerBrowser, showProjectFiles, settingsTool, showSettings, showEditor) {
            rootExitGate.reset()
        }
        // Back first closes the active surface / returns from terminal to editor.
        // Only two consecutive Back presses at the root workspace exit the app.
        WorkspaceBackHandler(enabled = true) {
            traceAppExit(
                appContext,
                "android_back_handler_entered",
                "showNewFileDialog=$showNewFileDialog showExamples=$showExamples showProjectFiles=$showProjectFiles showCrawlerBrowser=$showCrawlerBrowser settingsToolOpen=${settingsTool != null} showSettings=$showSettings showEditor=$showEditor useLandscapeSplit=$useLandscapeSplit"
            )
            when {
                showNewFileDialog -> { showNewFileDialog = false; rootExitGate.reset() }
                showExamples -> { showExamples = false; rootExitGate.reset() }
                showProjectFiles -> { showProjectFiles = false; rootExitGate.reset() }
                showCrawlerBrowser -> { closeCrawlerBrowser(); rootExitGate.reset() }
                settingsTool != null -> { settingsTool = null; rootExitGate.reset() }
                showSettings -> { showSettings = false; rootExitGate.reset() }
                !useLandscapeSplit && !showEditor -> { showEditor = true; rootExitGate.reset() }
                else -> {
                    val backAtMs = SystemClock.elapsedRealtime()
                    val exitConfirmed = rootExitGate.registerBack(backAtMs)
                    traceAppExit(
                        appContext,
                        if (exitConfirmed) "android_back_second_press_confirmed" else "android_back_first_press_registered",
                        "source=workspace_back_handler timeoutMs=2000 backAtMs=$backAtMs"
                    )
                    if (exitConfirmed) {
                        requestDroidPyExit(hostActivity, appContext, "android_back_handler")
                    } else {
                        android.widget.Toast.makeText(
                            appContext,
                            "再按一次返回鍵即可退出",
                            android.widget.Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        }
        var navigationDragOwned by remember { mutableStateOf(false) }
        var navigationDragDistance by remember { mutableStateOf(0f) }
        var navigationDragHandled by remember { mutableStateOf(false) }
        val navigationDragThreshold = with(LocalDensity.current) { GesturePolicy.NAVIGATION_SWIPE_THRESHOLD_DP.dp.toPx() }
        Box(
            modifier = Modifier.fillMaxSize().pointerInput(isWide, tabletSplitEnabled, systemBackEdgeWidthPx, isLandscape, useLandscapeSplit) {
                detectHorizontalDragGestures(
                    onDragStart = { start ->
                        navigationDragDistance = 0f
                        navigationDragHandled = false
                        val startedAtSystemBackEdge = GesturePolicy.isSystemBackEdge(
                            start.x, size.width.toFloat(), systemBackEdgeWidthPx
                        )
                        navigationDragOwned = GesturePolicy.canStartWorkspaceNavigation(start.x, size.width.toFloat(), systemBackEdgeWidthPx) &&
                            GesturePolicy.allowsWorkspaceNavigationSwipe(isWide, useLandscapeSplit) &&
                            gestureCoordinator.tryAcquire(GestureOwner.WORKSPACE_NAVIGATION)
                        if (startedAtSystemBackEdge) {
                            traceAppExit(
                                appContext,
                                "workspace_edge_pointer_observed",
                                "startX=${start.x} width=${size.width} edgeWidthPx=$systemBackEdgeWidthPx customSwipeAccepted=$navigationDragOwned"
                            )
                        }
                    },
                    onHorizontalDrag = { change, delta ->
                        if (navigationDragOwned &&
                            gestureCoordinator.owns(GestureOwner.WORKSPACE_NAVIGATION) &&
                            !navigationDragHandled) {
                            navigationDragDistance += delta
                            if (navigationDragDistance <= -navigationDragThreshold && showEditor) {
                                showEditor = false
                                navigationDragHandled = true
                            } else if (navigationDragDistance >= navigationDragThreshold && !showEditor) {
                                // First back-swipe from the terminal returns to the editor.
                                showEditor = true
                                navigationDragHandled = true
                            } else if (navigationDragDistance >= navigationDragThreshold && showEditor) {
                                // Root back-swipes follow the same two-step exit rule as Android Back.
                                navigationDragHandled = true
                                val backAtMs = SystemClock.elapsedRealtime()
                                val exitConfirmed = rootExitGate.registerBack(backAtMs)
                                traceAppExit(
                                    appContext,
                                    if (exitConfirmed) "workspace_swipe_second_back_confirmed" else "workspace_swipe_first_back_registered",
                                    "source=workspace_navigation_swipe backAtMs=$backAtMs distancePx=$navigationDragDistance"
                                )
                                if (exitConfirmed) {
                                    requestDroidPyExit(hostActivity, appContext, "workspace_navigation_swipe")
                                } else {
                                    android.widget.Toast.makeText(
                                        appContext,
                                        "再按一次返回即可退出",
                                        android.widget.Toast.LENGTH_SHORT
                                    ).show()
                                }
                            }
                            change.consume()
                        }
                    },
                    onDragEnd = {
                        if (navigationDragOwned) gestureCoordinator.release(GestureOwner.WORKSPACE_NAVIGATION)
                        navigationDragOwned = false
                    },
                    onDragCancel = {
                        if (navigationDragOwned) gestureCoordinator.release(GestureOwner.WORKSPACE_NAVIGATION)
                        navigationDragOwned = false
                    }
                )
            }
        ) {
            // Do not keep the GLSurfaceView alive underneath native WebView screens.
            // An INVISIBLE SurfaceView can still retain a separate compositor surface on
            // some Android builds and interfere with sibling AndroidView rendering.
            if (!showSettings && !showCrawlerBrowser && !showExamples && !showProjectFiles) {
                NativeAtmosphereSurface(
                    scenePreset.rendererIndex,
                    Modifier.fillMaxSize()
                )
            }
            // Lightweight tone layer: sits above the 3D scene but below the
            // adjustable paper and all workspace content. It never tints text/UI.
            Box(
                Modifier.fillMaxSize()
                    .background(Color(0x38120518))
            )
            // One adjustable translucent paper sheet spans the entire workspace.
            Box(Modifier.fillMaxSize().background(workspaceSurfaceColor(preset.surface, paneOpacity.toInt(), true)))
            Column(
                modifier = Modifier.fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .padding(horizontal = if (isWide) 12.dp else 8.dp, vertical = 0.dp)
            ) {
                // Global top navigation: settings and destinations share one aligned row.
                // The entire top toolbar uses one sky-region contrast pair.
                val topNavigationSamples = workspaceBackgroundSamples(
                    preset,
                    listOf(sceneColors.firstOrNull() ?: preset.background),
                    paneOpacity
                )
                val topNavigationAccent = ensureReadableAccentAcross(
                    preset.primary,
                    topNavigationSamples,
                    preset.onBackground
                )
                val topNavigationUnselected = readableThemeForegroundAcross(
                    preset.onSurfaceVariant,
                    topNavigationSamples
                )
                Row(
                    modifier = Modifier.fillMaxWidth().height(40.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    DroidPyActionButton(
                        onClick = {
                            settingsInitialCategory = null
                            showSettings = true
                        },
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(Icons.Outlined.Settings, contentDescription = "設定", tint = topNavigationUnselected, modifier = Modifier.size(18.dp))
                    }
                    if (isWide) {
                        DroidPyActionButton(
                            onClick = { tabletSplitEnabled = !tabletSplitEnabled },
                            contentPadding = PaddingValues(horizontal = 7.dp, vertical = 4.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                Icon(Icons.Outlined.ViewColumn, contentDescription = null, tint = topNavigationUnselected, modifier = Modifier.size(16.dp))
                                Text(if (tabletSplitEnabled) "單窗" else "分割", color = topNavigationUnselected, style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                    // Tablets keep the compact top navigation; phones use the
                    // dedicated bottom navigation bar to preserve thumb reach.
                    if (isWide) {
                        listOf("編輯器", "終端機", "檔案", "瀏覽器").forEachIndexed { index, label ->
                            val selected = when (index) {
                                0 -> showEditor
                                1 -> !showEditor
                                else -> false
                            }
                            DroidPyActionButton(
                                onClick = {
                                    when (index) {
                                        0 -> showEditor = true
                                        1 -> showEditor = false
                                        2 -> {
                                            val draft = autosaveDraft
                                            if (draft != null) {
                                                saveScope.launch {
                                                    val saved = withContext(Dispatchers.IO) {
                                                        workspaceSession.persistDraft(draft)
                                                    }
                                                    if (saved) {
                                                        showSettings = false
                                                        openPythonDocumentLauncher.launch(arrayOf("*/*"))
                                                    } else {
                                                        editorStatus = "目前程式尚未成功暫存，請稍後再開啟檔案"
                                                    }
                                                }
                                            } else {
                                                showSettings = false
                                                openPythonDocumentLauncher.launch(arrayOf("*/*"))
                                            }
                                        }
                                        3 -> showCrawlerBrowser = true
                                    }
                                },
                                modifier = Modifier,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                                ) {
                                    Icon(when (index) { 0 -> Icons.Outlined.Code; 1 -> Icons.Outlined.Terminal; 2 -> Icons.Outlined.FolderOpen; else -> Icons.Outlined.Language }, contentDescription = null, tint = if (selected) topNavigationAccent else topNavigationUnselected, modifier = Modifier.size(17.dp))
                                    Text(label,
                                        color = if (selected) topNavigationAccent else topNavigationUnselected,
                                        style = MaterialTheme.typography.labelSmall, maxLines = 1)
                                }
                            }
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    Row(horizontalArrangement = Arrangement.spacedBy(2.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        if (isRunning) {
                            TextButton(onClick = onPauseOrResumeScript,
                                contentPadding = PaddingValues(horizontal = 7.dp, vertical = 2.dp),
                                colors = ButtonDefaults.textButtonColors(containerColor = Color.Transparent, contentColor = topNavigationUnselected, disabledContainerColor = Color.Transparent)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) { Icon(if (isPaused) Icons.Filled.PlayArrow else Icons.Filled.Pause, contentDescription = null, tint = topNavigationUnselected, modifier = Modifier.size(15.dp)); Text(if (isPaused) "繼續" else "暫停", color = topNavigationUnselected, maxLines = 1) }
                            }
                        }
                        val showStopState = org.droidpy.next.runtime.RunButtonStatePolicy.showsStop(
                            isRunning = isRunning,
                            isRequestPending = isRunRequestPending
                        )
                        TextButton(
                            enabled = !isRunStopRequested && (showStopState || source.isNotBlank()),
                            onClick = onRunOrStopScript,
                            contentPadding = PaddingValues(horizontal = 7.dp, vertical = 2.dp),
                            colors = ButtonDefaults.textButtonColors(containerColor = Color.Transparent, contentColor = topNavigationUnselected, disabledContainerColor = Color.Transparent)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) { Icon(if (showStopState || isRunStopRequested) Icons.Filled.Stop else Icons.Filled.PlayArrow, contentDescription = null, tint = topNavigationUnselected, modifier = Modifier.size(15.dp)); Text(if (isRunStopRequested) "停止中" else if (showStopState) "停止" else "執行", color = topNavigationUnselected, fontWeight = FontWeight.SemiBold, maxLines = 1) }
                        }
                    }
                }

                val lifecycleTerminalHost = if (runtimeReady) {
                    termuxRuntimeManager.terminalHostOrNull()
                } else {
                    null
                }
                DisposableEffect(showEditor, runtimeReady, lifecycleTerminalHost) {
                    val host = lifecycleTerminalHost
                    val pane = if (showEditor) "EDITOR" else "TERMINAL"
                    if (runtimeReady && host == null) {
                        android.util.Log.w(
                            "DroidPyRuntime",
                            "Workspace lifecycle observer skipped: runtime is marked ready but terminal host is unavailable"
                        )
                    }
                    host?.logDiagnostic(
                        "WorkspaceLifecycle",
                        "Workspace pane entered pane=$pane runtimeReady=$runtimeReady hostId=${System.identityHashCode(host)}"
                    )
                    onDispose {
                        host?.logDiagnostic(
                            "WorkspaceLifecycle",
                            "Workspace pane observer disposed pane=$pane hostId=${System.identityHashCode(host)}"
                        )
                    }
                }

                DroidPyAdaptiveWorkspace(
                    activePane = if (showEditor) DroidPyWorkspacePane.EDITOR else DroidPyWorkspacePane.TERMINAL,
                    editorContent = {
                        MaterialTheme(colorScheme = editorColors, typography = DroidPyTypography.ui) {
                        EditorPane(
                            source = source,
                            fileName = workspaceState?.draft?.fileName ?: "main.py",
                            onSourceChange = { source = it },
                            modifier = Modifier.fillMaxSize(),
                            editorFontSize = editorFontSize,
                            editorTabSize = editorTabSize,
                            editorSymbolBar = editorSymbolBar,
                            symbolsAtBottom = isWide,
                            syntaxPalette = preset.syntaxFor(colorLuminance(editorEffectiveBackground) >= 0.179f).copy(keyword = editorPrimary),
                            toolbarIconTint = terminalColors.onSurfaceVariant,
                            isScriptRunning = isRunning,
                            isScriptPaused = isPaused,
                            showExecutionControls = false,
                            onRunOrStopScript = onRunOrStopScript,
                            onPauseOrResumeScript = onPauseOrResumeScript,
                            onSave = { openSaveDialog() },
                            onOpenExamples = { showExamples = true },
                            onNewFile = { newFileName = ""; showNewFileDialog = true }
                        )
                        }
                    },
                    terminalContent = {
                        MaterialTheme(colorScheme = terminalColors, typography = DroidPyTypography.ui) {
                        RuntimeTerminalPane(
                            runtimeReady = runtimeReady,
                            runtimeManager = termuxRuntimeManager,
                            runtimeStatus = termuxRuntimeStatus,
                            externalOutput = terminal,
                            isScriptRunning = isRunning,
                            isScriptPaused = isPaused,
                            scriptStartedAtElapsedMs = scriptStartedAtElapsedMs,
                            completedScriptDurationMs = completedScriptDurationMs,
                            terminalActivityStartedAtElapsedMs = terminalActivityStartedAtElapsedMs,
                            completedTerminalActivityDurationMs = completedTerminalActivityDurationMs,
                            onTerminalActivityStarted = onTerminalActivityStarted,
                            onTerminalActivityFinished = onTerminalActivityFinished,
                            onTerminalActivityDurationCleared = onTerminalActivityDurationCleared,
                            onRunOrStopScript = onRunOrStopScript,
                            onPauseOrResumeScript = onPauseOrResumeScript,
                            showExecutionControls = false,
                            onClearOutput = { terminal = "" },
                            onRequestTerminal = { showEditor = false },
                            initializePythonOnDemand = false,
                            terminalInputEnabled = shouldEnableTerminalInput(
                                activePane = if (showEditor) DroidPyWorkspacePane.EDITOR else DroidPyWorkspacePane.TERMINAL,
                                splitLayout = useLandscapeSplit
                            ),
                            pythonHealthRefreshKey = pythonHealthRefreshKey,
                            onPythonInitialized = {},
                            modifier = Modifier.fillMaxSize(),
                            onTerminalSizeChanged = { columns, rows ->
                                terminalColumns = columns.coerceIn(20, 300)
                                terminalRows = rows.coerceIn(5, 200)
                            }
                        )
                        }
                    },
                    splitEnabled = tabletSplitEnabled,
                    splitRatio = splitRatio,
                    onSplitRatioChange = { splitRatio = it },
                    gestureCoordinator = gestureCoordinator,
                    modifier = Modifier.weight(1f).fillMaxWidth()
                        .padding(top = 0.dp)
                )

                if (!isWide && !showSettings && !showCrawlerBrowser && !showExamples && !showProjectFiles) {
                    val bottomNavigationAccent = ensureReadableAccentAcross(
                        preset.primary,
                        workspaceBackgroundSamples(preset, listOf(sceneColors.firstOrNull() ?: preset.background), paneOpacity),
                        preset.onBackground
                    )
                    val bottomNavigationUnselected = readableThemeForegroundAcross(
                        preset.onSurfaceVariant,
                        workspaceBackgroundSamples(preset, listOf(sceneColors.firstOrNull() ?: preset.background), paneOpacity)
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth().height(56.dp),
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val destinations = listOf("編輯器", "終端機", "檔案", "瀏覽器")
                        destinations.forEachIndexed { index, label ->
                            val selected = when (index) {
                                0 -> showEditor
                                1 -> !showEditor
                                else -> false
                            }
                            TextButton(
                                onClick = {
                                    when (index) {
                                        0 -> showEditor = true
                                        1 -> showEditor = false
                                        2 -> {
                                            val draft = autosaveDraft
                                            if (draft != null) {
                                                saveScope.launch {
                                                    val saved = withContext(Dispatchers.IO) {
                                                        workspaceSession.persistDraft(draft)
                                                    }
                                                    if (saved) {
                                                        showSettings = false
                                                        openPythonDocumentLauncher.launch(arrayOf("*/*"))
                                                    } else {
                                                        editorStatus = "目前程式尚未成功暫存，請稍後再開啟檔案"
                                                    }
                                                }
                                            } else {
                                                showSettings = false
                                                openPythonDocumentLauncher.launch(arrayOf("*/*"))
                                            }
                                        }
                                        3 -> showCrawlerBrowser = true
                                    }
                                },
                                modifier = Modifier.weight(1f).height(56.dp),
                                contentPadding = PaddingValues(0.dp),
                                colors = ButtonDefaults.textButtonColors(
                                    containerColor = Color.Transparent,
                                    contentColor = if (selected) bottomNavigationAccent else bottomNavigationUnselected,
                                    disabledContainerColor = Color.Transparent
                                )
                            ) {
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    Icon(
                                        when (index) {
                                            0 -> Icons.Outlined.Code
                                            1 -> Icons.Outlined.Terminal
                                            2 -> Icons.Outlined.FolderOpen
                                            else -> Icons.Outlined.Language
                                        },
                                        contentDescription = null,
                                        tint = if (selected) bottomNavigationAccent else bottomNavigationUnselected,
                                        modifier = Modifier.size(19.dp)
                                    )
                                    Text(
                                        label,
                                        color = if (selected) bottomNavigationAccent else bottomNavigationUnselected,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontSize = 10.sp,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }
                }

            }
        }
    }
    if (showCrawlerBrowser) {
        NativeCrawlerBrowserScreen(
            onClose = closeCrawlerBrowser,
            initialUrl = crawlerBrowserInitialUrl,
            interventionReason = crawlerBrowserReason,
            onCookiesCaptured = { count, host, session ->
                val requestId = pendingCrawlerInterventionId
                if (requestId != null) {
                    // The bridge atomically checks the intervention's captured revision,
                    // encrypts the Session, and only then releases the waiting Python request.
                    // Saving here first would increment that revision and make the bridge
                    // correctly reject this very handoff as stale.
                    try {
                        termuxRuntimeManager.terminalHostOrNull()?.logDiagnostic(
                            "CrawlerFlow",
                            "session_handoff_submitted host=" + host.replace(Regex("[^A-Za-z0-9.-]"), "").take(253) +
                                " cookieCount=" + count
                        )
                        termuxRuntimeManager.gateway.respondCrawlerIntervention(requestId, session)
                        pendingCrawlerInterventionId = null
                        crawlerBrowserInitialUrl = null
                        crawlerBrowserReason = null
                        showCrawlerBrowser = false
                        terminal = (terminal + "\nDroidPy 正在安全保存並交接 $count 筆 Cookie（$host），正在恢復原爬蟲。\n").takeLast(120000)
                        true
                    } catch (error: Exception) {
                        terminal = (terminal + "\nDroidPy 工作階段交接失敗：${error.message ?: error.javaClass.simpleName}；瀏覽器保持開啟，請重試。\n").takeLast(120000)
                        false
                    }
                } else {
                    // A standalone browser session has no pending Python intervention,
                    // so persist it directly rather than using the revision-guarded handoff.
                    val savedHost = try {
                        CrawlerSessionStore.save(appContext, session)
                    } catch (error: Exception) {
                        termuxRuntimeManager.terminalHostOrNull()?.logDiagnostic(
                            "CrawlerFlow",
                            "session_persist_failed host=" + host.replace(Regex("[^A-Za-z0-9.-]"), "").take(253) +
                                " type=" + error.javaClass.simpleName
                        )
                        terminal = (terminal + "\nDroidPy Cookie 加密保存失敗，為避免下次重新認證，請保持瀏覽器並重試。\n").takeLast(120000)
                        null
                    }
                    if (savedHost == null) {
                        false
                    } else {
                        termuxRuntimeManager.terminalHostOrNull()?.logDiagnostic(
                            "CrawlerFlow",
                            "session_persisted host=$savedHost cookieCount=$count"
                        )
                        terminal = (terminal + "\nDroidPy 已安全加密保存 $savedHost 的登入工作階段（$count 筆 Cookie）。\n").takeLast(120000)
                        showCrawlerBrowser = false
                        showEditor = true
                        true
                    }
                }
            },
            modifier = Modifier.fillMaxSize()
        )
    }

    if (showExamples) {
        NativeExamplesScreen(
            onClose = { showExamples = false },
            onUseExample = { requestedName, exampleSource ->
                val currentDraft = autosaveDraft
                val currentState = workspaceState
                if (currentDraft == null || currentState == null) {
                    editorStatus = "工作區尚未就緒"
                    showExamples = false
                } else {
                    val now = System.currentTimeMillis()
                    val existing = currentState.snapshot.files.firstOrNull {
                        it.content == exampleSource
                    }
                    val targetName = if (existing != null) requestedName else {
                        val stem = requestedName.removeSuffix(".py")
                        var candidate = requestedName
                        var suffix = 1
                        while (currentState.snapshot.files.any { it.name.equals(candidate, ignoreCase = true) }) {
                            candidate = "${stem}_${suffix++}.py"
                        }
                        candidate
                    }
                    showExamples = false
                    saveScope.launch {
                        editorStatus = "正在載入範例"
                        val opened = if (existing != null) {
                            withContext(Dispatchers.IO) {
                                workspaceSession.activateFile(existing.id, currentDraft, now)
                            }
                        } else {
                            withContext(Dispatchers.IO) {
                                workspaceSession.createFile(targetName, currentDraft, now)
                            }
                        }
                        when (opened) {
                            is NativeWorkspaceSession.OpenResult.Ready -> {
                                if (existing != null) {
                                    workspaceState = opened.state
                                    source = opened.state.draft.content
                                    editorStatus = "已開啟範例"
                                } else {
                                    when (val saved = withContext(Dispatchers.IO) {
                                        workspaceSession.saveDraft(opened.state.draft.withContent(exampleSource), now)
                                    }) {
                                        is NativeWorkspaceSession.SaveResult.Saved -> {
                                            workspaceState = saved.state
                                            source = saved.state.draft.content
                                            editorStatus = "範例已建立"
                                        }
                                        NativeWorkspaceSession.SaveResult.Conflict -> editorStatus = "範例保存衝突，草稿已保留"
                                        is NativeWorkspaceSession.SaveResult.Failed -> editorStatus = saved.reason
                                    }
                                }
                            }
                            is NativeWorkspaceSession.OpenResult.Failed -> editorStatus = opened.reason
                        }
                    }
                }
            },
            modifier = Modifier.fillMaxSize()
        )
    }

    if (showProjectFiles) {
        NativeWorkspaceFilesScreen(
            snapshotFile = File(appContext.filesDir, LegacyWorkspaceStorageKeys.IDE_SNAPSHOT_FILE),
            liveSnapshotJson = null,
            liveSnapshotRevision = workspaceState?.snapshot?.files?.maxOfOrNull { it.updatedAt } ?: 0L,
            selectionStatus = null,
            onSelectFile = { fileId ->
                val draft = autosaveDraft
                if (draft != null) {
                    saveScope.launch {
                        editorStatus = "切換檔案中"
                        when (val opened = withContext(Dispatchers.IO) {
                            workspaceSession.activateFile(fileId, draft, System.currentTimeMillis())
                        }) {
                            is NativeWorkspaceSession.OpenResult.Ready -> {
                                workspaceState = opened.state
                                source = opened.state.draft.content
                                editorStatus = "已載入"
                                showProjectFiles = false
                                showEditor = true
                            }
                            is NativeWorkspaceSession.OpenResult.Failed -> editorStatus = opened.reason
                        }
                    }
                }
            },
            onSnapshotChanged = {
                saveScope.launch {
                    when (val opened = withContext(Dispatchers.IO) {
                        workspaceSession.open(source)
                    }) {
                        is NativeWorkspaceSession.OpenResult.Ready -> workspaceState = opened.state
                        is NativeWorkspaceSession.OpenResult.Failed -> editorStatus = opened.reason
                    }
                }
            },
            locale = "zh-TW",
            onClose = {
                showProjectFiles = false
                saveScope.launch {
                    when (val opened = withContext(Dispatchers.IO) { workspaceSession.open(source) }) {
                        is NativeWorkspaceSession.OpenResult.Ready -> {
                            workspaceState = opened.state
                            if (opened.state.draft.fileId == workspaceState?.draft?.fileId) {
                                source = opened.state.draft.content
                            }
                        }
                        is NativeWorkspaceSession.OpenResult.Failed -> editorStatus = opened.reason
                    }
                }
            },
            modifier = Modifier.fillMaxSize()
        )
    }

    if (showSettings) {
        Box(
            Modifier.fillMaxSize().pointerInput(gestureCoordinator) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    val acquired = gestureCoordinator.tryAcquire(GestureOwner.OVERLAY)
                    try {
                        do {
                            val event = awaitPointerEvent(PointerEventPass.Final)
                        } while (event.changes.any { it.pressed })
                    } finally {
                        if (acquired) gestureCoordinator.release(GestureOwner.OVERLAY)
                    }
                }
            }
        ) {
        when (settingsTool) {
            "packages" -> NativePackageManagerScreen(
                endpoint = termuxRuntimeManager.endpoint,
                token = termuxRuntimeManager.token,
                locale = "zh-TW",
                onClose = { settingsTool = null },
                modifier = Modifier.fillMaxSize()
            )
            "python" -> NativePythonEnvironmentScreen(
                endpoint = termuxRuntimeManager.endpoint,
                token = termuxRuntimeManager.token,
                locale = "zh-TW",
                onClose = { settingsTool = null },
                modifier = Modifier.fillMaxSize()
            )
            "about" -> NativeAboutScreen(
                versionName = org.droidpy.next.BuildConfig.VERSION_NAME,
                internalVersionCode = org.droidpy.next.BuildConfig.VERSION_CODE.toLong(),
                locale = "zh-TW",
                onClose = { settingsTool = null },
                onOpenUpdater = { settingsTool = "updater" },
                onShareCrashReport = onShareCrashReport,
                showDiagnostics = org.droidpy.next.BuildConfig.FLAVOR == "beta",
                modifier = Modifier.fillMaxSize()
            )
            "crawlerSessions" -> NativeCrawlerSessionManagerScreen(
                onClose = { settingsTool = null },
                modifier = Modifier.fillMaxSize()
            )
            "logs" -> NativeLogManagerScreen(
                runtimeGateway = termuxRuntimeManager.gateway,
                onClose = { settingsTool = null },
                modifier = Modifier.fillMaxSize()
            )
            "updater" -> NativeUpdaterScreen(
                currentVersion = org.droidpy.next.BuildConfig.VERSION_NAME,
                isBetaBuild = org.droidpy.next.BuildConfig.FLAVOR == "beta",
                downloadState = updaterDownloadState,
                onDownloadApk = { url, fileName, sha256, sizeBytes ->
                    saveScope.launch {
                        updaterDownloadState = NativeUpdaterDownloadState(status = "downloading", progress = -1, fileName = fileName, message = "正在下載並驗證原始簽名…")
                        try {
                            val file = downloadNativeApk(url, fileName, sha256, sizeBytes, File(appContext.filesDir, "updates")) { progress, received, total ->
                                updaterDownloadState = NativeUpdaterDownloadState(
                                    status = "downloading", progress = progress, downloadedBytes = received, totalBytes = total,
                                    fileName = fileName,
                                    message = if (total > 0L) "已下載 ${received / 1024} / ${total / 1024} KB" else "已下載 ${received / 1024} KB"
                                )
                            }
                            downloadedApkName = file.name
                            val launched = launchVerifiedApkInstaller(appContext, file)
                            updaterDownloadState = NativeUpdaterDownloadState(
                                status = if (launched) "installing" else "permission", progress = 100,
                                downloadedBytes = file.length(), totalBytes = file.length(), fileName = file.name,
                                message = if (launched) "APK 已驗證，已交給 Android 系統安裝器" else "請允許 DroidPy 安裝未知應用，返回後點擊「繼續安裝」"
                            )
                        } catch (error: Exception) {
                            updaterDownloadState = NativeUpdaterDownloadState(status = "error", fileName = fileName, message = error.message ?: "下載或簽名驗證失敗")
                        }
                    }
                },
                onInstallDownloaded = {
                    saveScope.launch {
                        val name = downloadedApkName
                        if (name.isNullOrBlank()) {
                            updaterDownloadState = updaterDownloadState.copy(status = "error", message = "尚未下載 APK")
                        } else try {
                            val launched = launchVerifiedApkInstaller(appContext, File(appContext.filesDir, "updates/$name"))
                            updaterDownloadState = updaterDownloadState.copy(
                                status = if (launched) "installing" else "permission",
                                message = if (launched) "已開啟 Android 系統安裝器" else "尚未允許安裝未知應用，請完成授權後再試"
                            )
                        } catch (error: Exception) {
                            updaterDownloadState = updaterDownloadState.copy(status = "error", message = error.message ?: "無法安裝 APK")
                        }
                    }
                },
                onClose = { settingsTool = null },
                locale = "zh-TW",
                modifier = Modifier.fillMaxSize()
            )
            "storage" -> NativeStorageManagerScreen(
                endpoint = termuxRuntimeManager.endpoint,
                token = termuxRuntimeManager.token,
                locale = "zh-TW",
                onClose = { settingsTool = null },
                onRequestPermission = {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && appContext.applicationInfo.targetSdkVersion >= Build.VERSION_CODES.R) {
                        val intent = Intent(
                            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                            Uri.parse("package:${appContext.packageName}")
                        )
                        try { appContext.startActivity(intent) }
                        catch (_: Exception) {
                            appContext.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                        }
                    } else {
                        storagePermissionLauncher.launch(
                            arrayOf(
                                android.Manifest.permission.READ_EXTERNAL_STORAGE,
                                android.Manifest.permission.WRITE_EXTERNAL_STORAGE
                            )
                        )
                    }
                },
                refreshKey = storageRefreshKey,
                workspaceFiles = workspaceState?.snapshot?.files ?: emptyList(),
                modifier = Modifier.fillMaxSize()
            )
            else -> NativeSettingsHub(
            initialCategory = settingsInitialCategory,
            themeOptions = ThemePreset.entries.map { it.label },
            selectedTheme = preset.label,
            onThemeChange = { label ->
                ThemePreset.entries.firstOrNull { it.label == label }?.let(onPresetChange)
            },
            sceneOptions = ScenePreset.entries.map { it.label },
            selectedScene = scenePreset.label,
            onSceneChange = { label ->
                ScenePreset.entries.firstOrNull { it.label == label }?.let(onSceneChange)
            },
            opacity = paneOpacity,
            onOpacityChange = onPaneOpacityChange,
            editorFontSize = editorFontSize,
            onEditorFontSizeChange = { editorFontSize = it; editorPreferences.edit().putInt("font_size", it).apply() },
            editorTabSize = editorTabSize,
            onEditorTabSizeChange = { editorTabSize = it; editorPreferences.edit().putInt("tab_size", it).apply() },
            editorSymbolBar = editorSymbolBar,
            onEditorSymbolBarChange = { editorSymbolBar = it; editorPreferences.edit().putBoolean("symbol_bar", it).apply() },
            onOpenPackageManager = { settingsTool = "packages" },
            onOpenPythonEnvironment = { settingsTool = "python" },
            storageCleanupBusy = storageCleanupBusy,
            storageCleanupMessage = storageCleanupMessage,
            onCleanupStorage = { category ->
                if (!storageCleanupBusy) {
                    saveScope.launch {
                        storageCleanupBusy = true
                        val categoryLabel = when (category) {
                            "pip" -> "pip／PyPI 快取"
                            "build" -> "編譯快取"
                            "apt-archives" -> "APT 下載套件"
                            "apt-indexes" -> "APT 套件索引"
                            else -> "應用程式快取"
                        }
                        storageCleanupMessage = "正在清理：$categoryLabel…"
                        try {
                            val result = performNativeStorageCleanup(
                                termuxRuntimeManager.endpoint,
                                termuxRuntimeManager.token,
                                category
                            )
                            val freed = result.optLong("freedBytes").coerceAtLeast(0L)
                            val usage = result.optJSONObject("usageAfter")
                            val remaining = usage?.optLong("reclaimableBytes") ?: 0L
                            fun pretty(bytes: Long): String = when {
                                bytes >= 1024L * 1024L * 1024L -> String.format(java.util.Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
                                bytes >= 1024L * 1024L -> String.format(java.util.Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
                                bytes >= 1024L -> String.format(java.util.Locale.US, "%.1f KB", bytes / 1024.0)
                                else -> "$bytes B"
                            }
                            storageCleanupMessage = "$categoryLabel 清理完成，釋放 ${pretty(freed)}；目前可回收空間 ${pretty(remaining)}。"
                            storageRefreshKey++
                        } catch (error: Exception) {
                            storageCleanupMessage = "清理失敗：${error.message ?: "請稍後重試"}"
                        } finally {
                            storageCleanupBusy = false
                        }
                    }
                }
            },
            onOpenLogs = { settingsTool = "logs" },
            onCrawlerSessions = { settingsTool = "crawlerSessions" },
            onOpenAbout = { settingsTool = "about" },
            onClose = { settingsTool = null; showSettings = false },
            onCategoryChange = { settingsInitialCategory = it },
            modifier = Modifier.fillMaxSize()
        )
        }
        }
    }

    if (showSaveDialog) {
        AlertDialog(
            containerColor = settingsContainerColor(),
            onDismissRequest = { if (!saveDialogBusy) showSaveDialog = false },
            tonalElevation = 6.dp,
            title = {
                Text("儲存 Python 程式", color = MaterialTheme.colorScheme.onSurface)
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = saveFileName,
                        onValueChange = { saveFileName = it; saveDialogMessage = "" },
                        singleLine = true,
                        label = { Text("檔案名稱", color = MaterialTheme.colorScheme.onSurfaceVariant) },
                        placeholder = { Text("例如：main.py") },
                        enabled = !saveDialogBusy,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = MaterialTheme.colorScheme.onSurface,
                            unfocusedTextColor = MaterialTheme.colorScheme.onSurface,
                            focusedLabelColor = MaterialTheme.colorScheme.primary,
                            unfocusedLabelColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            focusedPlaceholderColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            unfocusedPlaceholderColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            cursorColor = MaterialTheme.colorScheme.primary
                        )
                    )
                    Text(
                        "儲存至：內部儲存空間 / DroidPy/",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (saveDialogMessage.isNotBlank()) {
                        Text(saveDialogMessage, color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                DroidPyActionButton(onClick = { if (!saveDialogBusy) confirmSaveDialog() },
                    enabled = !saveDialogBusy) {
                    Text(if (saveDialogBusy) "處理中…" else "儲存")
                }
            },
            dismissButton = {
                DroidPyActionButton(onClick = { if (!saveDialogBusy) showSaveDialog = false },
                    enabled = !saveDialogBusy) { Text("取消") }
            }
        )
    }

    if (showOverwriteSaveDialog) {
        AlertDialog(
            containerColor = settingsContainerColor(),
            onDismissRequest = { if (!saveDialogBusy) showOverwriteSaveDialog = false },
            tonalElevation = 6.dp,
            title = {
                Text("檔案已存在", color = MaterialTheme.colorScheme.onSurface)
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "「${pendingSavePath.substringAfterLast('/')}」已存在。要用目前編輯器中的程式碼覆蓋它嗎？",
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    if (saveDialogMessage.isNotBlank()) {
                        Text(saveDialogMessage, color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                DroidPyActionButton(onClick = {
                    if (!saveDialogBusy) {
                        saveScope.launch {
                            saveDialogBusy = true
                            try { writeEditorCode(pendingSavePath) }
                            finally { saveDialogBusy = false }
                        }
                    }
                }, enabled = !saveDialogBusy) { Text("確認覆蓋") }
            },
            dismissButton = {
                DroidPyActionButton(onClick = { if (!saveDialogBusy) showOverwriteSaveDialog = false },
                    enabled = !saveDialogBusy) { Text("取消") }
            }
        )
    }

    if (showNewFileDialog) {
        AlertDialog(
            containerColor = settingsContainerColor(),
            onDismissRequest = { showNewFileDialog = false },
            title = { Text("新增 Python 檔案") },
            text = {
                OutlinedTextField(
                    value = newFileName,
                    onValueChange = { newFileName = it },
                    singleLine = true,
                    label = { Text("檔案名稱") },
                    placeholder = { Text("例如：tools") }
                )
            },
            confirmButton = {
                DroidPyActionButton(onClick = {
                    val draft = autosaveDraft
                    val requestedName = newFileName.trim()
                    if (draft == null) {
                        editorStatus = "工作區尚未就緒"
                    } else if (requestedName.isBlank()) {
                        editorStatus = "請輸入檔案名稱"
                    } else {
                        showNewFileDialog = false
                        saveScope.launch {
                            editorStatus = "建立檔案中"
                            when (val opened = withContext(Dispatchers.IO) {
                                workspaceSession.createFile(
                                    requestedName, draft, System.currentTimeMillis()
                                )
                            }) {
                                is NativeWorkspaceSession.OpenResult.Ready -> {
                                    workspaceState = opened.state
                                    source = opened.state.draft.content
                                    editorStatus = "已建立"
                                }
                                is NativeWorkspaceSession.OpenResult.Failed -> {
                                    editorStatus = opened.reason
                                }
                            }
                        }
                    }
                }) {
                    Text("建立")
                }
            },
            dismissButton = {
                DroidPyActionButton(onClick = { showNewFileDialog = false }) {
                    Text("取消")
                }
            }
        )
    }

}

private class PythonSyntaxTransformation(
    private val keywordColor: Color,
    private val stringColor: Color,
    private val numberColor: Color,
    private val commentColor: Color,
    private val builtinColor: Color,
    private val functionColor: Color,
    private val booleanColor: Color,
    private val operatorColor: Color,
    private val defaultColor: Color
) : androidx.compose.ui.text.input.VisualTransformation {
    // Keep token classes visually distinct, following the old CodeMirror editor:
    // keywords, strings, numbers, comments, built-ins, calls and operators each
    // have their own color instead of tinting every token with the UI theme.
    private val tokens = Regex(
        """(?s)(\"{3}.*?\"{3}|'{3}.*?'{3}|\"(?:\\.|[^\"\\])*\"|'(?:\\.|[^'\\])*')|(#[^\r\n]*)|(\b(?:False|True|None)\b)|(\b(?:and|as|assert|async|await|break|class|continue|def|del|elif|else|except|finally|for|from|global|if|import|in|is|lambda|nonlocal|not|or|pass|raise|return|try|while|with|yield)\b)|(\b\d+(?:\.\d+)?\b)|(\b(?:print|len|range|str|int|float|list|dict|set|tuple|bool|open|enumerate|zip|map|filter|sum|min|max|abs|super|self)\b)|(\b[A-Za-z_]\w*(?=\s*\())|([+*/%=<>!&|^~:-]+)"""
    )

    override fun filter(text: androidx.compose.ui.text.AnnotatedString): androidx.compose.ui.text.input.TransformedText {
        val output = androidx.compose.ui.text.buildAnnotatedString {
            var cursor = 0
            tokens.findAll(text.text).forEach { match ->
                if (match.range.first > cursor) append(text.text.substring(cursor, match.range.first))
                val token = match.value
                val color = when {
                    match.groups[1] != null -> stringColor
                    match.groups[2] != null -> commentColor
                    match.groups[3] != null -> booleanColor
                    match.groups[4] != null -> keywordColor
                    match.groups[5] != null -> numberColor
                    match.groups[6] != null -> builtinColor
                    match.groups[7] != null -> functionColor
                    match.groups[8] != null -> operatorColor
                    else -> defaultColor
                }
                pushStyle(androidx.compose.ui.text.SpanStyle(color = color))
                append(token)
                pop()
                cursor = match.range.last + 1
            }
            if (cursor < text.length) append(text.text.substring(cursor))
        }
        return androidx.compose.ui.text.input.TransformedText(
            output,
            androidx.compose.ui.text.input.OffsetMapping.Identity
        )
    }
}

private fun applyPythonEditorInput(
    previous: androidx.compose.ui.text.input.TextFieldValue,
    incoming: androidx.compose.ui.text.input.TextFieldValue,
    tabSize: Int
): androidx.compose.ui.text.input.TextFieldValue {
    val insertedLength = incoming.text.length - previous.text.length
    if (insertedLength != 1 || !incoming.selection.collapsed) return incoming

    var insertion = 0
    val limit = minOf(previous.text.length, incoming.text.length)
    while (insertion < limit && previous.text[insertion] == incoming.text[insertion]) {
        insertion++
    }
    if (insertion != previous.selection.start.coerceIn(0, previous.text.length)) return incoming

    val typed = incoming.text.getOrNull(insertion) ?: return incoming
    val closingFor = mapOf('(' to ')', '[' to ']', '{' to '}')
    val closingChars = setOf(')', ']', '}')

    // Move over an existing closing bracket instead of duplicating it.
    if (typed in closingChars && previous.text.getOrNull(previous.selection.start) == typed) {
        return androidx.compose.ui.text.input.TextFieldValue(
            text = incoming.text.removeRange(insertion, insertion + 1),
            selection = androidx.compose.ui.text.TextRange(insertion + 1)
        )
    }

    // Insert a matching bracket and leave the caret between the pair.
    val closing = closingFor[typed]
    if (closing != null) {
        if (incoming.text.getOrNull(insertion + 1) == closing) return incoming
        return androidx.compose.ui.text.input.TextFieldValue(
            text = incoming.text.substring(0, insertion + 1) + closing +
                incoming.text.substring(insertion + 1),
            selection = androidx.compose.ui.text.TextRange(insertion + 1)
        )
    }

    // Preserve the current indentation on Enter; add one level after a Python colon.
    if (typed == '\n') {
        val lineStart = incoming.text.lastIndexOf('\n', insertion - 1).let { it + 1 }
        val currentLine = incoming.text.substring(lineStart, insertion)
        val baseIndent = currentLine.takeWhile { it == ' ' || it == '\t' }
        val nextChar = incoming.text.getOrNull(insertion + 1)
        val indent = when {
            currentLine.trimEnd().endsWith(":") -> baseIndent + " ".repeat(tabSize.coerceIn(2, 8))
            nextChar != null && nextChar in closingChars && baseIndent.length >= tabSize ->
                baseIndent.dropLast(tabSize)
            else -> baseIndent
        }
        if (indent.isNotEmpty()) {
            val caret = insertion + 1 + indent.length
            return androidx.compose.ui.text.input.TextFieldValue(
                text = incoming.text.substring(0, insertion + 1) + indent +
                    incoming.text.substring(insertion + 1),
                selection = androidx.compose.ui.text.TextRange(caret)
            )
        }
    }
    return incoming
}

@Composable
private fun EditorPane(
    source: String,
    fileName: String = "main.py",
    onSourceChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    editorFontSize: Int = 14,
    editorTabSize: Int = 4,
    editorSymbolBar: Boolean = true,
    symbolsAtBottom: Boolean = false,
    syntaxPalette: SyntaxPalette,
    toolbarIconTint: Color,
    isScriptRunning: Boolean = false,
    isScriptPaused: Boolean = false,
    showExecutionControls: Boolean = true,
    onRunOrStopScript: () -> Unit = {},
    onPauseOrResumeScript: () -> Unit = {},
    onSave: () -> Unit = {},
    onOpenExamples: () -> Unit = {},
    onNewFile: () -> Unit = {}
) {
    val focusRequester = remember { FocusRequester() }
    val editorCodeFontFamily = DroidPyTypography.codeFamily
    val editorContext = LocalContext.current
    val editorView = LocalView.current
    val systemTextToolbar = LocalTextToolbar.current

    // Capture actual Android IME insets independently from Compose focus callbacks.
    // These events are written into the exported DroidPy native diagnostic log.
    DisposableEffect(editorView, editorContext) {
        val root = editorView.rootView
        var lastImeSignature: String? = null
        val layoutListener = ViewTreeObserver.OnGlobalLayoutListener {
            val insets = ViewCompat.getRootWindowInsets(editorView)
            val imeVisible = insets?.isVisible(WindowInsetsCompat.Type.ime()) ?: false
            val imeBottom = insets?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: -1
            val barsBottom = insets?.getInsets(WindowInsetsCompat.Type.systemBars())?.bottom ?: -1
            val visibleFrame = android.graphics.Rect()
            root.getWindowVisibleDisplayFrame(visibleFrame)
            val signature = "visible=$imeVisible imeBottomPx=$imeBottom systemBarsBottomPx=$barsBottom rootHeightPx=${root.height} visibleFrameBottomPx=${visibleFrame.bottom}"
            if (signature != lastImeSignature) {
                lastImeSignature = signature
                traceEditorInput(editorContext, "ime_insets_changed", signature)
            }
        }
        traceEditorInput(
            editorContext,
            "ime_monitor_attached",
            "viewAttached=${editorView.isAttachedToWindow} rootHeightPx=${root.height}"
        )
        root.viewTreeObserver.addOnGlobalLayoutListener(layoutListener)
        onDispose {
            if (root.viewTreeObserver.isAlive) {
                root.viewTreeObserver.removeOnGlobalLayoutListener(layoutListener)
            }
            traceEditorInput(editorContext, "ime_monitor_detached")
        }
    }

    val keyboardPreservingTextToolbar = remember(systemTextToolbar, editorContext) {
        object : TextToolbar {
            override val status get() = systemTextToolbar.status

            override fun showMenu(
                rect: Rect,
                onCopyRequested: (() -> Unit)?,
                onPasteRequested: (() -> Unit)?,
                onCutRequested: (() -> Unit)?,
                onSelectAllRequested: (() -> Unit)?
            ) {
                traceEditorInput(
                    editorContext,
                    "text_toolbar_show_requested",
                    "status=${systemTextToolbar.status} rect=${rect.left},${rect.top},${rect.right},${rect.bottom} copy=${onCopyRequested != null} paste=${onPasteRequested != null} cut=${onCutRequested != null} selectAll=${onSelectAllRequested != null}"
                )
                systemTextToolbar.showMenu(
                    rect,
                    onCopyRequested,
                    onPasteRequested,
                    onCutRequested,
                    onSelectAllRequested
                )
                // Showing the selection toolbar must never dismiss the Android IME.
                // The previous delayed hide caused both taps and long-presses to open
                // the keyboard briefly and then close it.
            }

            override fun hide() {
                traceEditorInput(editorContext, "text_toolbar_hide_requested", "status=${systemTextToolbar.status}")
                systemTextToolbar.hide()
            }
        }
    }
    var showSymbolPanel by remember { mutableStateOf(false) }
    var editorValue by remember {
        mutableStateOf(
            androidx.compose.ui.text.input.TextFieldValue(
                text = source,
                selection = androidx.compose.ui.text.TextRange(source.length)
            )
        )
    }
    var editHistory by remember { mutableStateOf(listOf(source)) }
    var historyIndex by remember { mutableStateOf(0) }
    val pushHistory: (String) -> Unit = { nextText ->
        if (editHistory.getOrNull(historyIndex) != nextText) {
            val nextHistory = (editHistory.take(historyIndex + 1) + nextText).takeLast(100)
            editHistory = nextHistory
            historyIndex = nextHistory.lastIndex
        }
    }
    LaunchedEffect(source) {
        if (editorValue.text != source) {
            pushHistory(source)
            editorValue = androidx.compose.ui.text.input.TextFieldValue(
                text = source,
                selection = androidx.compose.ui.text.TextRange(source.length)
            )
        }
    }
    var showSearchReplace by remember { mutableStateOf(false) }
    var searchText by remember { mutableStateOf("") }
    var replaceText by remember { mutableStateOf("") }
    var matchCase by remember { mutableStateOf(false) }
    var useRegex by remember { mutableStateOf(false) }
    var wholeWord by remember { mutableStateOf(false) }
    var searchError by remember { mutableStateOf("") }
    LaunchedEffect(editorValue.selection) {
        traceEditorInput(
            editorContext,
            "editor_selection_changed",
            "start=${editorValue.selection.start} end=${editorValue.selection.end} selectedLength=${kotlin.math.abs(editorValue.selection.end - editorValue.selection.start)}"
        )
    }
    val cursorOffset = editorValue.selection.start.coerceIn(0, editorValue.text.length)
    val textBeforeCursor = editorValue.text.substring(0, cursorOffset)
    val cursorLine = textBeforeCursor.count { it == '\n' } + 1
    val cursorColumn = textBeforeCursor.length - (textBeforeCursor.lastIndexOf('\n') + 1) + 1
    val syntaxDefaultColor = MaterialTheme.colorScheme.onBackground
    val syntaxTransformation = remember(syntaxPalette, syntaxDefaultColor) {
        PythonSyntaxTransformation(
            keywordColor = syntaxPalette.keyword,
            stringColor = syntaxPalette.string,
            numberColor = syntaxPalette.number,
            commentColor = syntaxPalette.comment,
            builtinColor = syntaxPalette.builtin,
            functionColor = syntaxPalette.function,
            booleanColor = syntaxPalette.boolean,
            operatorColor = syntaxPalette.operator,
            defaultColor = syntaxDefaultColor
        )
    }

    WorkspacePane(title = "編輯器", modifier = modifier) {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            // Match the terminal toolbar: 36dp touch targets, 12dp clipping, outline glyphs and muted theme tint.
            Row(
                Modifier.fillMaxWidth().height(36.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "$fileName  ·  行 $cursorLine 列 $cursorColumn",
                    modifier = Modifier.weight(1f),
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFamily = editorCodeFontFamily
                    ),
                    maxLines = 1
                )
                IconButton(onClick = {
                    if (source.isNotEmpty()) {
                        val hadFinalNewline = source.endsWith("\n")
                        val cleaned = source.lines().joinToString("\n") { it.trimEnd() }
                        onSourceChange(cleaned.trimEnd() + if (hadFinalNewline) "\n" else "")
                    }
                }, modifier = Modifier.size(36.dp).clip(RoundedCornerShape(12.dp))) {
                    Icon(Icons.Outlined.Brush, contentDescription = "格式整理",
                        tint = toolbarIconTint, modifier = Modifier.size(16.dp))
                }
                IconButton(onClick = { showSearchReplace = true; searchError = "" },
                    modifier = Modifier.size(36.dp).clip(RoundedCornerShape(12.dp))) {
                    Icon(Icons.Outlined.Search, contentDescription = "搜尋／取代",
                        tint = toolbarIconTint, modifier = Modifier.size(16.dp))
                }
                IconButton(onClick = onOpenExamples, modifier = Modifier.size(36.dp).clip(RoundedCornerShape(12.dp))) {
                    BookOpenMark(Modifier.size(16.dp))
                }
                IconButton(onClick = onNewFile, modifier = Modifier.size(36.dp).clip(RoundedCornerShape(12.dp))) {
                    Icon(Icons.Outlined.Add, contentDescription = "新增 Python 檔案",
                        tint = toolbarIconTint, modifier = Modifier.size(16.dp))
                }
                IconButton(onClick = {
                    showSymbolPanel = !showSymbolPanel
                }, modifier = Modifier.size(36.dp).clip(RoundedCornerShape(12.dp))) {
                    Icon(Icons.Outlined.Keyboard, contentDescription = if (showSymbolPanel) "收起程式符號" else "程式符號",
                        tint = if (showSymbolPanel) MaterialTheme.colorScheme.primary else toolbarIconTint,
                        modifier = Modifier.size(16.dp))
                }
                IconButton(onClick = onSave, enabled = true, modifier = Modifier.size(36.dp).clip(RoundedCornerShape(12.dp))) {
                    Icon(Icons.Outlined.Save, contentDescription = "儲存",
                        tint = toolbarIconTint, modifier = Modifier.size(16.dp))
                }
                if (showExecutionControls) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(0.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (isScriptRunning) {
                        TextButton(
                            onClick = onPauseOrResumeScript,
                            contentPadding = PaddingValues(horizontal = 5.dp, vertical = 2.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                                Icon(if (isScriptPaused) Icons.Filled.PlayArrow else Icons.Filled.Pause, contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(15.dp))
                                Text(if (isScriptPaused) "繼續" else "暫停", color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                            }
                        }
                    }
                    TextButton(
                        enabled = isScriptRunning || source.isNotBlank(),
                        onClick = onRunOrStopScript,
                        contentPadding = PaddingValues(horizontal = 5.dp, vertical = 2.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                            Icon(if (isScriptRunning) Icons.Filled.Stop else Icons.Filled.PlayArrow, contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(15.dp))
                            Text(if (isScriptRunning) "停止" else "執行",
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1)
                        }
                    }
                }
                }
            }
            CompositionLocalProvider(LocalTextToolbar provides keyboardPreservingTextToolbar) {
                OutlinedTextField(
                value = editorValue,
                onValueChange = {
                    val adjusted = applyPythonEditorInput(editorValue, it, editorTabSize)
                    traceEditorInput(
                        editorContext,
                        "editor_value_changed",
                        "textLength=${adjusted.text.length} selectionStart=${adjusted.selection.start} selectionEnd=${adjusted.selection.end} composing=${adjusted.composition != null}"
                    )
                    editorValue = adjusted
                    pushHistory(adjusted.text)
                    onSourceChange(adjusted.text)
                },
                modifier = Modifier.weight(1f).fillMaxWidth()
                    // Observe touch boundaries without consuming events or changing TextField gestures.
                    .pointerInput(editorContext) {
                        awaitEachGesture {
                            val down = awaitFirstDown(pass = PointerEventPass.Initial)
                            val downAt = SystemClock.elapsedRealtime()
                            traceEditorInput(
                                editorContext,
                                "editor_pointer_down",
                                "pointerId=${down.id.value} xPx=${down.position.x.toInt()} yPx=${down.position.y.toInt()} consumed=${down.isConsumed}"
                            )
                            // awaitEachGesture already provides the restricted pointer-event scope.
                            // Keep the event loop directly in that scope; nesting awaitPointerEventScope
                            // here is rejected by Kotlin's restricted suspension rules.
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed) {
                                    traceEditorInput(
                                        editorContext,
                                        "editor_pointer_up",
                                        "durationMs=${SystemClock.elapsedRealtime() - downAt} consumed=${change.isConsumed}"
                                    )
                                    break
                                }
                            }
                        }
                    }
                    .onFocusChanged { state ->
                        traceEditorInput(
                            editorContext,
                            "editor_focus_changed",
                            "isFocused=${state.isFocused} hasFocus=${state.hasFocus} isCaptured=${state.isCaptured}"
                        )
                    }
                    .focusRequester(focusRequester),
                textStyle = MaterialTheme.typography.bodyMedium.copy(
                    fontFamily = editorCodeFontFamily,
                    color = MaterialTheme.colorScheme.onBackground,
                    fontSize = editorFontSize.sp,
                    lineHeight = (editorFontSize * 1.65f).sp
                ),
                placeholder = { Text("Python 程式碼") },
                visualTransformation = syntaxTransformation,
                singleLine = false,
                colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = Color.Transparent,
                    unfocusedBorderColor = Color.Transparent,
                    disabledBorderColor = Color.Transparent,
                    errorBorderColor = Color.Transparent,
                    focusedContainerColor = Color.Transparent,
                    unfocusedContainerColor = Color.Transparent,
                    disabledContainerColor = Color.Transparent
                )
                )
            }
            if (editorSymbolBar && showSymbolPanel) {
                val pythonSymbols = listOf(
                    "()", "[]", "{}", ":", "=", "==", "!=", "<", "<=", ">", ">=",
                    "+", "-", "*", "**", "/", "//", "%", "+=", "-=", "*=", "/=",
                    "->", ":=", "<<", ">>", "...", ",", ";", ".", "_", "'", "\"",
                    "@", "#", "|", "&", "^", "~", "\\", "⇥"
                )
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // Match the legacy Android symbol panel: history and cursor controls
                    // live inside the keyboard panel, not in the editor toolbar.
                    DroidPyActionButton(
                        onClick = {
                            if (historyIndex > 0) {
                                val nextIndex = historyIndex - 1
                                historyIndex = nextIndex
                                val restored = editHistory[nextIndex]
                                editorValue = androidx.compose.ui.text.input.TextFieldValue(
                                    text = restored,
                                    selection = androidx.compose.ui.text.TextRange(
                                        editorValue.selection.start.coerceIn(0, restored.length)
                                    )
                                )
                                onSourceChange(restored)
                            }
                        },
                        enabled = historyIndex > 0,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Icon(Icons.Filled.Undo, contentDescription = "復原", modifier = Modifier.size(18.dp))
                    }
                    DroidPyActionButton(
                        onClick = {
                            if (historyIndex < editHistory.lastIndex) {
                                val nextIndex = historyIndex + 1
                                historyIndex = nextIndex
                                val restored = editHistory[nextIndex]
                                editorValue = androidx.compose.ui.text.input.TextFieldValue(
                                    text = restored,
                                    selection = androidx.compose.ui.text.TextRange(
                                        editorValue.selection.start.coerceIn(0, restored.length)
                                    )
                                )
                                onSourceChange(restored)
                            }
                        },
                        enabled = historyIndex < editHistory.lastIndex,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Icon(Icons.Filled.Redo, contentDescription = "重做", modifier = Modifier.size(18.dp))
                    }
                    DroidPyActionButton(
                        onClick = {
                            val cursor = (editorValue.selection.start - 1).coerceAtLeast(0)
                            editorValue = editorValue.copy(selection = androidx.compose.ui.text.TextRange(cursor))
                            focusRequester.requestFocus()
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                    ) { Text("‹", fontSize = 20.sp) }
                    DroidPyActionButton(
                        onClick = {
                            val cursor = (editorValue.selection.start + 1).coerceAtMost(editorValue.text.length)
                            editorValue = editorValue.copy(selection = androidx.compose.ui.text.TextRange(cursor))
                            focusRequester.requestFocus()
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                    ) { Text("›", fontSize = 20.sp) }
                    pythonSymbols.forEach { symbol ->
                        DroidPyActionButton(
                            onClick = {
                                val paired = symbol in setOf("()", "[]", "{}", "'", "\"")
                                val insertion = when (symbol) {
                                    "⇥" -> " ".repeat(editorTabSize)
                                    else -> symbol
                                }
                                val current = editorValue
                                val start = current.selection.min.coerceIn(0, current.text.length)
                                val end = current.selection.max.coerceIn(start, current.text.length)
                                val updatedText = current.text.replaceRange(start, end, insertion)
                                val cursor = start + if (paired) 1 else insertion.length
                                editorValue = androidx.compose.ui.text.input.TextFieldValue(
                                    text = updatedText,
                                    selection = androidx.compose.ui.text.TextRange(cursor)
                                )
                                pushHistory(updatedText)
                                onSourceChange(updatedText)
                                focusRequester.requestFocus()
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            colors = androidx.compose.material3.ButtonDefaults.textButtonColors(
                                containerColor = Color.Transparent,
                                contentColor = MaterialTheme.colorScheme.primary
                            )
                        ) { Text(symbol) }
                    }
                }
            }
        }
    }

    if (showSearchReplace) {
        val matchCount = remember(source, searchText, matchCase, useRegex, wholeWord) {
            if (searchText.isBlank()) 0 else try {
                val options = if (matchCase) emptySet() else setOf(RegexOption.IGNORE_CASE)
                val expression = if (useRegex) searchText else Regex.escape(searchText)
                val boundedExpression = if (wholeWord) "(?<![\\p{L}\\p{N}_])(?:$expression)(?![\\p{L}\\p{N}_])" else expression
                Regex(boundedExpression, options).findAll(source).count()
            } catch (_: Exception) { -1 }
        }
        AlertDialog(
            containerColor = settingsContainerColor(),
            onDismissRequest = { showSearchReplace = false },
            title = { Text("搜尋與取代") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = searchText,
                        onValueChange = { searchText = it; searchError = "" },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("搜尋內容") }
                    )
                    OutlinedTextField(
                        value = replaceText,
                        onValueChange = { replaceText = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("取代為") }
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = matchCase, onCheckedChange = { matchCase = it })
                        Text("區分大小寫")
                        Checkbox(checked = useRegex, onCheckedChange = { useRegex = it })
                        Text("正規表示式")
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = wholeWord, onCheckedChange = { wholeWord = it })
                        Text("整字匹配")
                    }
                    Text(
                        if (matchCount < 0) "正規表示式格式錯誤"
                        else "找到 $matchCount 處",
                        color = if (matchCount < 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall
                    )
                    if (searchError.isNotBlank()) {
                        Text(searchError, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                DroidPyActionButton(
                    enabled = searchText.isNotEmpty() && matchCount > 0,
                    onClick = {
                        try {
                            val options = if (matchCase) emptySet() else setOf(RegexOption.IGNORE_CASE)
                            val expression = if (useRegex) searchText else Regex.escape(searchText)
                            val boundedExpression = if (wholeWord) "(?<![\\p{L}\\p{N}_])(?:$expression)(?![\\p{L}\\p{N}_])" else expression
                            val pattern = Regex(boundedExpression, options)
                            onSourceChange(pattern.replace(source, replaceText))
                            searchError = "已全部取代"
                        } catch (error: Exception) {
                            searchError = error.message ?: "取代失敗"
                        }
                    }
                ) { Text("全部取代") }
            },
            dismissButton = {
                DroidPyActionButton(onClick = { showSearchReplace = false }) { Text("完成") }
            }
        )
    }
}

@Composable
private fun RuntimeTerminalPane(
    runtimeReady: Boolean,
    runtimeManager: TermuxRuntimeManager,
    runtimeStatus: String,
    externalOutput: String,
    modifier: Modifier = Modifier,
    onClose: () -> Unit = {},
    isScriptRunning: Boolean = false,
    isScriptPaused: Boolean = false,
    scriptStartedAtElapsedMs: Long? = null,
    completedScriptDurationMs: Long? = null,
    terminalActivityStartedAtElapsedMs: Long? = null,
    completedTerminalActivityDurationMs: Long? = null,
    onTerminalActivityStarted: (Long) -> Unit = {},
    onTerminalActivityFinished: (Long) -> Unit = {},
    onTerminalActivityDurationCleared: () -> Unit = {},
    onRunOrStopScript: () -> Unit = {},
    onPauseOrResumeScript: () -> Unit = {},
    onClearOutput: () -> Unit = {},
    onRequestTerminal: () -> Unit = {},
    initializePythonOnDemand: Boolean = false,
    pythonHealthRefreshKey: Int = 0,
    onPythonInitialized: () -> Unit = {},
    onPythonInitializationCancelled: () -> Unit = {},
    showExecutionControls: Boolean = true,
    terminalInputEnabled: Boolean = true,
    onTerminalSizeChanged: (Int, Int) -> Unit = { _, _ -> }
) {
    val terminalHost = if (runtimeReady) runtimeManager.terminalHostOrNull() else null
    if (!runtimeReady || terminalHost == null) {
        Box(
            modifier = modifier
                .background(Color.Transparent),
            contentAlignment = Alignment.Center
        ) {
            Text(
                if (runtimeReady) "正在重新連接原生終端…" else runtimeStatus,
                color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.72f),
                style = MaterialTheme.typography.bodySmall
            )
        }
    } else {
        NativeTerminalScreen(
            terminalHost = terminalHost,
            runtimeGateway = runtimeManager.gateway,
            externalOutput = externalOutput,
            locale = "zh-TW",
            onClose = onClose,
            modifier = modifier,
            isScriptRunning = isScriptRunning,
            isScriptPaused = isScriptPaused,
            scriptStartedAtElapsedMs = scriptStartedAtElapsedMs,
            completedScriptDurationMs = completedScriptDurationMs,
            terminalActivityStartedAtElapsedMs = terminalActivityStartedAtElapsedMs,
            completedTerminalActivityDurationMs = completedTerminalActivityDurationMs,
            onTerminalActivityStarted = onTerminalActivityStarted,
            onTerminalActivityFinished = onTerminalActivityFinished,
            onTerminalActivityDurationCleared = onTerminalActivityDurationCleared,
            onRunOrStopScript = onRunOrStopScript,
            onPauseOrResumeScript = onPauseOrResumeScript,
            onClearOutput = onClearOutput,
            onRequestTerminal = onRequestTerminal,
            initializePythonOnDemand = initializePythonOnDemand,
            pythonHealthRefreshKey = pythonHealthRefreshKey,
            onPythonInitialized = onPythonInitialized,
            onPythonInitializationCancelled = onPythonInitializationCancelled,
            showExecutionControls = showExecutionControls,
            terminalInputEnabled = terminalInputEnabled,
            onTerminalSizeChanged = onTerminalSizeChanged
        )
    }
}

@Composable
private fun WorkspacePane(
    title: String,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    Box(modifier = modifier.padding(horizontal = 4.dp)) {
        content()
    }
}

@Composable
private fun BoxWithAdaptiveLayout(content: @Composable (Boolean) -> Unit) {
    val configuration = LocalConfiguration.current
    // Classify the device by its smallest width, not the current orientation.
    // A phone in landscape can exceed 700dp temporarily but must retain phone navigation.
    val isTablet = configuration.smallestScreenWidthDp >= 600
    androidx.compose.foundation.layout.BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        content(isTablet)
    }
}
