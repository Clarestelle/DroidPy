package org.droidpy.next.runtime

import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/**
 * Installs the pinned, pure-Python pip wheel into the selected embedded CPython's purelib.
 * The caller must probe sysconfig.get_path("purelib") in that runtime and verify pip through
 * OfficialPythonRuntimeSession before enabling package operations.
 */
internal class OfficialPythonPipBootstrapper(
    private val filesRoot: File,
    private val connectionFactory: ConnectionFactory = ConnectionFactory { url ->
        (url.openConnection() as? HttpURLConnection)
            ?: throw IOException("pip bootstrap requires HTTP transport")
    }
) {
    fun interface ConnectionFactory {
        fun open(url: URL): HttpURLConnection
    }

    data class Result(val purelib: File, val wheelSha256: String, val installedFiles: Int)

    fun install(runtimePrefix: File, purelibDirectory: File): Result {
        val prefix = runtimePrefix.canonicalFile
        require(prefix.isDirectory) { "Selected CPython prefix is missing" }
        require(!Files.isSymbolicLink(prefix.toPath())) { "Selected CPython prefix cannot be a symbolic link" }

        val purelib = purelibDirectory.canonicalFile
        require(purelib.toPath().startsWith(prefix.toPath()) && purelib != prefix) {
            "CPython purelib must be inside the selected runtime prefix"
        }
        require(!Files.isSymbolicLink(purelibDirectory.toPath())) {
            "CPython purelib cannot be a symbolic link"
        }

        val pipDirectory = File(purelib, "pip")
        val distInfoDirectory = File(purelib, "pip-$PIP_VERSION.dist-info")
        require(!pipDirectory.exists() && !distInfoDirectory.exists()) {
            "A pip installation already exists; verify it before attempting bootstrap"
        }
        require(!Files.isSymbolicLink(pipDirectory.toPath()) &&
            !Files.isSymbolicLink(distInfoDirectory.toPath())) {
            "Existing pip paths cannot be symbolic links"
        }

        val privateRoot = filesRoot.canonicalFile
        require(prefix.toPath().startsWith(privateRoot.toPath())) {
            "Selected CPython prefix is outside app-private storage"
        }
        val tempRoot = File(privateRoot, "tmp/droidpy-pip-bootstrap").apply {
            if (!exists() && !mkdirs()) throw IOException("Unable to create pip bootstrap directory")
        }.canonicalFile
        require(tempRoot.toPath().startsWith(privateRoot.toPath())) {
            "pip bootstrap temporary directory escaped app-private storage"
        }

        val wheel = File(tempRoot, "pip-$PIP_VERSION-py3-none-any.whl")
        val part = File(tempRoot, wheel.name + ".part")
        val stageParent = purelib.parentFile
            ?: throw IllegalArgumentException("CPython purelib has no parent directory")
        if (!stageParent.exists() && !stageParent.mkdirs()) {
            throw IOException("Unable to create CPython purelib parent directory")
        }
        val stage = Files.createTempDirectory(stageParent.toPath(), ".droidpy-pip-stage-").toFile()
        var installedPip = false
        var installedDistInfo = false
        try {
            val digest = downloadWheel(part)
            Files.move(part.toPath(), wheel.toPath(), StandardCopyOption.REPLACE_EXISTING)
            if (!purelib.exists() && !purelib.mkdirs()) {
                throw IOException("Unable to create CPython purelib directory")
            }

            val extractedCount = extractAndValidate(wheel, stage)
            val stagedPip = File(stage, "pip")
            val stagedDistInfo = File(stage, "pip-$PIP_VERSION.dist-info")
            moveDirectory(stagedPip, pipDirectory)
            installedPip = true
            try {
                moveDirectory(stagedDistInfo, distInfoDirectory)
                installedDistInfo = true
            } catch (error: Exception) {
                pipDirectory.deleteRecursively()
                installedPip = false
                throw error
            }
            return Result(purelib, digest, extractedCount)
        } finally {
            if (installedPip && !installedDistInfo) pipDirectory.deleteRecursively()
            try { stage.deleteRecursively() } catch (_: Exception) {}
            try { wheel.delete() } catch (_: Exception) {}
            try { part.delete() } catch (_: Exception) {}
        }
    }

    private fun downloadWheel(destination: File): String {
        destination.delete()
        var connection: HttpURLConnection? = null
        try {
            var current = URL(WHEEL_URL)
            var redirects = 0
            while (true) {
                requireApprovedUrl(current)
                connection = connectionFactory.open(current).apply {
                    instanceFollowRedirects = false
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", "DroidPy-Pip-Bootstrap/1")
                    setRequestProperty("Accept-Encoding", "identity")
                    connect()
                }
                val status = connection.responseCode
                if (status in REDIRECT_CODES) {
                    val location = connection.getHeaderField("Location")
                        ?: throw IOException("pip wheel server returned a redirect without a location")
                    connection.disconnect()
                    connection = null
                    if (++redirects > MAX_REDIRECTS) throw IOException("pip wheel exceeded redirect limit")
                    current = URL(current, location)
                    continue
                }
                if (status != HttpURLConnection.HTTP_OK) {
                    throw IOException("pip wheel download failed with HTTP $status")
                }
                val declaredSize = connection.getHeaderFieldLong("Content-Length", -1L)
                if (declaredSize > MAX_WHEEL_BYTES) throw IOException("pip wheel exceeds size limit")

                val digest = MessageDigest.getInstance("SHA-256")
                var total = 0L
                connection.inputStream.use { input ->
                    destination.outputStream().buffered().use { output ->
                        val buffer = ByteArray(BUFFER_SIZE)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            total += count
                            if (total > MAX_WHEEL_BYTES) throw IOException("pip wheel exceeds size limit")
                            digest.update(buffer, 0, count)
                            output.write(buffer, 0, count)
                        }
                    }
                }
                val actual = digest.digest().joinToString("") { "%02x".format(it) }
                if (actual != WHEEL_SHA256) {
                    throw IOException("pip wheel SHA-256 mismatch; downloaded wheel was discarded")
                }
                return actual
            }
        } catch (error: Exception) {
            destination.delete()
            throw error
        } finally {
            connection?.disconnect()
        }
    }

    internal fun extractAndValidate(wheel: File, stage: File): Int {
        val stageRoot = stage.canonicalFile.toPath()
        var entryCount = 0
        var totalBytes = 0L
        ZipInputStream(FileInputStream(wheel).buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entryCount++
                if (entryCount > MAX_ENTRIES) throw IOException("pip wheel contains too many entries")
                val name = entry.name
                if (name.isBlank() || name.startsWith("/") || name.startsWith("\\") ||
                    name.contains('\\') || name.contains(':')) {
                    throw IOException("pip wheel contains an unsafe path")
                }
                val relative = java.nio.file.Paths.get(name).normalize()
                if (relative.isAbsolute || relative.any { it.toString() == ".." }) {
                    throw IOException("pip wheel contains a path traversal entry")
                }
                val first = relative.getName(0).toString()
                if (first != "pip" && first != "pip-$PIP_VERSION.dist-info") {
                    throw IOException("pip wheel contains an unexpected top-level entry")
                }
                val target = File(stage, relative.toString()).canonicalFile
                if (!target.toPath().startsWith(stageRoot)) {
                    throw IOException("pip wheel entry escaped staging directory")
                }
                if (entry.isDirectory) {
                    if (!target.exists() && !target.mkdirs()) throw IOException("Unable to create wheel directory")
                } else {
                    target.parentFile?.let { if (!it.exists() && !it.mkdirs()) throw IOException("Unable to create wheel parent") }
                    target.outputStream().buffered().use { output ->
                        val buffer = ByteArray(BUFFER_SIZE)
                        while (true) {
                            val count = zip.read(buffer)
                            if (count < 0) break
                            totalBytes += count
                            if (totalBytes > MAX_UNCOMPRESSED_BYTES) {
                                throw IOException("pip wheel uncompressed data exceeds size limit")
                            }
                            output.write(buffer, 0, count)
                        }
                    }
                }
                zip.closeEntry()
            }
        }

        val metadata = File(stage, "pip-$PIP_VERSION.dist-info/METADATA")
        val wheelMetadata = File(stage, "pip-$PIP_VERSION.dist-info/WHEEL")
        if (!metadata.isFile || !wheelMetadata.isFile || !File(stage, "pip/__init__.py").isFile) {
            throw IOException("pip wheel is missing required package metadata")
        }
        val metadataText = metadata.readText(Charsets.UTF_8)
        val name = Regex("(?im)^Name:\\s*pip\\s*$").containsMatchIn(metadataText)
        val version = Regex("(?im)^Version:\\s*$PIP_VERSION\\s*$").containsMatchIn(metadataText)
        val tags = wheelMetadata.readLines(Charsets.UTF_8)
            .filter { it.startsWith("Tag:", ignoreCase = true) }
            .map { it.substringAfter(':').trim() }
        if (!name || !version || "py3-none-any" !in tags) {
            throw IOException("pip wheel metadata does not match the pinned pure-Python release")
        }
        return entryCount
    }

    private fun moveDirectory(source: File, destination: File) {
        if (!source.isDirectory) throw IOException("pip wheel staging directory is missing")
        try {
            Files.move(source.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), destination.toPath())
        }
    }

    private fun requireApprovedUrl(url: URL) {
        require(url.protocol.equals("https", ignoreCase = true) &&
            url.host.equals(APPROVED_HOST, ignoreCase = true) &&
            url.userInfo == null
        ) { "pip wheel URL is outside the approved Python package host" }
    }

    companion object {
        private const val PIP_VERSION = "26.3.1"
        private const val APPROVED_HOST = "files.pythonhosted.org"
        private const val WHEEL_URL = "https://files.pythonhosted.org/packages/81/58/267b69da183283de67d6f1567dca30b7725f556a5a96451a096e426097e4/pip-26.3.1-py3-none-any.whl"
        private const val WHEEL_SHA256 = "5a08f47025d7d2502ca1434017098ba9ad26ab253cbfde8065aa4accc0d22afb"
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 30_000
        private const val BUFFER_SIZE = 32 * 1024
        private const val MAX_WHEEL_BYTES = 10L * 1024L * 1024L
        private const val MAX_UNCOMPRESSED_BYTES = 48L * 1024L * 1024L
        private const val MAX_ENTRIES = 10_000
        private const val MAX_REDIRECTS = 3
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
    }
}
