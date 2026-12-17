package org.droidpy.next

import org.droidpy.next.data.session.CrawlerSessionStore
import org.droidpy.next.runtime.BridgeEndpoint
import org.droidpy.next.runtime.NativeDiagnosticsScriptLocator
import org.droidpy.next.runtime.PythonRuntimeLaunchResolver
import org.droidpy.next.runtime.PythonRuntimeSession
import org.droidpy.next.runtime.PythonPackageRoutingPolicy
import org.droidpy.next.runtime.OfficialPythonRuntimeJni
import org.droidpy.next.runtime.OfficialPythonPackageEnvironment
import org.droidpy.next.runtime.OfficialPythonRuntimeSession
import org.droidpy.next.runtime.PythonRuntimeSlotRegistry
import org.droidpy.next.runtime.OfficialPythonPackageManager
import org.droidpy.next.runtime.OfficialPythonPackageTransaction
import org.droidpy.next.runtime.PythonRequiresPythonEvaluator
import org.droidpy.next.runtime.PythonStagedDistributionDiscovery
import org.droidpy.next.runtime.PythonPackageStoreLayout
import org.droidpy.next.runtime.SharedPythonPackageRegistry
import org.droidpy.next.runtime.PythonSharedRuntimeOwnerVersionResolver
import org.droidpy.next.runtime.PythonSharedPackageInstaller
import org.droidpy.next.runtime.PythonSharedPackageCompatibilityKey
import org.droidpy.next.runtime.PythonLegacyRuntimeInfo
import org.droidpy.next.runtime.PythonRuntimeOverlayRegistry
import org.droidpy.next.runtime.PythonRuntimeOverlayInstaller
import org.droidpy.next.runtime.PythonStagedDistributionPlanner
import org.droidpy.next.runtime.PythonSharedPackageUninstaller
import org.droidpy.next.runtime.PythonSharedPackageOwnerReconciler
import org.droidpy.next.runtime.PythonSharedPackageOwnerEligibility
import org.droidpy.next.runtime.TermuxPythonPackageManager

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.AssetManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.webkit.CookieManager
import android.widget.Toast
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.IDN
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.CountDownLatch
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class EmbeddedTermuxBridge(
    private val appContext: Context,
    private val usrDir: File,
    private val workspaceDir: File,
    private val token: String,
    private val assetManager: AssetManager? = null
) {
    @Volatile private var bridgeEndpoint: BridgeEndpoint? = null
    val endpoint: String
        get() = bridgeEndpoint?.url ?: error("Bridge endpoint is not available before startup")
    private val allowedOrigin: String
        get() = bridgeEndpoint?.origin ?: error("Bridge endpoint is not available before startup")
    private var serverSocket: ServerSocket? = null
    private var executor: ThreadPoolExecutor? = null
    private val activeClientSockets = java.util.Collections.newSetFromMap(
        java.util.concurrent.ConcurrentHashMap<Socket, Boolean>()
    )
    @Volatile private var running = false
    @Volatile private var activeProcess: Process? = null
    @Volatile private var activeTerminalSession: TerminalSession? = null
    @Volatile private var activeTerminalStarting: Boolean = false
    @Volatile private var activeProcessStarting: Boolean = false
    private val activeProcessLock = Any()
    private val officialPythonSessionLock = Any()
    private val legacyRuntimeProbeLock = Any()
    @Volatile private var legacyRuntimeProbeCompleted = false
    @Volatile private var cachedLegacyRuntimeInfo: PythonLegacyRuntimeInfo? = null
    @Volatile private var officialPythonSession: PythonRuntimeSession? = null
    @Volatile private var officialPythonSessionKey: String? = null
    @Volatile private var activeOfficialPythonSession: PythonRuntimeSession? = null
    @Volatile private var storageCleanupInProgress: Boolean = false
    private val atomicFileWriteLock = Any()
    private val activeProcessInputLock = Any()
    @Volatile private var activeProcessUsesPty: Boolean = false
    @Volatile private var activeProcessPaused: Boolean = false
    @Volatile private var activeProcessStopRequested: Boolean = false
    private val activeProcessStartedAt = AtomicLong(0L)
    private data class PendingCrawlerIntervention(
        val requestId: String,
        val host: String,
        val sessionRevision: Long,
        val latch: CountDownLatch = CountDownLatch(1),
        @Volatile var response: JSONObject? = null
    )
    private val pendingCrawlerInterventions = java.util.concurrent.ConcurrentHashMap<String, PendingCrawlerIntervention>()
    @Volatile private var activeCrawlerEventSink: ((JSONObject) -> Boolean)? = null
    @Volatile private var activeCrawlerInterventionToken: String? = null
    private val activeCrawlerStreamWriteLock = Any()
    private val logLock = Any()
    @Volatile private var sessionStartedAtEpochSeconds: Double = 0.0
    @Volatile private var lastLoggedPythonVersion: String? = null
    private val nativeLogFile: File
        get() = File(appContext.filesDir, "droidpy_native.log")
    // Shared log writes and retention are centralized in DroidPyLogStore.
    private fun appendPublicLog(line: String) {
        DroidPyLogStore.appendPublicLog(appContext, line)
    }
    private val activeProcessPidFile: File
        get() = File(usrDir, "tmp/droidpy-active-process.pid")
    private val activeTerminalPidFile: File
        get() = File(usrDir, "tmp/droidpy-active-terminal.pid")
    private val manifestFile: File
        get() = File(appContext.filesDir, "packages_manifest.json")

    private fun stripAnsiForLog(s: String): String {
        if (s.isEmpty()) return s
        val out = StringBuilder(s.length)
        var i = 0
        val n = s.length
        while (i < n) {
            val ch = s[i]
            if (ch == '\u001B' || ch == '\u009B') {
                if (ch == '\u001B' && i + 1 < n) {
                    val nxt = s[i + 1]
                    if (nxt == '[') {
                        i += 2
                        while (i < n && !(s[i] in '@'..'~')) i++
                        if (i < n) i++
                        continue
                    } else if (nxt == ']' || nxt == 'P' || nxt == 'X' || nxt == '^' || nxt == '_') {
                        i += 2
                        while (i < n && s[i] != '\u0007') {
                            if (s[i] == '\u001B' && i + 1 < n && s[i + 1] == '\\') {
                                i += 2
                                break
                            }
                            i++
                        }
                        if (i < n && s[i] == '\u0007') i++
                        continue
                    } else if (nxt == '(' || nxt == ')' || nxt == '#') {
                        i = (i + 3).coerceAtMost(n)
                        continue
                    } else if (nxt in ' '..'~') {
                        i += 2
                        continue
                    }
                    i++
                    continue
                } else if (ch == '\u009B') {
                    i++
                    while (i < n && !(s[i] in '@'..'~')) i++
                    if (i < n) i++
                    continue
                }
            }
            if (ch == '\r') {
                if (i + 1 < n && s[i + 1] == '\n') {
                    out.append('\n')
                    i += 2
                } else {
                    out.append('\n')
                    i++
                }
                continue
            }
            if (ch == '\uFFFD' || (ch.code in 0..8) || ch.code in 11..31 || ch.code in 127..159) {
                i++
                continue
            }
            out.append(ch)
            i++
        }
        return out.toString()
            .replace(Regex("\\[(?:[0-9]{0,3}(?:[;:][0-9]{0,3})*)?m{1,2}"), "")
            .replace(Regex("(?:^|(?<=[\\s\\]|:;]))(?:[34]?8[;:][25])?(?:[;:][0-9]{0,3})+m{1,2}"), "")
            .replace(Regex("^[0-9;:]{1,16}m{1,2}", RegexOption.MULTILINE), "")
    }

    /** Archive the completed app session, then start with a clean active log. */
    fun clearSessionLogs() {
        synchronized(logLock) {
            try {
                nativeLogFile.parentFile?.mkdirs()
                DroidPyLogStore.archiveCurrentSession(appContext, nativeLogFile)
                if (!nativeLogFile.exists()) nativeLogFile.writeText("", Charsets.UTF_8)
            } catch (_: Exception) {
                // Diagnostics are best-effort and must never block runtime startup/shutdown.
            }
            // Archive the shared log before starting a new session; never discard it.
            DroidPyLogStore.archivePublicSession(appContext)
        }
    }

    private fun clearAllDiagnosticLogs() {
        synchronized(logLock) {
            DroidPyLogStore.clearAll(appContext, nativeLogFile)
            DroidPyLogStore.clearPublic(appContext)
        }
    }

    private fun appendNativeLog(tag: String, msg: String) {
        try {
            val cleanMsg = DroidPyLogStore.redactForExport(stripAnsiForLog(msg))
            val level = when {
                Regex("(?i)(failed|failure|exception|denied|error|rejected)").containsMatchIn(cleanMsg) -> "ERROR"
                Regex("(?i)(warning|fallback|timeout|retry|unavailable)").containsMatchIn(cleanMsg) -> "WARN"
                else -> "INFO"
            }
            when (level) {
                "ERROR" -> android.util.Log.e("DroidPy", "[$tag] $cleanMsg")
                "WARN" -> android.util.Log.w("DroidPy", "[$tag] $cleanMsg")
                else -> android.util.Log.i("DroidPy", "[$tag] $cleanMsg")
            }
            val ts = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())
            val line = "[$ts] [$level] [$tag] [v${DroidPyLogStore.internalVersionCode(appContext)}] $cleanMsg\n"
            synchronized(logLock) {
                val f = nativeLogFile
                f.parentFile?.mkdirs()
                if (f.exists() && f.length() > 220 * 1024L) {
                    val lines = f.readLines(Charsets.UTF_8)
                    f.writeText(lines.takeLast((lines.size / 2).coerceAtLeast(100)).joinToString("\n") + "\n", Charsets.UTF_8)
                }
                f.appendText(line, Charsets.UTF_8)
                appendPublicLog(line)
            }
        } catch (_: Exception) {
        }
    }

    /** Write UI/runtime diagnostics into the persistent native log stream. */
    fun logDiagnostic(tag: String, message: String) {
        val normalized = stripAnsiForLog(message)
        if (normalized.isBlank()) {
            appendNativeLog(tag, "(no diagnostic output)")
            return
        }
        normalized.lineSequence().forEach { line ->
            appendNativeLog(tag, line.take(2800))
        }
    }

    fun start() {
        if (running) return
        // Every fresh bridge/app session starts with a clean diagnostic log.
        sessionStartedAtEpochSeconds = System.currentTimeMillis() / 1000.0
        clearSessionLogs()
        val localServer = ServerSocket().apply {
            reuseAddress = true
            // OS-assigned ephemeral port avoids fixed-port collisions across app variants.
            bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 16)
        }
        bridgeEndpoint = BridgeEndpoint(localServer.localPort)
        // Long-running /run-stream and package installs must not monopolize
        // the only core worker; health, stdin, backup and /stop need independent workers.
        val localExecutor = ThreadPoolExecutor(
            4, 8, 60L, TimeUnit.SECONDS, ArrayBlockingQueue<Runnable>(16)
        )
        serverSocket = localServer
        executor = localExecutor
        running = true
        appendNativeLog("App", "Session started version=${BuildConfig.VERSION_NAME} channel=${BuildConfig.FLAVOR} Android=${Build.VERSION.RELEASE} API=${Build.VERSION.SDK_INT}")
        appendNativeLog("Bridge", "Embedded runtime bridge started")
        Thread({
            while (running && serverSocket === localServer) {
                try {
                    val client = localServer.accept()
                    activeClientSockets.add(client)
                    try {
                        localExecutor.execute {
                            try {
                                handleClient(client)
                            } finally {
                                activeClientSockets.remove(client)
                            }
                        }
                    } catch (_: RejectedExecutionException) {
                        activeClientSockets.remove(client)
                        try {
                            client.getOutputStream().write(
                                "HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII)
                            )
                        } catch (_: Exception) {
                        }
                        try { client.close() } catch (_: Exception) {}
                        appendNativeLog("Bridge", "Rejected client: bounded request capacity reached")
                    }
                } catch (e: Exception) {
                    if (!running || serverSocket !== localServer) break
                    appendNativeLog("Bridge", "Accept loop error: ${e.message}")
                }
            }
        }, "DroidPyBridge-Accept").apply {
            isDaemon = true
            start()
        }
    }

    private fun cancelPendingCrawlerInterventions(reason: String) {
        pendingCrawlerInterventions.values.forEach { pending ->
            if (pending.response == null) {
                pending.response = JSONObject().put("approved", false).put("reason", reason)
                pending.latch.countDown()
            }
        }
    }

    fun isRunning(): Boolean = running

    /**
     * Create a real Termux PTY-backed shell session. The TerminalView owns rendering and
     * keyboard/IME input; this bridge owns the terminal session lifecycle independently from streamed Python execution.
     */
    fun createNativeTerminalSession(client: TerminalSessionClient): TerminalSession? {
        // The workspace may dispose and recreate its terminal pane when the user
        // switches between Editor and Terminal. The PTY belongs to the bridge,
        // not to an individual Compose screen: hand the existing session to the
        // replacement TerminalView instead of reporting it as a second process.
        val existing = synchronized(activeProcessLock) { activeTerminalSession }
        if (existing != null) {
            appendNativeLog(
                "TerminalLifecycle",
                "Existing native PTY session reused sessionId=${System.identityHashCode(existing)} pid=${existing.getPid()}"
            )
            return existing
        }

        val reserved = synchronized(activeProcessLock) {
            if (activeTerminalSession != null || activeTerminalStarting) {
                false
            } else {
                activeTerminalStarting = true
                true
            }
        }
        if (!reserved) {
            // Close the small race where another caller completed startup between
            // the initial lookup and reservation.
            val appeared = synchronized(activeProcessLock) { activeTerminalSession }
            if (appeared != null) {
                appendNativeLog(
                    "TerminalLifecycle",
                    "Existing native PTY session reused after reservation race sessionId=${System.identityHashCode(appeared)} pid=${appeared.getPid()}"
                )
                return appeared
            }
            return null
        }

        return try {
            val baseEnv = buildEnv().toMutableMap().apply {
                put("TERM", "xterm-256color")
                put("COLORTERM", "truecolor")
                put("TERM_PROGRAM", "DroidPy")
                // Suppress Bash/sh prompts completely; DroidPy renders a single blinking bar cursor.
                put("PS1", "")
                // Bash expands PS0 after a complete command is submitted, immediately before execution.
                // This works with Android soft-keyboard input, unlike TerminalView key callbacks.
                put("PS0", "\u001B]0;DROIDPY_COMMAND_START\u0007")
                // Every prompt must have a unique OSC title. Termux only notifies
                // onTitleChanged when the title changes; a constant marker causes all
                // commands after the first one to miss their timer completion callback.
                put("PROMPT_COMMAND", "DROIDPY_LAST_STATUS=\$?; . \"\$HOME/.droidpy_shellrc\" 2>/dev/null; DROIDPY_PROMPT_SEQ=\$((DROIDPY_PROMPT_SEQ + 1)); printf '\\033]0;DROIDPY_PROMPT:%s:%s\\007' \"\$DROIDPY_PROMPT_SEQ\" \"\$DROIDPY_LAST_STATUS\"")
            }
            // canExecute() only checks mode bits. On Android it does not prove that
            // execve() will work; a stale mount/SELinux denial otherwise creates a
            // PTY that immediately exits with PID -1. Probe each embedded shell first.
            val embeddedShells = listOf(
                File(usrDir, "bin/bash"),
                File(usrDir, "bin/sh"),
                File(usrDir, "bin/dash")
            )
            val shell = embeddedShells.firstNotNullOfOrNull { candidate ->
                if (!candidate.isFile || !candidate.canExecute()) return@firstNotNullOfOrNull null
                try {
                    val probe = ProcessBuilder(candidate.absolutePath, "-c", "exit 0")
                        .directory(workspaceDir)
                        .apply { environment().putAll(baseEnv) }
                        .redirectErrorStream(true)
                        .start()
                    val finished = probe.waitFor(3, TimeUnit.SECONDS)
                    if (!finished) probe.destroyForcibly()
                    if (finished && probe.exitValue() == 0) candidate else {
                        appendNativeLog("Terminal", "Embedded shell exec probe failed name=${candidate.name} finished=$finished")
                        null
                    }
                } catch (error: Exception) {
                    appendNativeLog("Terminal", "Embedded shell exec probe denied: ${error.javaClass.simpleName}")
                    null
                }
            } ?: File("/system/bin/sh").also {
                appendNativeLog("Terminal", "Using Android system shell fallback; embedded shell exec is unavailable")
            }
            val env = baseEnv.map { (key, value) -> "$key=$value" }.toTypedArray()

            val lifecycleClient = object : TerminalSessionClient by client {
                override fun onSessionFinished(finishedSession: TerminalSession) {
                    try {
                        client.onSessionFinished(finishedSession)
                    } finally {
                        releaseNativeTerminalSession(finishedSession)
                    }
                }
            }
            val session = TerminalSession(
                shell.absolutePath,
                workspaceDir.absolutePath,
                if (shell.name == "bash") {
                    // Do not start a login shell: it tries to source the legacy
                    // /data/data/com.termux profile path, which is not accessible
                    // inside DroidPy's private application sandbox.
                    arrayOf(
                        shell.absolutePath,
                        "--noprofile",
                        // Suppress the embedded Bash build's compiled-in Termux bashrc path.
                        // DroidPy loads its own command wrappers from PROMPT_COMMAND.
                        "--norc",
                        "-i"
                    )
                } else {
                    arrayOf(shell.absolutePath, "-i")
                },
                env,
                4000,
                lifecycleClient
            )
            synchronized(activeProcessLock) {
                activeTerminalSession = session
            }
            appendNativeLog("Terminal", "Native PTY session created shell=${shell.name}")
            session
        } catch (error: Exception) {
            synchronized(activeProcessLock) {
                activeTerminalStarting = false
            }
            appendNativeLog("Terminal", "Native PTY session creation failed: ${error.javaClass.simpleName}: ${error.message}")
            throw error
        }
    }

    /**
     * Register the PID after TerminalView attaches the session and initializes its PTY.
     * The pinned terminal-view API does not expose a shell-PID callback in Kotlin.
     */
    /** Forward keyboard input to the Python runner's private PTY while a script is active. */
    fun writeActivePythonInput(text: String): Boolean {
        val process = synchronized(activeProcessLock) {
            activeProcess?.takeIf { activeProcessUsesPty && it.isAlive }
        } ?: return false
        // The helper reads one JSON line from stdin; keep Enter as a JSON-escaped newline
        // so readline() completes, then the runner forwards it to the child PTY.
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
        return try {
            synchronized(activeProcessInputLock) {
                val control = JSONObject().put("data", normalized).toString() + "\n"
                process.outputStream.write(control.toByteArray(Charsets.UTF_8))
                process.outputStream.flush()
            }
            true
        } catch (error: Exception) {
            appendNativeLog("Exec", "Interactive Python input forwarding failed: ${error.javaClass.simpleName}: ${error.message}")
            false
        }
    }

    fun registerNativeTerminalPid(session: TerminalSession, pid: Int) {
        if (pid <= 0) return
        synchronized(activeProcessLock) {
            if (activeTerminalSession === session) {
                activeTerminalStarting = false
                activeTerminalPidFile.parentFile?.mkdirs()
                activeTerminalPidFile.writeText(pid.toString(), Charsets.US_ASCII)
            }
        }
        appendNativeLog("Terminal", "Native PTY shell registered")
    }

    fun finishNativeTerminalSession(session: TerminalSession) {
        val isCurrent = synchronized(activeProcessLock) { activeTerminalSession === session }
        val caller = Throwable().stackTrace.drop(1).take(7).joinToString(" <- ") {
            "${it.className.substringAfterLast('.') }.${it.methodName}:${it.lineNumber}"
        }
        appendNativeLog(
            "TerminalLifecycle",
            "PTY finish requested sessionId=${System.identityHashCode(session)} pid=${session.getPid()} isCurrent=$isCurrent caller=$caller"
        )
        if (!isCurrent) return
        if (session.getPid() > 0) {
            if (!signalProcessTree(activeTerminalPidFile, 9, "native-terminal-session-finish")) {
                appendNativeLog("TerminalLifecycle", "PTY finish fallback finishIfRunning sessionId=${System.identityHashCode(session)}")
                session.finishIfRunning()
            }
        } else {
            releaseNativeTerminalSession(session)
        }
    }

    private fun releaseNativeTerminalSession(session: TerminalSession) {
        val released = synchronized(activeProcessLock) {
            if (activeTerminalSession !== session) {
                false
            } else {
                activeTerminalSession = null
                activeTerminalStarting = false
                true
            }
        }
        if (released) {
            try { activeTerminalPidFile.delete() } catch (_: Exception) {}
            appendNativeLog(
                "TerminalLifecycle",
                "Native PTY session released sessionId=${System.identityHashCode(session)} pid=${session.getPid()}"
            )
        }
    }

    fun stop() {
        cancelPendingCrawlerInterventions("bridge_stopped")
        running = false
        appendNativeLog("Bridge", "EmbeddedTermuxBridge stopping")
        // Bridge shutdown must never terminate an active user Python process.
        // Only the explicit /stop action may terminate that process.
        val oldServer = serverSocket
        serverSocket = null
        try { oldServer?.close() } catch (_: Exception) {}
        // Let accepted requests finish naturally. shutdownNow() interrupted the
        // process-output reader and made a live Python job look like a bridge crash.
        val oldExecutor = executor
        executor = null
        try { oldExecutor?.shutdown() } catch (_: Exception) {}
    }

    private fun ensurePrefixWrappers(): File {
        val homeDir = workspaceDir.parentFile!!
        val wrapperDir = File(homeDir, ".droidpy_bin").apply { mkdirs() }
        val prefix = usrDir.absolutePath
        val legacyPrefix = "/data/data/com.termux/files/usr"

        // Heal symlinks first so etc/tls/cert.pem or etc/apt/trusted.gpg.d/* resolve properly
        val binDir = File(usrDir, "bin")
        binDir.mkdirs()

        fun healDirSymlinks(dir: File, depth: Int) {
            if (depth > 5 || !dir.isDirectory) return
            dir.listFiles()?.forEach { f ->
                try {
                    if (java.nio.file.Files.isSymbolicLink(f.toPath())) {
                        val target = android.system.Os.readlink(f.absolutePath)
                        if (target.startsWith("$legacyPrefix/")) {
                            f.delete()
                            android.system.Os.symlink(prefix + target.removePrefix(legacyPrefix), f.absolutePath)
                        } else if (target == legacyPrefix) {
                            f.delete()
                            android.system.Os.symlink(prefix, f.absolutePath)
                        }
                    } else if (f.isDirectory) {
                        healDirSymlinks(f, depth + 1)
                    }
                } catch (_: Exception) {
                }
            }
        }
        listOf(
            binDir,
            File(usrDir, "etc"),
            File(usrDir, "lib"),
            File(usrDir, "libexec"),
            File(usrDir, "share")
        ).forEach { healDirSymlinks(it, 0) }

        // App-private Termux archives may lose executable mode bits when initially
        // extracted/restored. Repair the actual in-prefix target (not arbitrary
        // system symlink targets) before ProcessBuilder tries to execute usr/bin/sh.
        val prefixCanonical = try { usrDir.canonicalFile } catch (_: Exception) { usrDir.absoluteFile }
        // Repair executable mode bits for all Termux commands after bootstrap extraction.
        // pkg depends on apt-get/dpkg and helpers, not only the interactive shell binaries.
        try {
            android.system.Os.chmod(usrDir.absolutePath, 0x1ED)
            android.system.Os.chmod(binDir.absolutePath, 0x1ED)
            binDir.listFiles()?.forEach { entry ->
                try {
                    val target = entry.canonicalFile
                    val insidePrefix = target.absolutePath.startsWith(prefixCanonical.absolutePath + File.separator)
                    if (insidePrefix && target.isFile) {
                        target.setReadable(true, false)
                        target.setExecutable(true, false)
                        android.system.Os.chmod(target.absolutePath, 0x1ED)
                    }
                } catch (error: Exception) {
                    appendNativeLog("Runtime", "Command permission repair failed name=${entry.name}: ${error.message}")
                }
            }
        } catch (error: Exception) {
            appendNativeLog("Runtime", "Termux bin permission repair failed: ${error.message}")
        }
        listOf("sh", "dash", "bash").forEach { shellName ->
            val shell = File(binDir, shellName)
            try {
                if (shell.exists() && shell.isFile) {
                    val target = shell.canonicalFile
                    val insidePrefix = target.absolutePath.startsWith(prefixCanonical.absolutePath + File.separator)
                    // Successful shell checks are routine startup details; keep the log quiet.
                } else {
                    appendNativeLog("Runtime", "Required shell is unavailable")
                }
            } catch (error: Exception) {
                appendNativeLog("Runtime", "Shell permission repair failed: ${error.javaClass.simpleName}")
            }
        }
        val shLink = File(binDir, "sh")
        if (!shLink.exists()) {
            val fallbackShell = listOf("dash", "bash").map { File(binDir, it) }
                .firstOrNull { it.isFile && it.canExecute() }
            if (fallbackShell != null) {
                try {
                    android.system.Os.symlink(fallbackShell.name, shLink.absolutePath)
                    appendNativeLog("Runtime", "Created missing sh link -> ${fallbackShell.name}")
                } catch (error: Exception) {
                    appendNativeLog("Runtime", "Could not create sh link: ${error.message}")
                }
            }
        }
        val certFile = resolveCaBundleFile()
        val cert = certFile?.absolutePath ?: File(usrDir, "etc/tls/cert.pem").absolutePath

        // Ensure essential APT/dpkg directories exist cleanly inside app filesDir/usr
        listOf(
            "etc/dpkg/dpkg.cfg.d",
            "etc/apt/apt.conf.d",
            "etc/apt/sources.list.d",
            "etc/apt/preferences.d",
            "etc/apt/trusted.gpg.d",
            "var/lib/apt/lists/partial",
            "var/cache/apt/archives/partial",
            "var/lib/dpkg/updates",
            "var/lib/dpkg/info",
            "var/log/apt"
        ).forEach { rel ->
            File(usrDir, rel).apply {
                mkdirs()
                setReadable(true, false)
                setExecutable(true, false)
            }
        }
        File(usrDir, "var/lib/dpkg/status").apply { if (!exists()) writeText("") }
        File(usrDir, "etc/apt/preferences").apply { if (!exists()) writeText("") }

        // Unconditionally write full APT config so libapt-pkg redirects Dir/Dir::Etc/Dir::Etc::parts
        // BEFORE it ever tries reading compiled-in /data/data/com.termux/files/usr/etc/apt/apt.conf.d/
        val aptConfLines = mutableListOf(
            "Dir \"$prefix/\";",
            "Dir::State \"$prefix/var/lib/apt\";",
            "Dir::State::status \"$prefix/var/lib/dpkg/status\";",
            "Dir::Cache \"$prefix/var/cache/apt\";",
            "Dir::Etc \"$prefix/etc/apt\";",
            "Dir::Etc::parts \"$prefix/etc/apt/apt.conf.d\";",
            "Dir::Etc::main \"$prefix/etc/apt/apt.conf\";",
            "Dir::Etc::preferences \"$prefix/etc/apt/preferences\";",
            "Dir::Etc::preferencesparts \"$prefix/etc/apt/preferences.d\";",
            "Dir::Etc::sourcelist \"$prefix/etc/apt/sources.list\";",
            "Dir::Etc::sourceparts \"$prefix/etc/apt/sources.list.d\";",
            "Dir::Etc::Trusted \"$prefix/etc/apt/trusted.gpg\";",
            "Dir::Etc::TrustedParts \"$prefix/etc/apt/trusted.gpg.d\";",
            "Dir::Log \"$prefix/var/log/apt\";",
            "Dir::Bin::methods \"$prefix/lib/apt/methods\";",
            "Dir::Bin::dpkg \"$prefix/bin/dpkg\";",
            "Dir::Bin::apt-key \"$prefix/bin/apt-key\";",
            "Dir::Bin::gpg \"$prefix/bin/gpgv\";",
            "APT::Sandbox::User \"root\";",
        )
        if (certFile != null) {
            aptConfLines.add("Acquire::https::CaInfo \"${certFile.absolutePath}\";")
        }
        val aptConfFile = File(usrDir, "etc/apt/apt.conf").apply {
            parentFile?.mkdirs()
            writeText(aptConfLines.joinToString("\n") + "\n")
        }

        // Rewrite legacy /data/data/com.termux/files/usr paths in apt.conf.d and bin/apt-key
        listOf(File(usrDir, "etc/apt/apt.conf.d"), File(usrDir, "bin/apt-key")).forEach { target ->
            val targets = if (target.isDirectory) target.listFiles()?.toList() ?: emptyList() else listOf(target)
            targets.forEach { cfg ->
                if (cfg.isFile && cfg.length() < 256 * 1024L) {
                    try {
                        val txt = cfg.readText()
                        if (txt.contains(legacyPrefix)) {
                            cfg.writeText(txt.replace(legacyPrefix, prefix))
                        }
                    } catch (_: Exception) {
                    }
                }
            }
        }

        // Preserve signed Termux repository metadata; never add trusted=yes while relocating legacy paths.
        // Strip the legacy trusted=yes option from configurations written by older DroidPy versions.
        val listFiles = mutableListOf<File>()
        val mainSources = File(usrDir, "etc/apt/sources.list")
        if (mainSources.isFile) listFiles.add(mainSources)
        File(usrDir, "etc/apt/sources.list.d").listFiles()?.filter { it.isFile }?.let { listFiles.addAll(it) }
        listFiles.forEach { cfg ->
            try {
                val orig = cfg.readText()
                val updated = orig.lines().joinToString("\n") { line ->
                    var cur = line.replace(legacyPrefix, prefix)
                    cur = cur.replace("[trusted=yes] ", "").replace(" [trusted=yes]", "")
                    cur
                }
                if (updated != orig) cfg.writeText(updated)
            } catch (_: Exception) {
            }
        }
        val activeDebLines = listFiles.sumOf { f ->
            try {
                f.readLines().count { it.trimStart().startsWith("deb ") }
            } catch (_: Exception) {
                0
            }
        }
        if (activeDebLines == 0) {
            try {
                mainSources.parentFile?.mkdirs()
                mainSources.writeText("deb https://packages-cf.termux.dev/apt/termux-main/ stable main\n")
            } catch (_: Exception) {
            }
        }

        val pyCand = binDir.listFiles()?.firstOrNull {
            it.name.startsWith("python3.") && !it.name.endsWith("-config") && it.isFile
        }
        if (pyCand != null) {
            pyCand.setExecutable(true, false)
            val py3 = File(binDir, "python3")
            if (!py3.exists()) {
                try {
                    if (java.nio.file.Files.isSymbolicLink(py3.toPath())) py3.delete()
                    android.system.Os.symlink(pyCand.name, py3.absolutePath)
                } catch (_: Exception) {}
            }
            val py = File(binDir, "python")
            if (!py.exists()) {
                try {
                    if (java.nio.file.Files.isSymbolicLink(py.toPath())) py.delete()
                    android.system.Os.symlink("python3", py.absolutePath)
                } catch (_: Exception) {}
            }
        }

        val d = '$'
        val caOpt = if (certFile != null) {
            "-o Acquire::https::CaInfo=${certFile.absolutePath}"
        } else {
            ""
        }

        val pkgLines = listOf(
            "#!/system/bin/sh",
            "PREFIX=\"$prefix\"",
            "APT_CONFIG=\"${aptConfFile.absolutePath}\"",
            "export PREFIX APT_CONFIG",
            "APT_OPTS=\"-c ${d}APT_CONFIG -o Dir=${d}PREFIX/ -o Dir::State=${d}PREFIX/var/lib/apt -o Dir::State::status=${d}PREFIX/var/lib/dpkg/status -o Dir::Cache=${d}PREFIX/var/cache/apt -o Dir::Etc=${d}PREFIX/etc/apt -o Dir::Etc::parts=${d}PREFIX/etc/apt/apt.conf.d -o Dir::Etc::main=${d}PREFIX/etc/apt/apt.conf -o Dir::Etc::preferences=${d}PREFIX/etc/apt/preferences -o Dir::Etc::preferencesparts=${d}PREFIX/etc/apt/preferences.d -o Dir::Etc::sourcelist=${d}PREFIX/etc/apt/sources.list -o Dir::Etc::sourceparts=${d}PREFIX/etc/apt/sources.list.d -o Dir::Etc::Trusted=${d}PREFIX/etc/apt/trusted.gpg -o Dir::Etc::TrustedParts=${d}PREFIX/etc/apt/trusted.gpg.d -o Dir::Log=${d}PREFIX/var/log/apt -o Dir::Bin::methods=${d}PREFIX/lib/apt/methods -o Dir::Bin::dpkg=${d}PREFIX/bin/dpkg -o Dir::Bin::apt-key=${d}PREFIX/bin/apt-key -o Dir::Bin::gpg=${d}PREFIX/bin/gpgv -o DPkg::Options::=--root=${d}PREFIX -o APT::Sandbox::User=root $caOpt\"",
            "mkdir -p \"${d}PREFIX/var/lib/apt/lists/partial\" \"${d}PREFIX/var/cache/apt/archives/partial\" \"${d}PREFIX/var/lib/dpkg/updates\" \"${d}PREFIX/var/lib/dpkg/info\" \"${d}PREFIX/etc/apt/apt.conf.d\" \"${d}PREFIX/etc/apt/preferences.d\" \"${d}PREFIX/var/log/apt\"",
            "touch \"${d}PREFIX/var/lib/dpkg/status\" \"${d}PREFIX/etc/apt/apt.conf\" \"${d}PREFIX/etc/apt/preferences\"",
            "SUB=\"${d}1\"",
            "[ -z \"${d}SUB\" ] && exit 1",
            "shift",
            "fix_prefix_symlinks() {",
            "  ROOT=\"${d}1\"",
            "  [ -d \"${d}ROOT\" ] || return 0",
            "  if [ -x \"${d}PREFIX/bin/find\" ]; then",
            "    \"${d}PREFIX/bin/find\" \"${d}ROOT\" -maxdepth 10 -type l 2>/dev/null | while IFS= read -r item; do",
            "      tgt=\"${d}(readlink \"${d}item\" 2>/dev/null)\"",
            "      case \"${d}tgt\" in",
            "        /data/data/com.termux/files/usr/*)",
            "          ln -sf \"${d}PREFIX/${d}{tgt#/data/data/com.termux/files/usr/}\" \"${d}item\" 2>/dev/null || true",
            "          ;;",
            "      esac",
            "    done",
            "  else",
            "    for item in \"${d}ROOT\"/*; do",
            "      [ -L \"${d}item\" ] || continue",
            "      tgt=\"${d}(readlink \"${d}item\" 2>/dev/null)\"",
            "      case \"${d}tgt\" in",
            "        /data/data/com.termux/files/usr/*)",
            "          ln -sf \"${d}PREFIX/${d}{tgt#/data/data/com.termux/files/usr/}\" \"${d}item\" 2>/dev/null || true",
            "          ;;",
            "      esac",
            "    done",
            "  fi",
            "}",
            "rewrite_sysconfig_prefix() {",
            "  for sc in \"${d}PREFIX/lib/python3.\"*/_sysconfigdata*.py \"${d}PREFIX/lib/python3.\"*/config-*/Makefile \"${d}PREFIX/lib/pkgconfig/\"*.pc; do",
            "    [ -f \"${d}sc\" ] || continue",
            "    if grep -q \"/data/data/com.termux/files/usr\" \"${d}sc\" 2>/dev/null; then",
            "      sed -i \"s|/data/data/com.termux/files/usr|${d}PREFIX|g\" \"${d}sc\" 2>/dev/null || true",
            "    fi",
            "  done",
            "}",
            "ensure_python_links() {",
            "  if [ ! -e \"${d}PREFIX/bin/python3\" ]; then",
            "    for pycand in \"${d}PREFIX/bin/python3.\"*; do",
            "      [ -f \"${d}pycand\" ] || continue",
            "      case \"${d}pycand\" in *-config) continue ;; esac",
            "      chmod 755 \"${d}pycand\" 2>/dev/null || true",
            "      ln -sf \"${d}(basename \"${d}pycand\")\" \"${d}PREFIX/bin/python3\" 2>/dev/null || true",
            "      break",
            "    done",
            "  fi",
            "  if [ -e \"${d}PREFIX/bin/python3\" ] && [ ! -e \"${d}PREFIX/bin/python\" ]; then",
            "    ln -sf python3 \"${d}PREFIX/bin/python\" 2>/dev/null || true",
            "  fi",
            "}",
            "record_dpkg_status() {",
            "  deb_file=\"${d}1\"",
            "  CTRL=\"${d}(\"${d}PREFIX/bin/dpkg-deb\" -f \"${d}deb_file\" 2>/dev/null)\"",
            "  PKG_NAME=\"${d}(printf '%s\n' \"${d}CTRL\" | sed -n 's/^Package: *//p' | head -n1)\"",
            "  [ -z \"${d}PKG_NAME\" ] && return 1",
            "  STATUS_FILE=\"${d}PREFIX/var/lib/dpkg/status\"",
            "  STATUS_TMP=\"${d}STATUS_FILE.droidpy-tmp\"",
            "  if [ -f \"${d}STATUS_FILE\" ]; then",
            "    awk -v pkg=\"${d}PKG_NAME\" 'BEGIN { RS=\"\"; ORS=\"\n\n\" } { name=\"\"; n=split(${d}0, lines, \"\n\"); for (i=1; i<=n; i++) if (lines[i] ~ /^Package: /) { name=substr(lines[i], 10); break } if (name != pkg) print ${d}0 }' \"${d}STATUS_FILE\" > \"${d}STATUS_TMP\" || return 1",
            "  else",
            "    : > \"${d}STATUS_TMP\" || return 1",
            "  fi",
            "  printf '%s\nStatus: install ok installed\n\n' \"${d}CTRL\" >> \"${d}STATUS_TMP\" || return 1",
            "  mv -f \"${d}STATUS_TMP\" \"${d}STATUS_FILE\" || return 1",
            "}",
            "relocate_debs() {",
            "  STAGE=\"${d}PREFIX/tmp_pkg_stage\"",
            "  INSTALL_FAILURE=0",
            "  for deb in \"${d}PREFIX/var/cache/apt/archives/\"*.deb; do",
            "    [ -f \"${d}deb\" ] || continue",
            "    echo \"DroidPy pkg 解壓安裝 ${d}(basename \"${d}deb\")...\"",
            "    rm -rf \"${d}STAGE\" && mkdir -p \"${d}STAGE\" || { INSTALL_FAILURE=1; continue; }",
            "    if ! \"${d}PREFIX/bin/dpkg-deb\" -x \"${d}deb\" \"${d}STAGE\"; then",
            "      echo \"DroidPy pkg 錯誤: 無法解壓 ${d}(basename \"${d}deb\")；保留檔案供重試。\" >&2",
            "      INSTALL_FAILURE=1",
            "      continue",
            "    fi",
            "    PAYLOAD=\"${d}STAGE/data/data/com.termux/files/usr\"",
            "    if [ -d \"${d}PAYLOAD\" ]; then",
            "      # Repair only the extracted package payload, never the whole PREFIX.",
            "      chmod -R u+rwX,go+rX \"${d}PAYLOAD\" 2>/dev/null || true",
            "      chmod -R 755 \"${d}PAYLOAD/libexec\" \"${d}PAYLOAD/lib/llvm-\"*\"/bin\" \"${d}PAYLOAD/aarch64-linux-android/bin\" 2>/dev/null || true",
            "      fix_prefix_symlinks \"${d}PAYLOAD\"",
            "      for f in \"${d}PAYLOAD/bin/\"*; do",
            "        [ -f \"${d}f\" ] || continue",
            "        chmod 755 \"${d}f\" 2>/dev/null || true",
            "        if head -c 120 \"${d}f\" 2>/dev/null | grep -q \"#!/data/data/com.termux/files/usr/bin/\"; then",
            "          sed -i \"1s|^#!/data/data/com.termux/files/usr/bin/|#!${d}PREFIX/bin/|\" \"${d}f\" 2>/dev/null || true",
            "        fi",
            "      done",
            "      if ! \"${d}PREFIX/bin/cp\" -af \"${d}PAYLOAD/.\" \"${d}PREFIX/\"; then",
            "        echo \"DroidPy pkg 錯誤: 無法寫入 ${d}(basename \"${d}deb\") 的檔案。\" >&2",
            "        INSTALL_FAILURE=1",
            "        continue",
            "      fi",
            "    fi",
            "    if ! python \"${d}HOME/.droidpy_lib/droidpy_native.py\" apt-record-files \"${d}deb\" \"${d}PAYLOAD\"; then",
            "      echo \"DroidPy pkg 錯誤: 無法記錄套件檔案清單；套件尚未標記完成。\" >&2",
            "      INSTALL_FAILURE=1",
            "      continue",
            "    fi",
            "    if ! record_dpkg_status \"${d}deb\"; then",
            "      echo \"DroidPy pkg 錯誤: 無法更新 ${d}(basename \"${d}deb\") 的 dpkg 狀態；保留檔案供重試。\" >&2",
            "      INSTALL_FAILURE=1",
            "      continue",
            "    fi",
            "    rm -f \"${d}deb\"",
            "  done",
            "  rm -rf \"${d}STAGE\"",
            "  rewrite_sysconfig_prefix",
            "  ensure_python_links",
            "  if [ \"${d}INSTALL_FAILURE\" -ne 0 ]; then",
            "    echo \"DroidPy pkg 套件安裝不完整；未成功的 .deb 已保留，請修復後重試。\" >&2",
            "    return 1",
            "  fi",
            "  echo \"DroidPy pkg 套件配置完成。\"",
            "  return 0",
            "}",
            "case \"${d}SUB\" in",
            "  update)",
            "    \"${d}PREFIX/bin/apt-get\" ${d}APT_OPTS update \"${d}@\"",
            "    ;;",
            "  upgrade)",
            "    \"${d}PREFIX/bin/apt-get\" ${d}APT_OPTS upgrade -y --download-only \"${d}@\" && relocate_debs",
            "    ;;",
            "  install|reinstall)",
            "    echo \"DroidPy pkg 檢查並修復既有套件依賴...\"",
            "    if ! \"${d}PREFIX/bin/apt-get\" ${d}APT_OPTS install -y --download-only --fix-broken --no-remove; then",
            "      echo \"DroidPy pkg 錯誤: 無法先修復既有套件依賴；未開始安裝新套件。\" >&2",
            "      exit 1",
            "    fi",
            "    relocate_debs || exit ${d}?",
            "    REINSTALL_OPT=\"\"",
            "    [ \"${d}SUB\" = reinstall ] && REINSTALL_OPT=\"--reinstall\"",
            "    \"${d}PREFIX/bin/apt-get\" ${d}APT_OPTS install -y --download-only --no-remove ${d}REINSTALL_OPT \"${d}@\" && relocate_debs",
            "    ;;",
            "  uninstall|remove|purge)",
            "    REMOVE_FAILURE=0",
            "    for rpkg in \"${d}@\"; do",
            "      case \"${d}rpkg\" in -*) continue ;; esac",
            "      [ -z \"${d}rpkg\" ] && continue",
            "      if [ ! -f \"${d}PREFIX/var/lib/dpkg/info/${d}rpkg.list\" ]; then",
            "        echo \"DroidPy pkg 正在為舊版套件補建檔案清單：${d}rpkg\" ",
            "        if ! /system/bin/sh \"${d}HOME/.droidpy_bin/pkg\" reinstall \"${d}rpkg\"; then",
            "          echo \"DroidPy pkg 錯誤: 無法安全重建 ${d}rpkg 的檔案清單；套件仍保留。\" >&2",
            "          REMOVE_FAILURE=1",
            "          continue",
            "        fi",
            "      fi",
            "      if ! python \"${d}HOME/.droidpy_lib/droidpy_native.py\" apt-remove-files \"${d}rpkg\"; then",
            "        echo \"DroidPy pkg 錯誤: 套件未能安全移除；保留套件狀態。\" >&2",
            "        REMOVE_FAILURE=1",
            "        continue",
            "      fi",
            "      ST=\"${d}PREFIX/var/lib/dpkg/status\"",
            "      if [ -f \"${d}ST\" ]; then",
            "        TMP_ST=\"${d}ST.tmp\"",
            "        BLK_ST=\"${d}ST.blk\"",
            "        : > \"${d}TMP_ST\"",
            "        : > \"${d}BLK_ST\"",
            "        SKIP_BLK=0",
            "        while IFS= read -r line || [ -n \"${d}line\" ]; do",
            "          if [ -z \"${d}line\" ]; then",
            "            if [ \"${d}SKIP_BLK\" -eq 0 ] && [ -s \"${d}BLK_ST\" ]; then",
            "              cat \"${d}BLK_ST\" >> \"${d}TMP_ST\"",
            "              printf '\n' >> \"${d}TMP_ST\"",
            "            fi",
            "            SKIP_BLK=0",
            "            : > \"${d}BLK_ST\"",
            "            continue",
            "          fi",
            "          case \"${d}line\" in",
            "            \"Package: ${d}rpkg\") SKIP_BLK=1 ;;",
            "          esac",
            "          printf '%s\n' \"${d}line\" >> \"${d}BLK_ST\"",
            "        done < \"${d}ST\"",
            "        if [ \"${d}SKIP_BLK\" -eq 0 ] && [ -s \"${d}BLK_ST\" ]; then",
            "          cat \"${d}BLK_ST\" >> \"${d}TMP_ST\"",
            "          printf '\n' >> \"${d}TMP_ST\"",
            "        fi",
            "        rm -f \"${d}BLK_ST\"",
            "        mv -f \"${d}TMP_ST\" \"${d}ST\"",
            "      fi",
            "      case \"${d}rpkg\" in",
            "        apt|dpkg|bash|dash|sh|coreutils|busybox|python|python3|python-pip|termux-tools) ;;",
            "        *) rm -f \"${d}PREFIX/bin/${d}rpkg\" 2>/dev/null || true ;;",
            "      esac",
            "    done",
            "    if [ \"${d}REMOVE_FAILURE\" -ne 0 ]; then",
            "      echo \"DroidPy pkg 部分套件未能安全移除；請確認安裝來源。\" >&2",
            "      exit 1",
            "    fi",
            "    echo \"DroidPy pkg 套件檔案已移除。\"",
            "    ;;",
            "  search|show|list)",
            "    \"${d}PREFIX/bin/apt-cache\" ${d}APT_OPTS \"${d}SUB\" \"${d}@\"",
            "    ;;",
            "  list-installed)",
            "    \"${d}PREFIX/bin/dpkg-query\" --admindir=\"${d}PREFIX/var/lib/dpkg\" -W \"${d}@\"",
            "    ;;",
            "  *)",
            "    \"${d}PREFIX/bin/apt-get\" ${d}APT_OPTS \"${d}SUB\" \"${d}@\"",
            "    ;;",
            "esac"
        )
        // Android's File.setExecutable() can silently fail to repair a stale
        // wrapper mode. Set directory and launcher permissions explicitly.
        try {
            android.system.Os.chmod(wrapperDir.absolutePath, 0x1ED) // 0755
        } catch (error: Exception) {
            appendNativeLog("Runtime", "Wrapper directory chmod failed: ${error.message}")
        }
        File(wrapperDir, "pkg").apply {
            writeText(pkgLines.joinToString("\n") + "\n")
            setReadable(true, false)
            setExecutable(true, false)
            try { android.system.Os.chmod(absolutePath, 0x1ED) } catch (error: Exception) {
                appendNativeLog("Runtime", "pkg launcher chmod failed: ${error.message}")
            }
            // Successful launcher permission checks are intentionally not logged.
        }
        // Android may reject direct execve() of generated app-private shell scripts.
        // Interactive mksh loads ENV, so dispatch these scripts through /system/bin/sh.
        val shellRc = File(homeDir, ".droidpy_shellrc")
        val rcText = listOf(
            "# DroidPy managed command launchers",
            "pkg() { /system/bin/sh \"\$HOME/.droidpy_bin/pkg\" \"\$@\"; }",
            "pip() { /system/bin/sh \"\$HOME/.droidpy_bin/pip\" \"\$@\"; }",
            "pip3() { /system/bin/sh \"\$HOME/.droidpy_bin/pip3\" \"\$@\"; }",
            "python() { if [ \"\${DROIDPY_PYTHON_PROVIDER:-termux}\" = \"official-jni\" ]; then \"\$PREFIX/bin/python3\" \"\$HOME/.droidpy_lib/droidpy_python.py\" \"\$@\"; elif [ \"\${1:-}\" = \"-m\" ] && [ \"\${2:-}\" = \"pip\" ] && { [ \"\${3:-}\" = \"install\" ] || [ \"\${3:-}\" = \"uninstall\" ]; }; then shift 2; /system/bin/sh \"\$HOME/.droidpy_bin/pip\" \"\$@\"; else \"\$PREFIX/bin/python\" \"\$@\"; fi; }",
            "python3() { python \"\$@\"; }",
            "make() { /system/bin/sh \"\$HOME/.droidpy_bin/make\" \"\$@\"; }",
            "droidpy_native() { \"\$PREFIX/bin/python\" \"\$HOME/.droidpy_lib/droidpy_native.py\" \"\$@\"; }",
        ).joinToString("\n") + "\n"
        if (!shellRc.isFile || runCatching { shellRc.readText(Charsets.UTF_8) }.getOrNull() != rcText) {
            shellRc.writeText(rcText, Charsets.UTF_8)
            appendNativeLog("Runtime", "Shell command wrappers updated")
        }
        shellRc.setReadable(true, false)
        // Remove PEP 668 EXTERNALLY-MANAGED markers so pip never refuses or splits user installs
        File(usrDir, "lib").listFiles()?.filter { it.isDirectory && it.name.startsWith("python3.") }?.forEach { pyLib ->
            try {
                val em = File(pyLib, "EXTERNALLY-MANAGED")
                if (em.exists()) em.delete()
            } catch (_: Exception) {
            }
        }

        val droidLibDir = File(homeDir, ".droidpy_lib").apply {
            mkdirs()
            setReadable(true, false)
            setExecutable(true, false)
        }
        try {
            appContext.assets.open("python/droidpy_crawler_monitor.py").use { input ->
                File(droidLibDir, "droidpy_crawler_monitor.py").outputStream().use { output -> input.copyTo(output) }
            }
            File(droidLibDir, "droidpy_crawler_monitor.py").setReadable(true, false)
        } catch (error: Exception) {
            appendNativeLog("Crawler", "Crawler monitor asset unavailable: ${error.javaClass.simpleName}")
        }

        try {
            appContext.assets.open("python/droidpy_native.py").use { input ->
                File(droidLibDir, "droidpy_native.py").outputStream().use { output -> input.copyTo(output) }
            }
            File(droidLibDir, "droidpy_native.py").setReadable(true, false)
        } catch (error: Exception) {
            appendNativeLog("NativeBuild", "Native toolchain helper asset unavailable: ${error.javaClass.simpleName}")
        }

        try {
            appContext.assets.open("python/droidpy_python.py").use { input ->
                File(droidLibDir, "droidpy_python.py").outputStream().use { output -> input.copyTo(output) }
            }
            File(droidLibDir, "droidpy_python.py").setReadable(true, false)
        } catch (error: Exception) {
            appendNativeLog("PythonRuntime", "Official Python terminal launcher asset unavailable: ${error.javaClass.simpleName}")
        }

        // Seed the local Frostwork provider ahead of site-packages so w3lib 2.6+
        // resolves its Python API without downloading or compiling the upstream Rust extension.
        // A genuinely installed native extension may still be used when one is available.
        try {
            val pythonLibRoots = listOf(File(usrDir, "lib"), File(homeDir, "py_user/lib"))
            val hasNativeFrostwork = pythonLibRoots.any { root ->
                root.listFiles()?.filter { it.isDirectory && it.name.startsWith("python3.") }
                    ?.any { pyLib ->
                        val packageDir = File(pyLib, "site-packages/frostwork")
                        packageDir.listFiles()?.any { native ->
                            native.isFile && native.extension.lowercase() in setOf("so", "pyd", "dylib")
                        } == true
                    } == true
            }
            val fallbackDir = File(droidLibDir, "frostwork")
            val fallbackInit = File(fallbackDir, "__init__.py")
            val isOurFallback = fallbackInit.isFile &&
                fallbackInit.readText(Charsets.UTF_8).contains("DroidPy's pure-Python Frostwork compatibility layer")
            val fallbackMetadata = File(droidLibDir, "frostwork-0.3.1+android.dist-info")
            val metadataFile = File(fallbackMetadata, "METADATA")
            val isOurFallbackMetadata = metadataFile.isFile &&
                metadataFile.readText(Charsets.UTF_8).contains("DroidPy pure-Python Android compatibility implementation")
            val legacyMetadata = File(droidLibDir, "frostwork-0.2.2.dist-info")
            val legacyMetadataFile = File(legacyMetadata, "METADATA")
            val isOurLegacyMetadata = legacyMetadataFile.isFile &&
                legacyMetadataFile.readText(Charsets.UTF_8).contains("DroidPy pure-Python Android compatibility implementation")

            if (hasNativeFrostwork) {
                if (isOurFallback) fallbackDir.deleteRecursively()
                if (isOurFallbackMetadata) fallbackMetadata.deleteRecursively()
                if (isOurLegacyMetadata) legacyMetadata.deleteRecursively()
            } else if (!fallbackInit.exists() || isOurFallback) {
                fallbackDir.mkdirs()
                listOf("__init__.py", "encoding.py", "engine.py").forEach { moduleName ->
                    appContext.assets.open("python/frostwork/$moduleName").use { input ->
                        File(fallbackDir, moduleName).outputStream().use { output -> input.copyTo(output) }
                    }
                }
                if (isOurLegacyMetadata) legacyMetadata.deleteRecursively()
                fallbackMetadata.mkdirs()
                appContext.assets.open("python/frostwork-0.3.1+android.dist-info/METADATA").use { input ->
                    File(fallbackMetadata, "METADATA").outputStream().use { output -> input.copyTo(output) }
                }
                File(fallbackMetadata, "top_level.txt").writeText("frostwork\n", Charsets.UTF_8)
                File(fallbackMetadata, "INSTALLER").writeText("DroidPy\n", Charsets.UTF_8)
                File(fallbackMetadata, "WHEEL").writeText(
                    "Wheel-Version: 1.0\nGenerator: DroidPy\nRoot-Is-Purelib: true\nTag: py3-none-any\n",
                    Charsets.UTF_8
                )
                File(fallbackMetadata, "RECORD").writeText(
                    "METADATA,,\nWHEEL,,\ntop_level.txt,,\nINSTALLER,,\nRECORD,,\n",
                    Charsets.UTF_8
                )
            }
        } catch (error: Exception) {
            android.util.Log.w("DroidPy", "Pure-Python Frostwork fallback seed warning: " + error.message, error)
        }
        val pipConfDir = File(homeDir, ".config/pip").apply { mkdirs() }
        val sysPipConf = File(usrDir, "etc/pip.conf")
        val userPipConf = File(pipConfDir, "pip.conf")
        val pyUserDir = File(homeDir, "py_user").apply {
            mkdirs()
            File(this, "bin").mkdirs()
            File(this, "lib").mkdirs()
            setReadable(true, false)
            setExecutable(true, false)
        }
        val pipConfBody = buildString {
            append("[global]\n")
            append("index-url = https://pypi.org/simple\n")
            append("no-cache-dir = true\n")
            append("break-system-packages = true\n")
            append("disable-pip-version-check = true\n")
            if (certFile != null && certFile.exists() && certFile.length() > 0L) {
                append("cert = ${certFile.absolutePath}\n")
            }
            append("\n[install]\n")
            append("user = true\n")
        }
        listOf(sysPipConf, userPipConf).forEach { cfg ->
            try {
                cfg.parentFile?.mkdirs()
                cfg.writeText(pipConfBody, Charsets.UTF_8)
                cfg.setReadable(true, false)
            } catch (_: Exception) {
            }
        }

        // Write sitecustomize.py so BOTH pip wrapper and direct python -m pip calls:
        // 1) Resolve a verified readable PEM bundle (and cache text in RAM via cadata)
        // 2) Bypass pip's truststore SSL context (preventing truststore/_api.py Errno 13)
        // 3) Fallback ssl.SSLContext.load_verify_locations to in-memory cadata on PermissionError
        val siteCustomizePy = """
import base64
import importlib
import importlib.abc
import json
import os
import re
import shutil
import ssl
import sys
import sysconfig

# Explicitly activate pip's configured user base so installed distributions remain importable.
try:
    import site
    _droidpy_user_base = os.environ.get("PYTHONUSERBASE")
    if _droidpy_user_base:
        _droidpy_user_site = site.getusersitepackages()
        if isinstance(_droidpy_user_site, (list, tuple)):
            _droidpy_user_sites = list(_droidpy_user_site)
        else:
            _droidpy_user_sites = [_droidpy_user_site]
        _droidpy_user_sites.append(os.path.join(
            _droidpy_user_base, "lib",
            "python%d.%d" % sys.version_info[:2], "site-packages"
        ))
        for _droidpy_site in _droidpy_user_sites:
            if _droidpy_site and os.path.isdir(_droidpy_site):
                site.addsitedir(_droidpy_site)
except Exception:
    pass

# Resolve shared package directories from the live ownership registry on every Termux
# interpreter start. This makes packages installed after the shell was opened immediately
# visible to the native Termux Python without requiring a terminal restart.
def _droidpy_add_shared_packages():
    try:
        user_base = os.environ.get("PYTHONUSERBASE")
        if not user_base:
            return
        python_root = os.path.join(user_base, "lib", "python")
        shared_root = os.path.realpath(os.path.join(python_root, "site-packages"))
        registry_path = os.path.join(python_root, ".droidpy-shared-packages.json")
        soabi = sysconfig.get_config_var("SOABI")
        platform = sysconfig.get_platform()
        if not soabi or not platform:
            return
        environment_id = "termux:%d.%d:%s:%s" % (
            sys.version_info[0], sys.version_info[1], soabi, platform
        )
        with open(registry_path, "r", encoding="utf-8") as registry_file:
            registry = json.load(registry_file)
        for record in registry.get("packages", []):
            if environment_id not in record.get("owners", []):
                continue
            relative = record.get("directory")
            if not isinstance(relative, str) or relative.startswith(("/", "\\")):
                continue
            segments = relative.replace("\\", "/").split("/")
            if any(segment in ("", ".", "..") for segment in segments):
                continue
            package_path = os.path.realpath(os.path.join(shared_root, *segments))
            if os.path.commonpath((shared_root, package_path)) != shared_root:
                continue
            if os.path.isdir(package_path):
                site.addsitedir(package_path)
    except Exception:
        pass

_droidpy_add_shared_packages()

_DROIDPY_CA_FILE = None
_DROIDPY_CA_TEXT = None

def _droidpy_read_pem(path):
    if not path or not os.path.isfile(path):
        return None
    try:
        if os.path.getsize(path) <= 0:
            return None
        with open(path, "rb") as fp:
            raw = fp.read()
        txt = raw.decode("utf-8-sig", errors="ignore")
        blocks = re.findall(
            r"-----BEGIN CERTIFICATE-----([\s\S]*?)-----END CERTIFICATE-----",
            txt,
        )
        clean_blocks = []
        for body in blocks:
            payload = "".join(body.split())
            if not payload or not re.fullmatch(r"[A-Za-z0-9+/=]+", payload):
                continue
            try:
                der = base64.b64decode(payload, validate=True)
            except Exception:
                continue
            encoded = base64.b64encode(der).decode("ascii")
            wrapped = "\n".join(encoded[i:i + 64] for i in range(0, len(encoded), 64))
            clean_blocks.append(
                "-----BEGIN CERTIFICATE-----\n" + wrapped +
                "\n-----END CERTIFICATE-----"
            )
        if clean_blocks:
            return "\n".join(clean_blocks) + "\n"
    except Exception:
        return None
    return None

def _droidpy_prepare_ca():
    global _DROIDPY_CA_FILE, _DROIDPY_CA_TEXT
    prefix = os.environ.get("PREFIX", "$prefix")
    home = os.environ.get("HOME", os.path.expanduser("~"))
    cands = [
        os.environ.get("SSL_CERT_FILE", ""),
        os.environ.get("PIP_CERT", ""),
        os.path.join(prefix, "tmp", "cacert.pem") if prefix else "",
        os.path.join(home, "tmp", "droidpy-cacert.pem") if home else "",
        os.path.join(prefix, "etc", "tls", "cert.pem") if prefix else "",
        os.path.join(prefix, "etc", "ssl", "cert.pem") if prefix else "",
        os.path.join(prefix, "etc", "ssl", "certs", "ca-certificates.crt") if prefix else "",
        os.path.join(prefix, "share", "ca-certificates", "cacert.pem") if prefix else "",
    ]
    for root in (prefix, os.path.join(home, ".local")):
        lib_dir = os.path.join(root, "lib") if root else ""
        if lib_dir and os.path.isdir(lib_dir):
            try:
                for entry in os.listdir(lib_dir):
                    if entry.startswith("python3."):
                        for sp in ("site-packages", "dist-packages"):
                            cands.append(os.path.join(lib_dir, entry, sp, "certifi", "cacert.pem"))
                            cands.append(os.path.join(lib_dir, entry, sp, "pip", "_vendor", "certifi", "cacert.pem"))
            except Exception:
                pass
    pem_text = None
    src_path = None
    for cand in cands:
        if not cand or cand in (src_path,):
            continue
        txt = _droidpy_read_pem(cand)
        if txt:
            pem_text = txt
            src_path = cand
            break
    if not pem_text:
        return None, None
    _DROIDPY_CA_TEXT = pem_text
    targets = []
    if prefix:
        targets.append(os.path.join(prefix, "tmp", "cacert.pem"))
    if home:
        targets.append(os.path.join(home, "tmp", "droidpy-cacert.pem"))
    chosen = src_path
    for dst in targets:
        try:
            os.makedirs(os.path.dirname(dst), exist_ok=True)
            if os.path.abspath(dst) != os.path.abspath(src_path) or not _droidpy_read_pem(dst):
                with open(dst, "w", encoding="utf-8") as fp:
                    fp.write(pem_text)
            os.chmod(dst, 0o644)
            if _droidpy_read_pem(dst):
                chosen = dst
                break
        except Exception:
            continue
    _DROIDPY_CA_FILE = chosen
    if chosen:
        for k in ("SSL_CERT_FILE", "PIP_CERT", "REQUESTS_CA_BUNDLE", "CURL_CA_BUNDLE"):
            os.environ[k] = chosen
    return chosen, pem_text

def _droidpy_patch_ssl():
    _orig_load = ssl.SSLContext.load_verify_locations
    def _safe_load_verify_locations(self, cafile=None, capath=None, cadata=None):
        try:
            return _orig_load(self, cafile=cafile, capath=capath, cadata=cadata)
        except (PermissionError, OSError):
            if cadata is not None:
                raise
            pem = None
            if cafile:
                pem = _droidpy_read_pem(cafile)
            if not pem:
                pem = _DROIDPY_CA_TEXT
            if pem:
                return _orig_load(self, cafile=None, capath=None, cadata=pem)
            if _DROIDPY_CA_FILE and _DROIDPY_CA_FILE != cafile:
                return _orig_load(self, cafile=_DROIDPY_CA_FILE, capath=None, cadata=None)
            raise
    ssl.SSLContext.load_verify_locations = _safe_load_verify_locations

def _droidpy_patch_module(name, mod):
    if mod is None:
        return
    if name in ("certifi", "pip._vendor.certifi") and _DROIDPY_CA_FILE:
        try:
            mod.where = lambda: _DROIDPY_CA_FILE
            if hasattr(mod, "core"):
                mod.core.where = lambda: _DROIDPY_CA_FILE
        except Exception:
            pass
    elif name == "pip._vendor.truststore._api":
        try:
            cls = getattr(mod, "SSLContext", None)
            if cls is not None and not getattr(cls, "_droidpy_patched", False):
                orig_ts_load = cls.load_verify_locations
                def _safe_ts_load(self, cafile=None, capath=None, cadata=None):
                    try:
                        return orig_ts_load(self, cafile=cafile, capath=capath, cadata=cadata)
                    except (PermissionError, OSError):
                        pem = _droidpy_read_pem(cafile) or _DROIDPY_CA_TEXT
                        if pem:
                            return orig_ts_load(self, cafile=None, capath=None, cadata=pem)
                        if _DROIDPY_CA_FILE and _DROIDPY_CA_FILE != cafile:
                            return orig_ts_load(self, cafile=_DROIDPY_CA_FILE, capath=None, cadata=None)
                        raise
                cls.load_verify_locations = _safe_ts_load
                cls._droidpy_patched = True
        except Exception:
            pass
    elif name == "pip._internal.cli.index_command":
        try:
            def _droidpy_create_ssl_context():
                pem = _DROIDPY_CA_TEXT
                if pem:
                    return ssl.create_default_context(cadata=pem)
                if _DROIDPY_CA_FILE:
                    return ssl.create_default_context(cafile=_DROIDPY_CA_FILE)
                return ssl.create_default_context()
            mod._create_truststore_ssl_context = _droidpy_create_ssl_context
        except Exception:
            pass

class _DroidPyHookLoader(importlib.abc.Loader):
    def __init__(self, orig_loader):
        self._orig_loader = orig_loader
        self._in_create = False
        self._in_exec = False

    def create_module(self, spec):
        loader = self._orig_loader
        if (
            loader is None
            or loader is self
            or isinstance(loader, _DroidPyHookLoader)
            or self._in_create
        ):
            return None
        fn = getattr(loader, "create_module", None)
        if fn is None:
            return None
        self._in_create = True
        try:
            return fn(spec)
        finally:
            self._in_create = False

    def exec_module(self, module):
        loader = self._orig_loader
        if (
            loader is not None
            and loader is not self
            and not isinstance(loader, _DroidPyHookLoader)
            and not self._in_exec
        ):
            self._in_exec = True
            try:
                if hasattr(loader, "exec_module"):
                    loader.exec_module(module)
                elif hasattr(loader, "load_module"):
                    loader.load_module(module.__name__)
            finally:
                self._in_exec = False
        _droidpy_patch_module(module.__name__, module)

    def __getattr__(self, name):
        return getattr(self._orig_loader, name)

class _DroidPySslImportHook(importlib.abc.MetaPathFinder):
    _TARGETS = frozenset({
        "certifi",
        "pip._vendor.certifi",
        "pip._vendor.truststore._api",
        "pip._internal.cli.index_command",
    })
    def __init__(self):
        self._in_progress = set()
    def find_spec(self, fullname, path, target=None):
        if fullname not in self._TARGETS or fullname in self._in_progress:
            return None
        self._in_progress.add(fullname)
        try:
            for finder in list(sys.meta_path):
                if isinstance(finder, _DroidPySslImportHook):
                    continue
                try:
                    spec = finder.find_spec(fullname, path, target)
                except Exception:
                    spec = None
                if spec is not None and spec.loader is not None:
                    orig_loader = spec.loader
                    if not isinstance(orig_loader, _DroidPyHookLoader) and not getattr(spec, "_droidpy_wrapped", False):
                        spec.loader = _DroidPyHookLoader(orig_loader)
                        try:
                            spec._droidpy_wrapped = True
                        except Exception:
                            pass
                    return spec
        finally:
            self._in_progress.discard(fullname)
        return None

if os.environ.get("DROIDPY_CRAWLER_MONITOR") == "1":
    try:
        import droidpy_crawler_monitor
        droidpy_crawler_monitor.install()
    except Exception:
        pass

_droidpy_prepare_ca()
_droidpy_patch_ssl()
for _mod_name in ("certifi", "pip._vendor.certifi", "pip._vendor.truststore._api", "pip._internal.cli.index_command"):
    if _mod_name in sys.modules:
        _droidpy_patch_module(_mod_name, sys.modules[_mod_name])
if not any(isinstance(f, _DroidPySslImportHook) for f in sys.meta_path):
    sys.meta_path.insert(0, _DroidPySslImportHook())

# pip may create a new top-level package directory while this interpreter is
# still running. CPython's FileFinder caches the site-packages directory
# listing, so a package installed by a child pip process can remain invisible
# until the next Python process. Watch the site directory metadata and
# invalidate import caches before the next import whenever pip changes it.
class _DroidPySitePackagesCacheRefreshFinder(importlib.abc.MetaPathFinder):
    def __init__(self):
        self._site_paths = tuple(
            os.path.abspath(path) for path in sys.path
            if path and os.path.basename(os.path.normpath(path)) in
            ("site-packages", "dist-packages")
        )
        self._snapshot = self._fingerprint()

    def _fingerprint(self):
        snapshot = []
        for path in self._site_paths:
            try:
                stat = os.stat(path)
                snapshot.append((
                    path,
                    getattr(stat, "st_mtime_ns", int(stat.st_mtime * 1000000000)),
                    getattr(stat, "st_ctime_ns", int(stat.st_ctime * 1000000000))
                ))
            except OSError:
                snapshot.append((path, None, None))
        return tuple(snapshot)

    def find_spec(self, fullname, path=None, target=None):
        current = self._fingerprint()
        if current != self._snapshot:
            self._snapshot = current
            importlib.invalidate_caches()
        return None

if not any(isinstance(f, _DroidPySitePackagesCacheRefreshFinder) for f in sys.meta_path):
    sys.meta_path.insert(0, _DroidPySitePackagesCacheRefreshFinder())
""".trimIndent() + "\n"

        try {
            File(droidLibDir, "sitecustomize.py").apply {
                writeText(siteCustomizePy, Charsets.UTF_8)
                setReadable(true, false)
            }
        } catch (_: Exception) {
        }
        File(usrDir, "lib").listFiles()?.filter { it.isDirectory && it.name.startsWith("python3.") }?.forEach { pyLib ->
            try {
                val spDir = File(pyLib, "site-packages")
                if (spDir.isDirectory) {
                    File(spDir, "sitecustomize.py").apply {
                        writeText(siteCustomizePy, Charsets.UTF_8)
                        setReadable(true, false)
                    }
                }
            } catch (_: Exception) {
            }
        }

        val pipScript = listOf(
            "#!/system/bin/sh",
            "PY_BIN=\"$prefix/bin/python\"",
            "[ -x \"${d}PY_BIN\" ] || PY_BIN=\"$prefix/bin/python3\"",
            "if [ ! -x \"${d}PY_BIN\" ]; then",
            "  for c in \"$prefix/bin/python3.\"*; do",
            "    [ -f \"${d}c\" ] || continue",
            "    case \"${d}c\" in *-config) continue ;; esac",
            "    chmod 755 \"${d}c\" 2>/dev/null || true",
            "    PY_BIN=\"${d}c\"; break",
            "  done",
            "fi",
            "if ! \"${d}PY_BIN\" -m pip --version >/dev/null 2>&1; then",
            "  \"${d}PY_BIN\" -m ensurepip --upgrade >/dev/null 2>&1 || true",
            "fi",
            "rm -f \"$prefix/lib/python3.\"*/EXTERNALLY-MANAGED 2>/dev/null || true",
            "DROID_LIB=\"${droidLibDir.absolutePath}\"",
            "case \":${d}PYTHONPATH:\" in *\":${d}DROID_LIB:\"*) ;; *) export PYTHONPATH=\"${d}DROID_LIB:${d}PYTHONPATH\" ;; esac",
            "export PIP_CONFIG_FILE=\"${sysPipConf.absolutePath}\"",
            "CA_RAW=\"${d}(\"${d}PY_BIN\" -c 'import certifi; print(certifi.where())' 2>/dev/null || true)\"",
            "if [ -z \"${d}CA_RAW\" ] || [ ! -s \"${d}CA_RAW\" ]; then",
            "  CA_RAW=\"${d}(\"${d}PY_BIN\" -c 'import pip._vendor.certifi as c; print(c.where())' 2>/dev/null || true)\"",
            "fi",
            "if [ -z \"${d}CA_RAW\" ] || [ ! -s \"${d}CA_RAW\" ]; then",
            "  for cf in \"$prefix/etc/tls/cert.pem\" \"$prefix/etc/ssl/cert.pem\" \"$prefix/etc/ssl/certs/ca-certificates.crt\" \"$prefix/share/ca-certificates/cacert.pem\"; do",
            "    if [ -r \"${d}cf\" ] && [ -s \"${d}cf\" ]; then",
            "      CA_RAW=\"${d}cf\"",
            "      break",
            "    fi",
            "  done",
            "fi",
            "CA_FOUND=\"\"",
            "if [ -n \"${d}CA_RAW\" ] && [ -s \"${d}CA_RAW\" ]; then",
            "  mkdir -p \"$prefix/tmp\" \"${d}HOME/tmp\" 2>/dev/null || true",
            "  if cp -f \"${d}CA_RAW\" \"$prefix/tmp/cacert.pem\" 2>/dev/null && chmod 644 \"$prefix/tmp/cacert.pem\" 2>/dev/null && [ -r \"$prefix/tmp/cacert.pem\" ]; then",
            "    CA_FOUND=\"$prefix/tmp/cacert.pem\"",
            "  elif cp -f \"${d}CA_RAW\" \"${d}HOME/tmp/droidpy-cacert.pem\" 2>/dev/null && chmod 644 \"${d}HOME/tmp/droidpy-cacert.pem\" 2>/dev/null && [ -r \"${d}HOME/tmp/droidpy-cacert.pem\" ]; then",
            "    CA_FOUND=\"${d}HOME/tmp/droidpy-cacert.pem\"",
            "  elif [ -r \"${d}CA_RAW\" ]; then",
            "    CA_FOUND=\"${d}CA_RAW\"",
            "  fi",
            "fi",
            "if [ -n \"${d}CA_FOUND\" ]; then",
            "  export PIP_CERT=\"${d}CA_FOUND\" SSL_CERT_FILE=\"${d}CA_FOUND\" REQUESTS_CA_BUNDLE=\"${d}CA_FOUND\" CURL_CA_BUNDLE=\"${d}CA_FOUND\"",
            "else",
            "  unset PIP_CERT SSL_CERT_FILE REQUESTS_CA_BUNDLE CURL_CA_BUNDLE",
            "fi",
            "if [ -d \"$prefix/etc/tls/certs\" ]; then export SSL_CERT_DIR=\"$prefix/etc/tls/certs\"; else export SSL_CERT_DIR=\"${d}HOME/tmp\"; fi",
            "export PYTHONUSERBASE=\"${pyUserDir.absolutePath}\"",
            "export PIP_DISABLE_PIP_VERSION_CHECK=1 PIP_BREAK_SYSTEM_PACKAGES=1 PIP_NO_CACHE_DIR=1",
            "if [ \"${d}1\" = \"install\" ] || [ \"${d}1\" = \"uninstall\" ]; then",
            "  exec \"${d}PY_BIN\" \"${d}DROID_LIB/droidpy_native.py\" pip-operation -- \"${d}@\"",
            "fi",
            "exec \"${d}PY_BIN\" -m pip \"${d}@\""
        ).joinToString("\n") + "\n"
        File(wrapperDir, "pip").apply {
            writeText(pipScript)
            setReadable(true, false)
            setExecutable(true, false)
            try { android.system.Os.chmod(absolutePath, 0x1ED) } catch (error: Exception) {
                appendNativeLog("Runtime", "pip launcher chmod failed: ${error.message}")
            }
        }
        File(wrapperDir, "pip3").apply {
            writeText(pipScript)
            setExecutable(true, false)
        }

        // Override GNU make's hardcoded /data/data/com.termux/files/usr/bin/sh default SHELL
        val makeWrapper = listOf(
            "#!/system/bin/sh",
            "PREFIX=\"$prefix\"",
            "MAKE_SH=\"${d}PREFIX/bin/sh\"",
            "[ -x \"${d}MAKE_SH\" ] || MAKE_SH=\"${d}PREFIX/bin/dash\"",
            "[ -x \"${d}MAKE_SH\" ] || MAKE_SH=\"${d}PREFIX/bin/bash\"",
            "[ -x \"${d}MAKE_SH\" ] || MAKE_SH=/system/bin/sh",
            "MAKE_BIN=\"${d}PREFIX/bin/make\"",
            "if [ ! -x \"${d}MAKE_BIN\" ]; then",
            "  echo \"make binary not found in ${d}PREFIX/bin\" >&2",
            "  exit 127",
            "fi",
            "exec \"${d}MAKE_BIN\" SHELL=\"${d}MAKE_SH\" \"${d}@\""
        ).joinToString("\n") + "\n"
        File(wrapperDir, "make").apply {
            writeText(makeWrapper)
            setExecutable(true, false)
        }

        // Write native droid.py bridge module for Embedded Termux Python scripts
        val sdcardPath = Environment.getExternalStorageDirectory().absolutePath
        val droidPy = """
import json
import os
import platform
import shutil
import urllib.request

_BRIDGE = "$endpoint"
_TOKEN = "$token"

def _call(path, payload=None):
    data = json.dumps(payload or {}).encode("utf-8")
    req = urllib.request.Request(
        _BRIDGE + path,
        data=data,
        headers={"Content-Type": "application/json", "X-DroidPy-Token": _TOKEN},
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=5) as resp:
        return json.loads(resp.read().decode("utf-8"))

class _AwaitableDict(dict):
    def __await__(self):
        async def _coro():
            return self
        return _coro().__await__()

def vibrate(pattern=50):
    try:
        res = _call("/droid-action", {"action": "vibrate", "pattern": pattern})
        return bool(res.get("ok"))
    except Exception:
        return False

def toast(message):
    try:
        _call("/droid-action", {"action": "toast", "message": str(message)})
    except Exception:
        pass

def device_info():
    try:
        return _call("/droid-action", {"action": "device_info"})
    except Exception:
        return {
            "platform": f"Android ({platform.platform()})",
            "deviceType": "phone",
            "screen": "Native Android",
            "maxTouchPoints": 5,
            "online": True,
        }

def sdcard_path():
    return os.environ.get("SDCARD", "$sdcardPath")

def storage_info():
    root = sdcard_path()
    try:
        du = shutil.disk_usage(root)
        return _AwaitableDict({
            "root": root,
            "totalBytes": du.total,
            "usedBytes": du.used,
            "freeBytes": du.free,
            "usageBytes": du.used,
            "quotaBytes": du.total,
            "persisted": True,
        })
    except Exception:
        return _AwaitableDict({
            "root": root,
            "usageBytes": 0,
            "quotaBytes": 0,
            "persisted": False,
        })

def battery():
    return _AwaitableDict({"supported": False, "level": 1.0, "charging": True})

def clipboard_set(text):
    return False
""".trimIndent()
        File(droidLibDir, "droid.py").writeText(droidPy)

        // Ensure ./sdcard symlink inside workspace points to real internal storage
        try {
            val sdLink = File(workspaceDir, "sdcard")
            if (!sdLink.exists()) {
                android.system.Os.symlink(sdcardPath, sdLink.absolutePath)
            }
        } catch (_: Exception) {
        }

        return wrapperDir
    }

    private fun hasStorageAccess(): Boolean {
        val requiresAllFilesAccess = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            appContext.applicationInfo.targetSdkVersion >= Build.VERSION_CODES.R
        return if (requiresAllFilesAccess) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun writeFileAtomically(target: File, bytes: ByteArray): ByteArray {
        val parent = target.parentFile ?: throw java.io.IOException("Target has no parent directory")
        if (!parent.exists() && !parent.mkdirs()) {
            throw java.io.IOException("Cannot create target directory: ${parent.absolutePath}")
        }
        synchronized(atomicFileWriteLock) {
            val temp = File(parent, ".${target.name}.${System.nanoTime()}.tmp")
            try {
                java.io.FileOutputStream(temp).use { stream ->
                    stream.write(bytes)
                    stream.fd.sync()
                }
                // POSIX rename is atomic on the same filesystem and replaces an existing file.
                android.system.Os.rename(temp.absolutePath, target.absolutePath)
                val committed = target.readBytes()
                if (!committed.contentEquals(bytes)) {
                    throw java.io.IOException("Atomic write read-back verification failed: ${target.name}")
                }
                return committed
            } finally {
                if (temp.exists()) temp.delete()
            }
        }
    }

    private fun fileWriteDiagnostic(bytes: ByteArray): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { "%02x".format(it) }
        val firstCodeByte = bytes.firstOrNull {
            it != 32.toByte() && it != 9.toByte() && it != 10.toByte() && it != 13.toByte()
        }
        val firstCodeByteHex = firstCodeByte?.let { "%02x".format(it) } ?: "none"
        return "bytes=${bytes.size} sha256=$digest firstNonWhitespaceByteHex=$firstCodeByteHex"
    }

    // Browsing/reading may cover shared storage; mutations remain confined to DroidPy.
    // Canonical-path validation blocks '..' traversal and symlink escapes in both modes.
    private fun resolveSdcardTarget(relPath: String, allowOutsideHome: Boolean = false): File? =
        SdcardPathPolicy(Environment.getExternalStorageDirectory())
            .resolve(relPath, allowOutsideWorkspace = allowOutsideHome)

    private fun isWithinDroidPy(target: File): Boolean =
        SdcardPathPolicy(Environment.getExternalStorageDirectory()).isWithinWorkspace(target)

    private fun processPid(proc: Process): Int {
        return try {
            val pidField = proc.javaClass.getDeclaredField("pid").apply { isAccessible = true }
            (pidField.get(proc) as? Int) ?: -1
        } catch (_: Exception) {
            -1
        }
    }

    private fun collectProcessDescendants(rootPid: Int): List<Int> {
        val descendants = mutableListOf<Int>()

        fun visit(parentPid: Int) {
            File("/proc").listFiles()?.forEach { entry ->
                val childPid = entry.name.toIntOrNull() ?: return@forEach
                if (childPid in descendants) return@forEach
                try {
                    val stat = File(entry, "stat").readText(Charsets.US_ASCII)
                    val closeParen = stat.lastIndexOf(')')
                    if (closeParen > 0) {
                        val fields = stat.substring(closeParen + 2).trim().split(Regex("""\s+"""))
                        val parentOfChild = fields.getOrNull(1)?.toIntOrNull()
                        if (parentOfChild == parentPid) {
                            visit(childPid)
                            descendants.add(childPid)
                        }
                    }
                } catch (_: Exception) {
                }
            }
        }

        visit(rootPid)
        return descendants
    }

    private fun killProcessTree(proc: Process) {
        try {
            val rootPid = processPid(proc)
            if (rootPid > 0) {
                (collectProcessDescendants(rootPid) + rootPid).forEach { pid ->
                    try { android.os.Process.killProcess(pid) } catch (_: Exception) {}
                }
            }
        } catch (_: Exception) {
        }
        try { proc.inputStream.close() } catch (_: Exception) {}
        try { proc.errorStream.close() } catch (_: Exception) {}
        try { proc.outputStream.close() } catch (_: Exception) {}
        try { proc.destroyForcibly() } catch (_: Exception) {}
    }

    private fun resolveCaBundleFile(): File? {
        val homeDir = workspaceDir.parentFile!!
        val candidates = mutableListOf(
            File(usrDir, "etc/tls/cert.pem"),
            File(usrDir, "etc/ssl/cert.pem"),
            File(usrDir, "etc/ssl/certs/ca-certificates.crt"),
            File(usrDir, "share/ca-certificates/cacert.pem")
        )
        listOf(File(usrDir, "lib"), File(usrDir, "local/lib"), File(homeDir, ".local/lib")).forEach { libRoot ->
            libRoot.listFiles()?.filter { it.isDirectory && it.name.startsWith("python3.") }?.forEach { pyLib ->
                listOf("site-packages", "dist-packages").forEach { sp ->
                    candidates.add(0, File(pyLib, "$sp/certifi/cacert.pem"))
                    candidates.add(File(pyLib, "$sp/pip/_vendor/certifi/cacert.pem"))
                }
            }
        }
        val source = candidates.firstOrNull { f ->
            try {
                f.exists() && f.isFile && f.length() > 0L
            } catch (_: Exception) {
                false
            }
        } ?: return null

        val writableTargets = listOf(
            File(usrDir, "tmp/cacert.pem"),
            File(homeDir, "tmp/droidpy-cacert.pem")
        )
        for (dst in writableTargets) {
            try {
                dst.parentFile?.mkdirs()
                if (source.canonicalPath != dst.canonicalPath) {
                    source.copyTo(dst, overwrite = true)
                }
                dst.setReadable(true, false)
                if (dst.exists() && dst.canRead() && dst.length() > 0L) {
                    return dst
                }
            } catch (_: Exception) {
            }
        }
        return source
    }

    private fun cleanupStuckPythonProcesses(manual: Boolean): JSONObject {
        // Read-only diagnostics only. Elapsed time never authorizes process termination.
        val myPid = android.os.Process.myPid()
        var scannedCount = 0
        File("/proc").listFiles()?.forEach { entry ->
            val pid = entry.name.toIntOrNull() ?: return@forEach
            if (pid <= 1 || pid == myPid) return@forEach
            try {
                val cmdRaw = try {
                    File(entry, "cmdline").readBytes().toString(Charsets.UTF_8).replace('\u0000', ' ').trim()
                } catch (_: Exception) {
                    ""
                }
                val comm = try { File(entry, "comm").readText(Charsets.UTF_8).trim() } catch (_: Exception) { "" }
                val lower = (cmdRaw + " " + comm).lowercase()
                if ((lower.contains("python") || lower.contains("pip")) && !lower.contains("droidpy_bridge")) {
                    scannedCount++
                }
            } catch (_: Exception) {
            }
        }
        return JSONObject()
            .put("ok", true)
            .put("checkedAt", System.currentTimeMillis())
            .put("manual", manual)
            .put("scannedCount", scannedCount)
            .put("killedCount", 0)
            .put("killed", JSONArray())
            .put("message", "Read-only process scan; no Python process is terminated based on age.")
    }

    /**
     * Python is considered initialized only after DroidPy's first-use bootstrap
     * has completed. This prevents a preloaded package or leftover binary from
     * making a fresh app appear ready before the user starts initialization.
     */
    private fun isPythonEnvironmentInitialized(): Boolean {
        return File(usrDir, "var/lib/droidpy/python-initialized").isFile
    }

    /**
     * Check dpkg's authoritative package state rather than merely finding a
     * python executable. Bootstrap files or an interrupted install can leave
     * binaries behind without completing the Python package installation.
     */
    private fun isPythonPackageInstalled(): Boolean {
        val statusFile = File(usrDir, "var/lib/dpkg/status")
        if (!statusFile.isFile || !statusFile.canRead()) return false
        return try {
            statusFile.readText(Charsets.UTF_8)
                .split(Regex("\n\\s*\n"))
                .any { stanza ->
                    var packageName: String? = null
                    var packageStatus: String? = null
                    stanza.lineSequence().forEach { line ->
                        if (line.startsWith("Package:")) {
                            packageName = line.substringAfter("Package:").trim()
                        } else if (line.startsWith("Status:")) {
                            packageStatus = line.substringAfter("Status:").trim()
                        }
                    }
                    packageName == "python" && packageStatus == "install ok installed"
                }
        } catch (error: Exception) {
            appendNativeLog("Health", "Python package-state check failed: ${error.javaClass.simpleName}: ${error.message}")
            false
        }
    }

    /**
     * A launcher file can survive an incomplete bootstrap or point to a broken runtime.
     * Only report Python as installed after the embedded interpreter actually starts.
     */
    private fun probePythonRuntimeInfo(forceRefresh: Boolean = false): PythonLegacyRuntimeInfo? =
        synchronized(legacyRuntimeProbeLock) {
            if (!forceRefresh && legacyRuntimeProbeCompleted) return@synchronized cachedLegacyRuntimeInfo
            val info = probePythonRuntimeInfoUncached()
            cachedLegacyRuntimeInfo = info
            legacyRuntimeProbeCompleted = true
            info
        }

    private fun probePythonRuntimeInfoUncached(): PythonLegacyRuntimeInfo? {
        val binDir = File(usrDir, "bin")
        val pyBin = listOf(
            File(binDir, "python"),
            File(binDir, "python3")
        ).firstOrNull { it.isFile && it.canExecute() }
            ?: binDir.listFiles()?.firstOrNull {
                it.name.startsWith("python3.") &&
                    !it.name.endsWith("-config") &&
                    it.isFile &&
                    it.canExecute()
            }
            ?: return null

        var process: Process? = null
        var outputFile: File? = null
        return try {
            val tmpDir = File(workspaceDir.parentFile!!, "tmp").apply { mkdirs() }
            val probeOutput = File.createTempFile("droidpy-python-runtime-", ".json", tmpDir)
            outputFile = probeOutput
            val probeCode = "import json,sys,sysconfig; print(json.dumps({" +
                "\"version\":\"%d.%d.%d\" % sys.version_info[:3]," +
                "\"soabi\":sysconfig.get_config_var(\"SOABI\")," +
                "\"platform\":sysconfig.get_platform()" +
                "}, separators=(',',':')))"
            val pb = ProcessBuilder(pyBin.absolutePath, "-c", probeCode)
            pb.directory(workspaceDir)
            pb.redirectErrorStream(true)
            pb.redirectOutput(probeOutput)
            // Probe without shared-site additions: identity discovery must not depend on itself.
            pb.environment().putAll(buildEnv(includeSharedPackagePaths = false))
            val runningProcess = pb.start()
            process = runningProcess
            val finished = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runningProcess.waitFor(6, TimeUnit.SECONDS)
            } else {
                runningProcess.waitFor()
                true
            }
            if (!finished) {
                runningProcess.destroy()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                    !runningProcess.waitFor(1, TimeUnit.SECONDS)
                ) {
                    runningProcess.destroyForcibly()
                }
                null
            } else if (runningProcess.exitValue() != 0 || !probeOutput.isFile) {
                null
            } else {
                PythonLegacyRuntimeInfo.parse(probeOutput.readText(Charsets.UTF_8))
            }
        } catch (error: Exception) {
            appendNativeLog("Health", "Python runtime probe failed: ${error.javaClass.simpleName}: ${error.message}")
            null
        } finally {
            try { process?.destroy() } catch (_: Exception) {}
            try { outputFile?.delete() } catch (_: Exception) {}
        }
    }

    private fun buildEnv(includeSharedPackagePaths: Boolean = true): Map<String, String> {
        val homeDir = workspaceDir.parentFile!!
        val wrapperBin = ensurePrefixWrappers().absolutePath
        val droidLib = File(homeDir, ".droidpy_lib").absolutePath
        val bin = File(usrDir, "bin").absolutePath
        val lib = File(usrDir, "lib").absolutePath
        val tmpDir = File(homeDir, "tmp").apply { mkdirs() }.absolutePath
        val pipCacheDir = File(homeDir, "tmp/pip-cache").apply { mkdirs() }.absolutePath
        val xdgCacheDir = File(homeDir, ".cache").apply { mkdirs() }.absolutePath
        val certFile = resolveCaBundleFile()
        val sdcard = Environment.getExternalStorageDirectory().absolutePath
        val certDir = File(usrDir, "etc/tls/certs")
        val shAbs = listOf(File(usrDir, "bin/sh"), File(usrDir, "bin/dash"), File(usrDir, "bin/bash"))
            .firstOrNull { it.exists() && it.canExecute() }?.absolutePath ?: "/system/bin/sh"
        val pyUserDir = File(homeDir, "py_user").apply {
            mkdirs()
            File(this, "bin").mkdirs()
            File(this, "lib").mkdirs()
        }
        // pip installs into this isolated user base; expose its versioned package
        // directory directly so every PTY-launched script can import those modules.
        // This is an explicit runtime path, not a dependency on sitecustomize.
        val pythonLibDirs = File(usrDir, "lib").listFiles()
            ?.filter { it.isDirectory && it.name.startsWith("python3.") }
            .orEmpty()
        val pythonUserSitePackages = pythonLibDirs.map { pythonLib ->
            // Create the user site directory BEFORE launching Python. If it is
            // absent at interpreter startup, CPython can cache the missing path
            // in sys.path_importer_cache; pip may install into it later in that
            // same script while imports still fail until the next process.
            File(pyUserDir, "lib/${pythonLib.name}/site-packages").apply {
                if (!exists() && !mkdirs()) {
                    appendNativeLog("Python", "Unable to create Python user site-packages directory")
                }
                setReadable(true, false)
                setExecutable(true, false)
            }.absolutePath
        }
        // Termux's pkg-installed Python modules live under PREFIX/lib, separately
        // from DroidPy's isolated pip user base. Expose those prebuilt packages to
        // the same interpreter so approved native fallbacks (for example pandas)
        // can actually be imported by scripts and by post-install verification.
        val termuxSystemSitePackages = pythonLibDirs
            .map { File(it, "site-packages") }
            .filter { it.isDirectory }
            .map { it.absolutePath }
        // Managed runtime-overlay and compatibility-verified shared packages must
        // precede legacy PYTHONUSERBASE and PREFIX copies. Otherwise an older pip install
        // can shadow the managed version (or reappear after a managed uninstall).
        val termuxManagedSitePackages = if (includeSharedPackagePaths) {
            probePythonRuntimeInfo()?.let { runtimeInfo ->
                runCatching {
                    PythonPackageStoreLayout(appContext.filesDir)
                        .importPathsFor(runtimeInfo.toPackageStoreIdentity())
                        .filter { it.isDirectory }
                        .map { it.absolutePath }
                }.onFailure { failure ->
                    appendNativeLog(
                        "PythonPackage",
                        "Termux managed import paths unavailable: ${failure.javaClass.simpleName}"
                    )
                }.getOrDefault(emptyList())
            } ?: emptyList()
        } else emptyList()
        val pythonPath = (
            listOf(droidLib, workspaceDir.absolutePath) +
                termuxManagedSitePackages +
                pythonUserSitePackages +
                termuxSystemSitePackages
            )
            .distinct()
            .joinToString(File.pathSeparator)
        val env = mutableMapOf(
            "PREFIX" to usrDir.absolutePath,
            "SHELL" to shAbs,
            "CONFIG_SHELL" to shAbs,
            "CMAKE_SH" to shAbs,
            "PYTHONHOME" to usrDir.absolutePath,
            "PYTHONUSERBASE" to pyUserDir.absolutePath,
            "PYTHONPATH" to pythonPath,
            "HOME" to homeDir.absolutePath,
            "ENV" to File(homeDir, ".droidpy_shellrc").absolutePath,
            "EXTERNAL_STORAGE" to sdcard,
            "SDCARD" to sdcard,
            "PATH" to "$wrapperBin:$bin:${pyUserDir.absolutePath}/bin:/system/bin",
            "LD_LIBRARY_PATH" to lib,
            "TERMINFO" to File(usrDir, "share/terminfo").absolutePath,
            "TMPDIR" to tmpDir,
            "TMP" to tmpDir,
            "TEMP" to tmpDir,
            "XDG_CACHE_HOME" to xdgCacheDir,
            "PIP_CACHE_DIR" to pipCacheDir,
            "PIP_NO_CACHE_DIR" to "1",
            "PIP_BREAK_SYSTEM_PACKAGES" to "1",
            "PIP_DISABLE_PIP_VERSION_CHECK" to "1",
            "PIP_CONFIG_FILE" to File(usrDir, "etc/pip.conf").absolutePath,
            "DROIDPY_DISABLE_TRUSTSTORE" to "1",
            "SSL_CERT_DIR" to (if (certDir.isDirectory) certDir.absolutePath else tmpDir),
            "PYTHONUNBUFFERED" to "1",
            "PYTHONUTF8" to "1",
            "PYTHONIOENCODING" to "utf-8",
            "PYTHON_BASIC_REPL" to "1",
            "TERM" to "xterm-256color",
            "LANG" to "en_US.UTF-8",
            "LC_ALL" to "en_US.UTF-8",
            "APT_CONFIG" to File(usrDir, "etc/apt/apt.conf").absolutePath
        )
        val selectedOfficialRuntime = PythonRuntimeLaunchResolver(appContext.filesDir, usrDir)
            .resolveOfficialRuntime()
        env["DROIDPY_PYTHON_PROVIDER"] = if (selectedOfficialRuntime != null) "official-jni" else "termux"
        // These credentials are inherited only by app-private terminal processes; never log them.
        bridgeEndpoint?.url?.let { env["DROIDPY_BRIDGE_URL"] = it }
        env["DROIDPY_BRIDGE_TOKEN"] = token
        val clangBin = listOf(File(usrDir, "bin/clang"), File(usrDir, "bin/aarch64-linux-android-clang")).firstOrNull { it.exists() }
        if (clangBin != null) {
            clangBin.setExecutable(true, false)
            val cxxBin = listOf(File(usrDir, "bin/clang++"), File(usrDir, "bin/aarch64-linux-android-clang++")).firstOrNull { it.exists() }
            val arBin = listOf(File(usrDir, "bin/llvm-ar"), File(usrDir, "bin/ar")).firstOrNull { it.exists() }
            val ranlibBin = listOf(File(usrDir, "bin/llvm-ranlib"), File(usrDir, "bin/ranlib")).firstOrNull { it.exists() }
            val prefixPath = usrDir.absolutePath
            env["CC"] = clangBin.absolutePath
            if (cxxBin != null) {
                cxxBin.setExecutable(true, false)
                env["CXX"] = cxxBin.absolutePath
            }
            env["LDSHARED"] = "${clangBin.absolutePath} -shared"
            if (arBin != null) {
                arBin.setExecutable(true, false)
                env["AR"] = arBin.absolutePath
            }
            if (ranlibBin != null) {
                ranlibBin.setExecutable(true, false)
                env["RANLIB"] = ranlibBin.absolutePath
            }
            env["CPPFLAGS"] = "-I$prefixPath/include"
            env["LDFLAGS"] = "-L$prefixPath/lib -Wl,-rpath,$prefixPath/lib"
            env["PKG_CONFIG_PATH"] = "$prefixPath/lib/pkgconfig"
            AndroidRustToolchain.configure(
                env = env,
                wrapperDir = File(wrapperBin),
                clang = clangBin,
                clangxx = cxxBin,
                ar = arBin,
                ranlib = ranlibBin
            )
        }
        if (certFile != null) {
            val certPath = certFile.absolutePath
            env["SSL_CERT_FILE"] = certPath
            env["CURL_CA_BUNDLE"] = certPath
            env["REQUESTS_CA_BUNDLE"] = certPath
            env["PIP_CERT"] = certPath
        }
        env.putIfAbsent("ANDROID_ROOT", "/system")
        env.putIfAbsent("ANDROID_DATA", "/data")
        return env
    }

    private fun normalizePipPkgName(name: String): String {
        return name.trim().lowercase().replace(Regex("[-_.]+"), "-")
    }

    // Keep backup restoration aligned with the native package routing used by the UI.
    private val nativeTermuxPythonPackages = mapOf(
        "numpy" to "python-numpy",
        "scipy" to "python-scipy",
        "pandas" to "python-pandas",
        "pillow" to "python-pillow",
        "pil" to "python-pillow",
        "lxml" to "python-lxml",
        "cryptography" to "python-cryptography",
        "matplotlib" to "matplotlib",
        "apsw" to "python-apsw",
        "bcrypt" to "python-bcrypt",
        "brotli" to "python-brotli",
        "grpcio" to "python-grpcio",
        "msgpack" to "python-msgpack",
        "psutil" to "python-psutil",
        "pycryptodomex" to "python-pycryptodomex",
        "tflite-runtime" to "python-tflite-runtime",
        "torch" to "python-torch",
        "torchaudio" to "python-torchaudio",
        "torchvision" to "python-torchvision",
        "yt-dlp" to "python-yt-dlp",
        "polars" to "python-polars"
    )

    private fun nativeTermuxPackageForPip(name: String): String? {
        return nativeTermuxPythonPackages[normalizePipPkgName(name)]
    }

    private data class PipInventory(val names: List<String>, val complete: Boolean)
    private data class PkgInventory(val names: List<String>, val complete: Boolean)

    private fun collectInstalledPipInventory(): PipInventory {
        val pipNames = mutableSetOf<String>()
        var metadataComplete = false
        val homeDir = workspaceDir.parentFile!!
        val libRoots = listOf(
            File(usrDir, "lib"),
            File(usrDir, "local/lib"),
            File(homeDir, "py_user/lib"),
            File(homeDir, ".local/lib")
        )
        try {
            libRoots.forEach { libRoot ->
                libRoot.listFiles()?.filter { it.isDirectory && it.name.startsWith("python3.") }?.forEach { pyLib ->
                    listOf(File(pyLib, "site-packages"), File(pyLib, "dist-packages"))
                        .filter { it.isDirectory }
                        .forEach { sp ->
                            sp.listFiles()?.filter { it.isDirectory }?.forEach { entry ->
                                val ename = entry.name
                                if (ename.startsWith("~")) return@forEach
                                var parsedName: String? = null
                                if (ename.endsWith(".dist-info")) {
                                    val meta = File(entry, "METADATA")
                                    if (meta.isFile) {
                                        try {
                                            meta.bufferedReader(Charsets.UTF_8).use { reader ->
                                                for (i in 0 until 25) {
                                                    val line = reader.readLine() ?: break
                                                    if (line.startsWith("Name:", ignoreCase = true)) {
                                                        parsedName = line.substringAfter(":").trim()
                                                        break
                                                    }
                                                }
                                            }
                                        } catch (_: Exception) {
                                        }
                                    }
                                    if (parsedName.isNullOrBlank()) {
                                        val base = ename.removeSuffix(".dist-info")
                                        parsedName = base.replace(Regex("-[0-9].*$"), "")
                                    }
                                } else if (ename.endsWith(".egg-info")) {
                                    val pkgInfo = File(entry, "PKG-INFO")
                                    if (pkgInfo.isFile) {
                                        try {
                                            pkgInfo.bufferedReader(Charsets.UTF_8).use { reader ->
                                                for (i in 0 until 25) {
                                                    val line = reader.readLine() ?: break
                                                    if (line.startsWith("Name:", ignoreCase = true)) {
                                                        parsedName = line.substringAfter(":").trim()
                                                        break
                                                    }
                                                }
                                            }
                                        } catch (_: Exception) {
                                        }
                                    }
                                    if (parsedName.isNullOrBlank()) {
                                        val base = ename.removeSuffix(".egg-info")
                                        parsedName = base.replace(Regex("-[0-9].*$"), "")
                                    }
                                }
                                if (!parsedName.isNullOrBlank()) {
                                    pipNames.add(normalizePipPkgName(parsedName!!))
                                }
                            }
                        }
                }
            }
        } catch (_: Exception) {
        }

        // Always cross-check filesystem metadata with Python's own distribution
        // database. One visible package must never suppress PYTHONUSERBASE discovery.
        val binDir = File(usrDir, "bin")
        val pyExe = listOf(File(binDir, "python3"), File(binDir, "python")).firstOrNull { it.exists() }
            ?: binDir.listFiles()?.firstOrNull {
                it.name.startsWith("python3.") && !it.name.endsWith("-config") && it.isFile
            }
        if (pyExe != null) {
            var proc: Process? = null
            var inventoryFile: File? = null
            try {
                pyExe.setExecutable(true, false)
                val homeTmp = File(homeDir, "tmp").apply { mkdirs() }
                val outputFile = File.createTempFile("pip-inventory-", ".json", homeTmp)
                inventoryFile = outputFile
                val pb = ProcessBuilder(
                    pyExe.absolutePath,
                    "-c",
                    "import importlib.metadata, json; print('DROIDPY_PIP_INVENTORY:' + json.dumps(sorted({d.metadata.get('Name','') for d in importlib.metadata.distributions() if d.metadata.get('Name')})))"
                )
                pb.directory(workspaceDir)
                pb.redirectErrorStream(true)
                pb.redirectOutput(outputFile)
                pb.environment().putAll(buildEnv())
                proc = pb.start()
                val finished = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    proc.waitFor(8, java.util.concurrent.TimeUnit.SECONDS)
                } else {
                    proc.waitFor() == 0
                }
                if (!finished) {
                    proc.destroyForcibly()
                } else if (proc.exitValue() == 0 && outputFile.isFile &&
                    outputFile.length() in 1L..(1024L * 1024L)) {
                    val txt = outputFile.readText(Charsets.UTF_8)
                    val marker = "DROIDPY_PIP_INVENTORY:"
                    val idx = txt.indexOf(marker)
                    if (idx >= 0) {
                        val jsonStart = idx + marker.length
                        val jsonEnd = txt.indexOf('\n', jsonStart).let { if (it < 0) txt.length else it }
                        val arr = JSONArray(txt.substring(jsonStart, jsonEnd).trim())
                        for (i in 0 until arr.length()) {
                            val raw = arr.optString(i, "").trim()
                            if (raw.isNotEmpty()) pipNames.add(normalizePipPkgName(raw))
                        }
                        metadataComplete = true
                    }
                }
            } catch (_: Exception) {
            } finally {
                try {
                    proc?.destroyForcibly()
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        proc?.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)
                    }
                } catch (_: Exception) {}
                try { proc?.inputStream?.close() } catch (_: Exception) {}
                try { proc?.errorStream?.close() } catch (_: Exception) {}
                try { proc?.outputStream?.close() } catch (_: Exception) {}
                try { inventoryFile?.delete() } catch (_: Exception) {}
            }
        }
        return PipInventory(pipNames.sorted(), metadataComplete)
    }

    /**
     * Collects the selected official runtime's complete pip view, including only shared
     * distributions registered to that exact runtime identity. This keeps post-script
     * reconciliation provider-aware instead of treating the Termux prefix as authoritative.
     */
    private fun collectInstalledOfficialPipInventory(): PipInventory {
        val runtime = PythonRuntimeLaunchResolver(appContext.filesDir, usrDir)
            .resolveOfficialRuntime()
            ?: return PipInventory(emptyList(), false)
        return runCatching {
            val session = officialPythonSessionFor(runtime)
            val layout = PythonPackageStoreLayout(appContext.filesDir)
            val identity = officialPythonPackageIdentityFor(runtime)
            val directories = layout.directoriesFor(identity)
            val sharedImportPaths = layout.importPathsFor(identity).drop(1)
            val packages = OfficialPythonPackageManager(
                session = session,
                workingDirectory = workspaceDir,
                targetDirectory = directories.runtimeSitePackages,
                additionalModuleSearchPaths = sharedImportPaths
            ).listInstalled()
            PipInventory(
                packages.map { normalizePipPkgName(it.name) }.distinct().sorted(),
                complete = true
            )
        }.onFailure { error ->
            appendNativeLog(
                "Package",
                "Official Python package inventory failed type=${error.javaClass.simpleName}: ${error.message}"
            )
        }.getOrDefault(PipInventory(emptyList(), false))
    }

    private fun collectInstalledPipNames(): List<String> = collectInstalledPipInventory().names

    private fun calcDirSize(target: File): Long {
        if (!target.exists()) return 0L
        if (target.isFile) return target.length()
        if (java.nio.file.Files.isSymbolicLink(target.toPath())) return 0L
        var total = 0L
        target.listFiles()?.forEach { child ->
            total += calcDirSize(child)
        }
        return total
    }

    private fun collectAppStorageUsage(): JSONObject {
        val homeDir = workspaceDir.parentFile!!
        val usrBytes = calcDirSize(usrDir)
        var tmpBytes = calcDirSize(File(appContext.filesDir, "usr_tmp")) +
            calcDirSize(File(usrDir, "tmp_pkg_stage"))
        File(homeDir, "tmp").listFiles()?.forEach { f ->
            if (f.name.startsWith("pip-") || f.name.startsWith("pip_build_") || f.name == "pip-cache") {
                tmpBytes += calcDirSize(f)
            }
        }
        val cacheNames = listOf(
            "pip", "uv", "poetry", "pip-tools", "wheels", "pip-wheel-cache",
            "matplotlib", "numba", "pytest", "mypy", "ruff",
            "ccache", "meson", "ninja", "cmake", "clangd"
        )
        val homeCache = File(homeDir, ".cache")
        val pythonCacheBytes = cacheNames.sumOf { calcDirSize(File(homeCache, it)) }
        val aptArchiveBytes = calcDirSize(File(usrDir, "var/cache/apt/archives"))
        val pipPrefixCacheBytes = calcDirSize(File(usrDir, "var/cache/pip"))
        val aptListsDir = File(usrDir, "var/lib/apt/lists")
        val aptListsBytes = aptListsDir.listFiles()?.filter { it.name != "lock" }?.sumOf { calcDirSize(it) } ?: 0L
        val usrTempBytes = File(usrDir, "tmp").listFiles()
            ?.filter { it.name != "cacert.pem" && it.name != "droidpy-cacert.pem" }
            ?.sumOf { calcDirSize(it) } ?: 0L
        val appCacheBytes = calcDirSize(appContext.cacheDir) +
            (appContext.externalCacheDir?.let { calcDirSize(it) } ?: 0L)
        val cacheBytes = calcDirSize(homeCache) + aptArchiveBytes + pipPrefixCacheBytes + appCacheBytes
        val workspaceBytes = calcDirSize(workspaceDir)
        val logBytes = if (nativeLogFile.isFile) nativeLogFile.length() else 0L
        val updatesDir = File(appContext.filesDir, "updates")
        val updateApks = updatesDir.listFiles()?.filter { it.isFile && it.extension.equals("apk", true) }
            ?.sortedByDescending { it.lastModified() } ?: emptyList()
        val apkUpdatesBytes = updateApks.drop(1).sumOf { it.length() }
        val reclaimableBytes = tmpBytes + usrTempBytes + pythonCacheBytes + aptArchiveBytes + pipPrefixCacheBytes + aptListsBytes + appCacheBytes + apkUpdatesBytes
        return JSONObject()
            .put("ok", true)
            .put("usrBytes", usrBytes)
            .put("tmpBytes", tmpBytes)
            .put("pythonCacheBytes", pythonCacheBytes)
            .put("aptCacheBytes", aptArchiveBytes)
            .put("pipPrefixCacheBytes", pipPrefixCacheBytes)
            .put("aptListsBytes", aptListsBytes)
            .put("usrTempBytes", usrTempBytes)
            .put("appCacheBytes", appCacheBytes)
            .put("cacheBytes", cacheBytes)
            .put("workspaceBytes", workspaceBytes)
            .put("logBytes", logBytes)
            .put("apkUpdatesBytes", apkUpdatesBytes)
            .put("reclaimableBytes", reclaimableBytes)
    }

    private fun pruneStaleCacheAndTemp(
        manualSafeCleanup: Boolean = false,
        cleanupCategory: String = "app"
    ): Long {
        val startedAt = android.os.SystemClock.elapsedRealtime()
        val homeDir = workspaceDir.parentFile!!
        val homeTmp = File(homeDir, "tmp")
        val homeCache = File(homeDir, ".cache")
        var freedBytes = 0L
        var removedEntries = 0

        fun removeTree(target: File) {
            try {
                val isSymlink = java.nio.file.Files.isSymbolicLink(target.toPath())
                if (!target.exists() && !isSymlink) return
                val bytes = if (isSymlink) 0L else calcDirSize(target)
                val removed = if (isSymlink) {
                    java.nio.file.Files.deleteIfExists(target.toPath())
                } else {
                    target.deleteRecursively()
                }
                if (removed) {
                    freedBytes += bytes
                    removedEntries++
                }
            } catch (_: Exception) { }
        }

        // Automatic cleanup only removes completed pip-owned temporary work directories.
        // Unknown usr/tmp and package extraction staging are never swept generically.
        homeTmp.listFiles()?.forEach { f ->
            if (f.name.startsWith("pip-") || f.name.startsWith("pip_build_") || f.name == "pip-cache") {
                removeTree(f)
            }
        }

        if (manualSafeCleanup) {
            when (cleanupCategory) {
                "app" -> {
                    removeTree(appContext.cacheDir)
                    appContext.externalCacheDir?.let { removeTree(it) }
                    val updatesDir = File(appContext.filesDir, "updates")
                    val updateApks = updatesDir.listFiles()?.filter { it.isFile && it.extension.equals("apk", true) }
                        ?.sortedByDescending { it.lastModified() } ?: emptyList()
                    updateApks.drop(1).forEach { removeTree(it) }
                }
                "pip" -> {
                    removeTree(File(usrDir, "var/cache/pip"))
                    listOf("pip", "uv", "poetry", "pip-tools", "wheels", "pip-wheel-cache")
                        .forEach { removeTree(File(homeCache, it)) }
                }
                "build" -> {
                    listOf("ccache", "meson", "ninja", "cmake", "clangd")
                        .forEach { removeTree(File(homeCache, it)) }
                }
                "apt-archives" -> {
                    File(usrDir, "var/cache/apt/archives").listFiles()?.forEach { f ->
                        if ((f.isFile && f.extension.equals("deb", true)) ||
                            (f.isDirectory && f.name == "partial")) removeTree(f)
                    }
                }
                "apt-indexes" -> {
                    File(usrDir, "var/lib/apt/lists").listFiles()?.forEach { f ->
                        if (f.isDirectory && f.name == "partial") removeTree(f)
                        else if (f.name != "lock") removeTree(f)
                    }
                }
            }
        }

        appendNativeLog(
            "PackagePerf",
            "cachePruneMs=${android.os.SystemClock.elapsedRealtime() - startedAt} freedBytes=$freedBytes removedEntries=$removedEntries mode=${if (manualSafeCleanup) "manual-$cleanupCategory" else "automatic"}"
        )
        return freedBytes
    }

    private fun collectInstalledPkgInventory(): PkgInventory {
        val pkgSet = mutableSetOf<String>()
        val statusFile = File(usrDir, "var/lib/dpkg/status")
        if (!statusFile.isFile || !statusFile.canRead()) return PkgInventory(emptyList(), false)
        return try {
            // A Package record alone is not proof that dpkg considers it installed.
            // Old/partial status databases can also contain "deinstall ok config-files"
            // and other non-installed states; counting those makes restore skip them.
            val statusText = statusFile.readText(Charsets.UTF_8)
            var parsedStanzas = 0
            var malformedStanzas = 0
            statusText.split(Regex("\n\\s*\n")).forEach { stanza ->
                if (stanza.isBlank()) return@forEach
                var packageName: String? = null
                var packageStatus: String? = null
                stanza.lineSequence().forEach { line ->
                    if (line.startsWith("Package:")) {
                        packageName = line.substringAfter("Package:").trim()
                    } else if (line.startsWith("Status:")) {
                        packageStatus = line.substringAfter("Status:").trim()
                    }
                }
                if (!packageName.isNullOrBlank() && !packageStatus.isNullOrBlank()) {
                    parsedStanzas++
                    if (packageStatus == "install ok installed") pkgSet.add(packageName!!)
                } else {
                    malformedStanzas++
                }
            }
            // A partial status file must never be treated as a complete inventory:
            // doing so would make restore skip packages whose stanzas were truncated.
            PkgInventory(pkgSet.sorted(), parsedStanzas > 0 && malformedStanzas == 0)
        } catch (_: Exception) {
            PkgInventory(pkgSet.sorted(), false)
        }
    }

    private fun collectInstalledPkgNames(): List<String> = collectInstalledPkgInventory().names

    private val corePipSet = setOf("pip", "setuptools", "wheel", "ensurepip", "distlib", "packaging")
    private val defaultUserPkgCandidates = setOf("python", "python-pip", "python-lxml", "libxml2", "libxslt", "clang", "ffmpeg", "git", "nodejs", "openssh")

    private fun writeAtomicTextFile(target: File, text: String): Boolean {
        val parent = target.parentFile ?: return false
        if (!parent.isDirectory && !parent.mkdirs()) return false
        val temp = try {
            File.createTempFile("droidpy-manifest-", ".tmp", parent)
        } catch (_: Exception) {
            return false
        }
        return try {
            temp.outputStream().use { output ->
                output.write(text.toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            temp.setReadable(true, false)
            temp.setWritable(true, false)
            // The temporary file is created beside the target, so rename stays
            // on the same filesystem and atomically replaces the old snapshot.
            android.system.Os.rename(temp.absolutePath, target.absolutePath)
            true
        } catch (_: Exception) {
            false
        } finally {
            try { temp.delete() } catch (_: Exception) {}
        }
    }

    private fun savePackageBackupSnapshot(
        pipInventory: PipInventory = collectInstalledPipInventory(),
        pkgInventory: PkgInventory = collectInstalledPkgInventory(),
        forceShrink: Boolean = false
    ): Boolean {
        try {
            val pipNames = pipInventory.names
            val pkgNames = pkgInventory.names
            val canShrink = forceShrink && pipInventory.complete && pkgInventory.complete
            val currentUserPip = pipNames.filter { it !in corePipSet }
            val currentUserPkg = pkgNames.filter { it in defaultUserPkgCandidates }
            val existing = readBackupManifest()
            val prevPipList = mutableListOf<String>()
            val prevArrP = existing?.optJSONArray("pipPackages")
            if (prevArrP != null) {
                for (i in 0 until prevArrP.length()) {
                    val v = prevArrP.optString(i, "").trim()
                    if (v.isNotEmpty()) prevPipList.add(v)
                }
            }
            val prevPkgList = mutableListOf<String>()
            val prevArrK = existing?.optJSONArray("pkgPackages")
            if (prevArrK != null) {
                for (i in 0 until prevArrK.length()) {
                    val v = prevArrK.optString(i, "").trim()
                    if (v.isNotEmpty()) prevPkgList.add(v)
                }
            }
            // Automatic snapshots merge package sets so an empty/baseline pip inventory
            // cannot erase a previously saved pip list; manual snapshots may shrink both lists.
            val mergedPip = if (canShrink) currentUserPip else (prevPipList + currentUserPip).distinct().sorted()
            val mergedPkg = if (canShrink) currentUserPkg else (prevPkgList + currentUserPkg).distinct().sorted()
            val manifest = JSONObject()
                .put("updatedAt", System.currentTimeMillis())
                .put("pipPackages", JSONArray(mergedPip))
                .put("pkgPackages", JSONArray(mergedPkg))
            val text = manifest.toString()
            val localSaved = writeAtomicTextFile(manifestFile, text)
            // Only this shared-storage copy survives Android's "Clear storage" action.
            // A private filesDir copy is useful for ordinary app restarts, but is not a durable backup.
            val backupFile = File(Environment.getExternalStorageDirectory(), "DroidPy/.droidpy_backup/packages_manifest.json")
            val externalSaved = hasStorageAccess() && writeAtomicTextFile(backupFile, text) &&
                backupFile.isFile && backupFile.length() > 2L
            if (!externalSaved) {
                appendNativeLog(
                    "Package",
                    if (!hasStorageAccess()) "Durable package backup skipped: all-files storage permission is not granted"
                    else "Durable package backup write failed; private snapshot may exist but is not counted as a backup"
                )
            } else if (!localSaved) {
                appendNativeLog("Package", "Durable package backup saved; private snapshot could not be updated")
            }
            return externalSaved
        } catch (e: Exception) {
            try {
                appendNativeLog("Package", "Package backup manifest update failed: ${e.javaClass.simpleName}")
            } catch (_: Exception) {
            }
            return false
        }
    }

    private fun readBackupManifest(): JSONObject? {
        val candidates = mutableListOf(manifestFile)
        if (hasStorageAccess()) {
            candidates.add(File(Environment.getExternalStorageDirectory(), "DroidPy/.droidpy_backup/packages_manifest.json"))
        }
        var best: JSONObject? = null
        var bestUpdatedAt = Long.MIN_VALUE
        var bestScore = -1
        for (f in candidates) {
            try {
                if (f.isFile && f.length() > 2L) {
                    val obj = JSONObject(f.readText(Charsets.UTF_8))
                    val updatedAt = obj.optLong("updatedAt", 0L)
                    val score = (obj.optJSONArray("pipPackages")?.length() ?: 0) + (obj.optJSONArray("pkgPackages")?.length() ?: 0)
                    // Prefer the newest successful snapshot; package count is only a tie-breaker.
                    if (updatedAt > bestUpdatedAt || (updatedAt == bestUpdatedAt && score > bestScore)) {
                        best = obj
                        bestUpdatedAt = updatedAt
                        bestScore = score
                    }
                }
            } catch (_: Exception) {
            }
        }
        return best
    }

    private fun constantTimeTokenEquals(supplied: String?, expected: String?): Boolean {
        if (supplied == null || expected == null) return false
        return java.security.MessageDigest.isEqual(
            supplied.toByteArray(Charsets.UTF_8),
            expected.toByteArray(Charsets.UTF_8)
        )
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.use { sock ->
            sock.soTimeout = 15000
            val bis = BufferedInputStream(sock.getInputStream())
            val headerBuf = ByteArrayOutputStream()
            var p3 = 0
            var p2 = 0
            var p1 = 0
            while (true) {
                val b = bis.read()
                if (b == -1) return
                headerBuf.write(b)
                if (p3 == 13 && p2 == 10 && p1 == 13 && b == 10) break
                p3 = p2
                p2 = p1
                p1 = b
                if (headerBuf.size() > 16 * 1024) {
                    try {
                        sock.getOutputStream().write(
                            "HTTP/1.1 431 Request Header Fields Too Large\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII)
                        )
                    } catch (_: Exception) {
                    }
                    return
                }
            }
            val headerLines = headerBuf.toString("ISO-8859-1").split("\r\n")
            val requestLine = headerLines.firstOrNull()?.trim() ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val rawTarget = parts[1]
            val path = rawTarget.substringBefore("?")
            val queryStr = rawTarget.substringAfter("?", "")

            val headers = mutableMapOf<String, String>()
            var duplicateContentLength = false
            for (hLine in headerLines.drop(1)) {
                if (hLine.isEmpty()) continue
                val idx = hLine.indexOf(':')
                if (idx > 0) {
                    val key = hLine.substring(0, idx).trim().lowercase()
                    if (key == "content-length" && headers.containsKey(key)) {
                        duplicateContentLength = true
                    }
                    headers[key] = hLine.substring(idx + 1).trim()
                }
            }

            val out = sock.getOutputStream()
            if (duplicateContentLength || headers.containsKey("transfer-encoding")) {
                writeJson(out, 400, JSONObject().put("error", "Ambiguous or unsupported request framing"))
                return
            }
            val requestHost = headers["host"]?.lowercase()
            if (bridgeEndpoint?.acceptsHostHeader(requestHost) != true) {
                writeJson(out, 403, JSONObject().put("error", "Untrusted Host"))
                return
            }
            val requestOrigin = headers["origin"]
            if (requestOrigin != null && bridgeEndpoint?.acceptsOrigin(requestOrigin) != true) {
                writeJson(out, 403, JSONObject().put("error", "Untrusted Origin"))
                return
            }
            if (method == "OPTIONS") {
                val allowPrivateNetwork = headers["access-control-request-private-network"].equals("true", ignoreCase = true)
                writeHeaders(out, 204, "text/plain", 0, allowPrivateNetwork)
                return
            }

            val apiRoutes = setOf(
                "/health",
                "/logs",
                "/logs/clear",
                "/stdin",
                "/stop",
                "/pause",
                "/resume",
                "/shell",
                "/run-stream",
                "/crawler/intervention",
                "/crawler/intervention/respond",
                "/crawler/session/load",
                "/crawler/session/revision",
                "/crawler/session/cookies",
                "/crawler/diagnostic",
                "/network/egress/config",
                "/initialize-python",
                "/install-stream",
                "/official-pip-stream",
                "/termux-pip-stream",
                "/shell-stream",
                "/environment-check",
                "/files",
                "/probe-url",
                "/droid-action",
                "/backup/status",
                "/backup/save",
                "/backup/restore",
                "/storage/app-usage",
                "/storage/cleanup",
                "/maintenance/cleanup-processes",
                "/sdcard/status",
                "/sdcard/list",
                "/sdcard/read",
                "/sdcard/write",
                "/sdcard/mkdir",
                "/sdcard/delete"
            )
            if (method == "GET" && path !in apiRoutes && !path.startsWith("/sdcard/") && serveBundledWebAsset(out, path)) {
                return
            }

            val suppliedToken = headers["x-droidpy-token"]
            val crawlerMonitorAuthorized = path in setOf("/crawler/intervention", "/crawler/diagnostic", "/crawler/session/load", "/crawler/session/revision", "/crawler/session/cookies", "/network/egress/config") &&
                suppliedToken != null && constantTimeTokenEquals(suppliedToken, activeCrawlerInterventionToken)
            if (!constantTimeTokenEquals(suppliedToken, token) && !crawlerMonitorAuthorized) {
                writeJson(out, 401, JSONObject().put("error", "Invalid token"))
                return
            }

            val rawLength = headers["content-length"] ?: "0"
            if (!rawLength.matches(Regex("[0-9]{1,10}"))) {
                writeJson(out, 400, JSONObject().put("error", "Invalid Content-Length"))
                return
            }
            val len = rawLength.toIntOrNull()
            if (len == null || len > 8 * 1024 * 1024) {
                writeJson(out, 413, JSONObject().put("error", "Request body exceeds the 8 MiB limit"))
                return
            }
            val bodyBytes = ByteArray(len)
            var readTotal = 0
            while (readTotal < len) {
                val r = bis.read(bodyBytes, readTotal, len - readTotal)
                if (r < 0) break
                readTotal += r
            }
            if (readTotal != len) {
                writeJson(out, 400, JSONObject().put("error", "Incomplete request body"))
                return
            }
            val bodyStr = if (readTotal > 0) String(bodyBytes, 0, readTotal, Charsets.UTF_8).trim() else ""
            val bodyJson = try {
                if (bodyStr.isBlank()) JSONObject() else JSONObject(bodyStr)
            } catch (_: Exception) {
                writeJson(out, 400, JSONObject().put("error", "Invalid JSON body"))
                return
            }

            when {
                method == "POST" && path == "/network/egress/config" -> {
                    // This token-protected loopback endpoint is the only bridge path that
                    // may return decrypted proxy credentials. Never log or persist its response.
                    val selectedId = org.droidpy.next.network.EgressProfileStore.selectedId(appContext)
                    if (selectedId == null) {
                        writeJson(out, 200, JSONObject()
                            .put("ok", true)
                            .put("active", false)
                            .put("type", "SYSTEM_ROUTE"))
                    } else {
                        val profile = org.droidpy.next.network.EgressProfileStore.list(appContext)
                            .firstOrNull { it.id == selectedId }
                        if (profile == null || !profile.enabled) {
                            writeJson(out, 409, JSONObject()
                                .put("ok", false)
                                .put("error", "Selected egress profile is unavailable"))
                        } else {
                            val config = JSONObject()
                                .put("ok", true)
                                .put("active", true)
                                .put("profileId", profile.id)
                                .put("displayName", profile.displayName)
                                .put("type", profile.type.name)
                                .put("failurePolicy", profile.failurePolicy.name)
                            profile.requiredEntry?.let { config.put("requiredEntry", it.name) }

                            if (profile.type == org.droidpy.next.network.EgressType.SYSTEM_ROUTE) {
                                writeJson(out, 200, config)
                            } else {
                                config.put("host", profile.host)
                                    .put("port", profile.port)
                                val credentialRef = profile.credentialRef?.takeIf { it.isNotBlank() }
                                if (credentialRef != null) {
                                    val credentials = org.droidpy.next.network.EgressCredentialStore
                                        .load(appContext, credentialRef)
                                    if (credentials == null) {
                                        writeJson(out, 409, JSONObject()
                                            .put("ok", false)
                                            .put("error", "Selected proxy credentials are unavailable"))
                                    } else {
                                        config.put("credentials", JSONObject()
                                            .put("username", credentials.username)
                                            .put("password", credentials.password))
                                        writeJson(out, 200, config)
                                    }
                                } else {
                                    writeJson(out, 200, config)
                                }
                            }
                        }
                    }
                }

                method == "POST" && path == "/crawler/session/revision" -> {
                    val host = bodyJson.optString("host", "").trim().lowercase()
                    if (host.isBlank() || !host.matches(Regex("[a-z0-9.-]{1,253}"))) {
                        writeJson(out, 400, JSONObject().put("ok", false).put("error", "Invalid host"))
                    } else {
                        writeJson(out, 200, JSONObject().put("host", host)
                            .put("revision", CrawlerSessionStore.revision(appContext, host)))
                    }
                }

                method == "POST" && path == "/crawler/session/cookies" -> {
                    val requestUrl = bodyJson.optString("url", "")
                    val parsedUrl = runCatching { URI(requestUrl) }.getOrNull()
                    val scheme = parsedUrl?.scheme?.lowercase().orEmpty()
                    val host = parsedUrl?.host?.lowercase().orEmpty()
                    val validUrl = requestUrl.length <= 8192 &&
                        scheme in setOf("http", "https") &&
                        parsedUrl?.rawUserInfo.isNullOrBlank() &&
                        host.matches(Regex("[a-z0-9.-]{1,253}"))
                    if (!validUrl) {
                        writeJson(out, 400, JSONObject().put("ok", false).put("error", "Invalid crawler request URL"))
                    } else {
                        // A saved encrypted Session is the permission gate. Deleting it
                        // disables Python reuse even if WebView's cookie database remains.
                        val savedSession = runCatching { CrawlerSessionStore.load(appContext, host) }.getOrNull()
                        if (savedSession == null) {
                            writeJson(out, 200, JSONObject()
                                .put("host", host)
                                .put("sessionAvailable", false)
                                .put("cookie_header", ""))
                        } else {
                            val cookieValue = AtomicReference<String?>(null)
                            val cookieLatch = CountDownLatch(1)
                            val readCookies = Runnable {
                                try {
                                    cookieValue.set(CookieManager.getInstance().getCookie(requestUrl))
                                } catch (_: Exception) {
                                } finally {
                                    cookieLatch.countDown()
                                }
                            }
                            val cookieReadCompleted = try {
                                if (Looper.myLooper() == Looper.getMainLooper()) {
                                    readCookies.run()
                                    true
                                } else {
                                    Handler(Looper.getMainLooper()).post(readCookies) &&
                                        cookieLatch.await(3, TimeUnit.SECONDS)
                                }
                            } catch (error: InterruptedException) {
                                Thread.currentThread().interrupt()
                                false
                            }
                            val cookieHeader = if (cookieReadCompleted) cookieValue.get().orEmpty() else ""
                            val cookieCount = cookieHeader.split(";").count { it.contains("=") }
                            appendNativeLog("CrawlerDiag", "stage=browser_cookie_lookup host=$host cookieCount=$cookieCount")
                            writeJson(out, 200, JSONObject()
                                .put("host", host)
                                .put("sessionAvailable", true)
                                .put("cookie_header", cookieHeader))
                        }
                    }
                }

                method == "POST" && path == "/crawler/session/load" -> {
                    val host = bodyJson.optString("host", "").trim().lowercase()
                    if (host.isBlank() || !host.matches(Regex("[a-z0-9.-]{1,253}"))) {
                        writeJson(out, 400, JSONObject().put("ok", false).put("error", "Invalid host"))
                    } else {
                        val session = runCatching { CrawlerSessionStore.load(appContext, host) }
                            .onFailure { appendNativeLog("Crawler", "Encrypted Session restore failed type=${it.javaClass.simpleName}") }
                            .getOrNull()
                        writeJson(out, 200, JSONObject().put("session", session)
                            .put("revision", CrawlerSessionStore.revision(appContext, host)))
                    }
                }

                method == "POST" && path == "/crawler/diagnostic" -> {
                    val stage = bodyJson.optString("stage", "").take(48)
                        .takeIf { it.matches(Regex("[A-Za-z0-9_]+")) }
                    if (stage.isNullOrBlank()) {
                        writeJson(out, 400, JSONObject().put("ok", false).put("error", "Invalid diagnostic stage"))
                    } else {
                        val host = bodyJson.optString("host", "").replace(Regex("[^A-Za-z0-9.:-]"), "").take(253)
                        val methodName = bodyJson.optString("method", "").replace(Regex("[^A-Za-z]"), "").take(12)
                        val adapter = bodyJson.optString("adapter", "").replace(Regex("[^A-Za-z0-9_,.-]"), "").take(32)
                        val reason = bodyJson.optString("reason", "").replace(Regex("[^A-Za-z0-9 _()/-]"), "").take(100)
                        val details = buildList {
                            if (host.isNotBlank()) add("host=" + host)
                            if (methodName.isNotBlank()) add("method=" + methodName)
                            if (adapter.isNotBlank()) add("adapter=" + adapter)
                            if (bodyJson.has("status")) add("status=" + bodyJson.optInt("status", 0).coerceIn(0, 599))
                            if (bodyJson.has("retry_status")) add("retryStatus=" + bodyJson.optInt("retry_status", 0).coerceIn(0, 599))
                            if (bodyJson.has("elapsed_ms")) add("elapsedMs=" + bodyJson.optInt("elapsed_ms", 0).coerceAtLeast(0))
                            if (bodyJson.has("cookie_count")) add("cookieCount=" + bodyJson.optInt("cookie_count", 0).coerceAtLeast(0))
                            if (bodyJson.has("local_storage_count")) add("localStorageCount=" + bodyJson.optInt("local_storage_count", 0).coerceAtLeast(0))
                            if (bodyJson.has("session_storage_count")) add("sessionStorageCount=" + bodyJson.optInt("session_storage_count", 0).coerceAtLeast(0))
                            if (bodyJson.has("approved")) add("approved=" + bodyJson.optBoolean("approved", false))
                            if (reason.isNotBlank()) add("reason=" + reason)
                        }
                        appendNativeLog("CrawlerDiag", "stage=" + stage + " " + details.joinToString(" "))
                        writeJson(out, 200, JSONObject().put("ok", true))
                    }
                }

                method == "POST" && path == "/crawler/intervention" -> {
                    val requestId = UUID.randomUUID().toString()
                    val safeHost = bodyJson.optString("host", "").trim().lowercase()
                        .replace(Regex("[^A-Za-z0-9.-]"), "").take(253)
                    val pending = PendingCrawlerIntervention(
                        requestId, safeHost, CrawlerSessionStore.revision(appContext, safeHost)
                    )
                    val sink = activeCrawlerEventSink
                    if (sink == null) {
                        writeJson(out, 409, JSONObject().put("approved", false).put("reason", "no_active_run"))
                    } else {
                        pendingCrawlerInterventions[requestId] = pending
                        val event = JSONObject()
                            .put("type", "browser_request")
                            .put("requestId", requestId)
                            .put("url", bodyJson.optString("url", ""))
                            .put("reason", bodyJson.optString("reason", "需要人工登入或驗證"))
                            .put("status", bodyJson.optInt("status", 0))
                            .put("host", safeHost)
                        appendNativeLog("Crawler", "Browser intervention requested host=$safeHost status=${bodyJson.optInt("status", 0)}")
                        val delivered = runCatching { sink(event) }.getOrDefault(false)
                        if (!delivered) {
                            pendingCrawlerInterventions.remove(requestId)
                            writeJson(out, 409, JSONObject().put("approved", false).put("reason", "ui_unavailable"))
                        } else {
                            val completed = try { pending.latch.await(10, TimeUnit.MINUTES) }
                                catch (_: InterruptedException) { Thread.currentThread().interrupt(); false }
                            val result = pending.response ?: JSONObject()
                                .put("approved", false)
                                .put("reason", if (completed) "cancelled" else "timeout")
                            pendingCrawlerInterventions.remove(requestId)
                            writeJson(out, 200, result)
                        }
                    }
                }

                method == "POST" && path == "/crawler/intervention/respond" -> {
                    val requestId = bodyJson.optString("requestId", "")
                    val pending = pendingCrawlerInterventions[requestId]
                    if (pending == null) {
                        writeJson(out, 404, JSONObject().put("ok", false).put("error", "Intervention request not found"))
                    } else {
                        val approved = bodyJson.optBoolean("approved", false)
                        val result = JSONObject().put("approved", approved)
                        if (approved) {
                            val session = bodyJson.optJSONObject("session")
                            if (session == null) {
                                writeJson(out, 400, JSONObject().put("ok", false).put("error", "Missing browser session"))
                                return
                            }
                            val submittedHost = runCatching {
                                android.net.Uri.parse(session.optString("url", "")).host?.lowercase().orEmpty()
                            }.getOrDefault("")
                            if (submittedHost != pending.host) {
                                result.put("approved", false).put("reason", "session_host_mismatch")
                            } else {
                                val saveResult = runCatching {
                                    CrawlerSessionStore.saveIfRevision(appContext, session, pending.host, pending.sessionRevision)
                                }
                                val persistedHost = saveResult.getOrNull()
                                when {
                                    saveResult.isFailure -> {
                                        appendNativeLog("Crawler", "Encrypted Session persistence failed type=${saveResult.exceptionOrNull()?.javaClass?.simpleName}")
                                        result.put("approved", false).put("reason", "session_save_failed")
                                    }
                                    persistedHost == null -> {
                                        result.put("approved", false).put("reason", "session_cleared")
                                        appendNativeLog("Crawler", "Rejected stale browser Session handoff host=${pending.host}")
                                    }
                                    else -> {
                                        appendNativeLog("Crawler", "Encrypted Session persisted host=$persistedHost")
                                        result.put("session", session)
                                        result.put("revision", CrawlerSessionStore.revision(appContext, persistedHost))
                                    }
                                }
                            }
                        } else {
                            result.put("reason", bodyJson.optString("reason", "user_cancelled"))
                        }
                        pending.response = result
                        pending.latch.countDown()
                        appendNativeLog("Crawler", if (approved) "Browser session returned to active crawler" else "Browser intervention cancelled")
                        writeJson(out, 200, JSONObject().put("ok", true))
                    }
                }

                method == "GET" && path == "/health" -> {
                    // A runnable binary alone is not proof that DroidPy's Python
                    // environment has been initialized. Require both a registered,
                    // fully-installed Termux package and a successful interpreter probe.
                    // The embedded Termux prefix and workspace live in app-private storage.
                    // Android 11+ all-files access is NOT required to execute Python there.
                    // Keep external-storage permission as a separate capability; never let
                    // its absence make an otherwise healthy private Python runtime unusable.
                    val storageAccessGranted = hasStorageAccess()
                    val selectedOfficialRuntime = PythonRuntimeLaunchResolver(appContext.filesDir, usrDir)
                        .resolveOfficialRuntime()
                    val legacyPythonVersion = if (selectedOfficialRuntime == null) {
                        val pythonInitialized = isPythonEnvironmentInitialized()
                        val pythonPackageInstalled = pythonInitialized && isPythonPackageInstalled()
                        if (pythonPackageInstalled) probePythonRuntimeInfo()?.version else null
                    } else null
                    val pythonVersion = selectedOfficialRuntime?.version?.toString() ?: legacyPythonVersion
                    if (pythonVersion != null && lastLoggedPythonVersion != pythonVersion) {
                        lastLoggedPythonVersion = pythonVersion
                        appendNativeLog(
                            "Python",
                            "Selected Python provider=" + (if (selectedOfficialRuntime != null) "official-jni" else "termux") +
                                " version=$pythonVersion"
                        )
                    }
                    val hasPython = selectedOfficialRuntime != null || legacyPythonVersion != null

                    // Keep the durable legacy backup inventory isolated from official JNI
                    // packages, while exposing every package path owned by the selected runtime.
                    val officialPipPackages = selectedOfficialRuntime?.let { runtime ->
                        runCatching {
                            val session = officialPythonSessionFor(runtime)
                            val layout = PythonPackageStoreLayout(appContext.filesDir)
                            val runtimeIdentity = officialPythonPackageIdentityFor(runtime)
                            val directories = layout.directoriesFor(runtimeIdentity)
                            val sharedImportPaths = layout.importPathsFor(runtimeIdentity).drop(1)
                            OfficialPythonPackageManager(
                                session = session,
                                workingDirectory = workspaceDir,
                                targetDirectory = directories.runtimeSitePackages,
                                additionalModuleSearchPaths = sharedImportPaths
                            ).listInstalled().map { "${it.name}==${it.version}" }
                        }.onFailure { error ->
                            appendNativeLog(
                                "PythonPackage",
                                "Official pip inventory unavailable type=${error.javaClass.simpleName}: ${error.message}"
                            )
                        }.getOrNull()
                    }
                    val pipInventory = if (selectedOfficialRuntime != null) {
                        PipInventory(emptyList(), false)
                    } else {
                        collectInstalledPipInventory()
                    }
                    val pipList = officialPipPackages ?: pipInventory.names
                    val pipArr = JSONArray(pipList)
                    val pkgInventory = collectInstalledPkgInventory()
                    val pkgList = pkgInventory.names
                    val pkgArr = JSONArray(pkgList)
                    if (hasPython && pipInventory.complete && pkgInventory.complete) {
                        // Save even when the user has no pip-only packages: native Termux
                        // packages are part of the same durable snapshot.
                        savePackageBackupSnapshot(pipInventory, pkgInventory)
                    }

                    val res = JSONObject()
                        .put("ok", true)
                        .put("streaming", true)
                        .put("embedded", true)
                        .put("hasPython", hasPython)
                        .put("hasStoragePermission", storageAccessGranted)
                        .put("pythonVersion", pythonVersion?.let { "Python $it" } ?: "Python not initialized")
                        .put("pythonProvider", if (selectedOfficialRuntime != null) "official-jni" else "termux")
                        .put("pipOperationsAvailable", selectedOfficialRuntime == null || officialPipPackages != null)
                        .put("arch", System.getProperty("os.arch") ?: "aarch64")
                        .put("hasClang", File(usrDir, "bin/clang").exists())
                        .put("hasFfmpeg", File(usrDir, "bin/ffmpeg").exists())
                        .put("workspaceDir", workspaceDir.absolutePath)
                        .put("installedPipPackages", pipArr)
                        .put("installedPkgPackages", pkgArr)
                    writeJson(out, 200, res)
                }

                method == "POST" && path == "/backup/save" -> {
                    val pipInventory = collectInstalledPipInventory()
                    val pkgInventory = collectInstalledPkgInventory()
                    if (!pipInventory.complete || !pkgInventory.complete) {
                        writeJson(
                            out,
                            503,
                            JSONObject()
                                .put("ok", false)
                                .put("error", "套件清單尚未完整，為避免覆蓋舊備份，本次未更新")
                                .put("pipInventoryComplete", pipInventory.complete)
                                .put("pkgInventoryComplete", pkgInventory.complete)
                        )
                    } else {
                        val durableSaved = savePackageBackupSnapshot(pipInventory, pkgInventory, forceShrink = true)
                        val backupFile = File(Environment.getExternalStorageDirectory(), "DroidPy/.droidpy_backup/packages_manifest.json")
                        val durableVerified = durableSaved && hasStorageAccess() && backupFile.isFile && backupFile.length() > 2L
                        val manifest = readBackupManifest()
                        writeJson(
                            out,
                            if (durableVerified) 200 else 503,
                            JSONObject()
                                .put("ok", durableVerified)
                                .put("hasBackup", manifest != null)
                                .put("durableBackup", durableVerified)
                                .put("hasStoragePermission", hasStorageAccess())
                                .put("error", if (durableVerified) "" else "無法確認共用儲存空間中的備份；為避免清除資料後遺失，這次不回報備份成功")
                                .put("updatedAt", manifest?.optLong("updatedAt", 0L) ?: 0L)
                                .put("pipPackageCount", manifest?.optJSONArray("pipPackages")?.length() ?: 0)
                                .put("pkgPackageCount", manifest?.optJSONArray("pkgPackages")?.length() ?: 0)
                        )
                    }
                }

                method == "GET" && path == "/backup/status" -> {
                    val manifest = readBackupManifest()
                    val pipInventory = collectInstalledPipInventory()
                    val pkgInventory = collectInstalledPkgInventory()
                    val currentPips = pipInventory.names.toSet()
                    val currentPkgs = pkgInventory.names.toSet()
                    val backedPipList = mutableListOf<String>()
                    val backedPkgList = mutableListOf<String>()
                    if (manifest != null) {
                        val arrP = manifest.optJSONArray("pipPackages")
                        if (arrP != null) {
                            for (i in 0 until arrP.length()) {
                                val v = arrP.optString(i, "").trim()
                                if (v.isNotEmpty()) backedPipList.add(v)
                            }
                        }
                        val arrK = manifest.optJSONArray("pkgPackages")
                        if (arrK != null) {
                            for (i in 0 until arrK.length()) {
                                val v = arrK.optString(i, "").trim()
                                if (v.isNotEmpty()) backedPkgList.add(v)
                            }
                        }
                    }
                    // Incomplete inventories must never be interpreted as every package being missing.
                    val missingPip = if (pipInventory.complete) backedPipList.filter { normalizePipPkgName(it) !in currentPips } else emptyList()
                    val missingPkg = if (pkgInventory.complete) backedPkgList.filter { it !in currentPkgs } else emptyList()
                    writeJson(
                        out,
                        200,
                        JSONObject()
                            .put("ok", true)
                            .put("hasBackup", manifest != null)
                            .put("hasStoragePermission", hasStorageAccess())
                            .put("durableBackupAvailable", hasStorageAccess() && File(Environment.getExternalStorageDirectory(), "DroidPy/.droidpy_backup/packages_manifest.json").let { it.isFile && it.length() > 2L })
                            .put("updatedAt", manifest?.optLong("updatedAt", 0L) ?: 0L)
                            .put("pipPackages", JSONArray(backedPipList))
                            .put("pkgPackages", JSONArray(backedPkgList))
                            .put("missingPipPackages", JSONArray(missingPip))
                            .put("missingPkgPackages", JSONArray(missingPkg))
                            .put("pipInventoryComplete", pipInventory.complete)
                            .put("pkgInventoryComplete", pkgInventory.complete)
                            .put("installedPipPackages", JSONArray(pipInventory.names))
                            .put("installedPkgPackages", JSONArray(pkgInventory.names))
                    )
                }

                method == "POST" && path == "/backup/delete" -> {
                    val privateDeleted = !manifestFile.exists() || manifestFile.delete()
                    val sharedBackup = File(Environment.getExternalStorageDirectory(), "DroidPy/.droidpy_backup/packages_manifest.json")
                    val sharedDeleted = !sharedBackup.exists() || sharedBackup.delete()
                    val deleted = privateDeleted && sharedDeleted
                    appendNativeLog("Package", "Package backup delete requested private=$privateDeleted shared=$sharedDeleted")
                    writeJson(out, if (deleted) 200 else 500, JSONObject()
                        .put("ok", deleted)
                        .put("error", if (deleted) "" else "無法完整刪除套件備份檔"))
                }

                method == "POST" && path == "/backup/restore" -> {
                    val manifest = readBackupManifest()
                    if (manifest == null) {
                        writeJson(out, 404, JSONObject().put("error", "找不到套件備份清單"))
                    } else {
                        val pipInventory = collectInstalledPipInventory()
                        val pkgInventory = collectInstalledPkgInventory()
                        val currentPips = pipInventory.names.toSet()
                        val currentPkgs = pkgInventory.names.toSet()
                        val needPkgs = mutableListOf("python", "python-pip")
                        val safePkgName = Regex("""^[A-Za-z0-9][A-Za-z0-9+.-]*$""")
                        var invalidPkgEntries = 0
                        val arrK = manifest.optJSONArray("pkgPackages")
                        if (arrK != null) {
                            for (i in 0 until arrK.length()) {
                                val v = arrK.optString(i, "").trim()
                                if (v.isNotEmpty()) {
                                    if (!safePkgName.matches(v)) {
                                        invalidPkgEntries++
                                    } else if ((!pkgInventory.complete || v !in currentPkgs) && v !in needPkgs) {
                                        // An incomplete dpkg inventory cannot prove that a saved package is installed.
                                        // Reinstall the saved package rather than silently skipping it.
                                        needPkgs.add(v)
                                    }
                                }
                            }
                        }
                        val arrP = manifest.optJSONArray("pipPackages")
                        val steps = mutableListOf<String>()
                        if (invalidPkgEntries > 0) {
                            steps.add("echo 'DroidPy Skipped invalid APT package names in backup manifest.' >&2")
                        }
                        val nativeRestoreTargets = linkedSetOf<String>()
                        val remainingPips = mutableListOf<String>()
                        val safePipName = Regex("""^[A-Za-z0-9][A-Za-z0-9._+-]*$""")
                        if (arrP != null) {
                            for (i in 0 until arrP.length()) {
                                val name = arrP.optString(i, "").trim()
                                if (name.isEmpty()) continue
                                if (!safePipName.matches(name)) {
                                    steps.add("echo 'DroidPy Skipped an invalid package name in the backup manifest.' >&2")
                                    continue
                                }
                                if (pipInventory.complete && normalizePipPkgName(name) in currentPips) continue
                                val nativeTarget = nativeTermuxPackageForPip(name)
                                if (nativeTarget != null) {
                                    if (!pkgInventory.complete || nativeTarget !in currentPkgs) nativeRestoreTargets.add(nativeTarget)
                                } else {
                                    remainingPips.add(name)
                                }
                            }
                        }
                        val missingPkgsOnly = (needPkgs + nativeRestoreTargets).distinct().filter { !pkgInventory.complete || it !in currentPkgs }
                        val needsTurPolars = "python-polars" in missingPkgsOnly
                        if (needsTurPolars) {
                            // Refresh the official Termux index before installing tur-repo.
                            // TUR is optional: a TUR outage must not block unrelated package restoration.
                            steps.add("(pkg update -y && pkg install -y tur-repo && pkg update -y) || echo 'DroidPy TUR setup failed; continuing without blocking other packages.' >&2")
                        }
                        if (nativeRestoreTargets.isNotEmpty()) {
                            steps.add("echo 'DroidPy Restoring native Termux packages: " + nativeRestoreTargets.joinToString(" ") + "'")
                        }
                        val packagesWithoutTur = missingPkgsOnly.filter { it != "python-polars" }
                        if (packagesWithoutTur.isNotEmpty()) {
                            steps.add("(pkg update -y || true)")
                            steps.add("pkg install -y " + packagesWithoutTur.joinToString(" "))
                        }
                        if (needsTurPolars) {
                            // Install the optional TUR package independently so its failure cannot abort the rest.
                            steps.add("if pkg install -y python-polars; then echo 'DroidPy Restored optional TUR package: python-polars.'; else echo 'DroidPy Could not restore optional TUR package python-polars; all other restore steps will continue.' >&2; fi")
                        }
                        // This restore path also bootstraps Python after Android's Clear storage action.
                        // Mark readiness only after both the interpreter and pip are executable.
                        steps.add("python --version && python -m pip --version && mkdir -p \"\$PREFIX/var/lib/droidpy\" && touch \"\$PREFIX/var/lib/droidpy/python-initialized\"")
                        if (remainingPips.isNotEmpty()) {
                            val restoreFailureFile = File(workspaceDir, ".droidpy-restore-failed").absolutePath
                            steps.add("rm -f '$restoreFailureFile'")
                            steps.add("if python -m pip install --no-cache-dir --prefer-binary " + remainingPips.joinToString(" ") +
                                "; then echo 'DroidPy Remaining pip packages restored.'; else echo 'DroidPy One or more pip packages failed to restore.' >&2; touch '$restoreFailureFile'; fi")
                            steps.add("test ! -f '$restoreFailureFile'")
                        }
                        val restoreCmd = if (steps.isEmpty()) {
                            "echo 'DroidPy 所有已備份套件均已存在，無需還原。'"
                        } else {
                            steps.joinToString(" && ")
                        }
                        streamShellCommand(out, restoreCmd)
                    }
                }

                method == "GET" && path == "/logs" -> {
                    val nativeLines = JSONArray()
                    var nativeReadError = ""
                    try {
                        synchronized(logLock) {
                            val f = nativeLogFile
                            if (f.isFile) {
                                f.readLines(Charsets.UTF_8).takeLast(450).forEach { nativeLines.put(it) }
                            }
                        }
                    } catch (error: Exception) {
                        nativeReadError = error.javaClass.simpleName
                    }
                    val logcatLines = JSONArray()
                    var logcatReadError = ""
                    var logcatProc: Process? = null
                    try {
                        val pid = android.os.Process.myPid()
                        logcatProc = ProcessBuilder("logcat", "-d", "-t", "120", "-v", "epoch", "--pid=$pid").redirectErrorStream(true).start()
                        val txt = logcatProc.inputStream.bufferedReader(Charsets.UTF_8).readText()
                        logcatProc.waitFor()
                        txt.lines().filter { line ->
                            val epoch = line.trimStart().substringBefore(' ').toDoubleOrNull()
                            epoch != null && epoch >= sessionStartedAtEpochSeconds
                        }.takeLast(80).forEach { logcatLines.put(stripAnsiForLog(it)) }
                    } catch (error: Exception) {
                        logcatReadError = error.javaClass.simpleName
                    } finally {
                        try { logcatProc?.inputStream?.close() } catch (_: Exception) {}
                        try { logcatProc?.errorStream?.close() } catch (_: Exception) {}
                        try { logcatProc?.outputStream?.close() } catch (_: Exception) {}
                    }
                    writeJson(
                        out,
                        200,
                        JSONObject()
                            .put("ok", true)
                            .put("logPath", nativeLogFile.absolutePath)
                            .put("nativeLines", nativeLines)
                            .put("logcatLines", logcatLines)
                            .put("nativeLineCount", nativeLines.length())
                            .put("logcatLineCount", logcatLines.length())
                            .put("nativeReadError", nativeReadError)
                            .put("logcatReadError", logcatReadError)
                    )
                }

                method == "POST" && path == "/logs/clear" -> {
                    clearAllDiagnosticLogs()
                    appendNativeLog("Logs", "Native log cleared by user")
                    writeJson(out, 200, JSONObject().put("ok", true))
                }

                method == "POST" && path == "/stdin" -> {
                    val rawData = bodyJson.optString("data", "")
                    val normalizedData = rawData.replace("\r\n", "\n").replace('\r', '\n')
                    val data = normalizedData + if (bodyJson.optBoolean("appendNewline", true)) "\n" else ""
                    val officialSession = activeOfficialPythonSession
                    if (officialSession != null) {
                        val inputDeadline = System.currentTimeMillis() + 2000L
                        while (!officialSession.isInputReady &&
                            activeOfficialPythonSession === officialSession &&
                            System.currentTimeMillis() < inputDeadline) {
                            try { Thread.sleep(20L) } catch (_: InterruptedException) { break }
                        }
                        if (!officialSession.isInputReady || activeOfficialPythonSession !== officialSession) {
                            writeJson(out, 409, JSONObject().put("error", "Official Python terminal input is not ready"))
                        } else {
                            try {
                                officialSession.writeInput(data)
                                writeJson(out, 200, JSONObject().put("ok", true).put("pty", false).put("runtime", "official-jni"))
                            } catch (error: Exception) {
                                writeJson(out, 500, JSONObject().put("error", error.message ?: "Write failed"))
                            }
                        }
                    } else {
                        var proc = activeProcess
                        if (proc == null && activeProcessStarting) {
                            val startDeadline = System.currentTimeMillis() + 2000L
                            while (proc == null && activeProcessStarting && System.currentTimeMillis() < startDeadline) {
                                try { Thread.sleep(20L) } catch (_: InterruptedException) { break }
                                proc = activeProcess
                            }
                        }
                        if (proc == null) {
                            writeJson(out, 409, JSONObject().put("error", "No active process"))
                        } else {
                            try {
                                val usesPty = activeProcessUsesPty
                                synchronized(activeProcessInputLock) {
                                    if (usesPty) {
                                        val control = JSONObject().put("data", data).toString() + "\n"
                                        proc.outputStream.write(control.toByteArray(Charsets.UTF_8))
                                    } else {
                                        proc.outputStream.write(data.toByteArray(Charsets.UTF_8))
                                    }
                                    proc.outputStream.flush()
                                }
                                writeJson(out, 200, JSONObject().put("ok", true).put("pty", usesPty))
                            } catch (e: Exception) {
                                writeJson(out, 500, JSONObject().put("error", e.message ?: "Write failed"))
                            }
                        }
                    }
                }

                method == "POST" && path == "/interrupt" -> {
                    val officialSession = activeOfficialPythonSession
                    val executionIsActive = officialSession != null || activeProcess?.isAlive == true || activeProcessStarting
                    val interrupted = if (officialSession != null) {
                        officialSession.interrupt()
                    } else if (executionIsActive) {
                        val processDeadline = System.currentTimeMillis() + 1200L
                        var process = activeProcess
                        while (process == null && activeProcessStarting && System.currentTimeMillis() < processDeadline) {
                            try { Thread.sleep(20L) } catch (_: InterruptedException) { break }
                            process = activeProcess
                        }
                        if (activeProcessUsesPty && process != null) {
                            try {
                                synchronized(activeProcessInputLock) {
                                    val control = JSONObject().put("data", "\u0003").toString() + "\n"
                                    process.outputStream.write(control.toByteArray(Charsets.UTF_8))
                                    process.outputStream.flush()
                                }
                                true
                            } catch (_: Exception) { false }
                        } else {
                            val pidDeadline = System.currentTimeMillis() + 1200L
                            while (!activeProcessPidFile.isFile && activeProcess?.isAlive == true &&
                                System.currentTimeMillis() < pidDeadline) {
                                try { Thread.sleep(20L) } catch (_: InterruptedException) { break }
                            }
                            signalProcessTree(activeProcessPidFile, 2)
                        }
                    } else {
                        val terminalSession = activeTerminalSession
                        if (terminalSession != null && terminalSession.getPid() > 0) {
                            try {
                                val interruptByte = byteArrayOf(3)
                                terminalSession.write(interruptByte, 0, interruptByte.size)
                                true
                            } catch (_: Exception) {
                                false
                            }
                        } else false
                    }
                    appendNativeLog("Exec", "Interrupt request delivered=$interrupted target=${if (executionIsActive) "script" else "pty"}")
                    writeJson(
                        out,
                        if (interrupted) 200 else 409,
                        JSONObject()
                            .put("ok", interrupted)
                            .put("error", if (interrupted) "" else "目前沒有可中斷的執行程序或終端機工作階段")
                    )
                }

                method == "POST" && (path == "/pause" || path == "/resume") -> {
                    val shouldPause = path == "/pause"
                    val officialSession = activeOfficialPythonSession
                    val changed = if (officialSession != null) {
                        officialSession.setPaused(shouldPause).also { accepted ->
                            appendNativeLog(
                                "Exec",
                                "Official CPython pause request paused=$shouldPause accepted=$accepted"
                            )
                        }
                    } else {
                        signalActiveProcess(if (shouldPause) 19 else 18)
                    }
                    if (changed) activeProcessPaused = shouldPause
                    writeJson(
                        out,
                        if (changed) 200 else 409,
                        JSONObject()
                            .put("ok", changed)
                            .put("paused", activeProcessPaused)
                            .put(
                                "error",
                                if (changed) "" else "目前沒有可暫停／繼續的原生或官方 Python 執行工作階段"
                            )
                    )
                }

                method == "POST" && path == "/stop" -> {
                    cancelPendingCrawlerInterventions("stopped")
                    val stopSource = bodyJson.optString("source", "unknown").take(40)
                    val stopOperation = bodyJson.optString("operation", "unknown").take(40)
                    appendNativeLog("Exec", "Stop endpoint invoked source=$stopSource operation=$stopOperation")

                    var stopped = true
                    val officialSession = activeOfficialPythonSession
                    if (officialSession != null) {
                        synchronized(activeProcessLock) { activeProcessStopRequested = true }
                        val interruptDelivered = officialSession.interrupt(closeInput = true)
                        val stopDeadline = System.currentTimeMillis() + 6000L
                        while (activeOfficialPythonSession === officialSession &&
                            System.currentTimeMillis() < stopDeadline) {
                            try { Thread.sleep(25L) } catch (_: InterruptedException) { break }
                        }
                        stopped = activeOfficialPythonSession !== officialSession
                        appendNativeLog(
                            "Exec",
                            "Embedded CPython Stop delivered=$interruptDelivered completed=$stopped"
                        )
                    } else {
                    var snapshot = synchronized(activeProcessLock) {
                        Triple(activeProcess, activeTerminalSession, activeProcessStarting)
                    }
                    val stopExecution = snapshot.first != null || snapshot.third
                    if (stopExecution) {
                        // Mark cancellation before killing the runner. Otherwise its PTY reader
                        // can throw InterruptedIOException while the shared flag is still false,
                        // misreporting an intentional Stop as a Python launch failure.
                        synchronized(activeProcessLock) {
                            if (snapshot.first != null && activeProcess === snapshot.first) {
                                activeProcessStopRequested = true
                            } else if (snapshot.first == null && snapshot.third && activeProcessStarting) {
                                activeProcessStopRequested = true
                            }
                        }
                        if (snapshot.first == null && snapshot.third) {
                            val startDeadline = System.currentTimeMillis() + 3500L
                            while (snapshot.first == null && snapshot.third &&
                                System.currentTimeMillis() < startDeadline) {
                                synchronized(activeProcessLock) { activeProcessStopRequested = true }
                                try { Thread.sleep(20L) } catch (_: InterruptedException) { break }
                                snapshot = synchronized(activeProcessLock) {
                                    Triple(activeProcess, activeTerminalSession, activeProcessStarting)
                                }
                            }
                        }
                        val proc = snapshot.first
                        if (proc != null) {
                            val ownsProcess = synchronized(activeProcessLock) {
                                if (activeProcess === proc) {
                                    activeProcessStopRequested = true
                                    true
                                } else {
                                    false
                                }
                            }
                            if (ownsProcess) {
                                appendNativeLog("Exec", "Stop request: force stopping process tree")
                                killProcessTree(proc)
                                try { if (proc.isAlive) proc.waitFor(2, TimeUnit.SECONDS) } catch (_: Exception) {}
                                val cleanupDeadline = System.currentTimeMillis() + 2500L
                                while (System.currentTimeMillis() < cleanupDeadline) {
                                    val stillActive = synchronized(activeProcessLock) {
                                        activeProcess === proc || activeProcessStarting
                                    }
                                    if (!stillActive) break
                                    try { Thread.sleep(20L) } catch (_: InterruptedException) { break }
                                }
                                stopped = synchronized(activeProcessLock) {
                                    !proc.isAlive && activeProcess !== proc && !activeProcessStarting
                                }
                            } else {
                                // The snapshotted process already finished; never let a stale
                                // Stop request interfere with a newer execution.
                                stopped = !proc.isAlive
                            }
                        } else {
                            stopped = synchronized(activeProcessLock) {
                                activeProcess == null && !activeProcessStarting
                            }
                        }
                    } else {
                        val terminalSession = snapshot.second
                        if (terminalSession != null) {
                            val ptyPidDeadline = System.currentTimeMillis() + 3500L
                            while (terminalSession.getPid() <= 0 && terminalSession.isRunning() &&
                                System.currentTimeMillis() < ptyPidDeadline) {
                                try { Thread.sleep(20L) } catch (_: InterruptedException) { break }
                            }
                            if (terminalSession.getPid() > 0) {
                                appendNativeLog("Terminal", "Stopping native PTY session")
                                if (!signalProcessTree(activeTerminalPidFile, 9)) terminalSession.finishIfRunning()
                            }
                            val cleanupDeadline = System.currentTimeMillis() + 3000L
                            while (System.currentTimeMillis() < cleanupDeadline) {
                                val stillActive = synchronized(activeProcessLock) {
                                    activeTerminalSession === terminalSession
                                }
                                if (!stillActive) break
                                try { Thread.sleep(20L) } catch (_: InterruptedException) { break }
                            }
                            stopped = synchronized(activeProcessLock) {
                                activeTerminalSession !== terminalSession
                            }
                        }
                    }


                    }

                    if (stopped) activeProcessPaused = false
                    writeJson(
                        out,
                        if (stopped) 200 else 409,
                        JSONObject()
                            .put("ok", stopped)
                            .put("stopped", stopped)
                            .put("error", if (stopped) "" else "停止逾時：原生程序或 PTY 工作階段尚未完成清理")
                    )
                }

                method == "POST" && path == "/droid-action" -> {
                    when (bodyJson.optString("action")) {
                        "toast" -> {
                            val msg = bodyJson.optString("message", "")
                            Handler(Looper.getMainLooper()).post {
                                Toast.makeText(appContext, msg, Toast.LENGTH_SHORT).show()
                            }
                            writeJson(out, 200, JSONObject().put("ok", true))
                        }
                        "vibrate" -> {
                            val ms = bodyJson.optLong("pattern", 45L).coerceIn(10L, 2000L)
                            try {
                                val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                    (appContext.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
                                } else {
                                    @Suppress("DEPRECATION")
                                    appContext.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                                }
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                    vibrator.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
                                } else {
                                    @Suppress("DEPRECATION")
                                    vibrator.vibrate(ms)
                                }
                                writeJson(out, 200, JSONObject().put("ok", true))
                            } catch (_: Exception) {
                                writeJson(out, 200, JSONObject().put("ok", false))
                            }
                        }
                        "device_info" -> {
                            val dm = appContext.resources.displayMetrics
                            writeJson(
                                out,
                                200,
                                JSONObject()
                                    .put("platform", "Android ${Build.VERSION.RELEASE} (${Build.MODEL})")
                                    .put("deviceType", "phone")
                                    .put("screen", "${dm.widthPixels}x${dm.heightPixels}")
                                    .put("pixelRatio", dm.density.toDouble())
                                    .put("maxTouchPoints", 5)
                                    .put("online", true)
                            )
                        }
                        else -> writeJson(out, 400, JSONObject().put("error", "Unknown action"))
                    }
                }

                method == "GET" && path == "/sdcard/status" -> {
                    val root = Environment.getExternalStorageDirectory()
                    val manageAll = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && appContext.applicationInfo.targetSdkVersion >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()
                    val runtimeWrite = ContextCompat.checkSelfPermission(appContext, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
                    val droidpyDir = File(root, "DroidPy").absolutePath
                    var totalBytes = 0L
                    var freeBytes = 0L
                    var usedBytes = 0L
                    try {
                        val st = StatFs(root.path)
                        totalBytes = st.totalBytes
                        freeBytes = st.availableBytes
                        usedBytes = (totalBytes - freeBytes).coerceAtLeast(0L)
                    } catch (_: Exception) {
                    }
                    writeJson(
                        out,
                        200,
                        JSONObject()
                            .put("granted", hasStorageAccess())
                            .put("manageAllFiles", manageAll)
                            .put("runtimeWrite", runtimeWrite)
                            .put("rootPath", root.absolutePath)
                            .put("droidpyDir", droidpyDir)
                            .put("totalBytes", totalBytes)
                            .put("freeBytes", freeBytes)
                            .put("usedBytes", usedBytes)
                    )
                }

                method == "GET" && path == "/sdcard/list" -> {
                    val relParam = queryStr.split("&")
                        .firstOrNull { it.startsWith("path=") }
                        ?.substringAfter("=")
                        ?.let { URLDecoder.decode(it, "UTF-8") } ?: ""
                    val dir = resolveSdcardTarget(relParam, allowOutsideHome = true)
                    if (dir == null) {
                        writeJson(out, 400, JSONObject().put("error", "Invalid path"))
                    } else if (!isWithinDroidPy(dir) && !hasStorageAccess()) {
                        writeJson(out, 403, JSONObject().put("error", "尚未取得手機內部儲存空間存取權限"))
                    } else {
                        val rootCanonical = Environment.getExternalStorageDirectory().canonicalPath
                        val homeCanonical = File(Environment.getExternalStorageDirectory(), "DroidPy").canonicalPath
                        val arr = JSONArray()
                        val children = dir.listFiles()?.sortedWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase() })) ?: emptyList()
                        for (child in children) {
                            if (child.name.startsWith(".")) continue
                            val childCanonical = try { child.canonicalPath } catch (_: Exception) { "" }
                            if (childCanonical.isBlank()) continue
                            if (childCanonical != rootCanonical && !childCanonical.startsWith(rootCanonical + File.separator)) continue
                            val childRel = childCanonical.removePrefix(rootCanonical).trimStart('/')
                            arr.put(
                                JSONObject()
                                    .put("name", child.name)
                                    .put("relPath", childRel)
                                    .put("isDir", child.isDirectory)
                                    .put("size", if (child.isFile) child.length() else 0L)
                                    .put("updatedAt", child.lastModified())
                            )
                        }
                        val currentRel = dir.canonicalPath.removePrefix(rootCanonical).trimStart('/')
                        writeJson(
                            out,
                            200,
                            JSONObject()
                                .put("granted", hasStorageAccess())
                                .put("rootPath", rootCanonical)
                                .put("currentPath", currentRel)
                                .put("entries", arr)
                        )
                    }
                }

                method == "POST" && path == "/sdcard/read" -> {
                    val relPath = bodyJson.optString("path", "")
                    val target = resolveSdcardTarget(relPath, allowOutsideHome = true)
                    if (target == null || !target.exists() || !target.isFile) {
                        writeJson(out, 404, JSONObject().put("error", "找不到目標檔案"))
                    } else if (!isWithinDroidPy(target) && !hasStorageAccess()) {
                        writeJson(out, 403, JSONObject().put("error", "尚未取得手機內部儲存空間存取權限"))
                    } else if (target.length() > 512 * 1024) {
                        writeJson(out, 413, JSONObject().put("error", "檔案超過 512 KB 上限"))
                    } else {
                        try {
                            val sourceBytes = target.readBytes()
                            val sourceContent = String(sourceBytes, Charsets.UTF_8)
                            appendNativeLog("Storage", "SD-card file read ${fileWriteDiagnostic(sourceBytes)}")
                            writeJson(
                                out,
                                200,
                                JSONObject()
                                    .put("name", target.name)
                                    .put("relPath", relPath)
                                    .put("content", sourceContent)
                            )
                        } catch (e: Exception) {
                            writeJson(out, 403, JSONObject().put("error", e.message ?: "讀取失敗"))
                        }
                    }
                }

                method == "POST" && path == "/sdcard/write" -> {
                    val backupStartedAt = System.currentTimeMillis()
                    appendNativeLog("Storage", "SD-card write request received")
                    if (!hasStorageAccess()) {
                        writeJson(out, 403, JSONObject().put("error", "尚未授予內部儲存空間權限"))
                    } else {
                        try {
                            val batch = bodyJson.optJSONArray("files")
                            if (batch != null) {
                                val folderRel = bodyJson.optString("dir", "DroidPy").ifBlank { "DroidPy" }
                                val destDir = resolveSdcardTarget(folderRel, allowOutsideHome = false)
                                if (destDir == null) {
                                    writeJson(out, 400, JSONObject().put("error", "Invalid folder"))
                                } else {
                                    destDir.mkdirs()
                                    var count = 0
                                    for (i in 0 until batch.length()) {
                                        val item = batch.getJSONObject(i)
                                        val name = File(item.optString("name", "")).name
                                        if (name.isNotBlank() && name != "." && name != "..") {
                                            val target = resolveSdcardTarget(
                                                File(destDir, name).relativeTo(Environment.getExternalStorageDirectory()).path,
                                                allowOutsideHome = false
                                            ) ?: throw java.io.IOException("Invalid file target")
                                            val bytes = item.optString("content", "").toByteArray(Charsets.UTF_8)
                                            val committed = writeFileAtomically(target, bytes)
                                            appendNativeLog("Storage", "SD-card file committed ${fileWriteDiagnostic(committed)}")
                                            count++
                                        }
                                    }
                                    appendNativeLog("Storage", "SD-card backup completed files=$count durationMs=${System.currentTimeMillis() - backupStartedAt}")
                                    writeJson(out, 200, JSONObject().put("ok", true).put("count", count).put("dir", destDir.absolutePath))
                                }
                            } else {
                                val relPath = bodyJson.optString("path", "")
                                val target = resolveSdcardTarget(relPath, allowOutsideHome = false)
                                if (target == null) {
                                    writeJson(out, 400, JSONObject().put("error", "Invalid path"))
                                } else {
                                    val bytes = bodyJson.optString("content", "").toByteArray(Charsets.UTF_8)
                                    val committed = writeFileAtomically(target, bytes)
                                    appendNativeLog("Storage", "SD-card file committed ${fileWriteDiagnostic(committed)}")
                                    writeJson(out, 200, JSONObject().put("ok", true).put("path", target.absolutePath))
                                }
                            }
                        } catch (e: Exception) {
                            appendNativeLog("Storage", "SD-card write failed durationMs=${System.currentTimeMillis() - backupStartedAt}: ${e.javaClass.simpleName}: ${e.message}")
                            writeJson(out, 403, JSONObject().put("error", e.message ?: "寫入失敗"))
                        }
                    }
                }

                method == "POST" && path == "/sdcard/mkdir" -> {
                    val relPath = bodyJson.optString("path", "")
                    val target = resolveSdcardTarget(relPath, allowOutsideHome = false)
                    if (target == null) {
                        writeJson(out, 400, JSONObject().put("error", "Invalid path"))
                    } else if (!hasStorageAccess()) {
                        writeJson(out, 403, JSONObject().put("error", "尚未授予內部儲存空間權限"))
                    } else {
                        val created = target.exists() || target.mkdirs()
                        writeJson(out, if (created) 200 else 500, JSONObject().put("ok", created))
                    }
                }

                method == "POST" && path == "/sdcard/delete" -> {
                    val relPath = bodyJson.optString("path", "")
                    val storageRootCanonical = Environment.getExternalStorageDirectory().canonicalPath
                    val workspaceRootCanonical = File(Environment.getExternalStorageDirectory(), "DroidPy").canonicalPath
                    val target = resolveSdcardTarget(relPath, allowOutsideHome = false)
                    if (target == null || target.canonicalPath == storageRootCanonical ||
                        target.canonicalPath == workspaceRootCanonical) {
                        writeJson(out, 400, JSONObject().put("error", "Invalid path"))
                    } else if (!hasStorageAccess()) {
                        writeJson(out, 403, JSONObject().put("error", "尚未授予內部儲存空間權限"))
                    } else {
                        val deleted = if (target.isDirectory) target.deleteRecursively() else target.delete()
                        writeJson(out, if (deleted) 200 else 500, JSONObject().put("ok", deleted))
                    }
                }

                method == "GET" && path == "/storage/app-usage" -> {
                    writeJson(out, 200, collectAppStorageUsage())
                }

                method == "POST" && path == "/storage/cleanup" -> {
                    // Reserve the package-operation lock for the entire cleanup pass.
                    // This prevents installs/uninstalls from starting while their caches
                    // and staging files are being inspected or removed.
                    val cleanupReserved = synchronized(activeProcessLock) {
                        if (activeProcess != null || activeProcessStarting || storageCleanupInProgress) {
                            false
                        } else {
                            storageCleanupInProgress = true
                            true
                        }
                    }
                    if (!cleanupReserved) {
                        writeJson(out, 409, JSONObject().put("ok", false).put("error", "套件或 Python 程序正在執行，請結束後再清理"))
                    } else {
                        try {
                            val category = bodyJson.optString("category", "app")
                            val allowedCategories = setOf("app", "pip", "build", "apt-archives", "apt-indexes")
                            if (category !in allowedCategories) {
                                writeJson(out, 400, JSONObject().put("ok", false).put("error", "無效的清理項目"))
                            } else {
                                val freed = pruneStaleCacheAndTemp(manualSafeCleanup = true, cleanupCategory = category)
                                appendNativeLog("Storage", "Cleaned category=$category freed=${freed}B")
                            writeJson(
                                out,
                                200,
                                JSONObject()
                                    .put("ok", true)
                                    .put("freedBytes", freed)
                                    .put("category", category)
                                    .put("usageAfter", collectAppStorageUsage())
                                )
                            }
                        } finally {
                            synchronized(activeProcessLock) { storageCleanupInProgress = false }
                        }
                    }
                }

                method == "POST" && path == "/maintenance/cleanup-processes" -> {
                    val manual = bodyJson.optBoolean("manual", true)
                    val res = cleanupStuckPythonProcesses(manual = manual)
                    appendNativeLog("Watchdog", "Cleanup checked=${res.optInt("scannedCount")} killed=${res.optInt("killedCount")} manual=$manual")
                    writeJson(out, 200, res)
                }

                method == "POST" && path == "/official-pip-stream" -> {
                    streamOfficialPythonPackageOperation(out, bodyJson)
                }

                method == "POST" && path == "/termux-pip-stream" -> {
                    streamTermuxPythonPackageOperation(out, bodyJson)
                }

                method == "POST" && path == "/shell" -> {
                    val cmd = bodyJson.optString("command", "").trim()
                    if (cmd.isEmpty()) {
                        writeJson(out, 400, JSONObject().put("error", "Missing command"))
                    } else {
                        val res = runBufferedShellCommand(cmd)
                        writeJson(out, 200, res)
                    }
                }

                method == "POST" && (path == "/run-stream" || path == "/initialize-python" || path == "/install-stream" || path == "/shell-stream" || path == "/environment-check") -> {
                    var runFiles: JSONArray? = null
                    when (path) {
                        "/initialize-python" -> appendNativeLog("Python", "Python runtime initialization requested")
                        "/environment-check" -> {
                            val doctorScript = NativeDiagnosticsScriptLocator.resolve(workspaceDir.parentFile!!).canonicalFile
                            val toolsDirectory = doctorScript.parentFile.canonicalFile
                            require(doctorScript.toPath().startsWith(toolsDirectory.toPath())) {
                                "DroidPy native diagnostics path is outside its tools directory"
                            }
                            val entry = ".droidpy-environment-doctor.py"
                            val runnerSource = buildString {
                                append("import os\nimport runpy\nimport sys\n")
                                append("doctor_script = ").append(JSONObject.quote(doctorScript.absolutePath).replace("\\/", "/")).append("\n")
                                append("if not os.path.isfile(doctor_script):\n")
                                append("    print('DroidPy native diagnostics script is missing: ' + doctor_script, file=sys.stderr)\n")
                                append("    raise SystemExit(2)\n")
                                append("sys.argv = [doctor_script, 'doctor']\n")
                                append("runpy.run_path(doctor_script, run_name='__main__')\n")
                            }
                            runFiles = JSONArray().put(
                                JSONObject().put("name", entry).put("content", runnerSource)
                            )
                            appendNativeLog("Package", "Environment diagnostics requested for the selected Python provider")
                        }
                        "/install-stream" -> {
                            val mode = bodyJson.optString("mode", "pip")
                            val target = bodyJson.optString("target", "").trim()
                            val safeTarget = target.takeIf { Regex("[A-Za-z0-9][A-Za-z0-9_.+:-]{0,127}").matches(it) }
                            if (safeTarget != null) {
                                appendNativeLog("Package", "Package operation requested mode=$mode package=$safeTarget")
                            } else {
                                appendNativeLog("Package", "Rejected invalid package operation request")
                            }
                        }
                    }
                    val shellCmd = when (path) {
                        "/initialize-python" -> "pkg update -y && pkg install -y python python-pip && python --version && python -m pip --version && mkdir -p \"\$PREFIX/var/lib/droidpy\" && touch \"\$PREFIX/var/lib/droidpy/python-initialized\"; droidpy_init_status=\$?; if [ \"\$droidpy_init_status\" -ne 0 ]; then printf '\n--- DroidPy APT diagnostics ---\n'; apt-get check 2>&1; printf '\n--- APT candidate versions ---\n'; apt-cache policy python python-pip clang lld llvm ndk-sysroot libllvm fontconfig ttf-dejavu freetype libpng glib libcairo; printf '\n--- Installed package records ---\n'; dpkg-query --admindir=\"\$PREFIX/var/lib/dpkg\" -W python python-pip clang lld llvm ndk-sysroot libllvm fontconfig ttf-dejavu freetype libpng glib libcairo 2>&1; printf '\n--- Configured repositories ---\n'; cat \"\$PREFIX/etc/apt/sources.list\" \"\$PREFIX\"/etc/apt/sources.list.d/*.list 2>&1; fi; if [ \"\$droidpy_init_status\" -eq 0 ]; then true; else false; fi"
                        "/run-stream" -> {
                            val arr = bodyJson.optJSONArray("files") ?: JSONArray()
                            runFiles = arr
                            val entry = File(bodyJson.optString("entry", "main.py")).name.ifBlank { "main.py" }
                            appendNativeLog("Exec", "Python script execution requested")
                            val safeEntrySh = entry.replace("'", "'\\''")
                            val pyPath = File(usrDir, "bin/python").absolutePath
                            val py3Path = File(usrDir, "bin/python3").absolutePath
                            val binDirPath = File(usrDir, "bin").absolutePath
                            "PY_BIN=\"$pyPath\"; [ -x \"${'$'}PY_BIN\" ] || PY_BIN=\"$py3Path\"; if [ ! -x \"${'$'}PY_BIN\" ]; then for c in \"$binDirPath/python3.\"*; do [ -f \"${'$'}c\" ] || continue; case \"${'$'}c\" in *-config) continue ;; esac; chmod 755 \"${'$'}c\" 2>/dev/null || true; PY_BIN=\"${'$'}c\"; break; done; fi; if [ ! -x \"${'$'}PY_BIN\" ]; then echo \"DroidPy 尚未初始化 Python。請先在終端機的初始化視窗選擇「開始初始化」，完成後再執行。\"; exit 127; fi; exec \"${'$'}PY_BIN\" -u '$safeEntrySh'"
                        }
                        "/install-stream" -> {
                            val mode = bodyJson.optString("mode", "pip")
                            val target = bodyJson.optString("target", "").trim()
                            val trustedHost = bodyJson.optBoolean("trustedHost", false)
                            val validTarget = Regex("[A-Za-z0-9][A-Za-z0-9_.+:-]{0,127}").matches(target)
                            if (!validTarget) {
                                "echo 'DroidPy: invalid package name' >&2; exit 2"
                            } else if (mode == "pkg") {
                                // Enable the optional official Termux repositories once.
                                // pandas is supplied by Termux main; its current recipe installs the wheel
                                // without Python dependencies, so explicitly add the missing PyPI dateutil dependency.
                                val officialRepoSetup = "if [ ! -f \"\$PREFIX/var/lib/droidpy/official-repos-enabled\" ]; then " +
                                    "if pkg install -y root-repo x11-repo; then mkdir -p \"\$PREFIX/var/lib/droidpy\" && touch \"\$PREFIX/var/lib/droidpy/official-repos-enabled\"; " +
                                    "else echo 'DroidPy Optional Termux repositories could not be enabled; continuing with main.' >&2; fi; fi"
                                val needsTur = target.equals("python-scipy", true) || target.equals("python-polars", true)
                                val baseInstall = if (target.equals("python-pandas", true)) {
                                    // Pandas is in Termux main. Do not let an unrelated optional TUR mirror
                                    // synchronization error block this install; update only the main source.
                                    val mainOnlyUpdate = "apt-get -o Dir::Etc::sourcelist=\$PREFIX/etc/apt/sources.list -o Dir::Etc::sourceparts=- -o APT::Get::List-Cleanup=0 update"
                                    "$mainOnlyUpdate && pkg reinstall -y '$target'"
                                } else if (needsTur) {
                                    "pkg update -y && ($officialRepoSetup) && pkg install -y tur-repo && pkg update -y && pkg install -y '$target'"
                                } else {
                                    "pkg update -y && ($officialRepoSetup) && pkg update -y && pkg install -y '$target'"
                                }
                                if (target.equals("python-pandas", true)) {
                                    val trustedPipFlags = if (trustedHost) " --trusted-host pypi.org --trusted-host files.pythonhosted.org" else ""
                                    val pythonCmd = File(usrDir, "bin/python3").absolutePath
                                    "$baseInstall && $pythonCmd -m pip install --no-cache-dir --index-url https://pypi.org/simple$trustedPipFlags python-dateutil && $pythonCmd -c 'import pandas, dateutil; print(\"pandas=\" + pandas.__version__ + \" dateutil=\" + dateutil.__version__)'"
                                } else {
                                    baseInstall
                                }
                            } else if (mode == "pkg-upgrade") {
                                // The embedded pkg wrapper's upgrade subcommand updates all packages.
                                // Use APT's package-scoped only-upgrade mode for this single target.
                                "pkg install --only-upgrade -y '$target'"
                            } else if (mode == "pip" || mode == "pip-upgrade") {
                                val officialRuntimeSelected = PythonRuntimeLaunchResolver(appContext.filesDir, usrDir)
                                    .resolveOfficialRuntime() != null
                                if (PythonPackageRoutingPolicy.shouldBlockPipInstallMode(officialRuntimeSelected, mode)) {
                                    "echo 'DroidPy: PyPI package operations are temporarily paused for the selected official CPython runtime. No Termux Python packages were changed.' >&2; exit 126"
                                } else {
                                val compatibilityCommand = resolvePackageCompatibilityCommand(
                                    target,
                                    trustedHost,
                                    upgrade = mode == "pip-upgrade"
                                )
                                if (compatibilityCommand != null) {
                                    compatibilityCommand
                                } else {
                                    val pythonCmd = File(usrDir, "bin/python3").absolutePath
                                    val upgradeArg = if (mode == "pip-upgrade") "--upgrade " else ""
                                    if (trustedHost) {
                                        "$pythonCmd -m pip install --no-cache-dir $upgradeArg--index-url https://pypi.org/simple --trusted-host pypi.org --trusted-host files.pythonhosted.org '$target'"
                                    } else {
                                        "$pythonCmd -m pip install --no-cache-dir $upgradeArg--index-url https://pypi.org/simple '$target'"
                                    }
                                }
                                }
                            } else {
                                "echo 'DroidPy: unsupported package operation' >&2; exit 2"
                            }
                        }
                        else -> bodyJson.optString("command", "")
                    }
                    val stageWorkspaceFiles: (() -> Unit)? = if (path == "/run-stream") {
                        {
                            val filesToStage = runFiles ?: JSONArray()
                            for (i in 0 until filesToStage.length()) {
                                val f = filesToStage.getJSONObject(i)
                                val name = File(f.optString("name", "")).name
                                if (name.isBlank()) continue
                                val target = File(workspaceDir, name)
                                val bytes = f.optString("content", "").toByteArray(Charsets.UTF_8)
                                val committedBytes = writeFileAtomically(target, bytes)
                                appendNativeLog("Exec", "Workspace file staged ${fileWriteDiagnostic(committedBytes)}")
                            }
                        }
                    } else null
                    if (path == "/run-stream" || path == "/environment-check") {
                        val entry = if (path == "/environment-check") {
                            ".droidpy-environment-doctor.py"
                        } else {
                            File(bodyJson.optString("entry", "main.py")).name.ifBlank { "main.py" }
                        }
                        val columns = bodyJson.optInt("columns", 80).coerceIn(20, 300)
                        val rows = bodyJson.optInt("rows", 24).coerceIn(5, 200)
                        appendNativeLog("Exec", "Python PTY size columns=$columns rows=$rows")
                        try {
                            streamPythonPtyCommand(out, entry, runFiles ?: JSONArray(), columns, rows)
                        } finally {
                            if (path == "/environment-check") {
                                try { File(workspaceDir, entry).delete() } catch (_: Exception) {}
                            }
                        }
                    } else {
                        streamShellCommand(out, shellCmd, stageWorkspaceFiles)
                    }
                }

                method == "GET" && path == "/files" -> {
                    val allowed = listOf(".py", ".json", ".csv", ".txt", ".md", ".html", ".xml", ".yaml", ".yml", ".ini", ".cfg", ".log", ".sh", ".toml")
                    val arr = JSONArray()
                    workspaceDir.listFiles()?.sortedBy { it.name }?.forEach { f ->
                        if (f.isFile && !f.name.startsWith(".") && f.length() <= 180 * 1024) {
                            val lower = f.name.lowercase()
                            if (allowed.any { lower.endsWith(it) } || f.name == "requirements.txt") {
                                try {
                                    arr.put(
                                        JSONObject()
                                            .put("name", f.name)
                                            .put("content", f.readText(Charsets.UTF_8))
                                            .put("updatedAt", f.lastModified())
                                    )
                                } catch (_: Exception) {
                                }
                            }
                        }
                    }
                    writeJson(out, 200, JSONObject().put("files", arr))
                }

                method == "POST" && path == "/probe-url" -> {
                    try {
                        writeJson(out, 200, probeUrlSafely(bodyJson.optString("url", "").trim(), bodyJson))
                    } catch (e: IllegalArgumentException) {
                        writeJson(out, 400, JSONObject().put("error", e.message ?: "Invalid probe URL"))
                    } catch (_: Exception) {
                        writeJson(out, 502, JSONObject().put("error", "Unable to safely probe target URL"))
                    }
                }

                else -> writeJson(out, 404, JSONObject().put("error", "Not found"))
            }
            }
        } catch (_: java.io.IOException) {
            // A WebView or terminal client may disconnect while a response is being written.
            // Treat the broken pipe as a normal request teardown, not a fatal worker-thread crash.
        }
    }

    private data class SafeProbeResponse(
        val statusCode: Int,
        val headers: Map<String, List<String>>,
        val body: ByteArray
    )

    private fun isPublicProbeAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress ||
            address.isLinkLocalAddress || address.isSiteLocalAddress ||
            address.isMulticastAddress) return false
        val b = address.address.map { it.toInt() and 0xff }
        if (address is Inet4Address) {
            val a0 = b[0]
            val a1 = b[1]
            val a2 = b[2]
            if (a0 == 0 || a0 == 10 || a0 == 127 || a0 >= 224) return false
            if (a0 == 100 && a1 in 64..127) return false
            if (a0 == 169 && a1 == 254) return false
            if (a0 == 172 && a1 in 16..31) return false
            if (a0 == 192 && (a1 == 0 || a1 == 2 || a1 == 168)) return false
            if (a0 == 192 && a1 == 88 && a2 == 99) return false
            if (a0 == 192 && a1 == 31 && a2 == 196) return false
            if (a0 == 192 && a1 == 52 && a2 == 193) return false
            if (a0 == 192 && a1 == 175 && a2 == 48) return false
            if (a0 == 198 && a1 in 18..19) return false
            if (a0 == 198 && a1 == 51 && a2 == 100) return false
            if (a0 == 203 && a1 == 0 && a2 == 113) return false
            return true
        }
        if (address is Inet6Address) {
            if ((b[0] and 0xe0) != 0x20) return false
            if (b[0] == 0x20 && b[1] == 0x01) {
                if (b[2] == 0x0d && b[3] == 0xb8) return false
                if (b[2] == 0x00 && b[3] <= 0x01) return false
                if (b[2] == 0x00 && b[3] == 0x02) return false
                if (b[2] == 0x00 && b[3] == 0x10) return false
                if (b[2] == 0x00 && b[3] == 0x20) return false
            }
            if (b[0] == 0x20 && b[1] == 0x02) return false
            if (b[0] == 0x3f && b[1] == 0xff) return false
            return true
        }
        return false
    }

    private fun validateProbeUrl(url: URL): String {
        val scheme = url.protocol.lowercase()
        if (scheme != "http" && scheme != "https") {
            throw IllegalArgumentException("Only HTTP and HTTPS URLs are allowed")
        }
        if (URI(url.toString()).rawUserInfo != null) {
            throw IllegalArgumentException("URLs containing credentials are not allowed")
        }
        val rawHost = url.host.removePrefix("[").removeSuffix("]").trimEnd('.').lowercase()
        if (rawHost.isBlank() || rawHost == "localhost" ||
            rawHost.endsWith(".localhost") || rawHost.endsWith(".local") ||
            rawHost.endsWith(".internal") || rawHost.endsWith(".test") ||
            rawHost.contains("%")) {
            throw IllegalArgumentException("Local hostnames and scoped IP addresses are not allowed")
        }
        return if (rawHost.contains(":")) rawHost else IDN.toASCII(rawHost)
    }

    private fun readProbeLine(input: BufferedInputStream, maxBytes: Int = 8192): String {
        val output = ByteArrayOutputStream()
        while (true) {
            val value = input.read()
            if (value < 0) {
                if (output.size() == 0) return ""
                break
            }
            if (value == 10) break
            if (value != 13) output.write(value)
            if (output.size() > maxBytes) throw IllegalArgumentException("HTTP response header line too large")
        }
        return output.toString("ISO-8859-1")
    }

    private fun readProbeExact(input: BufferedInputStream, output: ByteArrayOutputStream, count: Int) {
        var remaining = count
        val buffer = ByteArray(4096)
        while (remaining > 0) {
            val n = input.read(buffer, 0, minOf(buffer.size, remaining))
            if (n < 0) throw java.io.EOFException("Incomplete HTTP response body")
            output.write(buffer, 0, n)
            remaining -= n
        }
    }

    private fun readProbeBody(input: BufferedInputStream, headers: Map<String, List<String>>): ByteArray {
        val maxBytes = 24000
        val output = ByteArrayOutputStream()
        val transferEncoding = headers["transfer-encoding"]?.joinToString(",")?.lowercase().orEmpty()
        if (transferEncoding.isNotBlank() && headers.containsKey("content-length")) {
            throw IllegalArgumentException("Ambiguous HTTP response framing")
        }
        if (transferEncoding.isNotBlank() && transferEncoding.trim() != "chunked") {
            throw IllegalArgumentException("Unsupported HTTP transfer encoding")
        }
        if (transferEncoding.contains("chunked")) {
            while (output.size() < maxBytes) {
                val sizeLine = readProbeLine(input).substringBefore(';').trim()
                val chunkSize = sizeLine.toLongOrNull(16)
                    ?: throw IllegalArgumentException("Invalid chunked response")
                if (chunkSize < 0L) throw IllegalArgumentException("Invalid chunk size")
                if (chunkSize == 0L) {
                    while (readProbeLine(input).isNotEmpty()) { }
                    break
                }
                val remaining = maxBytes - output.size()
                val toRead = minOf(chunkSize, remaining.toLong()).toInt()
                readProbeExact(input, output, toRead)
                if (toRead.toLong() < chunkSize) break
                if (input.read() != 13 || input.read() != 10) {
                    throw IllegalArgumentException("Invalid chunk delimiter")
                }
            }
            return output.toByteArray()
        }
        val contentLengths = headers["content-length"]
        if (contentLengths != null && contentLengths.size != 1) {
            throw IllegalArgumentException("Ambiguous Content-Length")
        }
        val lengthHeader = contentLengths?.firstOrNull()
        if (lengthHeader != null) {
            val length = lengthHeader.toLongOrNull()
                ?: throw IllegalArgumentException("Invalid Content-Length")
            if (length < 0) throw IllegalArgumentException("Invalid Content-Length")
            readProbeExact(input, output, minOf(length, maxBytes.toLong()).toInt())
            return output.toByteArray()
        }
        val buffer = ByteArray(4096)
        while (output.size() < maxBytes) {
            val n = input.read(buffer, 0, minOf(buffer.size, maxBytes - output.size()))
            if (n < 0) break
            if (n > 0) output.write(buffer, 0, n)
        }
        return output.toByteArray()
    }

    private fun performPinnedProbeRequest(url: URL, requestHeaders: Map<String, String>): SafeProbeResponse {
        val host = validateProbeUrl(url)
        val port = if (url.port > 0) url.port else if (url.protocol.equals("https", true)) 443 else 80
        val addresses = InetAddress.getAllByName(host)
        if (addresses.isEmpty() || addresses.any { !isPublicProbeAddress(it) }) {
            throw IllegalArgumentException("Target resolves to a non-public IP address")
        }
        var lastError: Exception? = null
        for (pinnedAddress in addresses) {
            try {
                val rawSocket = Socket()
                try {
                    rawSocket.connect(InetSocketAddress(pinnedAddress, port), 15000)
                    rawSocket.soTimeout = 18000
                } catch (error: Exception) {
                    try { rawSocket.close() } catch (_: Exception) {}
                    throw error
                }
                val activeSocket: Socket = if (url.protocol.equals("https", true)) {
                    try {
                        val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
                        val ssl = factory.createSocket(rawSocket, host, port, true) as SSLSocket
                        val parameters = ssl.sslParameters
                        parameters.endpointIdentificationAlgorithm = "HTTPS"
                        if (!host.contains(":") && !host.matches(Regex("^[0-9.]+$"))) {
                            parameters.serverNames = listOf(SNIHostName(host))
                        }
                        ssl.sslParameters = parameters
                        ssl.startHandshake()
                        ssl
                    } catch (error: Exception) {
                        try { rawSocket.close() } catch (_: Exception) {}
                        throw error
                    }
                } else {
                    rawSocket
                }

                activeSocket.use { socket ->
                    val hostHeader = if (host.contains(":")) "[$host]" else host
                    val authority = if ((url.protocol.equals("https", true) && port == 443) ||
                        (url.protocol.equals("http", true) && port == 80)) hostHeader else "$hostHeader:$port"
                    val requestTarget = (url.path.ifBlank { "/" }) + (url.query?.let { "?" + it } ?: "")
                    if (requestTarget.contains("\r") || requestTarget.contains("\n")) {
                        throw IllegalArgumentException("Invalid request path")
                    }
                    val request = StringBuilder()
                        .append("GET ").append(requestTarget).append(" HTTP/1.1\r\n")
                        .append("Host: ").append(authority).append("\r\n")
                        .append("Connection: close\r\n")
                        .append("Accept-Encoding: identity\r\n")
                    for ((name, value) in requestHeaders) {
                        request.append(name).append(": ").append(value).append("\r\n")
                    }
                    request.append("\r\n")
                    socket.getOutputStream().write(request.toString().toByteArray(Charsets.ISO_8859_1))
                    socket.getOutputStream().flush()

                    val input = BufferedInputStream(socket.getInputStream())
                    val statusLine = readProbeLine(input)
                    val statusParts = statusLine.split(" ", limit = 3)
                    val statusCode = statusParts.getOrNull(1)?.toIntOrNull()
                        ?: throw IllegalArgumentException("Invalid HTTP status line")
                    val responseHeaders = linkedMapOf<String, MutableList<String>>()
                    var totalHeaderBytes = statusLine.length
                    var headerCount = 0
                    while (true) {
                        val line = readProbeLine(input)
                        if (line.isEmpty()) break
                        totalHeaderBytes += line.length
                        headerCount++
                        if (totalHeaderBytes > 32768 || headerCount > 100) {
                            throw IllegalArgumentException("HTTP response headers too large")
                        }
                        val separator = line.indexOf(':')
                        if (separator <= 0) throw IllegalArgumentException("Invalid HTTP response header")
                        val name = line.substring(0, separator).trim().lowercase()
                        val value = line.substring(separator + 1).trim()
                        responseHeaders.getOrPut(name) { mutableListOf() }.add(value)
                    }
                    val body = readProbeBody(input, responseHeaders)
                    return SafeProbeResponse(statusCode, responseHeaders, body)
                }
            } catch (error: Exception) {
                lastError = error
            }
        }
        throw lastError ?: java.io.IOException("No reachable public address for target")
    }

    private fun probeOrigin(url: URL): String {
        val host = url.host.lowercase()
        val port = if (url.port > 0) url.port else if (url.protocol.equals("https", true)) 443 else 80
        return url.protocol.lowercase() + "://" + host + ":" + port
    }

    private fun buildProbeHeaders(bodyJson: JSONObject): MutableMap<String, String> {
        val userAgent = bodyJson.optString("userAgent", "").ifBlank {
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36"
        }
        if (userAgent.length > 512 || userAgent.any { it.code < 32 && it.code != 9 } || userAgent.contains(127.toChar())) {
            throw IllegalArgumentException("Invalid User-Agent header")
        }
        val headers = linkedMapOf(
            "User-Agent" to userAgent,
            "Accept" to "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8"
        )
        val cookie = bodyJson.optString("cookieHeader", "").trim()
        if (cookie.isNotEmpty()) {
            if (cookie.length > 8192 || cookie.any { it.code < 32 && it.code != 9 } || cookie.contains(127.toChar())) {
                throw IllegalArgumentException("Invalid Cookie header")
            }
            headers["Cookie"] = cookie
        }
        val forbidden = setOf(
            "host", "connection", "content-length", "transfer-encoding",
            "proxy-authorization", "proxy-connection", "keep-alive",
            "upgrade", "te", "trailer", "cookie", "accept-encoding"
        )
        val extra = bodyJson.optJSONObject("extraHeaders")
        if (extra != null) {
            if (extra.length() > 32) throw IllegalArgumentException("Too many custom headers")
            val keys = extra.keys()
            while (keys.hasNext()) {
                val name = keys.next().trim()
                val value = extra.optString(name, "")
                if (name.isBlank() || name.length > 128 || value.length > 4096 ||
                    !Regex("^[A-Za-z0-9!#$%&'*+.^_|~-]+$").matches(name) ||
                    value.any { it.code < 32 && it.code != 9 } || value.contains(127.toChar()) ||
                    name.lowercase() in forbidden) {
                    throw IllegalArgumentException("Invalid or restricted custom header")
                }
                val existingName = headers.keys.firstOrNull { it.equals(name, ignoreCase = true) }
                headers[existingName ?: name] = value
            }
        }
        return headers
    }

    private fun probeUrlSafely(targetUrl: String, bodyJson: JSONObject): JSONObject {
        if (targetUrl.isBlank() || targetUrl.length > 4096 || targetUrl.any { it.isWhitespace() }) {
            throw IllegalArgumentException("Invalid or oversized URL")
        }
        var current = URL(targetUrl)
        val headers = buildProbeHeaders(bodyJson)
        for (redirectCount in 0..5) {
            val response = performPinnedProbeRequest(current, headers)
            val location = response.headers["location"]?.firstOrNull()
            if (response.statusCode in setOf(301, 302, 303, 307, 308) &&
                !location.isNullOrBlank() && redirectCount < 5) {
                val next = URL(current, location)
                if (probeOrigin(current) != probeOrigin(next)) {
                    headers.keys.removeAll { it.lowercase() in setOf("cookie", "authorization", "proxy-authorization", "referer") }
                }
                current = next
                continue
            }
            val bodyText = String(response.body, Charsets.UTF_8)
            val setCookies = JSONArray()
            val responseHeaders = JSONObject()
            response.headers.forEach { (name, values) ->
                if (name.equals("set-cookie", true)) {
                    values.forEach { setCookies.put(it.take(4096)) }
                } else {
                    responseHeaders.put(name, values.joinToString(", ").take(2048))
                }
            }
            val titleMatch = Regex("<title[^>]*>(.*?)</title>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)).find(bodyText)
            val title = titleMatch?.groupValues?.getOrNull(1)?.replace(Regex("\\s+"), " ")?.trim() ?: ""
            return JSONObject()
                .put("ok", response.statusCode in 200..399)
                .put("url", targetUrl)
                .put("finalUrl", current.toString())
                .put("statusCode", response.statusCode)
                .put("title", title)
                .put("setCookies", setCookies)
                .put("headers", responseHeaders)
                .put("bodyPreview", bodyText.take(8000))
        }
        throw IllegalArgumentException("Too many redirects")
    }

    private val nativeWheelOnlyPipPackages = setOf(
        "numpy", "scipy", "pandas", "matplotlib", "pillow", "pil", "lxml", "parsel",
        "psutil", "cryptography", "bcrypt", "brotli", "grpcio", "msgpack", "pycryptodomex",
        "tflite-runtime", "torch", "torchaudio", "torchvision", "polars", "apsw",
        "scikit-learn", "sklearn", "selectolax", "duckdb", "soundfile", "numexpr", "pycryptodome"
    )

    private fun resolvePackageCompatibilityCommand(target: String, trustedHost: Boolean = false, upgrade: Boolean = false): String? {
        val packageName = target.trim().lowercase().replace('_', '-')
        val fallbackTarget = nativeTermuxPackageForPip(packageName)
            ?: if (packageName == "parsel") "python-lxml" else null
        val wheelOnly = packageName in nativeWheelOnlyPipPackages
        val pipLauncher = "\"${workspaceDir.parentFile!!.absolutePath}/.droidpy_bin/pip\""
        val pythonCmd = File(usrDir, "bin/python3").absolutePath
        val installTarget = when (packageName) {
            "sklearn" -> "scikit-learn"
            "pil" -> "pillow"
            else -> target.trim()
        }
        val upgradeArg = if (upgrade) " --upgrade" else ""
        // Known native packages stay wheel-only so their approved Termux prebuilt
        // fallback remains the preferred Android path. Other packages may use an
        // sdist; the pip launcher provisions missing C/C++/Rust tools on demand.
        val binaryArg = if (wheelOnly) " --only-binary=:all:" else ""
        val trustedPipFlags = if (trustedHost) " --trusted-host pypi.org --trusted-host files.pythonhosted.org" else ""
        val pipCommand = "$pipLauncher install --no-cache-dir --prefer-binary$binaryArg$upgradeArg --index-url https://pypi.org/simple$trustedPipFlags '$installTarget'"

        // Try PyPI first. Known native distributions remain wheel-only when an approved
        // Termux fallback exists; unknown distributions can build from source through the managed pip launcher.
        if (fallbackTarget == null) return pipCommand

        val mainOnlyUpdate = "apt-get -o Dir::Etc::sourcelist=\$PREFIX/etc/apt/sources.list -o Dir::Etc::sourceparts=- -o APT::Get::List-Cleanup=0 update"
        val fallbackInstall = when (packageName) {
            "pandas" ->
                "$mainOnlyUpdate && pkg reinstall -y '$fallbackTarget' && \"$pythonCmd\" -m pip install --no-cache-dir --index-url https://pypi.org/simple$trustedPipFlags python-dateutil && \"$pythonCmd\" -c 'import pandas, dateutil; print(\"pandas=\" + pandas.__version__ + \" dateutil=\" + dateutil.__version__)'"
            "parsel" ->
                "$mainOnlyUpdate && pkg install -y python-lxml && \"$pythonCmd\" -m pip install --no-cache-dir --index-url https://pypi.org/simple$trustedPipFlags w3lib parsel"
            "scipy", "polars" ->
                "$mainOnlyUpdate && pkg install -y root-repo x11-repo && pkg install -y tur-repo && pkg update -y && pkg install -y '$fallbackTarget'"
            else ->
                "$mainOnlyUpdate && pkg install -y '$fallbackTarget'"
        }
        val compatibilityFailure = "No matching distribution found|Could not find a version that satisfies the requirement|Failed building wheel|Could not build wheels|subprocess-exited-with-error|fatal error:|undefined reference|error: command .* failed|unsupported wheel on this platform"
        val logPath = "\$PREFIX/tmp/droidpy-pip-fallback-\$\$.log"
        return """
            mkdir -p "${'$'}PREFIX/tmp"
            if $pipCommand >"$logPath" 2>&1; then
                cat "$logPath"
                rm -f "$logPath"
            else
                pipStatus=${'$'}?
                cat "$logPath"
                if grep -Eiq '$compatibilityFailure' "$logPath"; then
                    echo 'DroidPy: PyPI is not compatible with this Android Python runtime; trying the approved Termux prebuilt fallback.'
                    rm -f "$logPath"
                    $fallbackInstall
                else
                    rm -f "$logPath"
                    exit ${'$'}pipStatus
                fi
            fi
        """.trimIndent()
    }

    private fun normalizeShellCommand(command: String): String {
        if (PythonPackageRoutingPolicy.isPipCommand(command) &&
            PythonRuntimeLaunchResolver(appContext.filesDir, usrDir).resolveOfficialRuntime() != null
        ) {
            // Terminal pip install is handled by the managed launcher, which forwards
            // supported requests to /official-pip-stream. Do not route other pip actions
            // to the Termux interpreter while the official runtime is selected.
            val terminalPipInstall = Regex(
                """^\s*(?:pip3?|(?:[^\s;&|"'$\x60<>]+/)?pip)\s+install(?:\s+(?:--upgrade|-U|--prefer-binary|--no-cache-dir|[A-Za-z0-9][A-Za-z0-9._+!-]*(?:\[[A-Za-z0-9._,-]+\])?(?:(?:===|==|~=|!=|<=|>=|<|>)[A-Za-z0-9.*+!_-]+)?))*\s*$""",
                RegexOption.IGNORE_CASE
            ).matches(command)
            if (terminalPipInstall) return command
            return "echo 'DroidPy: official CPython terminal currently supports pip install PACKAGE [--upgrade]; no Termux Python package operation was run.' >&2; exit 126"
        }
        // Only rewrite a single, unambiguous pip install; preserve custom shell commands.
        // Match both short Python commands and DroidPy's absolute app-private interpreter path.
        val pipPrefix = """(?:(?:[^\s;&|]*/)?python(?:3(?:\.\d+)?)?\s+-m\s+)?"""
        val pipInstall = Regex(
            """^\s*""" + pipPrefix + """pip3?\s+install\s+([A-Za-z0-9_.-]+)\s*$""",
            RegexOption.IGNORE_CASE
        )
        val packageMatch = pipInstall.find(command)
        if (packageMatch != null) {
            resolvePackageCompatibilityCommand(packageMatch.groupValues[1])?.let { return it }
        }
        val installPrefix = Regex("""^\s*pkg\s+install\b""", RegexOption.IGNORE_CASE)
        val match = installPrefix.find(command) ?: return command
        val tailStart = match.range.last + 1
        val tail = command.substring(tailStart)
        val tokens = tail.trim().split(Regex("""\s+""")).filter { it.isNotBlank() }
        val safeTokens = tokens.isNotEmpty() && tokens.all {
            it.matches(Regex("""(?:--?[A-Za-z][A-Za-z0-9-]*|[A-Za-z0-9][A-Za-z0-9+_.-]*)"""))
        }
        val rewritten = if (safeTokens) {
            tokens.map { token ->
                if (token.startsWith("-")) token
                else nativeTermuxPackageForPip(token) ?: token
            }
        } else {
            emptyList()
        }
        val hasAssumeYes = Regex("""(?:^|\s)(?:-y|--assume-yes)(?:\s|$)""", RegexOption.IGNORE_CASE)
            .containsMatchIn(tail)
        val prefix = match.value + if (hasAssumeYes) "" else " -y"
        return if (safeTokens) prefix + " " + rewritten.joinToString(" ") else {
            command.replaceRange(match.range, prefix)
        }
    }

    private fun signalActiveProcess(signal: Int): Boolean {
        val executionIsActive = activeProcess?.isAlive == true || activeProcessStarting
        val pidFile = if (executionIsActive) activeProcessPidFile else activeTerminalPidFile
        if (executionIsActive && activeProcessUsesPty) {
            val deadline = System.currentTimeMillis() + 1200L
            while (!pidFile.isFile && (activeProcess?.isAlive == true || activeProcessStarting) &&
                System.currentTimeMillis() < deadline) {
                try { Thread.sleep(20L) } catch (_: InterruptedException) { break }
            }
        }
        val operation = if (executionIsActive) "python-execution-control" else "terminal-process-control"
        return signalProcessTree(pidFile, signal, operation)
    }

    private fun signalProcessTree(
        pidFile: File,
        signal: Int,
        operation: String = "shell-process-control"
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        return try {
            val rootPid = pidFile.takeIf { it.isFile }
                ?.readText(Charsets.US_ASCII)?.trim()?.toIntOrNull() ?: return false
            if (rootPid <= 0) return false

            val descendants = collectProcessDescendants(rootPid)
            val targets = if (signal == 19) descendants + rootPid else listOf(rootPid) + descendants.asReversed()
            var signaled = 0
            targets.forEach { targetPid ->
                try {
                    android.os.Process.sendSignal(targetPid, signal)
                    signaled++
                } catch (_: Exception) {
                }
            }
            appendNativeLog(
                if (operation.startsWith("native-terminal")) "TerminalLifecycle" else "ProcessTree",
                "Process-tree signal operation=$operation signal=$signal rootPid=$rootPid descendants=${descendants.size} signaled=$signaled"
            )
            signaled > 0
        } catch (error: Exception) {
            appendNativeLog("Exec", "Process-tree signal failed: ${error.message}")
            false
        }
    }

    /**
     * File.canExecute() only checks mode bits, not whether execve will succeed.
     * Retry every shell candidate and use filesDir as the initial cwd if the
     * workspace cannot be used by ProcessBuilder; then cd to the workspace.
     */
    private fun availableCommandShells(): List<File> =
        listOf(
            File(usrDir, "bin/bash"),
            File(usrDir, "bin/dash"),
            File(usrDir, "bin/sh"),
            File("/system/bin/sh")
        ).filter { it.isFile && it.canExecute() }

    private fun startShellProcess(
        command: String,
        env: Map<String, String>,
        operation: String,
        configure: (ProcessBuilder) -> Unit = {}
    ): Process {
        val shells = availableCommandShells()
        if (shells.isEmpty()) throw java.io.IOException("No executable shell found")
        val directories = listOf(workspaceDir, appContext.filesDir).distinctBy { it.absolutePath }
        var lastError: java.io.IOException? = null
        for (directory in directories) {
            for (shell in shells) {
                // Non-interactive Bash/dash do not load the ENV file. Source the
                // shared wrapper definitions explicitly so pkg/pip always dispatch
                // through /system/bin/sh instead of relying on direct execve of app-private scripts.
                val shellRc = File(workspaceDir.parentFile!!, ".droidpy_shellrc").absolutePath
                val quotedRc = "'${shellRc.replace("'", "'\\''")}'"
                val commandInWorkspace = if (directory == workspaceDir) command else
                    "cd '${workspaceDir.absolutePath.replace("'", "'\\''")}' || exit $?; $command"
                val actualCommand = ". $quotedRc || exit $?; $commandInWorkspace"
                val builder = ProcessBuilder(shell.absolutePath, "-c", actualCommand).directory(directory)
                builder.environment().putAll(env)
                configure(builder)
                try {
                    val process = builder.start()
                    appendNativeLog("Runtime", "$operation process started")
                    return process
                } catch (error: java.io.IOException) {
                    lastError = error
                    appendNativeLog("Runtime", "$operation launch failed: ${error.javaClass.simpleName}")
                }
            }
        }
        throw lastError ?: java.io.IOException("$operation could not start a shell process")
    }

    private fun runBufferedShellCommand(command: String): JSONObject {
        val normalizedCommand = normalizeShellCommand(command)
        val t0 = System.currentTimeMillis()
        val shFile = File(usrDir, "bin/sh")
        var code = 1
        var stdoutText = ""
        var stderrText = ""
        val isPkgOrPip = Regex("""(^|[;&|]\s*)(?:pkg|apt|apt-get|pip|python(?:3)?\s+-m\s+pip)\b""")
            .containsMatchIn(normalizedCommand)
        val logDir = File(usrDir, "tmp").apply { mkdirs() }
        var logFile: File? = null
        var proc: Process? = null
        try {
            val executionEnv = buildEnv()
            if (availableCommandShells().isEmpty()) {
                stderrText = "DroidPy Bootstrap shell 尚未就緒：${shFile.absolutePath}"
            } else {
                val outputLog = File.createTempFile("droidpy-shell-", ".log", logDir)
                logFile = outputLog
                proc = startShellProcess(normalizedCommand, executionEnv, "Buffered") { builder ->
                    builder.redirectErrorStream(true)
                    builder.redirectOutput(outputLog)
                }
                val done = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    proc.waitFor(120, java.util.concurrent.TimeUnit.SECONDS)
                } else {
                    proc.waitFor()
                    true
                }
                if (!done) {
                    proc.destroy()
                    val stopped = proc.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)
                    if (!stopped) proc.destroyForcibly()
                    code = 124
                    stderrText = "命令執行逾時（120 秒），已終止程序"
                } else {
                    code = proc.exitValue()
                }
                val output = logFile.takeIf { it.isFile }?.let { file ->
                    java.io.RandomAccessFile(file, "r").use { input ->
                        val maxBytes = 2L * 1024L * 1024L
                        val start = (input.length() - maxBytes).coerceAtLeast(0L)
                        input.seek(start)
                        ByteArray((input.length() - start).toInt()).also(input::readFully)
                            .toString(Charsets.UTF_8)
                    }
                }.orEmpty()
                stdoutText = if ((logFile?.length() ?: 0L) > 2L * 1024L * 1024L) {
                    "DroidPy 輸出過長，僅保留最後 2 MiB。\n" + output
                } else output
            }
        } catch (e: Exception) {
            stderrText = e.message ?: "Shell execution error"
            code = 1
        } finally {
            try { proc?.inputStream?.close() } catch (_: Exception) {}
            try { proc?.errorStream?.close() } catch (_: Exception) {}
            try { proc?.outputStream?.close() } catch (_: Exception) {}
            try { proc?.destroyForcibly() } catch (_: Exception) {}
            try { logFile?.delete() } catch (_: Exception) {}
            if (isPkgOrPip) {
                pruneStaleCacheAndTemp(manualSafeCleanup = false)
            }
        }
        if (code == 0 && isPkgOrPip) {
            val isUninstall = Regex("""(^|[;&|]\s*|\s)(uninstall|remove|purge)(\s|$)""", RegexOption.IGNORE_CASE)
                .containsMatchIn(normalizedCommand)
            savePackageBackupSnapshot(forceShrink = isUninstall)
        }
        return JSONObject()
            .put("exitCode", code)
            .put("stdout", stripAnsiForLog(stdoutText))
            .put("stderr", stripAnsiForLog(stderrText))
            .put("durationMs", System.currentTimeMillis() - t0)
    }


    private fun officialPythonPackageIdentityFor(
        runtime: PythonRuntimeSlotRegistry.InstalledRuntime
    ): PythonPackageStoreLayout.RuntimeIdentity = PythonPackageStoreLayout.RuntimeIdentity(
        provider = PythonPackageStoreLayout.Provider.OFFICIAL_JNI,
        pythonVersion = "3.${runtime.version.minor}",
        abiTag = runtime.abi,
        platformTag = "android_${runtime.abi}_api${runtime.androidApi}"
    )

    private fun officialPythonSessionFor(
        runtime: PythonRuntimeSlotRegistry.InstalledRuntime
    ): PythonRuntimeSession {
        val minorVersion = "3.${runtime.version.minor}"
        require(minorVersion == "3.14" || minorVersion == "3.15") {
            "Official Android CPython ${runtime.version} is not supported by the current JNI runtime"
        }
        val prefix = File(runtime.runtimeDirectory, "prefix").canonicalFile
        val key = prefix.absolutePath + "@" + runtime.version
        synchronized(officialPythonSessionLock) {
            val existing = officialPythonSession
            if (existing != null) {
                check(officialPythonSessionKey == key) {
                    "A different official CPython runtime is already loaded; restart DroidPy before switching versions"
                }
                return existing
            }
            val jni = OfficialPythonRuntimeJni(appContext.filesDir)
            val created = OfficialPythonRuntimeSession(
                initializeRuntime = {
                    jni.initializeVerifiedRuntime(prefix, minorVersion).pythonVersion
                },
                executeCode = { source -> jni.executeSimpleString(source) },
                interruptRuntime = { jni.requestInterrupt() },
                setPausedRuntime = { paused -> jni.setExecutionPaused(paused) }
            )
            officialPythonSession = created
            officialPythonSessionKey = key
            appendNativeLog("PythonRuntime", "Created process-scoped embedded CPython session version=${runtime.version}")
            try {
                val packageStatus = OfficialPythonPackageEnvironment(appContext.filesDir)
                    .ensurePip(prefix, created, workspaceDir)
                appendNativeLog(
                    "PythonPackage",
                    "Official CPython pip ready version=${packageStatus.pipVersion} bootstrapped=${packageStatus.bootstrapped}"
                )
            } catch (error: Exception) {
                // Package bootstrap is best-effort: an offline device must still be able to run
                // scripts that use the official runtime's standard library.
                appendNativeLog(
                    "PythonPackage",
                    "Official CPython pip is unavailable: ${error.javaClass.simpleName}: ${error.message}"
                )
            }
            return created
        }
    }

    /** Execute structured pip operations inside the selected official JNI runtime. */
    private fun streamOfficialPythonPackageOperation(out: OutputStream, request: JSONObject) {
        val startedAt = System.currentTimeMillis()
        val reserved = synchronized(activeProcessLock) {
            if (activeProcess != null || activeProcessStarting || storageCleanupInProgress) {
                false
            } else {
                activeProcessStopRequested = false
                activeProcessStarting = true
                activeProcessUsesPty = false
                activeProcessPaused = false
                activeProcessStartedAt.set(startedAt)
                true
            }
        }

        fun sendHeaders() {
            out.write((
                "HTTP/1.1 200 OK\r\n" +
                    corsHeaders() +
                    "Content-Type: application/x-ndjson; charset=utf-8\r\n" +
                    "Connection: close\r\n\r\n"
                ).toByteArray(Charsets.US_ASCII))
            out.flush()
        }

        val clientDisconnected = AtomicBoolean(false)
        fun sendEvent(type: String, data: String) {
            if (clientDisconnected.get()) return
            try {
                out.write((JSONObject().put("type", type).put("data", data).toString() + "\n").toByteArray(Charsets.UTF_8))
                out.flush()
            } catch (_: Exception) {
                clientDisconnected.set(true)
            }
        }

        fun sendDone(exitCode: Int) {
            if (clientDisconnected.get()) return
            try {
                out.write((
                    JSONObject()
                        .put("type", "done")
                        .put("exitCode", exitCode)
                        .put("durationMs", System.currentTimeMillis() - startedAt)
                        .toString() + "\n"
                    ).toByteArray(Charsets.UTF_8))
                out.flush()
            } catch (_: Exception) {
                clientDisconnected.set(true)
            }
        }

        try {
            sendHeaders()
            if (!reserved) {
                appendNativeLog("PythonPackage", "Rejected official pip operation because another process is active")
                sendEvent("stderr", "Another Python process is active; retry after it finishes.\n")
                sendDone(1)
                return
            }

            val runtime = PythonRuntimeLaunchResolver(appContext.filesDir, usrDir)
                .resolveOfficialRuntime()
                ?: throw IllegalStateException("No official JNI CPython runtime is selected")
            val session = officialPythonSessionFor(runtime)
            activeOfficialPythonSession = session
            if (activeProcessStopRequested) session.interrupt(closeInput = true)

            val layout = PythonPackageStoreLayout(appContext.filesDir)
            val runtimeIdentity = officialPythonPackageIdentityFor(runtime)
            val directories = layout.directoriesFor(runtimeIdentity)
            val sharedImportPaths = layout.importPathsFor(runtimeIdentity).drop(1)
            val manager = OfficialPythonPackageManager(
                session = session,
                workingDirectory = workspaceDir,
                targetDirectory = directories.runtimeSitePackages,
                additionalModuleSearchPaths = sharedImportPaths
            )
            val sharedRegistry = SharedPythonPackageRegistry(directories.sharedPurePython)
            val requestingEnvironmentId = layout.environmentIdFor(runtimeIdentity)
            val trustedHost = request.optBoolean("trustedHost", false)
            val operation = request.optString("operation").trim().lowercase()
            appendNativeLog("PythonPackage", "Official pip operation started operation=$operation runtime=${runtime.version}")

            val createPackageTransaction: () -> OfficialPythonPackageTransaction = {
                    val pythonVersion = session.initialize()
                    val requiresPythonEvaluator = PythonRequiresPythonEvaluator(session, workspaceDir)
                    val installedRuntimeSnapshot = PythonRuntimeSlotRegistry(appContext.filesDir).snapshot()
                    val runtimeIdentities = installedRuntimeSnapshot.installed.associateWith(
                        ::officialPythonPackageIdentityFor
                    )
                    val runtimeSitePackagesByEnvironmentId = runtimeIdentities.values
                        .associate { identity ->
                            layout.environmentIdFor(identity) to
                                layout.directoriesFor(identity).runtimeSitePackages
                        }
                        .toMutableMap()
                    runtimeSitePackagesByEnvironmentId[requestingEnvironmentId] =
                        directories.runtimeSitePackages
                    val runtimeVersionsByEnvironmentId = runtimeIdentities.entries
                        .groupBy { (_, identity) -> layout.environmentIdFor(identity) }
                        .mapValues { (_, entries) ->
                            entries.map { (installed, _) -> installed.version.toString() }.toSet()
                        }
                        .toMutableMap()
                    // Include the selected runtime even if its slot was activated before the
                    // current registry snapshot was refreshed.
                    runtimeVersionsByEnvironmentId[requestingEnvironmentId] =
                        (runtimeVersionsByEnvironmentId[requestingEnvironmentId].orEmpty() + runtime.version.toString())

                    // Termux is a separate Python provider. Probe its live interpreter instead
                    // of inferring ABI/platform from the Android device architecture.
                    val termuxPythonInstalled = isPythonPackageInstalled()
                    val legacyRuntimeInfo = if (termuxPythonInstalled) {
                        probePythonRuntimeInfo(forceRefresh = true)
                    } else null
                    val legacyRuntimeIdentity = legacyRuntimeInfo?.toPackageStoreIdentity()
                    val legacyEnvironmentId = legacyRuntimeIdentity?.let(layout::environmentIdFor)
                    if (legacyRuntimeInfo != null && legacyEnvironmentId != null) {
                        runtimeVersionsByEnvironmentId[legacyEnvironmentId] =
                            setOf(legacyRuntimeInfo.version)
                        legacyRuntimeIdentity?.let { identity ->
                            runtimeSitePackagesByEnvironmentId[legacyEnvironmentId] =
                                layout.directoriesFor(identity).runtimeSitePackages
                        }
                    }
                    val knownRuntimeOwnerIds = (
                        runtimeIdentities.values.map(layout::environmentIdFor).toSet() +
                            listOfNotNull(legacyEnvironmentId)
                        )
                    val ownerReconciliation = PythonSharedPackageOwnerReconciler(sharedRegistry).reconcile(
                        validEnvironmentIds = knownRuntimeOwnerIds,
                        preserveProviders = if (termuxPythonInstalled && legacyRuntimeInfo == null) {
                            setOf("termux")
                        } else {
                            emptySet()
                        }
                    )
                    if (ownerReconciliation.prunedOwnerIds.isNotEmpty() ||
                        ownerReconciliation.cleanupPending.isNotEmpty() ||
                        ownerReconciliation.failures.isNotEmpty()
                    ) {
                        appendNativeLog(
                            "PythonPackage",
                            "Shared owner reconciliation pruned=${ownerReconciliation.prunedOwnerIds.size} " +
                                "released=${ownerReconciliation.releasedPackageCount} " +
                                "deleted=${ownerReconciliation.deletedDirectories.size} " +
                                "cleanupPending=${ownerReconciliation.cleanupPending.size} " +
                                "failures=${ownerReconciliation.failures.size}"
                        )
                    }
                    val runtimeOwnerIds = knownRuntimeOwnerIds + sharedRegistry.ownerEnvironmentIds()
                    val resolvedRuntimeVersions = PythonSharedRuntimeOwnerVersionResolver.resolve(
                        ownerEnvironmentIds = runtimeOwnerIds,
                        requestingEnvironmentId = requestingEnvironmentId,
                        runtimeVersionsByEnvironmentId = runtimeVersionsByEnvironmentId
                    ).orEmpty()
                    // If Termux Python is installed but its live ABI/platform probe failed,
                    // do not publish a "shared" package that the Termux interpreter cannot own.
                    val sharedRuntimeVersions = if (termuxPythonInstalled && legacyRuntimeInfo == null) {
                        emptySet()
                    } else {
                        resolvedRuntimeVersions
                    }
                    val sharedOwnerEnvironmentIds = if (sharedRuntimeVersions.isNotEmpty()) {
                        runtimeVersionsByEnvironmentId.keys.toSet()
                    } else {
                        setOf(requestingEnvironmentId)
                    }
                    appendNativeLog(
                        "PythonPackage",
                        "Shared package compatibility inventory owners=${runtimeOwnerIds.size} " +
                            "termuxInstalled=$termuxPythonInstalled termuxProbed=${legacyRuntimeInfo != null} " +
                            "resolvedVersions=${sharedRuntimeVersions.sorted().joinToString()} " +
                            "sharedOwners=${sharedOwnerEnvironmentIds.size} " +
                            "sharedEligible=${sharedRuntimeVersions.isNotEmpty()}"
                    )
                    val transaction = OfficialPythonPackageTransaction(
                        runtimeSitePackages = directories.runtimeSitePackages,
                        stagingRoot = File(appContext.cacheDir, "python-package-staging"),
                        installToStaging = { name, staging, isUpgrade, allowTrustedHost, preferBinary, output ->
                            manager.installToStaging(
                                packageName = name,
                                stagingDirectory = staging,
                                upgrade = isUpgrade,
                                trustedHost = allowTrustedHost,
                                onOutput = output,
                                preferBinary = preferBinary
                            )
                        },
                        discover = { staging ->
                            PythonStagedDistributionDiscovery.discover(
                                stagingDirectory = staging,
                                runtimePythonVersion = pythonVersion
                            ) { specifier, version ->
                                requiresPythonEvaluator.evaluate(specifier, setOf(version))[version] == true
                            }
                        },
                        runtimePythonVersions = sharedRuntimeVersions,
                        evaluateRequiresPython = { specifier, versions ->
                            requiresPythonEvaluator.evaluate(specifier, versions)
                        },
                        existingSharedPaths = { replacingPackageNames ->
                            sharedRegistry.existingInstalledPaths(
                                excludingEnvironmentId = requestingEnvironmentId,
                                replacingPackageNames = replacingPackageNames
                            )
                        },
                        publishShared = { staging, plan ->
                            val normalizedName = plan.distribution.lowercase().replace(Regex("[-_.]+"), "-")
                            val overlayPackageNamesByEnvironmentId = runtimeSitePackagesByEnvironmentId.mapValues {
                                (_, sitePackages) ->
                                runCatching {
                                    PythonRuntimeOverlayRegistry(sitePackages)
                                        .installedDistributions()
                                        .map { it.name }
                                        .toSet()
                                }.getOrElse { setOf(normalizedName) }
                            }
                            val eligibleSharedOwnerEnvironmentIds =
                                PythonSharedPackageOwnerEligibility.resolve(
                                    requestingEnvironmentId = requestingEnvironmentId,
                                    compatibleEnvironmentIds = sharedOwnerEnvironmentIds,
                                    overlayPackageNamesByEnvironmentId = overlayPackageNamesByEnvironmentId,
                                    packageName = normalizedName
                                )
                            val deferredOverlayOwners =
                                sharedOwnerEnvironmentIds - eligibleSharedOwnerEnvironmentIds
                            if (deferredOverlayOwners.isNotEmpty()) {
                                appendNativeLog(
                                    "PythonPackage",
                                    "Shared package deferred owners with existing overlays count=${deferredOverlayOwners.size}"
                                )
                            }
                            val sharedResult = PythonSharedPackageInstaller(sharedRegistry).install(
                                stagingDirectory = staging,
                                plan = plan,
                                sharedSitePackages = directories.sharedPurePython,
                                environmentId = requestingEnvironmentId,
                                compatibilityKey = PythonSharedPackageCompatibilityKey.universalPurePython(),
                                additionalEnvironmentIds = eligibleSharedOwnerEnvironmentIds - requestingEnvironmentId
                            )
                            val overlayRegistry = PythonRuntimeOverlayRegistry(directories.runtimeSitePackages)
                            val existingOverlay = overlayRegistry.installedDistributions()
                                .any { it.name == normalizedName }
                            if (plan.runtimeSpecificFiles.isNotEmpty()) {
                                val consoleScriptPlan = plan.copy(
                                    placement = PythonStagedDistributionPlanner.Placement.RUNTIME_OVERLAY,
                                    reason = "Generated console scripts are runtime-specific",
                                    files = plan.runtimeSpecificFiles,
                                    runtimeSpecificFiles = emptyList()
                                )
                                if (existingOverlay) {
                                    PythonRuntimeOverlayInstaller.upgrade(
                                        stagingDirectory = staging,
                                        plan = consoleScriptPlan,
                                        runtimeSitePackages = directories.runtimeSitePackages
                                    )
                                } else {
                                    PythonRuntimeOverlayInstaller.install(
                                        stagingDirectory = staging,
                                        plan = consoleScriptPlan,
                                        runtimeSitePackages = directories.runtimeSitePackages
                                    )
                                }
                            } else if (existingOverlay) {
                                overlayRegistry.uninstall(plan.distribution)
                            }
                            appendNativeLog(
                                "PythonPackage",
                                "Shared package committed name=$normalizedName owners=${sharedResult.installedPackage.owners.size} " +
                                    "runtimeScripts=${plan.runtimeSpecificFiles.size}"
                            )
                            if (sharedResult.cleanupPending.isNotEmpty()) {
                                appendNativeLog(
                                    "PythonPackage",
                                    "Shared package cleanup pending count=${sharedResult.cleanupPending.size}"
                                )
                            }
                        }
                    )
                transaction
            }

            val exitCode = when (operation) {
                "install", "upgrade" -> {
                    val packageName = request.optString("package").trim()
                    val transaction = createPackageTransaction()
                    val result = transaction.install(
                        packageName = packageName,
                        upgrade = operation == "upgrade",
                        trustedHost = trustedHost,
                        onOutput = { sendEvent("stdout", it) },
                        preferBinary = request.optBoolean("preferBinary", false)
                    )
                    result.installedDistributions.forEach {
                        sendEvent("stdout", "DroidPy 已提交 $it 至執行環境。\n")
                    }
                    result.failure?.let { sendEvent("stderr", "$it\n") }
                    result.exitCode
                }
                "uninstall" -> {
                    val packageName = request.optString("package").trim()
                    OfficialPythonPackageManager.buildUninstallArguments(packageName)
                    val overlayRemoved = PythonRuntimeOverlayRegistry(directories.runtimeSitePackages)
                        .uninstall(packageName)
                    val sharedResult = PythonSharedPackageUninstaller(sharedRegistry).uninstall(
                        packageName = packageName,
                        environmentId = requestingEnvironmentId
                    )
                    val removedCount = (if (overlayRemoved != null) 1 else 0) +
                        sharedResult.releasedPackageCount
                    if (removedCount == 0) {
                        sendEvent("stderr", "此執行環境沒有由 DroidPy 管理的 $packageName 套件。\n")
                        1
                    } else {
                        sendEvent("stdout", "已從此執行環境卸載 $packageName。\n")
                        if (sharedResult.cleanupPending.isNotEmpty()) {
                            sendEvent(
                                "stderr",
                                "共享套件已解除目前執行環境的使用權，但有 " +
                                    sharedResult.cleanupPending.size +
                                    " 個目錄待清理。\n"
                            )
                            1
                        } else 0
                    }
                }
                "upgrade_all" -> {
                    val protectedPackages = setOf("pip", "setuptools", "wheel")
                    val upgradeTargets = manager.listOutdated(trustedHost)
                        .map { it.name }
                        .filterNot { it.lowercase().replace(Regex("[-_.]+"), "-") in protectedPackages }
                        .distinctBy { it.lowercase().replace(Regex("[-_.]+"), "-") }
                    if (upgradeTargets.isEmpty()) {
                        sendEvent("stdout", "所有可管理的套件均為最新版本。\n")
                        0
                    } else {
                        sendEvent("stdout", "準備逐一安全升級 ${upgradeTargets.size} 個套件。\n")
                        val result = createPackageTransaction().upgradeAll(
                            packageNames = upgradeTargets,
                            trustedHost = trustedHost,
                            onOutput = { sendEvent("stdout", it) }
                        )
                        result.installedDistributions.forEach {
                            sendEvent("stdout", "DroidPy 已提交 $it 至執行環境。\n")
                        }
                        result.failure?.let { sendEvent("stderr", "$it\n") }
                        result.exitCode
                    }
                }
                "list" -> {
                    manager.listInstalled().forEach { item ->
                        sendEvent("stdout", "${item.name}==${item.version}\n")
                    }
                    0
                }
                "outdated" -> {
                    manager.listOutdated(trustedHost).forEach { item ->
                        sendEvent("stdout", "${item.name} ${item.currentVersion} -> ${item.latestVersion}\n")
                    }
                    0
                }
                else -> throw IllegalArgumentException("Unsupported official pip operation")
            }
            appendNativeLog("PythonPackage", "Official pip operation finished operation=$operation exitCode=$exitCode")
            sendDone(exitCode)
        } catch (error: Exception) {
            appendNativeLog(
                "PythonPackage",
                "Official pip operation failed type=${error.javaClass.simpleName}: ${error.message}"
            )
            sendEvent("stderr", (error.message ?: "Official pip operation failed") + "\n")
            sendDone(1)
        } finally {
            if (reserved) {
                synchronized(activeProcessLock) {
                    activeProcessStarting = false
                    activeProcessUsesPty = false
                    activeProcessPaused = false
                    activeProcessStopRequested = false
                    activeProcessStartedAt.set(0L)
                }
                activeOfficialPythonSession = null
            }
        }
    }


    /** Execute pip through the Termux interpreter's shared-package transaction. */
    private fun streamTermuxPythonPackageOperation(out: OutputStream, request: JSONObject) {
        val startedAt = System.currentTimeMillis()
        val reserved = synchronized(activeProcessLock) {
            if (activeProcess != null || activeProcessStarting || storageCleanupInProgress) {
                false
            } else {
                activeProcessStopRequested = false
                activeProcessStarting = true
                activeProcessUsesPty = false
                activeProcessPaused = false
                activeProcessStartedAt.set(startedAt)
                true
            }
        }

        fun sendHeaders() {
            out.write((
                "HTTP/1.1 200 OK\r\n" +
                    corsHeaders() +
                    "Content-Type: application/x-ndjson; charset=utf-8\r\n" +
                    "Connection: close\r\n\r\n"
                ).toByteArray(Charsets.US_ASCII))
            out.flush()
        }

        val clientDisconnected = AtomicBoolean(false)
        fun sendEvent(type: String, data: String) {
            if (clientDisconnected.get()) return
            try {
                out.write((JSONObject().put("type", type).put("data", data).toString() + "\n").toByteArray(Charsets.UTF_8))
                out.flush()
            } catch (_: Exception) {
                clientDisconnected.set(true)
            }
        }

        fun sendDone(exitCode: Int) {
            if (clientDisconnected.get()) return
            try {
                out.write((
                    JSONObject()
                        .put("type", "done")
                        .put("exitCode", exitCode)
                        .put("durationMs", System.currentTimeMillis() - startedAt)
                        .toString() + "\n"
                    ).toByteArray(Charsets.UTF_8))
                out.flush()
            } catch (_: Exception) {
                clientDisconnected.set(true)
            }
        }

        try {
            sendHeaders()
            if (!reserved) {
                appendNativeLog("PythonPackage", "Rejected Termux pip operation because another process is active")
                sendEvent("stderr", "Another Python process is active; retry after it finishes.\n")
                sendDone(1)
                return
            }
            check(
                PythonRuntimeLaunchResolver(appContext.filesDir, usrDir).resolveOfficialRuntime() == null
            ) { "Official JNI Python is selected; Termux pip transaction was refused" }

            val runtimeInfo = probePythonRuntimeInfo(forceRefresh = true)
                ?: throw IllegalStateException("Termux Python ABI/platform probe is unavailable")
            val pythonExecutable = listOf(File(usrDir, "bin/python"), File(usrDir, "bin/python3"))
                .firstOrNull { it.isFile && it.canExecute() }
                ?: throw IllegalStateException("Termux Python executable is unavailable")
            val layout = PythonPackageStoreLayout(appContext.filesDir)
            val runtimeIdentity = runtimeInfo.toPackageStoreIdentity()
            val directories = layout.directoriesFor(runtimeIdentity)
            val requestingEnvironmentId = layout.environmentIdFor(runtimeIdentity)
            val sharedRegistry = SharedPythonPackageRegistry(directories.sharedPurePython)
            val userBase = File(workspaceDir.parentFile!!, "py_user")
            val legacyUserSitePackages = File(
                userBase,
                "lib/python${runtimeInfo.minorVersion}/site-packages"
            )
            val baseEnvironment = buildEnv().toMutableMap().apply {
                // The bridge credential is needed by the shell-side pip dispatcher only.
                // Never pass it into pip, package build backends, or arbitrary setup code.
                remove("DROIDPY_BRIDGE_URL")
                remove("DROIDPY_BRIDGE_TOKEN")
            }
            var activeTermuxProcess: Process? = null
            val manager = TermuxPythonPackageManager(
                pythonExecutable = pythonExecutable,
                workingDirectory = workspaceDir,
                baseEnvironment = baseEnvironment
            ) { command, workingDirectory, environment, onOutput ->
                if (activeProcessStopRequested) {
                    -1
                } else {
                    val builder = ProcessBuilder(command)
                        .directory(workingDirectory)
                        .redirectErrorStream(true)
                    builder.environment().clear()
                    builder.environment().putAll(environment)
                    val running = builder.start()
                    activeTermuxProcess = running
                    val stopImmediately = synchronized(activeProcessLock) {
                        activeProcess = running
                        activeProcessUsesPty = false
                        activeProcessPaused = false
                        activeProcessStopRequested
                    }
                    if (stopImmediately) killProcessTree(running)
                    try {
                        InputStreamReader(running.inputStream, Charsets.UTF_8).use { reader ->
                            val buffer = CharArray(1024)
                            while (true) {
                                val count = reader.read(buffer)
                                if (count < 0) break
                                if (count > 0) onOutput(String(buffer, 0, count))
                            }
                        }
                        running.waitFor()
                        running.exitValue()
                    } finally {
                        try { running.inputStream.close() } catch (_: Exception) {}
                        try { running.errorStream.close() } catch (_: Exception) {}
                        try { running.outputStream.close() } catch (_: Exception) {}
                        synchronized(activeProcessLock) {
                            if (activeProcess === running) activeProcess = null
                        }
                        if (activeTermuxProcess === running) activeTermuxProcess = null
                    }
                }
            }

            val installedRuntimeSnapshot = PythonRuntimeSlotRegistry(appContext.filesDir).snapshot()
            val runtimeIdentities = installedRuntimeSnapshot.installed.associateWith(
                ::officialPythonPackageIdentityFor
            )
            val runtimeSitePackagesByEnvironmentId = runtimeIdentities.values
                .associate { identity ->
                    layout.environmentIdFor(identity) to
                        layout.directoriesFor(identity).runtimeSitePackages
                }
                .toMutableMap()
            runtimeSitePackagesByEnvironmentId[requestingEnvironmentId] =
                directories.runtimeSitePackages
            val runtimeVersionsByEnvironmentId = runtimeIdentities.entries
                .groupBy { (_, identity) -> layout.environmentIdFor(identity) }
                .mapValues { (_, entries) ->
                    entries.map { (installed, _) -> installed.version.toString() }.toSet()
                }
                .toMutableMap()
            runtimeVersionsByEnvironmentId[requestingEnvironmentId] = setOf(runtimeInfo.version)
            val knownRuntimeOwnerIds = (
                runtimeIdentities.values.map(layout::environmentIdFor).toSet() +
                    requestingEnvironmentId
                )
            val ownerReconciliation = PythonSharedPackageOwnerReconciler(sharedRegistry).reconcile(
                validEnvironmentIds = knownRuntimeOwnerIds
            )
            if (ownerReconciliation.prunedOwnerIds.isNotEmpty() ||
                ownerReconciliation.cleanupPending.isNotEmpty() ||
                ownerReconciliation.failures.isNotEmpty()
            ) {
                appendNativeLog(
                    "PythonPackage",
                    "Shared owner reconciliation pruned=${ownerReconciliation.prunedOwnerIds.size} " +
                        "released=${ownerReconciliation.releasedPackageCount} " +
                        "deleted=${ownerReconciliation.deletedDirectories.size} " +
                        "cleanupPending=${ownerReconciliation.cleanupPending.size} " +
                        "failures=${ownerReconciliation.failures.size}"
                )
            }
            val runtimeOwnerIds = knownRuntimeOwnerIds + sharedRegistry.ownerEnvironmentIds()
            val resolvedRuntimeVersions = PythonSharedRuntimeOwnerVersionResolver.resolve(
                ownerEnvironmentIds = runtimeOwnerIds,
                requestingEnvironmentId = requestingEnvironmentId,
                runtimeVersionsByEnvironmentId = runtimeVersionsByEnvironmentId
            )
            val sharedRuntimeVersions = resolvedRuntimeVersions.orEmpty()
            val sharedOwnerEnvironmentIds = if (resolvedRuntimeVersions != null) {
                runtimeVersionsByEnvironmentId.keys.toSet()
            } else {
                setOf(requestingEnvironmentId)
            }
            appendNativeLog(
                "PythonPackage",
                "Termux shared compatibility inventory owners=${runtimeOwnerIds.size} " +
                    "runtime=${runtimeInfo.version} resolvedVersions=${sharedRuntimeVersions.sorted().joinToString()} " +
                    "sharedOwners=${sharedOwnerEnvironmentIds.size} sharedEligible=${sharedRuntimeVersions.isNotEmpty()}"
            )

            fun createPackageTransaction(): OfficialPythonPackageTransaction =
                OfficialPythonPackageTransaction(
                    runtimeSitePackages = directories.runtimeSitePackages,
                    stagingRoot = File(appContext.cacheDir, "python-package-staging"),
                    installToStaging = { name, staging, isUpgrade, allowTrustedHost, preferBinary, output ->
                        manager.installToStaging(
                            packageName = name,
                            stagingDirectory = staging,
                            runtimeSitePackages = directories.runtimeSitePackages,
                            upgrade = isUpgrade,
                            trustedHost = allowTrustedHost,
                            preferBinary = preferBinary,
                            onOutput = output
                        )
                    },
                    discover = { staging ->
                        PythonStagedDistributionDiscovery.discover(
                            stagingDirectory = staging,
                            runtimePythonVersion = runtimeInfo.version
                        ) { specifier, version ->
                            manager.evaluateRequiresPython(specifier, setOf(version))[version] == true
                        }
                    },
                    runtimePythonVersions = sharedRuntimeVersions,
                    evaluateRequiresPython = { specifier, versions ->
                        manager.evaluateRequiresPython(specifier, versions)
                    },
                    existingSharedPaths = { replacingPackageNames ->
                        sharedRegistry.existingInstalledPaths(
                            excludingEnvironmentId = requestingEnvironmentId,
                            replacingPackageNames = replacingPackageNames
                        )
                    },
                    publishShared = { staging, plan ->
                        val normalizedName = plan.distribution.lowercase().replace(Regex("[-_.]+"), "-")
                        val overlayPackageNamesByEnvironmentId = runtimeSitePackagesByEnvironmentId.mapValues {
                            (_, sitePackages) ->
                            runCatching {
                                PythonRuntimeOverlayRegistry(sitePackages)
                                    .installedDistributions()
                                    .map { it.name }
                                    .toSet()
                            }.getOrElse { setOf(normalizedName) }
                        }
                        val eligibleSharedOwnerEnvironmentIds =
                            PythonSharedPackageOwnerEligibility.resolve(
                                requestingEnvironmentId = requestingEnvironmentId,
                                compatibleEnvironmentIds = sharedOwnerEnvironmentIds,
                                overlayPackageNamesByEnvironmentId = overlayPackageNamesByEnvironmentId,
                                packageName = normalizedName
                            )
                        val deferredOverlayOwners =
                            sharedOwnerEnvironmentIds - eligibleSharedOwnerEnvironmentIds
                        if (deferredOverlayOwners.isNotEmpty()) {
                            appendNativeLog(
                                "PythonPackage",
                                "Termux shared package deferred owners with existing overlays count=${deferredOverlayOwners.size}"
                            )
                        }
                        val sharedResult = PythonSharedPackageInstaller(sharedRegistry).install(
                            stagingDirectory = staging,
                            plan = plan,
                            sharedSitePackages = directories.sharedPurePython,
                            environmentId = requestingEnvironmentId,
                            compatibilityKey = PythonSharedPackageCompatibilityKey.universalPurePython(),
                            additionalEnvironmentIds = eligibleSharedOwnerEnvironmentIds - requestingEnvironmentId
                        )
                        val overlayRegistry = PythonRuntimeOverlayRegistry(directories.runtimeSitePackages)
                        val existingOverlay = overlayRegistry.installedDistributions()
                            .any { it.name == normalizedName }
                        if (plan.runtimeSpecificFiles.isNotEmpty()) {
                            val consoleScriptPlan = plan.copy(
                                placement = PythonStagedDistributionPlanner.Placement.RUNTIME_OVERLAY,
                                reason = "Generated console scripts are runtime-specific",
                                files = plan.runtimeSpecificFiles,
                                runtimeSpecificFiles = emptyList()
                            )
                            if (existingOverlay) {
                                PythonRuntimeOverlayInstaller.upgrade(
                                    stagingDirectory = staging,
                                    plan = consoleScriptPlan,
                                    runtimeSitePackages = directories.runtimeSitePackages
                                )
                            } else {
                                PythonRuntimeOverlayInstaller.install(
                                    stagingDirectory = staging,
                                    plan = consoleScriptPlan,
                                    runtimeSitePackages = directories.runtimeSitePackages
                                )
                            }
                        } else if (existingOverlay) {
                            overlayRegistry.uninstall(plan.distribution)
                        }
                        appendNativeLog(
                            "PythonPackage",
                            "Termux shared package committed name=$normalizedName owners=${sharedResult.installedPackage.owners.size} " +
                                "runtimeScripts=${plan.runtimeSpecificFiles.size}"
                        )
                        if (sharedResult.cleanupPending.isNotEmpty()) {
                            appendNativeLog(
                                "PythonPackage",
                                "Termux shared package cleanup pending count=${sharedResult.cleanupPending.size}"
                            )
                        }
                    }
                )

            val operation = request.optString("operation").trim().lowercase()
            val trustedHost = request.optBoolean("trustedHost", false)
            appendNativeLog(
                "PythonPackage",
                "Termux pip operation started operation=$operation runtime=${runtimeInfo.version}"
            )
            val exitCode = when (operation) {
                "install", "upgrade" -> {
                    val packageName = request.optString("package").trim()
                    val result = createPackageTransaction().install(
                        packageName = packageName,
                        upgrade = operation == "upgrade",
                        trustedHost = trustedHost,
                        onOutput = { sendEvent("stdout", it) },
                        preferBinary = request.optBoolean("preferBinary", false)
                    )
                    result.installedDistributions.forEach { installed ->
                        sendEvent("stdout", "DroidPy 已提交 $installed 至 Termux 執行環境。\n")
                        val distributionName = installed.substringBefore("==").trim()
                        if (distributionName.isNotEmpty()) {
                            runCatching {
                                manager.uninstallLegacyUserDistribution(
                                    packageName = distributionName,
                                    userBaseRoot = userBase,
                                    legacySitePackages = legacyUserSitePackages
                                )
                            }.onFailure { cleanupError ->
                                appendNativeLog(
                                    "PythonPackage",
                                    "Legacy Termux package cleanup deferred name=$distributionName " +
                                        "type=${cleanupError.javaClass.simpleName}"
                                )
                            }
                        }
                    }
                    result.failure?.let { sendEvent("stderr", "$it\n") }
                    result.exitCode
                }
                "upgrade_all" -> {
                    val requestedPackages = request.optJSONArray("packages") ?: JSONArray()
                    val requestedNames = (0 until requestedPackages.length())
                        .map { requestedPackages.optString(it).trim() }
                    val targets = requestedNames
                        .filter { it.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}")) }
                        .distinctBy { it.lowercase().replace(Regex("[-_.]+"), "-") }
                    if (requestedNames.size != targets.size) {
                        sendEvent("stderr", "已略過格式不合法或重複的套件名稱。\n")
                    }
                    if (targets.isEmpty()) {
                        sendEvent("stdout", "沒有可批次更新的 PyPI 套件。\n")
                        0
                    } else {
                        sendEvent("stdout", "準備逐一安全升級 ${targets.size} 個 Termux PyPI 套件。\n")
                        val result = createPackageTransaction().upgradeAll(
                            packageNames = targets,
                            trustedHost = trustedHost,
                            onOutput = { sendEvent("stdout", it) }
                        )
                        result.installedDistributions.forEach { installed ->
                            sendEvent("stdout", "DroidPy 已提交 $installed 至 Termux 執行環境。\n")
                            val distributionName = installed.substringBefore("==").trim()
                            if (distributionName.isNotEmpty()) {
                                runCatching {
                                    manager.uninstallLegacyUserDistribution(
                                        packageName = distributionName,
                                        userBaseRoot = userBase,
                                        legacySitePackages = legacyUserSitePackages
                                    )
                                }.onFailure { cleanupError ->
                                    appendNativeLog(
                                        "PythonPackage",
                                        "Legacy Termux package cleanup deferred name=$distributionName " +
                                            "type=${cleanupError.javaClass.simpleName}"
                                    )
                                }
                            }
                        }
                        result.failure?.let { sendEvent("stderr", "$it\n") }
                        result.exitCode
                    }
                }
                "uninstall" -> {
                    val packageName = request.optString("package").trim()
                    OfficialPythonPackageManager.buildUninstallArguments(packageName)
                    // Remove the legacy user-site copy first. If its RECORD is unsafe, fail closed
                    // without releasing the managed owner and allowing the old copy to reappear.
                    val legacyRemoved = manager.uninstallLegacyUserDistribution(
                        packageName = packageName,
                        userBaseRoot = userBase,
                        legacySitePackages = legacyUserSitePackages
                    )
                    val overlayRemoved = PythonRuntimeOverlayRegistry(directories.runtimeSitePackages)
                        .uninstall(packageName)
                    val sharedResult = PythonSharedPackageUninstaller(sharedRegistry).uninstall(
                        packageName = packageName,
                        environmentId = requestingEnvironmentId
                    )
                    val removedCount = (if (overlayRemoved != null) 1 else 0) +
                        sharedResult.releasedPackageCount
                    if (removedCount == 0 && !legacyRemoved) {
                        sendEvent("stderr", "Termux 執行環境沒有由 DroidPy 管理或舊版 pip 安裝的 $packageName 套件。\n")
                        1
                    } else if (sharedResult.cleanupPending.isNotEmpty()) {
                        sendEvent(
                            "stderr",
                            "已解除 $packageName 的 Termux 使用權，但有 ${sharedResult.cleanupPending.size} 個共享目錄待清理。\n"
                        )
                        1
                    } else {
                        sendEvent("stdout", "已從 Termux 執行環境卸載 $packageName。\n")
                        0
                    }
                }
                else -> throw IllegalArgumentException("Unsupported Termux pip operation")
            }
            appendNativeLog(
                "PythonPackage",
                "Termux pip operation finished operation=$operation exitCode=$exitCode"
            )
            sendDone(exitCode)
        } catch (error: Exception) {
            appendNativeLog(
                "PythonPackage",
                "Termux pip operation failed type=${error.javaClass.simpleName}: ${error.message}"
            )
            sendEvent("stderr", (error.message ?: "Termux pip operation failed") + "\n")
            sendDone(1)
        } finally {
            if (reserved) {
                synchronized(activeProcessLock) {
                    activeProcess = null
                    activeProcessStarting = false
                    activeProcessUsesPty = false
                    activeProcessPaused = false
                    activeProcessStopRequested = false
                }
                activeProcessStartedAt.set(0L)
            }
        }
    }

    private fun streamPythonPtyCommand(out: OutputStream, entry: String, files: JSONArray, columns: Int, rows: Int) {
        val startedAt = System.currentTimeMillis()
        val port = bridgeEndpoint?.port ?: error("Bridge endpoint is unavailable")
        val crawlerToken = UUID.randomUUID().toString()
        val reservationFailure = synchronized(activeProcessLock) {
            when {
                activeProcess != null -> "active_process"
                activeProcessStarting -> "process_starting"
                storageCleanupInProgress -> "storage_cleanup"
                else -> {
                    activeProcessStopRequested = false
                    activeProcessStarting = true
                    activeProcessUsesPty = true
                    null
                }
            }
        }

        fun sendHeaders() {
            out.write((
                "HTTP/1.1 200 OK\r\n" +
                    corsHeaders() +
                    "Content-Type: application/x-ndjson; charset=utf-8\r\n" +
                    "Connection: close\r\n\r\n"
                ).toByteArray())
            out.flush()
        }
        val clientDisconnected = AtomicBoolean(false)
        fun sendJsonEvent(event: JSONObject): Boolean = synchronized(activeCrawlerStreamWriteLock) {
            if (clientDisconnected.get()) return@synchronized false
            try {
                out.write((event.toString() + "\n").toByteArray(Charsets.UTF_8))
                out.flush()
                true
            } catch (_: Exception) {
                clientDisconnected.set(true)
                false
            }
        }
        fun sendEvent(type: String, data: String) {
            sendJsonEvent(JSONObject().put("type", type).put("data", data))
        }
        fun sendDone(exitCode: Int) {
            sendJsonEvent(JSONObject().put("type", "done").put("exitCode", exitCode)
                .put("durationMs", System.currentTimeMillis() - startedAt))
        }
        val eventSink: (JSONObject) -> Boolean = { event -> sendJsonEvent(event) }

        if (reservationFailure != null) {
            appendNativeLog(
                "Exec",
                "Python execution rejected reason=$reservationFailure"
            )
            try {
                sendHeaders()
                sendEvent(
                    "stderr",
                    "DroidPy：目前有另一項 Shell／Python 操作正在執行，請等它完成後再執行。\n"
                )
            } catch (_: Exception) {
            }
            sendDone(1)
            return
        }

        var process: Process? = null
        var exitCode = 1
        var usedOfficialPythonRuntime = false
        fun emitOutput(text: String) {
            if (text.isEmpty()) return
            if (!sendJsonEvent(JSONObject().put("type", "stdout").put("data", text))) {
                appendNativeLog("Exec", "PTY stream client disconnected; process will continue")
            }
        }

        try {
            sendHeaders()
            activeCrawlerInterventionToken = crawlerToken
            activeCrawlerEventSink = eventSink
            for (i in 0 until files.length()) {
                val item = files.optJSONObject(i) ?: continue
                val name = File(item.optString("name", "")).name
                if (name.isBlank() || name == "." || name == "..") continue
                val bytes = item.optString("content", "").toByteArray(Charsets.UTF_8)
                val written = writeFileAtomically(File(workspaceDir, name), bytes)
                appendNativeLog("Exec", "PTY workspace file committed " + fileWriteDiagnostic(written))
            }

            val launchResolver = PythonRuntimeLaunchResolver(appContext.filesDir, usrDir)
            val selectedOfficialRuntime = launchResolver.resolveOfficialRuntime()
            if (selectedOfficialRuntime != null) {
                usedOfficialPythonRuntime = true
                val session = officialPythonSessionFor(selectedOfficialRuntime)
                activeOfficialPythonSession = session
                synchronized(activeProcessLock) { activeProcessUsesPty = false }
                activeProcessStartedAt.set(System.currentTimeMillis())
                appendNativeLog(
                    "PythonRuntime",
                    "Starting embedded CPython version=${selectedOfficialRuntime.version} slot=${selectedOfficialRuntime.slot.key}"
                )
                if (activeProcessStopRequested) {
                    session.interrupt(closeInput = true)
                    exitCode = -1
                } else {
                    exitCode = session.execute(
                        script = File(workspaceDir, entry),
                        workingDirectory = workspaceDir,
                        scriptSearchPaths = PythonPackageStoreLayout(appContext.filesDir)
                            .importPathsFor(officialPythonPackageIdentityFor(selectedOfficialRuntime)),
                        bridgeUrl = "http://127.0.0.1:$port",
                        bridgeToken = crawlerToken,
                        isCancelled = { activeProcessStopRequested },
                        onOutput = ::emitOutput,
                        onDiagnostic = { diagnostic ->
                            when (diagnostic.optString("event")) {
                                "system_exit" -> {
                                    val exitCodeDetail = if (diagnostic.has("exit_code")) {
                                        " exitCode=${diagnostic.optInt("exit_code")}"
                                    } else {
                                        " exitCodeType=${diagnostic.optString("exit_code_type").take(64)}"
                                    }
                                    val exitTrace = diagnostic.optString("exit_trace")
                                        .split('>')
                                        .take(8)
                                        .mapNotNull { frame ->
                                            frame.filter { it.isLetterOrDigit() || it in "._:-" }
                                                .take(64)
                                                .takeIf { it.isNotBlank() }
                                        }
                                        .joinToString(">")
                                    val exitTraceDetail = if (exitTrace.isNotBlank()) {
                                        " exitTrace=$exitTrace"
                                    } else {
                                        ""
                                    }
                                    appendNativeLog(
                                        "PythonRuntime",
                                        "script_system_exit$exitCodeDetail$exitTraceDetail"
                                    )
                                }
                                "unhandled_exception" -> {
                                    val exceptionType = diagnostic.optString("exception_type")
                                        .filter { it.isLetterOrDigit() || it == '_' }
                                        .take(64)
                                        .ifBlank { "Unknown" }
                                    appendNativeLog("PythonRuntime", "script_unhandled_exception exceptionType=$exceptionType")
                                }
                                "keyboard_interrupt" -> appendNativeLog("PythonRuntime", "script_keyboard_interrupt")
                                "output_summary" -> appendNativeLog(
                                    "PythonRuntime",
                                    "script_output_summary stdoutBytes=${diagnostic.optLong("stdout_bytes")} " +
                                        "stderrBytes=${diagnostic.optLong("stderr_bytes")} " +
                                        "stdoutFrames=${diagnostic.optInt("stdout_frames")} " +
                                        "stderrFrames=${diagnostic.optInt("stderr_frames")}"
                                )
                            }
                        }
                    )
                    if (activeProcessStopRequested) exitCode = -1
                }
                appendNativeLog("PythonRuntime", "Embedded CPython script finished exitCode=$exitCode")
            } else {
            val pythonLaunch = try {
                launchResolver.resolve()
            } catch (error: Exception) {
                appendNativeLog("PythonRuntime", "No usable selected Python runtime: ${error.javaClass.simpleName}: ${error.message}")
                null
            }
            val python = pythonLaunch?.executable
            if (pythonLaunch == null || python == null) {
                emitOutput("DroidPy 尚未安裝可用的 Python 執行環境，請先安裝或初始化 Python。\n")
                exitCode = 127
            } else if (activeProcessStopRequested) {
                emitOutput("DroidPy 執行工作在啟動前已取消。\n")
                exitCode = -1
            } else {
                val runner = File(usrDir, "tmp/droidpy-pty-runner.py")
                runner.parentFile?.mkdirs()
                runner.writeText(
                    """
                    import codecs
                    import errno
                    import fcntl
                    import json
                    import os
                    import pty
                    import select
                    import signal
                    import struct
                    import sys
                    import termios
                    import traceback

                    python_bin, entry, pid_file, work_dir = sys.argv[1:5]
                    child_pid = None
                    master_fd = None
                    child_status = None
                    input_open = True
                    master_open = True
                    decoder = codecs.getincrementaldecoder("utf-8")("replace")

                    def emit(kind, **payload):
                        event = {"type": kind}
                        event.update(payload)
                        sys.stdout.write(json.dumps(event, ensure_ascii=False) + "\n")
                        sys.stdout.flush()

                    try:
                        child_pid, master_fd = pty.fork()
                        if child_pid > 0:
                            fcntl.ioctl(master_fd, termios.TIOCSWINSZ, struct.pack('HHHH', ${rows.coerceIn(5, 200)}, ${columns.coerceIn(20, 300)}, 0, 0))
                        if child_pid == 0:
                            try:
                                os.chdir(work_dir)
                                child_env = os.environ.copy()
                                child_env["TERM"] = "xterm-256color"
                                child_env["COLORTERM"] = "truecolor"
                                child_env["DROIDPY_CRAWLER_MONITOR"] = "1"
                                child_env["DROIDPY_BRIDGE_URL"] = "http://127.0.0.1:${port}"
                                child_env["DROIDPY_BRIDGE_TOKEN"] = "${crawlerToken}"
                                os.execve(python_bin, [python_bin, "-u", entry], child_env)
                            except BaseException:
                                traceback.print_exc()
                                os._exit(127)

                        os.makedirs(os.path.dirname(pid_file), exist_ok=True)
                        temp_pid = pid_file + ".tmp"
                        with open(temp_pid, "w", encoding="ascii") as fp:
                            fp.write(str(child_pid))
                            fp.flush()
                            os.fsync(fp.fileno())
                        os.replace(temp_pid, pid_file)

                        while True:
                            readers = [master_fd] if master_open else []
                            if input_open and child_status is None:
                                readers.append(sys.stdin)
                            if not readers:
                                break
                            ready, _, _ = select.select(readers, [], [], 0.1)

                            if master_open and master_fd in ready:
                                try:
                                    chunk = os.read(master_fd, 4096)
                                except OSError as error:
                                    if error.errno in (errno.EIO, errno.EBADF):
                                        chunk = b""
                                    else:
                                        raise
                                if chunk:
                                    emit("output", data=decoder.decode(chunk, False))
                                else:
                                    master_open = False

                            if input_open and child_status is None and sys.stdin in ready:
                                line = sys.stdin.readline()
                                if not line:
                                    input_open = False
                                else:
                                    try:
                                        request = json.loads(line)
                                        data = request.get("data", "")
                                        if isinstance(data, str) and data:
                                            os.write(master_fd, data.encode("utf-8"))
                                    except Exception as error:
                                        emit("error", data="PTY input error: " + str(error))

                            if child_status is None:
                                waited_pid, status = os.waitpid(child_pid, os.WNOHANG)
                                if waited_pid == child_pid:
                                    child_status = status

                            if child_status is not None and not master_open:
                                break

                        tail = decoder.decode(b"", True)
                        if tail:
                            emit("output", data=tail)
                        exit_code = os.waitstatus_to_exitcode(child_status) if child_status is not None else 1
                        emit("done", exitCode=exit_code)
                    except BaseException:
                        emit("error", data=traceback.format_exc())
                        emit("done", exitCode=1)
                    finally:
                        if child_pid is not None and child_status is None:
                            try:
                                os.killpg(child_pid, signal.SIGKILL)
                            except OSError:
                                pass
                            try:
                                os.waitpid(child_pid, 0)
                            except OSError:
                                pass
                        if master_fd is not None:
                            try:
                                os.close(master_fd)
                            except OSError:
                                pass
                        try:
                            os.unlink(pid_file)
                        except OSError:
                            pass
                    """.trimIndent(),
                    Charsets.UTF_8
                )
                activeProcessPidFile.delete()
                val builder = ProcessBuilder(
                    python.absolutePath,
                    "-u",
                    runner.absolutePath,
                    python.absolutePath,
                    entry,
                    activeProcessPidFile.absolutePath,
                    workspaceDir.absolutePath
                )
                builder.directory(workspaceDir)
                builder.redirectErrorStream(true)
                builder.environment().putAll(buildEnv())
                pythonLaunch.applyEnvironment(builder.environment())
                appendNativeLog("PythonRuntime", "PTY runner selected source=${pythonLaunch.source} version=${pythonLaunch.version ?: "termux"}")
                val started = builder.start()
                process = started
                val stopImmediately = synchronized(activeProcessLock) {
                    activeProcess = started
                    activeProcessStarting = false
                    activeProcessPaused = false
                    activeProcessUsesPty = true
                    activeProcessStopRequested
                }
                if (stopImmediately) killProcessTree(started)
                activeProcessStartedAt.set(System.currentTimeMillis())
                appendNativeLog("Exec", "Python PTY process started")

                val reader = InputStreamReader(started.inputStream, Charsets.UTF_8).buffered()
                var doneEventReceived = false
                while (true) {
                    val line = reader.readLine() ?: break
                    try {
                        val event = JSONObject(line)
                        when (event.optString("type")) {
                            "output" -> emitOutput(event.optString("data", ""))
                            "error" -> emitOutput("[DroidPy PTY] " + event.optString("data", "") + "\n")
                            "done" -> {
                                exitCode = event.optInt("exitCode", 1)
                                doneEventReceived = true
                            }
                        }
                    } catch (_: Exception) {
                        emitOutput(line + "\n")
                    }
                }
                exitCode = if (activeProcessStopRequested) -1
                    else if (doneEventReceived) exitCode
                    else if (started.isAlive) started.waitFor()
                    else started.exitValue()
                appendNativeLog("Exec", "PTY Python process finished exitCode=" + exitCode)
            }
            }
        } catch (error: Exception) {
            if (activeProcessStopRequested) {
                // Closing the PTY reader during an explicit Stop is expected cancellation,
                // not a Python launch failure. Do not inject a false error into the terminal.
                exitCode = -1
                appendNativeLog("Exec", "PTY output read ended after explicit Stop (" +
                    error.javaClass.simpleName + ": " + error.message + ")")
            } else {
                appendNativeLog("Exec", "PTY Python launch failed: " + error.javaClass.simpleName + ": " + error.message)
                emitOutput("DroidPy PTY 執行失敗：" + (error.message ?: error.javaClass.simpleName) + "\n")
                exitCode = 1
            }
        } finally {
            if (activeCrawlerEventSink === eventSink) activeCrawlerEventSink = null
            if (activeCrawlerInterventionToken == crawlerToken) activeCrawlerInterventionToken = null
            try { process?.outputStream?.close() } catch (_: Exception) {}
            try { process?.inputStream?.close() } catch (_: Exception) {}
            activeOfficialPythonSession = null
            synchronized(activeProcessLock) {
                activeProcess = null
                activeProcessStarting = false
                activeProcessPaused = false
                activeProcessStopRequested = false
                activeProcessUsesPty = false
            }
            activeProcessStartedAt.set(0L)
            try { activeProcessPidFile.delete() } catch (_: Exception) {}
        }

        if (exitCode != 0 && exitCode != -1) {
            appendNativeLog("Exec", "Python execution failed exitCode=" + exitCode)
        }
        appendNativeLog("Exec", "PTY stream completed exitCode=" + exitCode + " durationMs=" + (System.currentTimeMillis() - startedAt))
        // Scripts may install or uninstall packages through pip/pkg subprocesses.
        // Reconcile after every script, including one that fails later after a
        // successful install (for example, an import immediately after pip install).
        if (exitCode != -1) {
            val pipInventory = if (usedOfficialPythonRuntime) {
                collectInstalledOfficialPipInventory()
            } else {
                collectInstalledPipInventory()
            }
            val pkgInventory = collectInstalledPkgInventory()
            val provider = if (usedOfficialPythonRuntime) "official-jni" else "termux"
            if (pipInventory.complete && pkgInventory.complete) {
                // Script reconciliation is automatic: an empty inventory must not
                // erase a previously saved package list. Explicit uninstall and manual
                // backup-save flows retain their intentional shrink behavior.
                val saved = savePackageBackupSnapshot(
                    pipInventory = pipInventory,
                    pkgInventory = pkgInventory
                )
                appendNativeLog(
                    "Package",
                    "Post-script package backup reconciliation saved=$saved provider=$provider pipPackages=${pipInventory.names.size}"
                )
            } else {
                appendNativeLog(
                    "Package",
                    "Post-script package backup reconciliation skipped provider=$provider " +
                        "pipComplete=${pipInventory.complete} pkgComplete=${pkgInventory.complete}"
                )
            }
        }
        sendDone(exitCode)
    }

    private fun streamShellCommand(out: OutputStream, command: String, beforeStart: (() -> Unit)? = null) {
        val t0 = System.currentTimeMillis()
        val appPssBeforeKb = android.os.Debug.getPss()
        val appCpuBeforeMs = android.os.Process.getElapsedCpuTime()
        val normalizedCommand = normalizeShellCommand(command)
        val shFile = File(usrDir, "bin/sh")
        val isPkgOrPip = Regex("""(^|[;&|]\s*)(?:pkg|apt|apt-get|pip|python(?:3)?\s+-m\s+pip)\b""")
            .containsMatchIn(normalizedCommand)
        appendNativeLog("Exec", "Stream operation started type=${if (isPkgOrPip) "package-manager" else "shell"}")

        val reserved = synchronized(activeProcessLock) {
            if (activeProcess != null || activeProcessStarting || storageCleanupInProgress) {
                false
            } else {
                activeProcessStopRequested = false
                activeProcessStarting = true
                activeProcessUsesPty = false
                true
            }
        }
        if (!reserved) {
            appendNativeLog("Exec", "Rejected overlapping streamed operation; active process is still reserved")
            val headers = "HTTP/1.1 200 OK\r\n" +
                corsHeaders() +
                "Content-Type: application/x-ndjson; charset=utf-8\r\n" +
                "Connection: close\r\n\r\n"
            val output = JSONObject().put("type", "stdout")
                .put("data", "")
                .toString() + "\n"
            val done = JSONObject().put("type", "done").put("exitCode", 1).put("durationMs", 0).toString() + "\n"
            try {
                out.write(headers.toByteArray())
                out.write(output.toByteArray(Charsets.UTF_8))
                out.write(done.toByteArray(Charsets.UTF_8))
                out.flush()
            } catch (_: Exception) {
            }
            return
        }
        try {
            out.write((
                "HTTP/1.1 200 OK\r\n" +
                corsHeaders() +
                "Content-Type: application/x-ndjson; charset=utf-8\r\n" +
                "Connection: close\r\n\r\n"
            ).toByteArray())
            out.flush()
        } catch (error: Exception) {
            synchronized(activeProcessLock) {
                activeProcessStarting = false
                activeProcessStopRequested = false
            }
            throw error
        }

        fun sendStdout(text: String) {
            val line = JSONObject().put("type", "stdout").put("data", text).toString() + "\n"
            out.write(line.toByteArray(Charsets.UTF_8))
            out.flush()
        }

        try {
            beforeStart?.invoke()
        } catch (error: Exception) {
            appendNativeLog("Exec", "Workspace staging failed: ${error.javaClass.simpleName}: ${error.message}")
            try {
                sendStdout("DroidPy 無法安全寫入工作區檔案；原有檔案未被部分覆寫。\n")
                val done = JSONObject().put("type", "done").put("exitCode", 1).put("durationMs", System.currentTimeMillis() - t0).toString() + "\n"
                out.write(done.toByteArray(Charsets.UTF_8))
                out.flush()
            } catch (_: Exception) {
            }
            synchronized(activeProcessLock) {
                activeProcessStarting = false
                activeProcessStopRequested = false
            }
            return
        }

        val executionEnv = try {
            buildEnv()
        } catch (error: Exception) {
            appendNativeLog("Runtime", "Environment preparation failed: ${error.javaClass.simpleName}: ${error.message}")
            emptyMap()
        }
        var commandShells = availableCommandShells()
        if (commandShells.isEmpty()) {
            try {
                sendStdout("DroidPy Waiting for Termux bootstrap extraction...\n")
            } catch (_: Exception) {
                synchronized(activeProcessLock) {
                    activeProcessStarting = false
                    activeProcessStopRequested = false
                }
                return
            }
            var waited = 0
            while (commandShells.isEmpty() && waited < 45000 && !activeProcessStopRequested) {
                try { Thread.sleep(250) } catch (_: InterruptedException) { break }
                waited += 250
                commandShells = availableCommandShells()
            }
        }

        var code = 1
        if (activeProcessStopRequested) {
            code = -1
            appendNativeLog("Exec", "Run request canceled before native process launch")
        } else if (commandShells.isEmpty()) {
            appendNativeLog("Exec", "Bootstrap has no executable shell under ${usrDir.absolutePath} or /system/bin/sh")
            try {
                sendStdout("DroidPy Bootstrap 尚無可執行 Shell：${shFile.absolutePath}\n")
            } catch (_: Exception) {
            }
        } else {
            var proc: Process? = null
            try {
                activeProcessPidFile.parentFile?.mkdirs()
                activeProcessPidFile.delete()
                val wrappedCommand = "echo \$\$ > '${activeProcessPidFile.absolutePath}'; $normalizedCommand"
                val startedProcess = startShellProcess(wrappedCommand, executionEnv, "Stream") { builder ->
                    builder.redirectErrorStream(true)
                }
                proc = startedProcess
                val stopImmediately = synchronized(activeProcessLock) {
                    activeProcess = startedProcess
                    activeProcessStarting = false
                    activeProcessPaused = false
                    activeProcessStopRequested
                }
                if (stopImmediately) {
                    appendNativeLog("Exec", "Stop arrived during process launch; terminating process")
                    killProcessTree(startedProcess)
                }
                activeProcessStartedAt.set(System.currentTimeMillis())
                appendNativeLog("Exec", "Process started type=${if (isPkgOrPip) "package-manager" else "shell"}")
                var clientDisconnected = false
                val charBuf = CharArray(1024)
                val inpReader = InputStreamReader(startedProcess.inputStream, Charsets.UTF_8)
                while (true) {
                    val n = inpReader.read(charBuf)
                    if (n < 0) break
                    if (n > 0) {
                        val s = String(charBuf, 0, n)
                        if (!clientDisconnected) {
                            try {
                                sendStdout(s)
                            } catch (e: Exception) {
                                clientDisconnected = true
                                appendNativeLog("Exec", "Stream client disconnected; process continues (${e.javaClass.simpleName})")
                            }
                        }
                    }
                }
                code = startedProcess.waitFor()
                if (activeProcessStopRequested) code = -1
                appendNativeLog("Exec", "Process exited exitCode=$code")
            } catch (e: Exception) {
                if (activeProcessStopRequested) {
                    code = -1
                    appendNativeLog("Exec", "Process output read ended after explicit Stop (${e.javaClass.simpleName})")
                } else {
                    appendNativeLog("Exec", "Exec exception: ${e.javaClass.simpleName}: ${e.message}")
                    try {
                        sendStdout("DroidPy Exec error: ${e.message}\n")
                    } catch (_: Exception) {
                    }
                }
            } finally {
                try { proc?.inputStream?.close() } catch (_: Exception) {}
                try { proc?.errorStream?.close() } catch (_: Exception) {}
                try { proc?.outputStream?.close() } catch (_: Exception) {}
                synchronized(activeProcessLock) {
                    activeProcess = null
                    activeProcessStarting = false
                    activeProcessPaused = false
                    activeProcessStopRequested = false
                    activeProcessUsesPty = false
                }
                activeProcessStartedAt.set(0L)
                try { activeProcessPidFile.delete() } catch (_: Exception) {}
                if (isPkgOrPip) {
                    pruneStaleCacheAndTemp(manualSafeCleanup = false)
                }
            }
        }

        synchronized(activeProcessLock) {
            if (activeProcess == null) {
                activeProcessStarting = false
                activeProcessPaused = false
                activeProcessStopRequested = false
            }
        }
        val elapsed = System.currentTimeMillis() - t0
        appendNativeLog("Exec", "Stream shell finished: exitCode=$code, durationMs=$elapsed")
        if (code == 0 && isPkgOrPip) {
            val isUninstall = Regex("""(^|[;&|]\s*|\s)(uninstall|remove|purge)(\s|$)""", RegexOption.IGNORE_CASE)
                .containsMatchIn(command)
            val snapshotStartedAt = android.os.SystemClock.elapsedRealtime()
            val saved = savePackageBackupSnapshot(forceShrink = isUninstall)
            appendNativeLog("PackagePerf", "backupSnapshotMs=${android.os.SystemClock.elapsedRealtime() - snapshotStartedAt} saved=$saved")
        }
        if (isPkgOrPip) {
            appendNativeLog("PackagePerf", "operationMs=$elapsed appProcessCpuDeltaMs=${android.os.Process.getElapsedCpuTime() - appCpuBeforeMs} appPssStartKb=$appPssBeforeKb appPssEndKb=${android.os.Debug.getPss()}")
        }
        if (code != 0 && code != -1) {
            appendNativeLog("Exec", "Operation failed exitCode=$code type=${if (isPkgOrPip) "package-manager" else "shell"}")
        }

        val doneLine = JSONObject()
            .put("type", "done")
            .put("exitCode", code)
            .put("durationMs", elapsed)
            .toString() + "\n"
        try {
            out.write(doneLine.toByteArray(Charsets.UTF_8))
            out.flush()
        } catch (_: Exception) {
        }
    }

    private fun corsHeaders(allowPrivateNetwork: Boolean = false): String {
        val pnaHeader = if (allowPrivateNetwork) "Access-Control-Allow-Private-Network: true\r\n" else ""
        return "Access-Control-Allow-Origin: $allowedOrigin\r\n" +
            "Vary: Origin\r\n" +
            pnaHeader +
            "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n" +
            "Access-Control-Allow-Headers: Content-Type, X-DroidPy-Token\r\n"
    }

    private fun serveBundledWebAsset(out: OutputStream, requestPath: String): Boolean {
        val mgr = assetManager ?: return false
        val rel = requestPath.trimStart('/').trimEnd('/')
        if (rel.contains("..")) return false
        val candidate = rel.ifEmpty { "index.html" }

        fun readAssetBytes(assetRel: String): ByteArray? = try {
            mgr.open("www/$assetRel").use { it.readBytes() }
        } catch (_: Exception) {
            null
        }

        var resolvedPath = candidate
        var bytes = readAssetBytes(resolvedPath)
        if (bytes == null && !candidate.substringAfterLast('/', "").contains('.')) {
            resolvedPath = "index.html"
            bytes = readAssetBytes(resolvedPath)
        }
        if (bytes == null) return false

        writeHeaders(out, 200, mimeTypeForPath(resolvedPath), bytes.size)
        out.write(bytes)
        out.flush()
        return true
    }

    private fun mimeTypeForPath(path: String): String {
        val lower = path.lowercase()
        return when {
            lower.endsWith(".html") -> "text/html; charset=utf-8"
            lower.endsWith(".js") || lower.endsWith(".mjs") -> "application/javascript; charset=utf-8"
            lower.endsWith(".css") -> "text/css; charset=utf-8"
            lower.endsWith(".json") || lower.endsWith(".webmanifest") -> "application/json; charset=utf-8"
            lower.endsWith(".svg") -> "image/svg+xml"
            lower.endsWith(".png") -> "image/png"
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
            lower.endsWith(".ico") -> "image/x-icon"
            lower.endsWith(".woff2") -> "font/woff2"
            lower.endsWith(".txt") -> "text/plain; charset=utf-8"
            else -> "application/octet-stream"
        }
    }

    private fun statusReason(status: Int): String = when (status) {
        200 -> "OK"
        204 -> "No Content"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        404 -> "Not Found"
        409 -> "Conflict"
        502 -> "Bad Gateway"
        else -> "OK"
    }

    private fun writeHeaders(
        out: OutputStream,
        status: Int,
        contentType: String,
        length: Int,
        allowPrivateNetwork: Boolean = false
    ) {
        out.write((
            "HTTP/1.1 $status ${statusReason(status)}\r\n" +
            corsHeaders(allowPrivateNetwork) +
            "Content-Type: $contentType\r\n" +
            "Content-Length: $length\r\n" +
            "Connection: close\r\n\r\n"
        ).toByteArray())
        out.flush()
    }

    private fun writeJson(out: OutputStream, status: Int, json: JSONObject) {
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        writeHeaders(out, status, "application/json; charset=utf-8", bytes.size)
        out.write(bytes)
        out.flush()
    }
}
