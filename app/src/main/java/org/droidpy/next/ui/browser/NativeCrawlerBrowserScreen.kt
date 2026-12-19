package org.droidpy.next.ui.browser

import android.net.Uri
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.graphics.Color as AndroidColor
import android.view.View
import android.view.ViewGroup
import android.util.Log
import org.droidpy.next.DroidPyLogStore
import org.droidpy.next.data.session.parseCrawlerCookieHeader
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.ArrowBack
import androidx.compose.material.icons.outlined.ArrowForward
import androidx.compose.material.icons.outlined.DesktopWindows
import androidx.compose.material.icons.outlined.Smartphone
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Button
import androidx.compose.material3.TextButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.platform.LocalContext
import androidx.webkit.WebViewCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.json.JSONArray
import java.util.concurrent.atomic.AtomicBoolean

private const val DEFAULT_CRAWLER_URL = "https://www.google.com/"
private const val MOBILE_CRAWLER_UA =
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
private const val DESKTOP_CRAWLER_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

private fun crawlerHost(raw: String?): String =
    runCatching { Uri.parse(raw.orEmpty()).host?.take(180) ?: "unknown-host" }
        .getOrDefault("unknown-host")

private fun normalizeCrawlerAddress(raw: String): String {
    val value = raw.trim().ifBlank { DEFAULT_CRAWLER_URL }
    return if (Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://").containsMatchIn(value)) value
    else "https://$value"
}

/**
 * Isolated native WebView used only for interactive crawler login.
 * No privileged JavaScript interface is installed in third-party pages.
 */
@Composable
fun NativeCrawlerBrowserScreen(
    onClose: () -> Unit,
    initialUrl: String? = null,
    interventionReason: String? = null,
    onCookiesCaptured: suspend (count: Int, host: String, session: JSONObject) -> Boolean,
    modifier: Modifier = Modifier
) {
    val appContext = LocalContext.current.applicationContext
    val profileStart = remember(appContext) {
        runCatching { CrawlerBrowserProfile.begin(appContext) }
    }
    val profileSession = profileStart.getOrNull()
    if (profileSession == null) {
        Surface(modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(
                Modifier.fillMaxSize().padding(24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("安全瀏覽工作階段無法啟動", style = MaterialTheme.typography.titleLarge)
                Text(
                    profileStart.exceptionOrNull()?.message
                        ?: "目前的 Android System WebView 不支援獨立瀏覽資料區。為避免沿用舊登入資料，已停止開啟瀏覽器；請更新 Android System WebView 後重試。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Button(onClick = onClose) { Text("返回") }
            }
        }
        return
    }
    fun logBrowser(level: String = "INFO", message: String) {
        DroidPyLogStore.append(appContext, "Browser", level, message)
    }

    val initialAddress = initialUrl?.takeIf { it.startsWith("https://") || it.startsWith("http://") } ?: DEFAULT_CRAWLER_URL
    var address by remember(initialAddress) { mutableStateOf(initialAddress) }
    var addressField by remember(initialAddress) {
        mutableStateOf(TextFieldValue(initialAddress, selection = TextRange(initialAddress.length)))
    }
    fun updateAddress(value: String) {
        address = value
        addressField = TextFieldValue(value, selection = TextRange(value.length))
    }
    var browser by remember { mutableStateOf<WebView?>(null) }
    var webViewDestroyed by remember { mutableStateOf(false) }
    val webViewInvalidated = remember { AtomicBoolean(false) }
    fun isWebViewDestroyed(): Boolean = webViewDestroyed || webViewInvalidated.get()
    fun activeWebView(): WebView? = browser?.takeUnless { isWebViewDestroyed() }
    var desktopMode by remember { mutableStateOf(false) }
    var pageLoading by remember { mutableStateOf(false) }
    var pageProgress by remember { mutableIntStateOf(0) }
    var pageError by remember { mutableStateOf<String?>(null) }
    var pageDiagnostic by remember { mutableStateOf("WebView 等待建立") }
    var webViewSize by remember { mutableStateOf("0 × 0") }
    var captureBusy by remember { mutableStateOf(false) }
    var message by remember(interventionReason, profileSession.pendingCleanupFailures) {
        mutableStateOf(
            if (profileSession.pendingCleanupFailures > 0) {
                "已建立全新隔離工作階段；上次瀏覽資料清理仍待系統重試。"
            } else {
                interventionReason?.let { "爬蟲需要人工介入：$it。完成登入或驗證後，保存工作階段即可繼續原程序。" }
                    ?: "登入網站後，按「保存登入工作階段」即可加密保存至 DroidPy。"
            }
        )
    }
    val scope = rememberCoroutineScope()

    fun navigate(raw: String) {
        val target = normalizeCrawlerAddress(raw)
        updateAddress(target)
        logBrowser(message = "Navigation requested host=${crawlerHost(target)}")
        activeWebView()?.let { view -> runCatching { view.loadUrl(target) }.onFailure { logBrowser("WARN", "Navigation dispatch failed type=${it.javaClass.simpleName}") } }
    }

    // Screen lifetime is logged separately from the native View lifetime.
    // The WebView itself is destroyed only by AndroidView.onRelease, after Compose
    // has removed it from its parent. Disposing a side effect here is too early:
    // the native View may still be attached to the window.
    DisposableEffect(Unit) {
        logBrowser(message = "Browser screen entered composition")
        onDispose {
            logBrowser(message = "Browser screen left composition")
        }
    }

    Surface(modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Column(
            Modifier.fillMaxSize().imePadding(),
            verticalArrangement = Arrangement.spacedBy(1.dp)
        ) {
            // Address bar is the primary control and stays visible on both phone and tablet.
            Row(
                Modifier.statusBarsPadding().fillMaxWidth().height(48.dp).padding(horizontal = 8.dp, vertical = 0.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                OutlinedTextField(
                    value = addressField,
                    onValueChange = {
                        addressField = it
                        address = it.text
                    },
                    modifier = Modifier.weight(1f).height(48.dp),
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyMedium,
                    placeholder = { Text("輸入網址或網域") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                    keyboardActions = KeyboardActions(onGo = { navigate(addressField.text) })
                )
                IconButton(
                    modifier = Modifier.size(48.dp),
                    onClick = {
                        val current = activeWebView()
                        if (current != null) {
                            runCatching { current.reload() }
                                .onFailure { error ->
                                    message = "重新整理失敗：${error.message ?: error.javaClass.simpleName}"
                                    logBrowser("WARN", "Reload failed type=${error.javaClass.simpleName}")
                                }
                        } else navigate(address)
                    },
                    enabled = !captureBusy
                ) {
                    Icon(Icons.Outlined.Refresh, contentDescription = "重新整理")
                }
            }

            if (pageLoading) {
                LinearProgressIndicator(
                    progress = { (pageProgress.coerceIn(0, 100) / 100f) },
                    modifier = Modifier.fillMaxWidth()
                )
            }
            AndroidView(
                modifier = Modifier.weight(1f).fillMaxWidth().onSizeChanged { size ->
                    webViewSize = "${size.width} × ${size.height} px"
                },
                factory = { context ->
                    object : WebView(context) {
                        override fun onAttachedToWindow() {
                            super.onAttachedToWindow()
                            logBrowser(message = "WebView attached owner=${System.identityHashCode(this)} size=${width}x${height}")
                        }

                        override fun onDetachedFromWindow() {
                            logBrowser(message = "WebView detached owner=${System.identityHashCode(this)} parent=${parent?.javaClass?.simpleName ?: "none"}")
                            super.onDetachedFromWindow()
                        }
                    }.apply {
                        val owner = this
                        val profileReady = runCatching {
                            WebViewCompat.setProfile(owner, profileSession.name)
                            val profileCookies = WebViewCompat.getProfile(owner).cookieManager
                            profileCookies.setAcceptCookie(true)
                            profileCookies.setAcceptThirdPartyCookies(owner, true)
                            true
                        }.getOrElse { error ->
                            pageError = "無法建立隔離瀏覽資料區，已停止載入網站。"
                            pageDiagnostic = "WebView profile setup failed type=${error.javaClass.simpleName}"
                            logBrowser("ERROR", pageDiagnostic)
                            false
                        }
                        fun isOwnerActive(): Boolean =
                            browser === owner && !webViewDestroyed && !webViewInvalidated.get()
                        webViewDestroyed = false
                        webViewInvalidated.set(false)
                        browser = owner
                        Log.i("DroidPyBrowser", "WebView created")
                        logBrowser(message = "WebView created")
                        pageDiagnostic = "WebView 已建立，等待頁面載入"
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.loadsImagesAutomatically = true
                        settings.databaseEnabled = true
                        settings.useWideViewPort = true
                        settings.loadWithOverviewMode = false
                        settings.setSupportZoom(true)
                        settings.builtInZoomControls = true
                        settings.displayZoomControls = false
                        settings.mediaPlaybackRequiresUserGesture = true
                        settings.allowFileAccess = false
                        settings.allowContentAccess = true
                        isFocusable = true
                        isFocusableInTouchMode = true
                        visibility = View.VISIBLE
                        setBackgroundColor(AndroidColor.WHITE)
                        settings.javaScriptCanOpenWindowsAutomatically = false
                        settings.setSupportMultipleWindows(false)
                        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                        settings.userAgentString = if (desktopMode) DESKTOP_CRAWLER_UA else MOBILE_CRAWLER_UA
                        webViewClient = object : WebViewClient() {
                            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                                if (!isOwnerActive()) return
                                if (!url.isNullOrBlank()) updateAddress(url)
                                pageLoading = true
                                pageProgress = 0
                                pageError = null
                                pageDiagnostic = "已收到 onPageStarted：${url ?: "網址未知"}"
                                Log.i("DroidPyBrowser", pageDiagnostic)
                                logBrowser(message = "Navigation started host=${crawlerHost(url)}")
                            }

                            override fun onPageCommitVisible(view: WebView?, url: String?) {
                                if (!isOwnerActive()) return
                                pageError = null
                                pageDiagnostic = "頁面已提交顯示：${url ?: "未知網址"}"
                                Log.i("DroidPyBrowser", "onPageCommitVisible url=$url size=${view?.width}x${view?.height}")
                                logBrowser(message = "Page became visible host=${crawlerHost(url)} size=${view?.width}x${view?.height}")
                            }

                            override fun onRenderProcessGone(view: WebView?, detail: android.webkit.RenderProcessGoneDetail?): Boolean {
                                if (!isOwnerActive()) return true
                                pageLoading = false
                                pageError = "網頁渲染程序已中止（崩潰或系統回收）；請重新整理。"
                                pageDiagnostic = "RenderProcessGone didCrash=${detail?.didCrash()} priority=${detail?.rendererPriorityAtExit()}"
                                Log.e("DroidPyBrowser", pageDiagnostic)
                                logBrowser("ERROR", "WebView renderer exited crashed=${detail?.didCrash()} priority=${detail?.rendererPriorityAtExit()}")
                                return true
                            }

                            override fun onReceivedError(
                                view: WebView?, request: WebResourceRequest?, error: WebResourceError?
                            ) {
                                if (!isOwnerActive()) return
                                if (request?.isForMainFrame == true) {
                                    pageLoading = false
                                    pageError = "網頁載入失敗：${error?.description ?: "網路連線錯誤"}"
                                    pageDiagnostic = "MainFrame 網路錯誤 code=${error?.errorCode} url=${request.url}"
                                    Log.e("DroidPyBrowser", pageDiagnostic)
                                    logBrowser("ERROR", "Main-frame network error code=${error?.errorCode} host=${crawlerHost(request.url.toString())}")
                                }
                            }

                            override fun onReceivedHttpError(
                                view: WebView?, request: WebResourceRequest?, errorResponse: WebResourceResponse?
                            ) {
                                if (!isOwnerActive()) return
                                if (request?.isForMainFrame == true) {
                                    pageLoading = false
                                    pageError = "網站回應 HTTP ${errorResponse?.statusCode ?: "錯誤"}，請確認網址或登入狀態。"
                                    pageDiagnostic = "MainFrame HTTP ${errorResponse?.statusCode} url=${request.url}"
                                    Log.e("DroidPyBrowser", pageDiagnostic)
                                    logBrowser("ERROR", "Main-frame HTTP status=${errorResponse?.statusCode} host=${crawlerHost(request.url.toString())}")
                                }
                            }

                            override fun onReceivedSslError(
                                view: WebView?, handler: SslErrorHandler?, error: android.net.http.SslError?
                            ) {
                                if (!isOwnerActive()) { handler?.cancel(); return }
                                handler?.cancel()
                                pageLoading = false
                                pageError = "網站安全憑證驗證失敗，已安全停止載入。"
                                logBrowser("ERROR", "TLS certificate validation failed host=${crawlerHost(error?.url)} primaryError=${error?.primaryError}")
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                if (!isOwnerActive()) return
                                if (!url.isNullOrBlank()) updateAddress(url)
                                pageLoading = false
                                pageProgress = 100
                                view?.evaluateJavascript("(function(){return JSON.stringify({ready:document.readyState,title:document.title,url:location.href,body:!!document.body,bodyText:document.body?document.body.innerText.length:0,html:document.documentElement?document.documentElement.innerHTML.length:0})})()") { result ->
                                    if (!isOwnerActive()) return@evaluateJavascript
                                    pageDiagnostic = "頁面完成；尺寸=${view?.width}×${view?.height}；JS=${result ?: "無回傳"}"
                                    Log.i("DroidPyBrowser", pageDiagnostic)
                                    logBrowser(message = "Page finished host=${crawlerHost(url)} jsProbeReturned=${!result.isNullOrBlank()} view=${view?.width}x${view?.height}")
                                }
                            }
                        }
                        var lastLoggedProgressBucket = -1
                        webChromeClient = object : WebChromeClient() {
                            override fun onConsoleMessage(consoleMessage: android.webkit.ConsoleMessage?): Boolean {
                                if (!isOwnerActive()) return true
                                val detail = "JS ${consoleMessage?.messageLevel()}: ${consoleMessage?.message()} @${consoleMessage?.sourceId()}:${consoleMessage?.lineNumber()}"
                                pageDiagnostic = detail.take(220)
                                Log.w("DroidPyBrowser", detail)
                                logBrowser(if (consoleMessage?.messageLevel() == android.webkit.ConsoleMessage.MessageLevel.ERROR) "WARN" else "DEBUG", "JavaScript console level=${consoleMessage?.messageLevel()} sourceHost=${crawlerHost(consoleMessage?.sourceId())} line=${consoleMessage?.lineNumber()}")
                                return true
                            }

                            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                if (!isOwnerActive()) return
                                pageProgress = newProgress
                                pageLoading = newProgress < 100
                                pageDiagnostic = "收到 WebChrome 進度回呼：$newProgress% · url=${view?.url ?: "尚無網址"}"
                                val bucket = when {
                                    newProgress >= 100 -> 100
                                    newProgress >= 75 -> 75
                                    newProgress >= 50 -> 50
                                    newProgress >= 25 -> 25
                                    else -> 0
                                }
                                if (bucket != lastLoggedProgressBucket) {
                                    lastLoggedProgressBucket = bucket
                                    logBrowser(message = "Load progress=$bucket% host=${crawlerHost(view?.url)}")
                                }
                            }
                        }
                        val provider = WebView.getCurrentWebViewPackage()
                        pageDiagnostic = "WebView 核心：${provider?.packageName ?: "系統未回報提供者"} ${provider?.versionName ?: ""}；排程載入 $DEFAULT_CRAWLER_URL"
                        Log.i("DroidPyBrowser", pageDiagnostic)
                        logBrowser(message = "WebView provider=${provider?.packageName ?: "unknown"} version=${provider?.versionName ?: "unknown"}")
                        post {
                            if (!isOwnerActive()) return@post
                            if (!profileReady) return@post
                            pageDiagnostic = "WebView 已附著並使用獨立 Profile，排程載入網站"
                            Log.i("DroidPyBrowser", pageDiagnostic)
                            logBrowser(message = "Initial loadUrl dispatched profile=isolated host=${crawlerHost(initialAddress)}")
                            loadUrl(initialAddress)
                        }
                    }
                },
                update = { view ->
                    if (browser !== view) {
                        webViewDestroyed = false
                        webViewInvalidated.set(false)
                        browser = view
                        logBrowser(message = "AndroidView update claimed WebView owner=${System.identityHashCode(view)}")
                    }
                },
                onRelease = { released ->
                    val wasCurrent = browser === released
                    val parent = released.parent as? ViewGroup
                    logBrowser(
                        message = "WebView release begin owner=${System.identityHashCode(released)} current=$wasCurrent attached=${released.isAttachedToWindow} parent=${parent?.javaClass?.simpleName ?: "none"}"
                    )
                    if (wasCurrent) {
                        webViewInvalidated.set(true)
                        webViewDestroyed = true
                        browser = null
                    }
                    // Compose normally detaches the View before onRelease. Keep a
                    // defensive detach for OEM/Compose edge cases so destroy() is
                    // never called while the WebView is still attached to a window.
                    if (parent != null) {
                        runCatching { parent.removeView(released) }
                            .onFailure { logBrowser("WARN", "WebView detach before destroy failed type=${it.javaClass.simpleName}") }
                    }
                    runCatching { released.webChromeClient = null }
                    runCatching { released.webViewClient = WebViewClient() }
                    if (wasCurrent) {
                        runCatching { WebViewCompat.getProfile(released).cookieManager.flush() }
                            .onFailure { logBrowser("WARN", "Persistent browser profile flush failed type=${it.javaClass.simpleName}") }
                    }
                    runCatching { released.destroy() }
                        .onFailure { logBrowser("ERROR", "WebView destroy failed type=${it.javaClass.simpleName}") }
                    if (wasCurrent) {
                        logBrowser(message = "Persistent browser profile retained profile=${profileSession.name}")
                    }
                    logBrowser(message = "WebView release complete owner=${System.identityHashCode(released)} attached=${released.isAttachedToWindow}")
                }
            )
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    pageError ?: message,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (pageError != null) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1
                )
                Text(
                    if (pageLoading) "$pageProgress%" else "WebView 就緒",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            // Bottom toolbar keeps browser actions away from the system status bar.
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 0.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                IconButton(
                    onClick = {
                        val current = activeWebView()
                        if (current?.let { runCatching { it.canGoBack() }.getOrDefault(false) } == true)
                            runCatching { current.goBack() }
                        else message = "沒有可返回的頁面"
                    },
                    enabled = activeWebView()?.let { runCatching { it.canGoBack() }.getOrDefault(false) } == true
                ) { Icon(Icons.Outlined.ArrowBack, contentDescription = "上一頁") }
                IconButton(
                    onClick = {
                        val current = activeWebView()
                        if (current?.let { runCatching { it.canGoForward() }.getOrDefault(false) } == true)
                            runCatching { current.goForward() }
                        else message = "沒有下一頁"
                    },
                    enabled = activeWebView()?.let { runCatching { it.canGoForward() }.getOrDefault(false) } == true
                ) { Icon(Icons.Outlined.ArrowForward, contentDescription = "下一頁") }
                IconButton(
                    onClick = {
                        desktopMode = !desktopMode
                        activeWebView()?.let { view ->
                            runCatching {
                                view.settings.userAgentString = if (desktopMode) DESKTOP_CRAWLER_UA else MOBILE_CRAWLER_UA
                                view.reload()
                            }
                        }
                    },
                    enabled = !captureBusy
                ) {
                    Icon(
                        if (desktopMode) Icons.Outlined.Smartphone else Icons.Outlined.DesktopWindows,
                        contentDescription = if (desktopMode) "切換手機版" else "切換桌面版"
                    )
                }
                androidx.compose.foundation.layout.Spacer(Modifier.weight(1f))
                TextButton(
                    onClick = {
                        val current = activeWebView()
                        val target = current?.url ?: address
                        val parsed = Uri.parse(target)
                        if (current == null ||
                            (!parsed.scheme.equals("http", true) && !parsed.scheme.equals("https", true)) ||
                            parsed.host.isNullOrBlank()
                        ) {
                            message = "請先開啟要登入的網站。"
                        } else {
                            captureBusy = true
                            message = "正在擷取 Cookie 與網頁工作階段…"
                            try {
                                val profileCookies = WebViewCompat.getProfile(current).cookieManager
                                profileCookies.flush()
                                val rawCookie = profileCookies.getCookie(target).orEmpty()
                                // Keep the complete URL-scoped Cookie header as the source of truth.
                                // A JSONObject keyed by cookie name cannot represent duplicate names
                                // that are valid at different paths, so preserve every pair separately.
                                val cookiePairs = parseCrawlerCookieHeader(rawCookie)
                                val cookieMap = JSONObject()
                                val cookiePairArray = JSONArray()
                                cookiePairs.forEach { cookie ->
                                    cookieMap.put(cookie.name, cookie.value)
                                    cookiePairArray.put(
                                        JSONObject()
                                            .put("name", cookie.name)
                                            .put("value", cookie.value)
                                    )
                                }
                                val cookieCount = cookiePairs.size
                                val storageScript = """
                                    (function() {
                                      function readStorage(store) {
                                        var result = {};
                                        var total = 0;
                                        try {
                                          for (var i = 0; i < store.length; i++) {
                                            var key = store.key(i);
                                            if (!key) continue;
                                            var value = store.getItem(key) || "";
                                            var size = key.length + value.length;
                                            if (total + size > 524288) continue;
                                            result[key] = value;
                                            total += size;
                                          }
                                        } catch (ignored) {}
                                        return result;
                                      }
                                      try {
                                        return JSON.stringify({
                                          origin: location.origin,
                                          local_storage: readStorage(window.localStorage),
                                          session_storage: readStorage(window.sessionStorage)
                                        });
                                      } catch (ignored) {
                                        return JSON.stringify({
                                          origin: location.origin,
                                          local_storage: {},
                                          session_storage: {}
                                        });
                                      }
                                    })()
                                """.trimIndent()
                                current.evaluateJavascript(storageScript) { encoded ->
                                    try {
                                        val storageSnapshot = runCatching {
                                            JSONObject(JSONArray("[$encoded]").getString(0))
                                        }.getOrDefault(JSONObject())
                                        val localStorage = storageSnapshot.optJSONObject("local_storage") ?: JSONObject()
                                        val sessionStorage = storageSnapshot.optJSONObject("session_storage") ?: JSONObject()
                                        val storageCount = localStorage.length() + sessionStorage.length()
                                        if (cookieCount == 0 && storageCount == 0) {
                                            message = "目前沒有可擷取的登入工作階段；請確認已完成登入。"
                                            logBrowser("WARN", "Session capture found no cookies or web storage host=" + parsed.host)
                                            captureBusy = false
                                        } else {
                                            val userAgent = current.settings.userAgentString ?: MOBILE_CRAWLER_UA
                                            val session = JSONObject()
                                                .put("url", target)
                                                .put("origin", storageSnapshot.optString("origin", parsed.scheme + "://" + parsed.host))
                                                .put("headers", JSONObject().put("User-Agent", userAgent))
                                                .put("cookies", cookieMap)
                                                .put("cookie_pairs", cookiePairArray)
                                                .put("cookie_header", rawCookie)
                                                .put("local_storage", localStorage)
                                                .put("session_storage", sessionStorage)
                                            message = "已擷取 " + cookieCount + " 筆 Cookie、" + storageCount + " 項網頁儲存資料，正在交接…"
                                            scope.launch {
                                                try {
                                                    logBrowser(message = "Browser session exported cookies=" + cookieCount + " localStorage=" + localStorage.length() + " sessionStorage=" + sessionStorage.length() + " host=" + parsed.host)
                                                    val handedOff = onCookiesCaptured(cookieCount, parsed.host.orEmpty(), session)
                                                    if (handedOff) onClose()
                                                    else message = "工作階段尚未交接成功；請保持此頁面，稍後重試。"
                                                } catch (error: Exception) {
                                                    message = "工作階段保存失敗：" + (error.message ?: error.javaClass.simpleName)
                                                    logBrowser("ERROR", "Browser session export failed type=" + error.javaClass.simpleName)
                                                } finally {
                                                    captureBusy = false
                                                }
                                            }
                                        }
                                    } catch (error: Exception) {
                                        message = "網頁儲存資料擷取失敗：" + (error.message ?: error.javaClass.simpleName)
                                        logBrowser("ERROR", "Web storage capture failed type=" + error.javaClass.simpleName)
                                        captureBusy = false
                                    }
                                }
                            } catch (error: Exception) {
                                message = "工作階段擷取失敗：" + (error.message ?: error.javaClass.simpleName)
                                captureBusy = false
                            }
                        }
                    },
                    enabled = !captureBusy
                ) {
                    Text(if (captureBusy) "保存中…" else "保存登入")
                }
                IconButton(onClick = onClose, enabled = !captureBusy) {
                    Icon(Icons.Outlined.Close, contentDescription = "關閉瀏覽器")
                }
            }
        }
    }
}
