package org.droidpy.next.runtime

import android.content.Context
import android.os.SystemClock
import android.util.Log
import org.droidpy.next.EmbeddedTermuxBridge
import java.io.File
import java.security.SecureRandom
import java.util.zip.ZipInputStream

/**
 * Prepares the app-private Termux prefix and starts the loopback-only bridge.
 * Existing prefixes are preserved; bootstrap extraction is only used on a truly
 * empty install so user packages are never overwritten by a repair attempt.
 */
class TermuxRuntimeManager(context: Context) {
    private val appContext = context.applicationContext
    val usrDir = File(appContext.filesDir, "usr")
    val workspaceDir = File(appContext.filesDir, "droidpy_workspace")
    val endpoint: String
        get() = synchronized(TermuxRuntimeManager::class.java) {
            retainedBridge?.endpoint ?: error("Native runtime bridge is not started")
        }
    val token: String by lazy { loadOrCreateBridgeToken() }
    /** Single UI-facing entry point for native runtime operations. */
    val gateway: RuntimeGateway by lazy { BridgeRuntimeGateway({ endpoint }, token) }
    /** Hide the concrete bridge while exposing the active terminal session host. */
    /** Return null while startup has not yet retained the bridge; UI composition must remain safe. */
    fun terminalHostOrNull(): NativeTerminalHost? =
        synchronized(TermuxRuntimeManager::class.java) {
            val active = retainedBridge ?: return@synchronized null
            retainedTerminalHost ?: BridgeNativeTerminalHost(active).also {
                retainedTerminalHost = it
            }
        }

    /** Strict accessor for non-UI callers that require an already-started runtime. */
    val terminalHost: NativeTerminalHost
        get() = terminalHostOrNull() ?: error("Native runtime is not started")

    fun initializeAndStart() {
        val startupStartedAtMs = SystemClock.elapsedRealtime()
        val prefixStartedAtMs = SystemClock.elapsedRealtime()
        preparePrefix()
        logStartupPhase("prefixPreparation", prefixStartedAtMs)
        synchronized(TermuxRuntimeManager::class.java) {
            val existing = retainedBridge
            if (existing != null && existing.isRunning()) {
                logStartupPhase("bridgeReuse", startupStartedAtMs)
                return
            }
            val created = EmbeddedTermuxBridge(
                appContext = appContext,
                usrDir = usrDir,
                workspaceDir = workspaceDir,
                token = token,
                assetManager = appContext.assets
            )
            val bridgeStartedAtMs = SystemClock.elapsedRealtime()
            created.start()
            logStartupPhase("bridgeStart", bridgeStartedAtMs)
            retainedBridge = created
            retainedTerminalHost = BridgeNativeTerminalHost(created)
            logStartupPhase("initializeAndStartTotal", startupStartedAtMs)
            return
        }
    }

    private fun logStartupPhase(phase: String, startedAtMs: Long) {
        val elapsedMs = (SystemClock.elapsedRealtime() - startedAtMs).coerceAtLeast(0L)
        Log.i(
            "DroidPyRuntimeStartup",
            "phase=$phase elapsedMs=$elapsedMs thread=${Thread.currentThread().name}"
        )
    }

    fun clearSessionLogs() {
        synchronized(TermuxRuntimeManager::class.java) { retainedBridge }?.clearSessionLogs()
    }

    /**
     * Keep the Python working directory inside this app's private sandbox and
     * explicitly restore owner-only access. A directory can exist while lacking
     * the execute bit required for ProcessBuilder to chdir into it (EACCES).
     * Never delete or replace an existing workspace: it may contain user files.
     */
    private fun ensureWorkspaceDirectory() {
        val filesRoot = appContext.filesDir
        try {
            android.system.Os.chmod(filesRoot.absolutePath, android.system.OsConstants.S_IRWXU)
        } catch (error: Exception) {
            throw IllegalStateException(
                "Cannot access DroidPy private files directory: ${filesRoot.absolutePath}",
                error
            )
        }
        if (!filesRoot.isDirectory || !filesRoot.canRead() || !filesRoot.canWrite() || !filesRoot.canExecute()) {
            throw IllegalStateException(
                "DroidPy private files directory is not accessible: ${filesRoot.absolutePath}"
            )
        }

        if (!workspaceDir.exists() && !workspaceDir.mkdirs() && !workspaceDir.isDirectory) {
            throw IllegalStateException(
                "Cannot create Python workspace: ${workspaceDir.absolutePath}"
            )
        }
        if (java.nio.file.Files.isSymbolicLink(workspaceDir.toPath())) {
            throw IllegalStateException("Python workspace must not be a symbolic link")
        }
        try {
            android.system.Os.chmod(workspaceDir.absolutePath, android.system.OsConstants.S_IRWXU)
        } catch (error: Exception) {
            throw IllegalStateException(
                "Cannot repair Python workspace permissions: ${workspaceDir.absolutePath}",
                error
            )
        }
        if (!workspaceDir.isDirectory || !workspaceDir.canRead() ||
            !workspaceDir.canWrite() || !workspaceDir.canExecute()
        ) {
            throw IllegalStateException(
                "Python workspace is not readable, writable and searchable: ${workspaceDir.absolutePath}"
            )
        }

        // Verify real create/delete access instead of trusting File.canWrite alone.
        val probe = File(workspaceDir, ".droidpy-write-test-${android.os.Process.myPid()}")
        try {
            if (!probe.createNewFile()) {
                throw IllegalStateException("Python workspace write test could not create a file")
            }
        } catch (error: Exception) {
            throw IllegalStateException(
                "Python workspace is not writable: ${workspaceDir.absolutePath}",
                error
            )
        } finally {
            probe.delete()
        }
    }

    private fun preparePrefix() {
        val preparationStartedAtMs = SystemClock.elapsedRealtime()
        val workspaceStartedAtMs = SystemClock.elapsedRealtime()
        ensureWorkspaceDirectory()
        logStartupPhase("workspacePreparation", workspaceStartedAtMs)
        val marker = File(usrDir, ".droidpy_bootstrap_ok")
        val hasExistingInstall = marker.exists() ||
            File(usrDir, "var/lib/dpkg/status").exists() ||
            File(usrDir, "bin/apt-get").exists() ||
            File(usrDir, "bin/python").exists() ||
            File(usrDir, "bin/python3").exists() ||
            File(usrDir, "bin/dash").exists() ||
            File(usrDir, "bin/bash").exists()
        val hasExistingUsrData = usrDir.exists() && (
            !usrDir.isDirectory || usrDir.listFiles()?.isNotEmpty() != false
        )
        val prefixRepairStartedAtMs = SystemClock.elapsedRealtime()
        if (!hasExistingInstall && !hasExistingUsrData) {
            extractTermuxBootstrap(usrDir)
            logStartupPhase("prefixBootstrapExtraction", prefixRepairStartedAtMs)
        } else {
            repairTermuxRuntime(usrDir)
            logStartupPhase("prefixRepair", prefixRepairStartedAtMs)
        }
        val shellCheckStartedAtMs = SystemClock.elapsedRealtime()
        val shellReady = listOf("bash", "sh", "dash").any {
            val shell = File(usrDir, "bin/$it")
            shell.isFile && shell.canExecute()
        }
        if (!shellReady) {
            throw IllegalStateException("Termux bootstrap is incomplete: no executable shell was found")
        }
        logStartupPhase("shellReadinessCheck", shellCheckStartedAtMs)
        logStartupPhase("preparePrefixTotal", preparationStartedAtMs)
    }

    private fun loadOrCreateBridgeToken(): String {
        val tokenFile = File(appContext.filesDir, "droidpy_bridge_token")
        val existing = try {
            tokenFile.readText(Charsets.US_ASCII).trim()
        } catch (_: Exception) {
            ""
        }
        if (Regex("^[a-fA-F0-9]{64}$").matches(existing)) return existing.lowercase()
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        val token = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val temp = File(appContext.filesDir, "droidpy_bridge_token.tmp")
        try {
            temp.writeText(token, Charsets.US_ASCII)
            if (!temp.renameTo(tokenFile)) {
                tokenFile.writeText(token, Charsets.US_ASCII)
                temp.delete()
            }
        } catch (error: Exception) {
            temp.delete()
            throw IllegalStateException("Unable to persist the per-install bridge token", error)
        }
        return token
    }

    companion object {
        private const val TAG = "DroidPyRuntime"
        @Volatile private var retainedBridge: EmbeddedTermuxBridge? = null
        @Volatile private var retainedTerminalHost: NativeTerminalHost? = null
    }

    private fun extractTermuxBootstrap(usrDir: File) {
        val tempDir = File(appContext.filesDir, "usr_tmp").apply {
            deleteRecursively()
            mkdirs()
        }
        val tempCanonical = tempDir.canonicalPath
        appContext.assets.open("bootstrap-aarch64.zip").use { input ->
            ZipInputStream(input).use { zis ->
                var entry = zis.nextEntry
                val symlinks = mutableListOf<Pair<String, String>>()
                while (entry != null) {
                    if (entry.name == "SYMLINKS.txt") {
                        val content = zis.bufferedReader().readText()
                        content.lines().filter { it.contains("←") }.forEach { line ->
                            val parts = line.split("←")
                            if (parts.size == 2) symlinks.add(parts[0] to parts[1])
                        }
                    } else {
                        val outFile = TermuxBootstrapPathGuard.resolveArchiveEntry(tempDir, entry.name)
                        if (outFile == tempDir && !entry.isDirectory) {
                            throw IllegalStateException("Termux bootstrap archive contains an invalid root file entry")
                        }
                        if (entry.isDirectory) {
                            outFile.mkdirs()
                        } else {
                            outFile.parentFile?.mkdirs()
                            outFile.outputStream().use { zis.copyTo(it) }
                            if (entry.name.startsWith("bin/") || entry.name.startsWith("libexec/") || entry.name.startsWith("lib/")) {
                                outFile.setExecutable(true, false)
                            }
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
                symlinks.forEach { (target, linkPath) ->
                    val fixedTarget = when {
                        target.startsWith("/data/data/com.termux/files/usr/") ->
                            usrDir.absolutePath + target.removePrefix("/data/data/com.termux/files/usr")
                        target == "/data/data/com.termux/files/usr" ->
                            usrDir.absolutePath
                        else -> target
                    }
                    val link = TermuxBootstrapPathGuard.resolveSymlinkPath(tempDir, linkPath)
                    require(link.parentFile?.let { it.isDirectory || it.mkdirs() } == true) {
                        "Unable to prepare Termux bootstrap symlink parent: $linkPath"
                    }
                    TermuxBootstrapPathGuard.verifySymlinkParent(tempDir, link)
                    try {
                        android.system.Os.symlink(fixedTarget, link.absolutePath)
                    } catch (error: Exception) {
                        throw IllegalStateException(
                            "Unable to create Termux bootstrap symlink $linkPath -> $fixedTarget",
                            error
                        )
                    }
                }
            }
        }
        if (usrDir.exists()) {
            usrDir.deleteRecursively()
        }
        if (!tempDir.renameTo(usrDir)) {
            tempDir.copyRecursively(usrDir, overwrite = true)
            tempDir.deleteRecursively()
        }
        repairTermuxRuntime(usrDir)
        try {
            File(usrDir, ".droidpy_bootstrap_ok").writeText("1")
        } catch (_: Exception) {
        }
    }

    private fun repairTermuxRuntime(usrDir: File) {
        val repairStartedAtMs = SystemClock.elapsedRealtime()
        val binDir = File(usrDir, "bin").apply { mkdirs() }
        // Reassert execute/search permissions on every ancestor as well as the
        // shell file. File.canExecute() checks only the target mode bits and can
        // report true while execve still fails because a parent directory cannot
        // be traversed after restore/copy operations.
        try {
            android.system.Os.chmod(usrDir.absolutePath, 0x1C0) // 0700
            android.system.Os.chmod(binDir.absolutePath, 0x1ED) // 0755
        } catch (error: Exception) {
            throw IllegalStateException("Cannot repair Termux prefix directory permissions", error)
        }
        val shFile = File(binDir, "sh")
        if (!shFile.exists()) {
            val shTarget = listOf("dash", "bash", "mksh", "busybox")
                .map { File(binDir, it) }
                .firstOrNull { it.exists() }
            if (shTarget != null) {
                try {
                    if (shFile.exists() || java.nio.file.Files.isSymbolicLink(shFile.toPath())) {
                        shFile.delete()
                    }
                    android.system.Os.symlink(shTarget.name, shFile.absolutePath)
                } catch (_: Exception) {
                }
            }
        }
        val legacyPrefix = "/data/data/com.termux/files/usr"
        fun healSymlinksRecursive(dir: File, depth: Int) {
            if (depth > 5 || !dir.isDirectory) return
            dir.listFiles()?.forEach { f ->
                try {
                    val p = f.toPath()
                    if (java.nio.file.Files.isSymbolicLink(p)) {
                        val target = android.system.Os.readlink(f.absolutePath)
                        if (target.startsWith("$legacyPrefix/")) {
                            val fixed = usrDir.absolutePath + target.removePrefix(legacyPrefix)
                            f.delete()
                            android.system.Os.symlink(fixed, f.absolutePath)
                        } else if (target == legacyPrefix) {
                            f.delete()
                            android.system.Os.symlink(usrDir.absolutePath, f.absolutePath)
                        }
                    } else if (f.isDirectory) {
                        healSymlinksRecursive(f, depth + 1)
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
        ).forEach { healSymlinksRecursive(it, 0) }
        logStartupPhase("prefixSymlinkRepair", repairStartedAtMs)
        val configRepairStartedAtMs = SystemClock.elapsedRealtime()
        val libDir = File(usrDir, "lib")
        val prefix = usrDir.absolutePath
        libDir.listFiles()?.filter { it.isDirectory && it.name.startsWith("python3.") }?.forEach { pyLib ->
            pyLib.listFiles()?.forEach { f ->
                try {
                    if (f.isFile && f.name.startsWith("_sysconfigdata") && f.name.endsWith(".py")) {
                        val txt = f.readText(Charsets.UTF_8)
                        if (txt.contains(legacyPrefix)) {
                            f.writeText(txt.replace(legacyPrefix, prefix), Charsets.UTF_8)
                        }
                    } else if (f.isDirectory && f.name.startsWith("config-")) {
                        val mk = File(f, "Makefile")
                        if (mk.isFile) {
                            val txt = mk.readText(Charsets.UTF_8)
                            if (txt.contains(legacyPrefix)) {
                                mk.writeText(txt.replace(legacyPrefix, prefix), Charsets.UTF_8)
                            }
                        }
                    }
                } catch (_: Exception) {
                }
            }
        }
        File(libDir, "pkgconfig").listFiles()?.forEach { pc ->
            if (pc.isFile && pc.name.endsWith(".pc")) {
                try {
                    val txt = pc.readText(Charsets.UTF_8)
                    if (txt.contains(legacyPrefix)) {
                        pc.writeText(txt.replace(legacyPrefix, prefix), Charsets.UTF_8)
                    }
                } catch (_: Exception) {
                }
            }
        }
        logStartupPhase("prefixConfigRepair", configRepairStartedAtMs)
        val permissionRepairStartedAtMs = SystemClock.elapsedRealtime()
        // ZipInputStream does not preserve Unix mode bits. The first bootstrap
        // extraction marks bin/* executable, but the copyRecursively fallback and
        // upgrades can leave usr/bin/sh (or dash/bash) without +x. Repair every
        // regular command in bin on every launch; never chmod symlink entries.
        binDir.listFiles()?.forEach { command ->
            try {
                if (!java.nio.file.Files.isSymbolicLink(command.toPath()) && command.isFile) {
                    command.setReadable(true, false)
                    command.setExecutable(true, false)
                }
            } catch (_: Exception) {
            }
        }
        binDir.setReadable(true, false)
        binDir.setExecutable(true, false)

        // Official bootstrap applets are often symlinks in bin/ (mkdir/touch -> coreutils).
        // Repair the resolved in-prefix target, not just the symlink inode.
        val prefixCanonical = try { usrDir.canonicalFile } catch (_: Exception) { usrDir.absoluteFile }
        val commandNames = listOf(
            "sh", "bash", "dash", "mkdir", "touch", "apt", "apt-get", "dpkg",
            "coreutils", "busybox", "find", "chmod", "ln", "cp", "mv", "rm",
            "tar", "gzip", "xz", "bzip2", "python", "python3"
        )
        // A command symlink can resolve into a nested directory such as
        // usr/libexec/<package>/... . Fixing only the ELF file and the top-level
        // libexec directory is insufficient: every parent must be searchable
        // (x bit) or execve returns EACCES even when the target itself is 0755.
        fun repairExecutablePath(target: File) {
            var current: File? = target.canonicalFile
            val prefixPath = prefixCanonical.absolutePath
            while (current != null) {
                val path = current.absolutePath
                if (path != prefixPath && !path.startsWith(prefixPath + File.separator)) break
                if (current.isDirectory) {
                    android.system.Os.chmod(path, 0x1ED) // 0755
                } else if (current.isFile) {
                    android.system.Os.chmod(path, 0x1ED) // 0755
                }
                if (path == prefixPath) break
                current = current.parentFile
            }
        }
        commandNames.forEach { name ->
            val command = File(binDir, name)
            try {
                if (command.exists()) {
                    val target = command.canonicalFile
                    val insidePrefix = target.absolutePath.startsWith(prefixCanonical.absolutePath + File.separator)
                    if (insidePrefix && target.isFile) repairExecutablePath(target)
                    val stat = if (target.exists()) android.system.Os.stat(target.absolutePath) else null
                    val parentModes = generateSequence(target.parentFile) { it.parentFile }
                        .takeWhile { it.absolutePath.startsWith(prefixCanonical.absolutePath) }
                        .joinToString(",") { parent ->
                            runCatching {
                                "${parent.name}=${Integer.toOctalString(android.system.Os.stat(parent.absolutePath).st_mode)}"
                            }.getOrDefault("${parent.name}=unreadable")
                        }
                    android.util.Log.i(
                        TAG,
                        "Command permission probe name=$name link=${command.absolutePath} target=${target.absolutePath} insidePrefix=$insidePrefix mode=${stat?.st_mode?.let { Integer.toOctalString(it) } ?: "missing"} parents=[$parentModes] canExecute=${command.canExecute()} accessX=${runCatching { android.system.Os.access(command.absolutePath, android.system.OsConstants.X_OK) }.getOrDefault(false)}"
                    )
                } else {
                    android.util.Log.w(TAG, "Command permission probe name=$name missing link=${command.absolutePath}")
                }
            } catch (error: Exception) {
                android.util.Log.w(TAG, "Command permission repair failed name=$name", error)
            }
        }

        // Keep executable-bearing directory ancestors searchable after copy/restore.
        listOf(File(usrDir, "bin"), File(usrDir, "libexec"), File(usrDir, "lib")).forEach { dir ->
            try {
                if (dir.isDirectory) android.system.Os.chmod(dir.absolutePath, 0x1ED)
            } catch (error: Exception) {
                android.util.Log.w(TAG, "Command directory permission repair failed path=${dir.absolutePath}", error)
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
                } catch (_: Exception) {
                }
            }
            val py = File(binDir, "python")
            if (!py.exists()) {
                try {
                    if (java.nio.file.Files.isSymbolicLink(py.toPath())) py.delete()
                    android.system.Os.symlink("python3", py.absolutePath)
                } catch (_: Exception) {
                }
            }
        }
        // Normalize directory & cert bundle permissions inside usrDir to prevent Errno 13 Permission denied
        fun fixReadableTree(dir: File, depth: Int) {
            if (depth > 8 || !dir.isDirectory) return
            dir.setReadable(true, false)
            dir.setExecutable(true, false)
            dir.listFiles()?.forEach { child ->
                try {
                    if (java.nio.file.Files.isSymbolicLink(child.toPath())) return@forEach
                    if (child.isDirectory) {
                        fixReadableTree(child, depth + 1)
                    } else {
                        child.setReadable(true, false)
                    }
                } catch (_: Exception) {
                }
            }
        }
        listOf(
            File(usrDir, "etc"),
            File(usrDir, "tmp"),
            File(usrDir, "share/ca-certificates")
        ).forEach { fixReadableTree(it, 0) }
        logStartupPhase("prefixPermissionRepair", permissionRepairStartedAtMs)

        // File.canExecute()/access(X_OK) only report mode/permission checks; they
        // do not prove that Android will allow execve from this app-private mount.
        // Capture the effective mount options and SELinux domain, then actually
        // launch the exact binaries used by pkg. This distinguishes a bad wrapper
        // from noexec/SELinux/loader failures without touching the installed prefix.
        fun matchingMount(path: String): String {
            return try {
                val normalized = path.replace(" ", "\\040")
                File("/proc/self/mountinfo").readLines()
                    .mapNotNull { line ->
                        val fields = line.split(" ")
                        val mountPoint = fields.getOrNull(4) ?: return@mapNotNull null
                        if (normalized == mountPoint || normalized.startsWith(mountPoint.trimEnd('/') + "/")) {
                            val separator = fields.indexOf("-")
                            val options = fields.getOrNull(5).orEmpty()
                            val fs = fields.getOrNull(separator + 1).orEmpty()
                            val source = fields.getOrNull(separator + 2).orEmpty()
                            Triple(mountPoint.length, "$mountPoint options=$options fs=$fs source=$source", line)
                        } else null
                    }
                    .maxByOrNull { it.first }
                    ?.second ?: "no matching mount entry"
            } catch (error: Exception) {
                "mountinfo unavailable: ${error.javaClass.simpleName}: ${error.message}"
            }
        }
        val selinuxDomain = runCatching {
            File("/proc/self/attr/current").readText().trim()
        }.getOrDefault("unavailable")
        android.util.Log.i(
            TAG,
            "Exec environment filesDir=${appContext.filesDir.absolutePath} usr=${usrDir.absolutePath} " +
                "mount=${matchingMount(usrDir.absolutePath)} selinux=$selinuxDomain"
        )

        listOf("mkdir", "touch", "apt-get").forEach { name ->
            val execProbeStartedAtMs = SystemClock.elapsedRealtime()
            val link = File(binDir, name)
            if (!link.exists()) {
                android.util.Log.w(TAG, "Real exec probe skipped name=$name reason=missing path=${link.absolutePath}")
                return@forEach
            }
            val executable = try { link.canonicalFile } catch (_: Exception) { link }
            val output = File(appContext.cacheDir, "droidpy-exec-probe-$name-${android.os.Process.myPid()}.log")
            try {
                val process = ProcessBuilder(executable.absolutePath, "--version")
                    .redirectErrorStream(true)
                    .redirectOutput(output)
                    .start()
                val completed = process.waitFor(4, java.util.concurrent.TimeUnit.SECONDS)
                if (!completed) {
                    process.destroyForcibly()
                    process.waitFor(1, java.util.concurrent.TimeUnit.SECONDS)
                }
                val detail = runCatching { output.readText(Charsets.UTF_8).take(1200) }.getOrDefault("")
                    .replace("\\n", " ").replace("\\r", " ")
                android.util.Log.i(
                    TAG,
                    "Real exec probe name=$name target=${executable.absolutePath} completed=$completed " +
                        "exit=${if (completed) process.exitValue() else "timeout"} output=$detail"
                )
            } catch (error: Exception) {
                android.util.Log.e(
                    TAG,
                    "Real exec probe FAILED name=$name target=${executable.absolutePath} " +
                        "error=${error.javaClass.name}: ${error.message}",
                    error
                )
            } finally {
                output.delete()
                logStartupPhase("prefixRealExecProbe:$name", execProbeStartedAtMs)
            }
        }

        // The shell is the process entry point for every command, including
        // first-run pkg install and editor execution. Fail early with a precise
        // diagnostic instead of letting ProcessBuilder return EACCES later.
        val shell = listOf("sh", "dash", "bash", "mksh", "busybox")
            .map { File(binDir, it) }
            .firstOrNull { it.isFile && it.canExecute() }
        if (shell != null) {
            try {
                val target = shell.canonicalFile
                android.system.Os.chmod(target.absolutePath, 0x1ED) // 0755
                val stat = android.system.Os.stat(target.absolutePath)
                val parentStat = android.system.Os.stat(usrDir.absolutePath)
                android.util.Log.i(
                    "DroidPyRuntime",
                    "Shell exec probe metadata path=${target.absolutePath} mode=${Integer.toOctalString(stat.st_mode)} prefixMode=${Integer.toOctalString(parentStat.st_mode)} accessX=${android.system.Os.access(target.absolutePath, android.system.OsConstants.X_OK)}"
                )
            } catch (error: Exception) {
                android.util.Log.e("DroidPyRuntime", "Shell exec metadata probe failed", error)
            }
        }
        if (shell == null) {
            throw IllegalStateException(
                "Termux shell is not executable: " +
                    listOf("sh", "dash", "bash").joinToString { name ->
                        val file = File(binDir, name)
                        "$name(exists=${file.exists()}, executable=${file.canExecute()})"
                    }
            )
        }
        libDir.listFiles()?.filter { it.isDirectory && it.name.startsWith("python3.") }?.forEach { pyLib ->
            pyLib.setReadable(true, false)
            pyLib.setExecutable(true, false)
            listOf(File(pyLib, "site-packages/certifi"), File(pyLib, "site-packages/pip/_vendor/certifi")).forEach { certDir ->
                fixReadableTree(certDir, 0)
            }
        }
        logStartupPhase("prefixRepairTotal", repairStartedAtMs)
    }

}
