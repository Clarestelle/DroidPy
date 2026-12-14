package org.droidpy.next.ui.settings

import org.droidpy.next.BuildConfig

import org.droidpy.next.ui.interaction.WorkspaceBackHandler
import org.droidpy.next.ui.DroidPyTypography
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

private suspend fun packagePost(endpoint: String, token: String, path: String, body: JSONObject, timeoutMs: Int = 180000): String =
    withContext(Dispatchers.IO) {
        val c = (URL(endpoint.trimEnd('/') + path).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 10000
            readTimeout = timeoutMs
            setRequestProperty("X-DroidPy-Token", token)
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            doOutput = true
        }
        try {
            c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val raw = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                val detail = try {
                    JSONObject(raw).optString("error").takeIf { it.isNotBlank() }
                } catch (_: Exception) {
                    null
                } ?: raw.takeIf { it.isNotBlank() } ?: "Request failed"
                error("HTTP " + code + ": " + detail)
            }
            raw
        } finally { c.disconnect() }
    }

private data class PackageCommandResult(
    val stdout: String,
    val stderr: String,
    val exitCode: Int
) {
    fun displayText(): String = listOf(stdout.trimEnd(), stderr.trimEnd())
        .filter { it.isNotBlank() }
        .joinToString("\n")
}

private suspend fun packageShellCommand(
    endpoint: String,
    token: String,
    command: String,
    timeoutMs: Int = 180000
): PackageCommandResult {
    val raw = packagePost(
        endpoint,
        token,
        "/shell",
        JSONObject().put("command", command),
        timeoutMs
    )
    return try {
        val response = JSONObject(raw)
        PackageCommandResult(
            stdout = response.optString("stdout"),
            stderr = response.optString("stderr"),
            exitCode = response.optInt("exitCode", 1)
        )
    } catch (_: Exception) {
        PackageCommandResult(raw, "Invalid shell response", 1)
    }
}

private data class PackageStreamResult(val output: String, val exitCode: Int)

private suspend fun packageStream(
    endpoint: String,
    token: String,
    path: String,
    body: JSONObject,
    timeoutMs: Int = 900000,
    onOutput: (String) -> Unit
): PackageStreamResult = withContext(Dispatchers.IO) {
    val connection = (URL(endpoint.trimEnd('/') + path).openConnection() as HttpURLConnection).apply {
        requestMethod = "POST"
        connectTimeout = 10000
        readTimeout = timeoutMs
        setRequestProperty("X-DroidPy-Token", token)
        setRequestProperty("Content-Type", "application/json; charset=utf-8")
        doOutput = true
    }
    val collected = StringBuilder()
    var exitCode = 1
    var receivedDone = false
    try {
        connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        val code = connection.responseCode
        if (code !in 200..299) {
            val raw = connection.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            error("HTTP $code: " + raw.ifBlank { "Request failed" })
        }
        connection.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
            lines.forEach { line ->
                if (line.isBlank()) return@forEach
                val event = try { JSONObject(line) } catch (_: Exception) { null } ?: return@forEach
                when (event.optString("type")) {
                    "stdout", "stderr" -> {
                        val chunk = event.optString("data")
                        if (chunk.isNotEmpty()) {
                            collected.append(chunk)
                            withContext(Dispatchers.Main) { onOutput(collected.toString()) }
                        }
                    }
                    "done" -> {
                        exitCode = event.optInt("exitCode", 1)
                        receivedDone = true
                    }
                }
            }
        }
        if (!receivedDone) error("Install stream ended before completion status was received.")
        PackageStreamResult(collected.toString(), exitCode)
    } finally {
        connection.disconnect()
    }
}

private suspend fun packageHealth(endpoint: String, token: String): JSONObject =
    withContext(Dispatchers.IO) {
        val c = (URL(endpoint.trimEnd('/') + "/health").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10000
            readTimeout = 30000
            setRequestProperty("X-DroidPy-Token", token)
        }
        try {
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val raw = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: "{}"
            if (code !in 200..299) error("HTTP " + code + ": " + raw)
            JSONObject(raw)
        } finally { c.disconnect() }
    }

private fun quotePackage(value: String) = "'" + value.replace("'", "'\\''") + "'"

private fun normalizePackageName(value: String) = value.trim().lowercase().replace(Regex("[-_.]+"), "-")

private data class NativeOutdatedPackage(val name: String, val currentVersion: String, val latestVersion: String)

private fun parseNativeOutdatedPackages(raw: String, installedApt: List<String>): List<NativeOutdatedPackage> {
    val start = raw.indexOf('[')
    val end = raw.lastIndexOf(']')
    if (start < 0 || end <= start) return emptyList()
    return try {
        val aptNames = installedApt.map { normalizePackageName(it.substringBefore("==")) }.toSet()
        val nativeNames = nativePackageCatalog.filter { it.mode == "pkg" }
            .flatMap { listOf(it.name, it.target) + it.aliases }.map(::normalizePackageName).toSet()
        val json = JSONArray(raw.substring(start, end + 1))
        (0 until json.length()).mapNotNull { index ->
            val item = json.optJSONObject(index) ?: return@mapNotNull null
            val name = item.optString("name").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val current = item.optString("version").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val latest = item.optString("latest_version").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val normalized = normalizePackageName(name)
            if (current == latest || normalized in aptNames || normalized in nativeNames) null
            else NativeOutdatedPackage(name, current, latest)
        }.sortedBy { it.name.lowercase() }
    } catch (_: Exception) {
        emptyList()
    }
}

private fun parseOfficialOutdatedPackages(raw: String, installedApt: List<String>): List<NativeOutdatedPackage> {
    val aptNames = installedApt.map { normalizePackageName(it.substringBefore("==")) }.toSet()
    val nativeNames = nativePackageCatalog.filter { it.mode == "pkg" }
        .flatMap { listOf(it.name, it.target) + it.aliases }.map(::normalizePackageName).toSet()
    val row = Regex("^(.+?)\\s+(.+?)\\s+->\\s+(.+?)\\s*$")
    return raw.lineSequence().mapNotNull { line ->
        val match = row.matchEntire(line.trim()) ?: return@mapNotNull null
        val name = match.groupValues[1].trim()
        val current = match.groupValues[2].trim()
        val latest = match.groupValues[3].trim()
        val normalized = normalizePackageName(name)
        if (name.isBlank() || current.isBlank() || latest.isBlank() ||
            current == latest || normalized in aptNames || normalized in nativeNames
        ) null else NativeOutdatedPackage(name, current, latest)
    }.distinctBy { normalizePackageName(it.name) }.sortedBy { it.name.lowercase() }.toList()
}

private val protectedAptPackages = setOf("apt", "dpkg", "bash", "dash", "coreutils", "python", "python-pip", "busybox", "termux-tools", "libandroid-support", "libc++")
private val protectedPipPackages = setOf("pip", "setuptools", "wheel")

private val packageNamePattern = Regex("[A-Za-z0-9][A-Za-z0-9_.+:-]{0,127}")

private fun JSONObject.readNames(key: String): List<String> {
    val array = optJSONArray(key) ?: return emptyList()
    return (0 until array.length()).mapNotNull { array.optString(it).takeIf(String::isNotBlank) }
}

@Composable
fun NativePackageManagerScreen(
    endpoint: String,
    token: String,
    locale: String,
    trustedHost: Boolean = false,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val zh = locale == "zh-TW" || locale == "zh-CN"
    val scope = rememberCoroutineScope()
    val clipboardManager = LocalClipboardManager.current
    var source by remember { mutableStateOf("pip") }
    var category by remember { mutableStateOf("all") }
    var packageName by remember { mutableStateOf("") }
    var nativeLibraryPath by remember { mutableStateOf("") }
    var removePackageName by remember { mutableStateOf("") }
    var removePackageSource by remember { mutableStateOf("apt") }
    var output by remember { mutableStateOf(if (zh) "正在讀取套件環境…" else "Loading package environment…") }
    var busy by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var hasPython by remember { mutableStateOf(false) }
    var pythonVersion by remember { mutableStateOf("—") }
    var pythonProvider by remember { mutableStateOf("unknown") }
    var pipOperationsAvailable by remember { mutableStateOf(false) }
    var arch by remember { mutableStateOf("—") }
    var aptPackages by remember { mutableStateOf(emptyList<String>()) }
    var pipPackages by remember { mutableStateOf(emptyList<String>()) }
    var confirmRemove by remember { mutableStateOf(false) }
    var confirmUpgradeApt by remember { mutableStateOf(false) }
    var showOperationDialog by remember { mutableStateOf(false) }
    var outdatedPip by remember { mutableStateOf(emptyList<NativeOutdatedPackage>()) }
    val operationOutputScroll = rememberScrollState()
    LaunchedEffect(output) { operationOutputScroll.animateScrollTo(operationOutputScroll.maxValue) }

    suspend fun refreshInventory() {
        loading = true
        try {
            val info = packageHealth(endpoint, token)
            hasPython = info.optBoolean("hasPython", false)
            pythonVersion = info.optString("pythonVersion", "—")
            pythonProvider = info.optString("pythonProvider", "termux")
            pipOperationsAvailable = info.optBoolean("pipOperationsAvailable", true)
            arch = info.optString("arch", "—")
            aptPackages = info.readNames("installedPkgPackages").sortedBy { it.lowercase() }
            pipPackages = info.readNames("installedPipPackages").sortedBy { it.lowercase() }
        } catch (e: Exception) {
            output = (if (zh) "環境讀取失敗：" else "Environment read failed: ") +
                (e.message ?: "Unknown error")
        } finally { loading = false }
    }

    suspend fun runOperation(
        path: String,
        body: JSONObject,
        label: String,
        timeoutMs: Int = if (path == "/install-stream" || path == "/shell-stream" || path == "/official-pip-stream") 900000 else 180000,
    ) {
        if (busy) return
        busy = true
        showOperationDialog = true
        output = label + "\n" + (if (zh) "正在連線並等待套件輸出…\n" else "Connecting and waiting for package output…\n")
        try {
            if (path == "/install-stream" || path == "/shell-stream" || path == "/official-pip-stream" || path == "/environment-check") {
                val result = packageStream(endpoint, token, path, body, timeoutMs) { streamed ->
                    output = label + "\n" + streamed
                }
                output = label + "\n" + result.output +
                    if (result.exitCode == 0) {
                        if (zh) "\n操作已完成。" else "\nOperation completed."
                    } else {
                        (if (zh) "\n操作失敗，退出碼：" else "\nOperation failed, exit code: ") + result.exitCode
                    }
                if (result.exitCode != 0) error("Package operation exited with code " + result.exitCode)
            } else {
                val result = packageShellCommand(endpoint, token, body.optString("command"), timeoutMs)
                output = label + "\n" + result.displayText()
                if (result.exitCode != 0) error("Command exited with code " + result.exitCode)
            }
            refreshInventory()
            outdatedPip = emptyList()
        } catch (e: Exception) {
            val detail = e.message ?: "Unknown error"
            if (!output.contains(detail)) output += "\n" + (if (zh) "操作失敗：" else "Operation failed: ") + detail
        } finally { busy = false }
    }

    LaunchedEffect(endpoint, token) { refreshInventory() }
    WorkspaceBackHandler(onBack = onClose)

    fun checkOutdatedPip() {
        if (busy) return
        if (!pipOperationsAvailable) {
            output = if (zh) "官方 CPython 的 PyPI 套件通道尚未接線，未執行任何 Termux 套件操作。" else "Official CPython PyPI routing is not connected yet; no Termux package operation was run."
            showOperationDialog = true
            return
        }
        scope.launch {
            busy = true
            showOperationDialog = true
            output = if (zh) "正在檢查 PyPI 套件更新…" else "Checking PyPI package updates…"
            try {
                if (pythonProvider == "official-jni") {
                    val result = packageStream(
                        endpoint,
                        token,
                        "/official-pip-stream",
                        JSONObject().put("operation", "outdated").put("trustedHost", trustedHost),
                        timeoutMs = 900000
                    ) { streamed -> output = streamed }
                    output = result.output
                    if (result.exitCode != 0) error("Official pip update check exited with code " + result.exitCode)
                    outdatedPip = parseOfficialOutdatedPackages(result.output, aptPackages)
                } else {
                    val trustedFlags = if (trustedHost) " --trusted-host pypi.org --trusted-host files.pythonhosted.org" else ""
                    val result = packageShellCommand(
                        endpoint, token,
                        "python -m pip list --outdated --format=json$trustedFlags"
                    )
                    output = result.displayText()
                    if (result.exitCode != 0) error("Update check exited with code " + result.exitCode)
                    outdatedPip = parseNativeOutdatedPackages(result.stdout, aptPackages)
                }
                output = if (outdatedPip.isEmpty()) {
                    if (zh) "檢查完成：沒有可更新的 PyPI 套件。" else "Check complete: no outdated PyPI packages."
                } else {
                    (if (zh) "找到 " else "Found ") + outdatedPip.size +
                        (if (zh) " 個可更新套件。" else " outdated package(s).") + "\n" +
                        outdatedPip.joinToString("\n") { "${it.name}: ${it.currentVersion} → ${it.latestVersion}" }
                }
            } catch (e: Exception) {
                output = (if (zh) "更新檢查失敗：" else "Update check failed: ") + (e.message ?: "Unknown error")
            } finally { busy = false }
        }
    }

    fun upgradeAllPip() {
        if (busy) return
        if (!pipOperationsAvailable) {
            output = if (zh) "官方 CPython 的 PyPI 套件通道尚未接線，未執行任何 Termux 套件操作。" else "Official CPython PyPI routing is not connected yet; no Termux package operation was run."
            showOperationDialog = true
            return
        }
        val nativeNames = nativePackageCatalog.filter { it.mode == "pkg" }
            .flatMap { listOf(it.name, it.target) + it.aliases }.map(::normalizePackageName).toSet()
        val protectedNames = protectedPipPackages.map(::normalizePackageName).toSet()
        val targets = pipPackages.map { it.substringBefore("==").trim() }
            .filter { it.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}")) }
            .filter { name ->
                val normalized = normalizePackageName(name)
                normalized !in protectedNames && normalized !in nativeNames &&
                    aptPackages.none { normalizePackageName(it.substringBefore("==")) == normalized }
            }.distinct()
        scope.launch {
            if (pythonProvider == "official-jni") {
                runOperation(
                    "/official-pip-stream",
                    JSONObject()
                        .put("operation", "upgrade_all")
                        .put("packages", JSONArray(targets))
                        .put("trustedHost", trustedHost),
                    if (zh) "批次更新官方 CPython 套件" else "Upgrade all official CPython packages",
                    timeoutMs = 900000
                )
            } else {
                val hostFlags = if (trustedHost) " --trusted-host pypi.org --trusted-host files.pythonhosted.org" else ""
                val command = if (targets.isEmpty()) "python -m pip install --upgrade --index-url https://pypi.org/simple$hostFlags pip"
                    else "python -m pip install --upgrade --index-url https://pypi.org/simple$hostFlags " + targets.joinToString(" ") { quotePackage(it) }
                runOperation(
                    "/shell-stream", JSONObject().put("command", command),
                    if (zh) "批次更新 PyPI 套件" else "Upgrade all PyPI packages",
                    timeoutMs = 900000
                )
            }
        }
    }

    val installed = if (source == "apt") aptPackages else pipPackages
    val filteredInstalled = remember(installed, packageName) {
        if (packageName.isBlank()) installed
        else installed.filter { it.contains(packageName.trim(), ignoreCase = true) }
    }
    val validPackage = packageName.trim().matches(packageNamePattern)
    val catalogMatches = remember(packageName, category) { searchNativePackageCatalog(packageName, category) }

    Surface(modifier.fillMaxSize(), color = settingsContainerColor()) {
        Column(Modifier.fillMaxSize()) {
            // Navigation uses Android's system Back action/gesture; keep the app bar focused on content.
            Surface(color = settingsContainerColor(), tonalElevation = 2.dp) {
                Row(
                    Modifier.fillMaxWidth().statusBarsPadding().heightIn(min = 60.dp)
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            if (zh) "套件管理" else "Package manager",
                            style = MaterialTheme.typography.titleLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            if (BuildConfig.FLAVOR == "beta") {
                                if (zh) "Beta 完整相容性測試庫 · Frostwork" else "Beta compatibility lab · Frostwork"
                            } else {
                                if (zh) "正式版常用套件" else "Stable essentials"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1
                        )
                    }
                    TextButton(
                        enabled = !busy && !loading,
                        onClick = { scope.launch { refreshInventory() } }
                    ) { Text(if (loading) "…" else if (zh) "重新整理" else "Refresh") }
                }
            }

            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                // Compact runtime status card, using the active theme's native Material surface.
                Card(
                    colors = CardDefaults.cardColors(containerColor = settingsContainerColor()),
                    shape = RoundedCornerShape(20.dp)
                ) {
                    Column(
                        Modifier.fillMaxWidth().padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                if (zh) "執行環境" else "Runtime",
                                style = MaterialTheme.typography.titleMedium,
                                modifier = Modifier.weight(1f)
                            )
                            AssistChip(
                                onClick = {},
                                enabled = false,
                                label = {
                                    Text(
                                        if (hasPython) {
                                            when (pythonProvider) {
                                                "official-jni" -> if (zh) "官方 CPython · JNI" else "Official CPython · JNI"
                                                else -> if (zh) "Termux Python" else "Termux Python"
                                            }
                                        } else {
                                            if (zh) "尚未就緒" else "Not ready"
                                        }
                                    )
                                }
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                            Column(Modifier.weight(1f)) {
                                Text("Python", style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(pythonVersion, style = MaterialTheme.typography.bodyLarge)
                                Text(
                                    if (pythonProvider == "official-jni") {
                                        if (zh) "官方 Android 嵌入式執行環境" else "Official Android embedded runtime"
                                    } else {
                                        if (zh) "Termux 執行環境" else "Termux runtime"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Column(Modifier.weight(1f)) {
                                Text(if (zh) "裝置架構" else "Architecture",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(arch, style = MaterialTheme.typography.bodyLarge)
                            }
                            Column(Modifier.weight(1f)) {
                                Text(if (zh) "已安裝" else "Installed",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(installed.size.toString(), style = MaterialTheme.typography.bodyLarge)
                            }
                        }
                    }
                }

                Card(
                    colors = CardDefaults.cardColors(containerColor = settingsContainerColor()),
                    shape = RoundedCornerShape(20.dp)
                ) {
                    Column(
                        Modifier.fillMaxWidth().padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(if (zh) "Android 原生套件相容性" else "Android native package compatibility",
                            style = MaterialTheme.typography.titleMedium)
                        Text(
                            if (zh) "檢查 .so 的 ARM64 架構、Python ABI 與動態相依庫。套件安裝優先使用相容的 Android 預編譯版本，不要求在手機上安裝 C++／Rust 編譯工具。"
                            else "Inspect .so architecture, Python ABI and shared-library dependencies. Package installation uses compatible Android prebuilt packages; no on-device C++/Rust toolchain is required.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            TextButton(
                                enabled = !busy && !loading,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    scope.launch {
                                        runOperation("/environment-check",
                                            JSONObject(),
                                            if (zh) "檢查原生環境" else "Check native environment")
                                    }
                                }
                            ) { Text(if (zh) "環境檢查" else "Check") }
                        }
                        OutlinedTextField(
                            value = nativeLibraryPath,
                            onValueChange = { nativeLibraryPath = it },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            label = { Text(if (zh) ".so 檔案路徑" else ".so file path") },
                            placeholder = { Text("\$PREFIX/lib/example.so") },
                            enabled = !busy
                        )
                        TextButton(
                            enabled = !busy && !loading && nativeLibraryPath.isNotBlank(),
                            onClick = {
                                val path = quotePackage(nativeLibraryPath.trim())
                                scope.launch {
                                    runOperation("/shell-stream",
                                        JSONObject().put("command", "python \"\$HOME/.droidpy_lib/droidpy_native.py\" inspect $path"),
                                        if (zh) "檢查原生函式庫" else "Inspect shared library")
                                }
                            }
                        ) { Text(if (zh) "檢查 .so 相容性" else "Inspect .so compatibility") }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (zh) "套件來源" else "Package source",
                        style = MaterialTheme.typography.titleMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = source == "apt",
                            onClick = { if (!busy) { source = "apt"; packageName = "" } },
                            label = { Text(if (zh) "Termux 官方庫" else "Termux official") }
                        ,
                        colors = FilterChipDefaults.filterChipColors(
                            containerColor = Color.Transparent,
                            labelColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.82f),
                            selectedContainerColor = Color.Transparent,
                            selectedLabelColor = MaterialTheme.colorScheme.primary
                        ),
                        border = null
                    )
                        FilterChip(
                            selected = source == "pip",
                            onClick = { if (!busy) { source = "pip"; packageName = "" } },
                            label = { Text(if (zh) "PyPI 官方庫" else "PyPI official") }
                        ,
                        colors = FilterChipDefaults.filterChipColors(
                            containerColor = Color.Transparent,
                            labelColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.82f),
                            selectedContainerColor = Color.Transparent,
                            selectedLabelColor = MaterialTheme.colorScheme.primary
                        ),
                        border = null
                    )
                    }
                    Text(
                        if (source == "apt") {
                            if (zh) "使用 Termux 官方套件來源。" else "Uses the Termux package repositories."
                        } else {
                            if (zh) "使用 PyPI，並套用 DroidPy 的 Android／Python 相容性規則。" else
                                "Uses PyPI with DroidPy Android/Python compatibility rules."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (source == "pip" && pythonProvider == "official-jni" && !pipOperationsAvailable) {
                        Text(
                            if (zh) "官方 CPython 已選定。PyPI 套件管理正在接線中；目前暫停安裝、更新與移除，避免套件誤裝到 Termux Python。"
                            else "Official CPython is selected. PyPI package routing is still being connected; install, upgrade and removal are paused to prevent changes to the separate Termux Python environment.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.tertiary
                        )
                    }
                }

                Card(
                    colors = CardDefaults.cardColors(containerColor = settingsContainerColor()),
                    shape = RoundedCornerShape(18.dp)
                ) {
                    Column(Modifier.fillMaxWidth().padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(if (zh) "套件維護" else "Package maintenance",
                            style = MaterialTheme.typography.titleSmall)
                        if (source == "pip") {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(
                                    enabled = !busy && !loading && pipOperationsAvailable,
                                    modifier = Modifier.weight(1f),
                                    onClick = ::checkOutdatedPip
                                ) { Text(if (zh) "檢查更新" else "Check updates") }
                                TextButton(
                                    enabled = !busy && !loading && pipOperationsAvailable && pipPackages.isNotEmpty(),
                                    modifier = Modifier.weight(1f),
                                    onClick = ::upgradeAllPip
                                ) { Text(if (zh) "全部更新" else "Upgrade all") }
                            }
                            if (outdatedPip.isNotEmpty()) {
                                Text((if (zh) "可更新套件（" else "Updates available (") +
                                    outdatedPip.size + ")",
                                    style = MaterialTheme.typography.labelLarge)
                                outdatedPip.forEach { item ->
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f)) {
                                            Text(item.name, style = MaterialTheme.typography.bodyMedium)
                                            Text("${item.currentVersion} → ${item.latestVersion}",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                        TextButton(enabled = !busy && pipOperationsAvailable, onClick = {
                                            scope.launch {
                                                if (pythonProvider == "official-jni") {
                                                    runOperation(
                                                        "/official-pip-stream",
                                                        JSONObject().put("operation", "upgrade")
                                                            .put("package", item.name)
                                                            .put("trustedHost", trustedHost),
                                                        (if (zh) "更新 " else "Upgrade ") + item.name,
                                                        timeoutMs = 900000
                                                    )
                                                } else {
                                                    val command = "python -m pip install --upgrade" +
                                                        (if (trustedHost) " --trusted-host pypi.org --trusted-host files.pythonhosted.org" else "") +
                                                        " " + quotePackage(item.name)
                                                    runOperation("/shell-stream", JSONObject().put("command", command),
                                                        (if (zh) "更新 " else "Upgrade ") + item.name,
                                                        timeoutMs = 900000)
                                                }
                                            }
                                        }) { Text(if (zh) "更新" else "Update") }
                                    }
                                }
                            }
                        } else {
                            Text(if (zh) "更新 Termux 系統套件與相依項目。" else
                                "Update Termux system packages and dependencies.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            TextButton(
                                enabled = !busy && !loading && aptPackages.isNotEmpty(),
                                modifier = Modifier.fillMaxWidth(),
                                onClick = { confirmUpgradeApt = true }
                            ) { Text(if (zh) "更新所有 APT 套件" else "Upgrade all APT packages") }
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (zh) "搜尋套件" else "Find packages",
                        style = MaterialTheme.typography.titleMedium)
                    OutlinedTextField(
                        value = packageName,
                        onValueChange = { packageName = it },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = true,
                        singleLine = true,
                        shape = RoundedCornerShape(16.dp),
                        label = { Text(if (zh) "套件名稱或關鍵字" else "Package name or keyword") },
                        supportingText = {
                            Text(if (zh) {
                                if (source == "pip" && pythonProvider == "official-jni") "官方 CPython 的套件搜尋尚未接線；可直接輸入套件名稱安裝或更新。"
                                else "同一欄位可搜尋目錄、篩選已安裝套件，或直接輸入套件名稱操作。"
                            } else {
                                if (source == "pip" && pythonProvider == "official-jni") "Package index search is not wired for official CPython yet; install or upgrade by package name."
                                else "Use this field to search the catalog, filter installed packages, or enter a package name."
                            })
                        },
                        trailingIcon = {
                            if (packageName.isNotEmpty()) {
                                TextButton(onClick = { packageName = "" }, enabled = true) {
                                    Text(if (zh) "清除" else "Clear")
                                }
                            }
                        }
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(
                            enabled = !busy && validPackage && (source == "apt" || (pipOperationsAvailable && pythonProvider != "official-jni")),
                            modifier = Modifier.weight(1.15f).heightIn(min = 48.dp),
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp),
                            onClick = {
                                val name = packageName.trim()
                                scope.launch {
                                    busy = true
                                    output = if (zh) "正在搜尋套件…" else "Searching packages…"
                                    showOperationDialog = true
                                    try {
                                        val trustedFlags = if (trustedHost) " --trusted-host pypi.org --trusted-host files.pythonhosted.org" else ""
                                        val command = if (source == "apt") "pkg search " + quotePackage(name)
                                            else "python -m pip index versions --index-url https://pypi.org/simple$trustedFlags " + quotePackage(name)
                                        val result = packageShellCommand(endpoint, token, command)
                                        output = result.displayText().ifBlank {
                                            if (result.exitCode == 0) "No output." else "Command exited with code ${result.exitCode}"
                                        }
                                        if (result.exitCode != 0) output += "\nCommand exited with code ${result.exitCode}"
                                    } catch (e: Exception) {
                                        output = e.message ?: "Request failed"
                                    } finally { busy = false }
                                }
                            }
                        ) { Text(if (zh) "搜尋庫" else "Search") }
                        TextButton(
                            enabled = !busy && validPackage && (source == "apt" || pipOperationsAvailable),
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp),
                            onClick = {
                                val name = packageName.trim()
                                scope.launch {
                                    if (source == "pip" && pythonProvider == "official-jni") {
                                        runOperation(
                                            "/official-pip-stream",
                                            JSONObject().put("operation", "install")
                                                .put("package", name)
                                                .put("trustedHost", trustedHost),
                                            (if (zh) "安裝 " else "Installing ") + name
                                        )
                                    } else {
                                        runOperation("/install-stream",
                                            JSONObject().put("mode", if (source == "apt") "pkg" else "pip")
                                                .put("target", name).put("trustedHost", trustedHost),
                                            (if (zh) "安裝 " else "Installing ") + name
                                        )
                                    }
                                }
                            }
                        ) { Text(if (zh) "安裝" else "Install") }
                        TextButton(
                            enabled = !busy && validPackage && (source == "apt" || pipOperationsAvailable),
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp),
                            onClick = {
                                val name = packageName.trim()
                                scope.launch {
                                    if (source == "pip" && pythonProvider == "official-jni") {
                                        runOperation(
                                            "/official-pip-stream",
                                            JSONObject().put("operation", "upgrade")
                                                .put("package", name)
                                                .put("trustedHost", trustedHost),
                                            (if (zh) "更新 " else "Upgrade ") + name,
                                            timeoutMs = 900000
                                        )
                                    } else {
                                        runOperation("/install-stream",
                                            JSONObject().put("mode", if (source == "apt") "pkg-upgrade" else "pip-upgrade")
                                                .put("target", name).put("trustedHost", trustedHost),
                                            if (zh) "更新結果" else "Upgrade result")
                                    }
                                }
                            }
                        ) { Text(if (zh) "更新" else "Upgrade") }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(if (zh) "套件目錄" else "Package catalog",
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.weight(1f))
                        Text("${catalogMatches.size}" + (if (zh) " 項" else " items"),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(7.dp)
                    ) {
                        visibleNativePackageCategories.forEach { id ->
                            val label = when (id) {
                                "all" -> if (zh) "全部" else "All"
                                "crawler" -> if (zh) "爬蟲網路" else "Crawler"
                                "data" -> if (zh) "科學數據" else "Data"
                                "media" -> if (zh) "影音文件" else "Media"
                                "web" -> if (zh) "Web API" else "Web/API"
                                "automation" -> if (zh) "自動化" else "Automation"
                                "dev" -> if (zh) "開發測試" else "Development"
                                "database" -> if (zh) "資料庫" else "Database"
                                "document" -> if (zh) "文件格式" else "Documents"
                                "security" -> if (zh) "安全網路" else "Security"
                                else -> if (zh) "系統工具" else "System"
                            }
                            FilterChip(
                                selected = category == id,
                                onClick = { category = id },
                                label = { Text(label) }
                            ,
                        colors = FilterChipDefaults.filterChipColors(
                            containerColor = Color.Transparent,
                            labelColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.82f),
                            selectedContainerColor = Color.Transparent,
                            selectedLabelColor = MaterialTheme.colorScheme.primary
                        ),
                        border = null
                    )
                        }
                    }
                    if (catalogMatches.isEmpty()) {
                        Text(
                            if (zh) "沒有符合條件的目錄套件，可直接搜尋來源套件庫。" else
                                "No catalog matches. You can still search the package repository.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = settingsContainerColor()),
                            shape = RoundedCornerShape(18.dp)
                        ) {
                            Column {
                                catalogMatches.forEachIndexed { index, item ->
                                    val isPolars = item.name.equals("polars", true)
                                    val polarsAptInstalled = isPolars && aptPackages.any { normalizePackageName(it.substringBefore("==")) == "python-polars" }
                                    val targetInstalled = if (item.mode == "pkg") {
                                        aptPackages.any { normalizePackageName(it.substringBefore("==")) == normalizePackageName(item.target) }
                                    } else {
                                        pipPackages.any { normalizePackageName(it.substringBefore("==")) == normalizePackageName(item.target) } || polarsAptInstalled
                                    }
                                    val actionMode = if (polarsAptInstalled) "apt" else if (item.mode == "pkg") "apt" else "pip"
                                    val actionTarget = if (polarsAptInstalled) "python-polars" else item.target
                                    val protectedTarget = if (actionMode == "apt") actionTarget.lowercase() in protectedAptPackages else actionTarget.lowercase() in protectedPipPackages
                                    Column(
                                        Modifier.fillMaxWidth()
                                            .clickable(enabled = !busy) {
                                                source = if (item.mode == "pkg") "apt" else "pip"
                                                output = item.runtimeHint
                                            }
                                            .padding(horizontal = 14.dp, vertical = 12.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Text(
                                                item.name,
                                                modifier = Modifier.weight(1f),
                                                style = MaterialTheme.typography.titleSmall
                                            )
                                            Text(
                                                if (item.tier == "popular") {
                                                    if (zh) "常用" else "Popular"
                                                } else {
                                                    if (zh) "進階" else "Advanced"
                                                },
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.primary
                                            )
                                        }
                                        Text(
                                            item.description,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        Text(
                                            (if (zh) "建議來源：" else "Suggested source: ") +
                                                (if (item.mode == "pkg") "Termux APT · " else "PyPI · ") +
                                                item.target,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.secondary
                                        )
                                        Text(
                                            item.runtimeHint,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        if (item.testCommand.isNotBlank()) {
                                            Text(
                                                (if (zh) "測試範例：" else "Test example: ") + item.testCommand,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                            if (targetInstalled && item.testCommand.isNotBlank()) {
                                                TextButton(
                                                    enabled = !busy && !loading,
                                                    onClick = {
                                                        scope.launch {
                                                            runOperation(
                                                                "/shell-stream",
                                                                JSONObject().put("command", item.testCommand),
                                                                (if (zh) "測試 " else "Testing ") + item.name
                                                            )
                                                        }
                                                    },
                                                    contentPadding = PaddingValues(horizontal = 18.dp, vertical = 8.dp)
                                                ) { Text(if (zh) "執行測試" else "Test") }
                                            }
                                            if (targetInstalled) {
                                                TextButton(
                                                    enabled = !busy && !protectedTarget &&
                                                        (actionMode == "apt" || pythonProvider != "official-jni"),
                                                    onClick = {
                                                        removePackageName = actionTarget
                                                        removePackageSource = actionMode
                                                        confirmRemove = true
                                                    },
                                                    contentPadding = PaddingValues(horizontal = 18.dp, vertical = 8.dp)
                                                ) { Text(if (zh) "移除" else "Remove") }
                                            } else {
                                                TextButton(
                                                    enabled = !busy && !loading && (item.mode == "pkg" || pipOperationsAvailable),
                                                    onClick = {
                                                        source = if (item.mode == "pkg") "apt" else "pip"
                                                        scope.launch {
                                                            if (item.mode == "pip" && pythonProvider == "official-jni") {
                                                                runOperation(
                                                                    "/official-pip-stream",
                                                                    JSONObject().put("operation", "install")
                                                                        .put("package", item.target)
                                                                        .put("trustedHost", trustedHost),
                                                                    (if (zh) "安裝 " else "Installing ") + item.name,
                                                                    timeoutMs = 900000
                                                                )
                                                            } else {
                                                                runOperation(
                                                                    "/install-stream",
                                                                    JSONObject().put("mode", item.mode)
                                                                        .put("target", item.target)
                                                                        .put("trustedHost", trustedHost),
                                                                    (if (zh) "安裝 " else "Installing ") + item.name
                                                                )
                                                            }
                                                        }
                                                    },
                                                    contentPadding = PaddingValues(horizontal = 18.dp, vertical = 8.dp)
                                                ) { Text(if (zh) "安裝" else "Install") }
                                            }
                                        }
                                    }
                                    if (index != catalogMatches.lastIndex) {
                                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
                                    }
                                }
                            }
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            if (zh) "已安裝套件" else "Installed packages",
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            filteredInstalled.size.toString() + (if (zh) " 項" else " items"),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (loading && installed.isEmpty()) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    } else if (filteredInstalled.isEmpty()) {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = settingsContainerColor()),
                            shape = RoundedCornerShape(16.dp)
                        ) {
                            Text(
                                if (installed.isEmpty()) {
                                    if (zh) "尚無已安裝套件，或清單仍在載入。" else "No installed packages, or inventory is still loading."
                                } else {
                                    if (zh) "沒有符合搜尋條件的套件。" else "No installed packages match this search."
                                },
                                Modifier.fillMaxWidth().padding(16.dp),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                    } else {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = settingsContainerColor()),
                            shape = RoundedCornerShape(18.dp)
                        ) {
                            Column {
                                filteredInstalled.take(120).forEachIndexed { index, item ->
                                    Row(
                                        Modifier.fillMaxWidth()
                                            .clickable(enabled = !busy) {
                                                packageName = item.substringBefore("==").trim()
                                            }
                                            .padding(horizontal = 14.dp, vertical = 11.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(Modifier.weight(1f)) {
                                            Text(
                                                item.substringBefore("=="),
                                                style = MaterialTheme.typography.bodyMedium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            if (item.contains("==")) {
                                                Text(
                                                    item.substringAfter("=="),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                        }
                                        val installedName = item.substringBefore("==").trim()
                                        val protected = if (source == "apt") installedName.lowercase() in protectedAptPackages else installedName.lowercase() in protectedPipPackages
                                        TextButton(
                                            enabled = !busy && !protected &&
                                                (source == "apt" || (pipOperationsAvailable && pythonProvider != "official-jni")),
                                            onClick = {
                                                removePackageName = installedName
                                                removePackageSource = source
                                                confirmRemove = true
                                            }
                                        ) { Text(if (zh) "移除" else "Remove") }
                                    }
                                    if (index != filteredInstalled.lastIndex && index != 119) {
                                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
                                    }
                                }
                            }
                        }
                        if (filteredInstalled.size > 120) {
                            Text(
                                if (zh) "目前顯示前 120 項；可使用上方搜尋縮小範圍。" else
                                    "Showing the first 120 entries. Use search to narrow the list.",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))
            }
        }
    }

    if (showOperationDialog) {
        AlertDialog(
            onDismissRequest = { if (!busy) showOperationDialog = false },
            containerColor = settingsContainerColor(),
            title = {
                Text(
                    if (busy) {
                        if (zh) "套件操作進行中" else "Package operation"
                    } else {
                        if (zh) "操作結果" else "Operation result"
                    }
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (busy) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                            Text(if (zh) "正在即時接收安裝輸出…" else "Receiving live installation output…")
                        }
                    }
                    Surface(
                        modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
                        color = settingsContainerColor(),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Column(Modifier.verticalScroll(operationOutputScroll).padding(14.dp)) {
                            Text(
                                output.ifBlank { if (zh) "尚無操作記錄。" else "No operation output yet." },
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = DroidPyTypography.codeFamily),
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        enabled = output.isNotBlank(),
                        onClick = { clipboardManager.setText(AnnotatedString(output)) }
                    ) { Text(if (zh) "複製" else "Copy") }
                    TextButton(
                        enabled = !busy,
                        onClick = { showOperationDialog = false }
                    ) { Text(if (zh) "關閉" else "Close") }
                }
            }
        )
    }

    if (confirmUpgradeApt) {
        AlertDialog(
            onDismissRequest = { if (!busy) confirmUpgradeApt = false },
            containerColor = settingsContainerColor(),
            title = { Text(if (zh) "更新所有系統套件？" else "Upgrade all system packages?") },
            text = {
                Text(if (zh)
                    "將先同步 Termux 套件清單，再更新所有可更新的 APT 套件。此操作可能需要較長時間。"
                    else "This syncs Termux package indexes and upgrades all available APT packages. It may take several minutes.")
            },
            confirmButton = {
                TextButton(enabled = !busy, onClick = {
                    confirmUpgradeApt = false
                    scope.launch {
                        runOperation(
                            "/shell-stream", JSONObject().put("command", "pkg update -y && pkg upgrade -y"),
                            if (zh) "更新所有 APT 套件" else "Upgrade all APT packages",
                            timeoutMs = 900000
                        )
                    }
                }) { Text(if (zh) "開始更新" else "Upgrade") }
            },
            dismissButton = {
                TextButton(onClick = { confirmUpgradeApt = false }) {
                    Text(if (zh) "取消" else "Cancel")
                }
            }
        )
    }

    if (confirmRemove) {
        AlertDialog(
            onDismissRequest = { confirmRemove = false },
            containerColor = settingsContainerColor(),
            title = { Text(if (zh) "確認移除套件" else "Confirm package removal") },
            text = {
                Text(
                    if (zh) "確定要移除「" + removePackageName.trim() + "」嗎？這可能影響其他套件的相依關係。"
                    else "Remove '" + removePackageName.trim() + "'? This may affect dependent packages."
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !busy && (removePackageSource == "apt" ||
                        (pipOperationsAvailable && pythonProvider != "official-jni")),
                    onClick = {
                        confirmRemove = false
                        val safeName = quotePackage(removePackageName.trim())
                        val command = "pkg uninstall -y " + safeName
                        scope.launch {
                            runOperation("/shell-stream", JSONObject().put("command", command),
                                if (zh) "移除結果" else "Removal result")
                        }
                    }
                ) { Text(if (zh) "確認移除" else "Remove") }
            },
            dismissButton = {
                TextButton(onClick = { confirmRemove = false }) {
                    Text(if (zh) "取消" else "Cancel")
                }
            }
        )
    }
}
