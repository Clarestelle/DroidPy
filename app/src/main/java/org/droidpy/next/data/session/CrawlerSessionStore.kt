package org.droidpy.next.data.session

import android.content.Context
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Log
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import java.util.concurrent.TimeUnit

internal const val CRAWLER_SESSION_TTL_MILLIS = 7L * 24L * 60L * 60L * 1000L

internal fun isCrawlerSessionExpired(savedAtMillis: Long, nowMillis: Long): Boolean =
    savedAtMillis <= 0L || (nowMillis >= savedAtMillis && nowMillis - savedAtMillis >= CRAWLER_SESSION_TTL_MILLIS)

internal fun crawlerSessionExpiryDelayMillis(savedAtMillis: Long, nowMillis: Long): Long {
    if (savedAtMillis <= 0L || nowMillis >= savedAtMillis &&
        nowMillis - savedAtMillis >= CRAWLER_SESSION_TTL_MILLIS
    ) return 0L
    if (nowMillis < savedAtMillis) return CRAWLER_SESSION_TTL_MILLIS
    return (CRAWLER_SESSION_TTL_MILLIS - (nowMillis - savedAtMillis)).coerceAtLeast(0L)
}

/**
 * A Cookie header may contain multiple cookies with the same name when their
 * Path scopes differ. Keep each name/value pair instead of collapsing to a map.
 */
internal data class CrawlerCookiePair(val name: String, val value: String)

internal fun parseCrawlerCookieHeader(cookieHeader: String): List<CrawlerCookiePair> {
    if (cookieHeader.isBlank()) return emptyList()
    return cookieHeader.split(';').mapNotNull { segment ->
        val item = segment.trim()
        val separator = item.indexOf('=')
        if (separator <= 0) return@mapNotNull null
        val name = item.substring(0, separator).trim()
        if (name.isEmpty()) return@mapNotNull null
        CrawlerCookiePair(name, item.substring(separator + 1).trim())
    }
}

data class CrawlerSessionSummary(val host: String, val savedAtMillis: Long, val cookieCount: Int) {
    val expiresAtMillis: Long
        get() = savedAtMillis + CRAWLER_SESSION_TTL_MILLIS
}

/** Monotonic revision helper shared with JVM tests. */
internal fun nextCrawlerSessionGlobalRevision(currentGlobalRevision: Long, hostRevisions: Collection<Long>): Long {
    val maxHostRevision = hostRevisions.maxOrNull() ?: 0L
    return Math.addExact(Math.addExact(currentGlobalRevision, maxHostRevision), 1L)
}

/**
 * Encrypted crawler sessions live only in this app's Android/data/<package>/files
 * directory. SharedPreferences stores revision counters only, never Cookie or
 * web-storage values. No shared-storage or internal-storage fallback is used.
 */
object CrawlerSessionStore {
    private const val PREFS_NAME = "droidpy_crawler_sessions_v1"
    private const val KEY_ALIAS = "droidpy.crawler.sessions.v1"
    private const val META_PREFIX = "@meta:"
    private const val REVISION_PREFIX = "@revision:"
    private const val GLOBAL_REVISION_KEY = "@global_revision"
    private const val DIRECTORY_NAME = "crawler-sessions"
    private const val FILE_SUFFIX = ".session"
    private const val GCM_TAG_BITS = 128
    private const val IV_BYTES = 12
    private val hostPattern = Regex("[a-z0-9.-]{1,253}")

    private fun preferences(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun sessionDirectory(context: Context): File {
        val directory = context.applicationContext.getExternalFilesDir(DIRECTORY_NAME)
            ?: throw IllegalStateException("DroidPy app-specific Android/data storage is unavailable")
        if (!directory.exists() && !directory.mkdirs()) {
            throw IllegalStateException("Unable to create DroidPy crawler session directory")
        }
        if (!directory.isDirectory) throw IllegalStateException("Crawler session path is not a directory")
        return directory
    }

    private fun sessionFile(context: Context, host: String) =
        AtomicFile(File(sessionDirectory(context), host + FILE_SUFFIX))

    private fun normalizedHost(session: JSONObject): String {
        val host = runCatching { Uri.parse(session.optString("url", "")).host }
            .getOrNull()?.lowercase().orEmpty()
        require(host.matches(hostPattern)) { "Session URL must contain a valid host" }
        return host
    }

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    private fun encrypt(session: JSONObject): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val packed = cipher.iv + cipher.doFinal(session.toString().toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(packed, Base64.NO_WRAP)
    }

    private fun decrypt(encoded: String): JSONObject {
        val packed = Base64.decode(encoded, Base64.NO_WRAP)
        require(packed.size > IV_BYTES) { "Encrypted Session payload is truncated" }
        val iv = packed.copyOfRange(0, IV_BYTES)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
        return JSONObject(String(cipher.doFinal(packed.copyOfRange(IV_BYTES, packed.size)), Charsets.UTF_8))
    }

    private fun writeAtomic(file: AtomicFile, bytes: ByteArray) {
        var output: FileOutputStream? = null
        try {
            output = file.startWrite()
            output.write(bytes)
            file.finishWrite(output)
        } catch (error: Exception) {
            if (output != null) runCatching { file.failWrite(output) }
            throw error
        }
    }

    private fun readEnvelope(file: AtomicFile): JSONObject? =
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) null
        else JSONObject(String(file.readFully(), Charsets.UTF_8))

    private fun writeSessionFile(
        context: Context,
        host: String,
        encoded: String,
        savedAt: Long,
        cookieCount: Int
    ) {
        val envelope = JSONObject()
            .put("host", host)
            .put("encrypted_payload", encoded)
            .put("saved_at", savedAt)
            .put("cookie_count", cookieCount)
        writeAtomic(sessionFile(context, host), envelope.toString().toByteArray(Charsets.UTF_8))
    }

    /**
     * Delete expired encrypted sessions and advance each host revision first,
     * so running Python processes discard any cached copy on their next check.
     * Unreadable envelopes are preserved for safety rather than guessed at.
     */
    @Synchronized
    private fun pruneExpiredSessions(context: Context, nowMillis: Long = System.currentTimeMillis()) {
        val directory = sessionDirectory(context)
        val prefs = preferences(context)
        directory.listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(FILE_SUFFIX) }
            .forEach { file ->
                val host = file.name.removeSuffix(FILE_SUFFIX)
                if (!host.matches(hostPattern)) return@forEach
                val savedAt = runCatching {
                    readEnvelope(AtomicFile(file))?.optLong("saved_at", 0L)
                }.getOrNull() ?: return@forEach
                if (!isCrawlerSessionExpired(savedAt, nowMillis)) return@forEach

                val nextRevision = Math.addExact(prefs.getLong(REVISION_PREFIX + host, 0L), 1L)
                check(prefs.edit().putLong(REVISION_PREFIX + host, nextRevision).commit()) {
                    "Unable to invalidate expired crawler Session revision"
                }
                val atomicFile = AtomicFile(file)
                atomicFile.delete()
                check(!file.exists() && !File(file.path + ".bak").exists()) {
                    "Unable to delete expired crawler Session"
                }
            }
    }

    private fun enqueueExpiry(
        context: Context,
        host: String,
        policy: ExistingWorkPolicy
    ) {
        val normalized = host.trim().lowercase()
        if (!normalized.matches(hostPattern)) return
        val envelope = readEnvelope(sessionFile(context, normalized)) ?: return
        val savedAt = envelope.optLong("saved_at", 0L)
        val delay = crawlerSessionExpiryDelayMillis(savedAt, System.currentTimeMillis())
        val request = OneTimeWorkRequestBuilder<CrawlerSessionExpiryWorker>()
            .setInputData(workDataOf(CrawlerSessionExpiryWorker.KEY_HOST to normalized))
            .setInitialDelay(delay, TimeUnit.MILLISECONDS)
            .build()
        try {
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(CrawlerSessionExpiryWorker.uniqueWorkName(normalized), policy, request)
        } catch (error: Exception) {
            // The encrypted Session is already durable. A scheduling failure must not
            // turn a successful save into a false persistence failure; startup retries it.
            Log.w(
                "CrawlerSessionStore",
                "crawler_session_expiry_schedule_failed type=${error.javaClass.simpleName}"
            )
        }
    }

    /** Rebuild missing expiry jobs after process/app restarts without resetting existing timers. */
    @Synchronized
    fun schedulePendingExpirations(context: Context) {
        list(context).forEach { enqueueExpiry(context, it.host, ExistingWorkPolicy.KEEP) }
    }

    /** Worker entry point: only deletes the exact host if its current saved record is expired. */
    @Synchronized
    internal fun deleteIfExpired(context: Context, host: String, nowMillis: Long = System.currentTimeMillis()): Boolean {
        val normalized = host.trim().lowercase()
        if (!normalized.matches(hostPattern)) return false
        val file = sessionFile(context, normalized)
        val envelope = readEnvelope(file) ?: return false
        val savedAt = envelope.optLong("saved_at", 0L)
        if (!isCrawlerSessionExpired(savedAt, nowMillis)) return false

        val prefs = preferences(context)
        val nextRevision = Math.addExact(prefs.getLong(REVISION_PREFIX + normalized, 0L), 1L)
        check(prefs.edit().putLong(REVISION_PREFIX + normalized, nextRevision).commit()) {
            "Unable to invalidate expired crawler Session revision"
        }
        file.delete()
        check(!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) {
            "Unable to delete expired crawler Session"
        }
        return true
    }

    /**
     * One-time migration from the previous encrypted SharedPreferences format.
     * A legacy secret is removed only after its encrypted file is durably written.
     */
    @Synchronized
    private fun migrateLegacySessions(context: Context) {
        val prefs = preferences(context)
        val legacy = prefs.all.keys.filter { it.matches(hostPattern) }
        if (legacy.isEmpty()) return
        val directory = sessionDirectory(context)
        legacy.forEach { host ->
            val encoded = prefs.getString(host, null) ?: return@forEach
            val target = AtomicFile(File(directory, host + FILE_SUFFIX))
            if (!target.baseFile.exists()) {
                val metadata = runCatching {
                    JSONObject(prefs.getString(META_PREFIX + host, "{}") ?: "{}")
                }.getOrDefault(JSONObject())
                val session = runCatching { decrypt(encoded) }.getOrNull()
                if (session == null || runCatching { normalizedHost(session) }.getOrNull() != host) {
                    // Preserve unreadable legacy data rather than silently destroying it.
                    return@forEach
                }
                writeSessionFile(
                    context,
                    host,
                    encoded,
                    metadata.optLong("saved_at", 0L),
                    metadata.optInt("cookie_count", session.optJSONObject("cookies")?.length() ?: 0)
                )
            }
            check(prefs.edit().remove(host).remove(META_PREFIX + host).commit()) {
                "Unable to finish legacy crawler Session migration"
            }
        }
    }

    @Synchronized
    fun save(context: Context, session: JSONObject): String {
        val host = normalizedHost(session)
        migrateLegacySessions(context)
        pruneExpiredSessions(context)
        val prefs = preferences(context)
        val nextRevision = Math.addExact(prefs.getLong(REVISION_PREFIX + host, 0L), 1L)
        check(prefs.edit().putLong(REVISION_PREFIX + host, nextRevision).commit()) {
            "Unable to update crawler Session revision"
        }
        val cookieHeader = session.optString("cookie_header", "")
        val cookieCount = if (cookieHeader.isNotBlank()) parseCrawlerCookieHeader(cookieHeader).size
            else session.optJSONArray("cookie_pairs")?.length()
                ?: session.optJSONObject("cookies")?.length() ?: 0
        writeSessionFile(context, host, encrypt(session), System.currentTimeMillis(), cookieCount)
        enqueueExpiry(context, host, ExistingWorkPolicy.REPLACE)
        return host
    }

    @Synchronized
    fun saveIfRevision(context: Context, session: JSONObject, expectedHost: String, expectedRevision: Long): String? {
        val host = runCatching { normalizedHost(session) }.getOrNull() ?: return null
        if (host != expectedHost.trim().lowercase() || revision(context, host) != expectedRevision) return null
        return save(context, session)
    }

    @Synchronized
    fun load(context: Context, host: String): JSONObject? {
        migrateLegacySessions(context)
        pruneExpiredSessions(context)
        val normalized = host.trim().lowercase()
        if (!normalized.matches(hostPattern)) return null
        val file = sessionFile(context, normalized)
        return try {
            val envelope = readEnvelope(file) ?: return null
            require(envelope.optString("host") == normalized) { "Session host mismatch" }
            val session = decrypt(envelope.getString("encrypted_payload"))
            session.takeIf { normalizedHost(it) == normalized }
        } catch (_: Exception) {
            runCatching { file.delete() }
            null
        }
    }

    /** Exposes only host, save time and cookie count; never secret values. */
    @Synchronized
    fun list(context: Context): List<CrawlerSessionSummary> {
        migrateLegacySessions(context)
        pruneExpiredSessions(context)
        return sessionDirectory(context).listFiles()
            .orEmpty()
            .filter { it.isFile && it.name.endsWith(FILE_SUFFIX) }
            .mapNotNull { file ->
                val host = file.name.removeSuffix(FILE_SUFFIX)
                if (!host.matches(hostPattern)) return@mapNotNull null
                runCatching {
                    val envelope = readEnvelope(AtomicFile(file)) ?: return@mapNotNull null
                    val session = decrypt(envelope.getString("encrypted_payload"))
                    if (envelope.optString("host") != host || normalizedHost(session) != host) return@mapNotNull null
                    CrawlerSessionSummary(
                        host,
                        envelope.optLong("saved_at", 0L),
                        envelope.optInt("cookie_count", session.optJSONObject("cookies")?.length() ?: 0)
                    )
                }.getOrNull()
            }.sortedByDescending { it.savedAtMillis }
    }

    /** Monotonic host/global revision used by running Python processes to invalidate caches. */
    @Synchronized
    fun revision(context: Context, host: String): Long {
        migrateLegacySessions(context)
        pruneExpiredSessions(context)
        val prefs = preferences(context)
        val normalized = host.trim().lowercase()
        return prefs.getLong(GLOBAL_REVISION_KEY, 0L) +
            if (normalized.matches(hostPattern)) prefs.getLong(REVISION_PREFIX + normalized, 0L) else 0L
    }

    @Synchronized
    fun delete(context: Context, host: String): Boolean {
        migrateLegacySessions(context)
        val normalized = host.trim().lowercase()
        if (!normalized.matches(hostPattern)) return false
        val prefs = preferences(context)
        val nextRevision = Math.addExact(prefs.getLong(REVISION_PREFIX + normalized, 0L), 1L)
        check(prefs.edit().putLong(REVISION_PREFIX + normalized, nextRevision).commit()) {
            "Unable to update crawler Session revision"
        }
        val file = sessionFile(context, normalized)
        return runCatching { file.delete(); !file.baseFile.exists() }.getOrDefault(false)
    }

    @Synchronized
    fun clearAll(context: Context): Boolean {
        migrateLegacySessions(context)
        val prefs = preferences(context)
        val currentGlobalRevision = prefs.getLong(GLOBAL_REVISION_KEY, 0L)
        val hostRevisions = prefs.all.entries
            .asSequence()
            .filter { it.key.startsWith(REVISION_PREFIX) }
            .mapNotNull { it.value as? Long }
            .toList()
        val nextRevision = nextCrawlerSessionGlobalRevision(currentGlobalRevision, hostRevisions)
        val directory = sessionDirectory(context)
        val files = directory.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(FILE_SUFFIX) }
        val deleted = files.all { runCatching { AtomicFile(it).delete(); !it.exists() }.getOrDefault(false) }
        if (!deleted) return false
        val cleared = prefs.edit().clear().putLong(GLOBAL_REVISION_KEY, nextRevision).commit()
        if (cleared) runCatching {
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (keyStore.containsAlias(KEY_ALIAS)) keyStore.deleteEntry(KEY_ALIAS)
        }
        return cleared
    }
}
