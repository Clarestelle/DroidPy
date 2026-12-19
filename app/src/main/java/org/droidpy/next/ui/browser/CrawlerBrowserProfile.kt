package org.droidpy.next.ui.browser

import android.content.Context
import android.os.Looper
import android.util.Log
import android.webkit.CookieManager
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewFeature
import org.droidpy.next.DroidPyLogStore

/**
 * Owns DroidPy's persistent, isolated crawler-browser profile.
 *
 * The same profile is reused by the interactive WebView and the native bridge,
 * so URL-scoped CookieManager lookups see the exact cookies created by login.
 * The default WebView profile remains completely separate.
 */
internal object CrawlerBrowserProfile {
    private const val TAG = "DroidPyBrowserProfile"
    private const val PREFS_NAME = "droidpy_crawler_browser"
    private const val PENDING_KEY = "pending_profile_cleanup"
    private const val PROFILE_PREFIX = "droidpy-crawler-"
    internal const val PROFILE_NAME = "droidpy-crawler-session"

    private fun trace(context: Context, level: String, event: String, details: String = "") {
        DroidPyLogStore.append(context, "BrowserCleanup", level, "event=$event $details".trim())
    }

    data class Session(
        val name: String,
        val pendingCleanupFailures: Int
    )

    fun begin(context: Context): Session {
        check(isSupported()) {
            "目前的 Android System WebView 不支援獨立瀏覽資料區。為避免沿用舊登入資料，請先更新 Android System WebView。"
        }

        // Never recreate the crawler profile while an earlier exit cleanup is
        // still pending. Otherwise stale cookies and Web Storage could be reused.
        val pendingFailures = runCatching { retryPending(context) }
            .getOrElse { error ->
                trace(context, "ERROR", "begin_recovery_failed", "type=${error.javaClass.simpleName}")
                Log.w(TAG, "Startup browser cleanup could not be verified", error)
                1
            }
        trace(context, if (pendingFailures == 0) "INFO" else "WARN", "begin_recovery_finished", "failures=$pendingFailures")
        check(pendingFailures == 0) {
            "上次工作階段的瀏覽資料尚未清理完成，已暫停開啟瀏覽器；請重新啟動 DroidPy 再試一次。"
        }

        // A stable profile is retained during ordinary app use and removed only
        // after a true exit, on the next app launch.
        ProfileStore.getInstance().getOrCreateProfile(PROFILE_NAME).cookieManager
            .setAcceptCookie(true)
        return Session(PROFILE_NAME, pendingFailures)
    }

    /**
     * ProfileStore lookup is UI-thread-only. CookieManager itself supports
     * cross-thread access, so callers may retain the returned manager afterward.
     */
    fun cookieManager(): CookieManager? {
        check(Looper.myLooper() == Looper.getMainLooper()) {
            "Crawler Profile must be resolved on the main thread"
        }
        if (!isSupported()) return null
        return ProfileStore.getInstance().getProfile(PROFILE_NAME)?.cookieManager
    }

    fun isSupported(): Boolean =
        WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)

    /**
     * Persist the cleanup intent before the Activity is finished. If Android
     * kills the process before onDestroy completes, the next launch retries it.
     */
    fun prepareForAppExit(context: Context): Boolean {
        if (!isSupported()) return true
        val pending = readPending(context)
        pending.add(PROFILE_NAME)
        val saved = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putStringSet(PENDING_KEY, pending)
            .commit()
        trace(context, if (saved) "INFO" else "ERROR", "exit_journal_saved", "saved=$saved pendingCount=${pending.size}")
        Log.i(TAG, "App-exit browser cleanup journal saved=$saved")
        return saved
    }

    /**
     * Run before any browser screen is composed on the next app launch.
     * Failures remain journaled and prevent the crawler profile from reopening.
     */
    fun recoverPendingCleanup(context: Context): Int {
        if (!isSupported()) return 0
        val failures = runCatching { retryPending(context) }
            .getOrElse { error ->
                trace(context, "ERROR", "startup_recovery_failed", "type=${error.javaClass.simpleName}")
                Log.w(TAG, "Startup browser cleanup recovery failed", error)
                1
            }
        trace(context, if (failures == 0) "INFO" else "WARN", "startup_recovery_finished", "failures=$failures")
        Log.i(TAG, "Startup browser cleanup recovery failures=$failures")
        return failures
    }

    /**
     * Legacy cleanup is retained only for profiles created by older builds.
     * The persistent crawler profile must never be deleted during WebView release.
     */
    fun deleteAfterWebViewDestroyed(context: Context, profileName: String): Boolean {
        if (profileName == PROFILE_NAME || !profileName.startsWith(PROFILE_PREFIX)) return false
        return try {
            ProfileStore.getInstance().deleteProfile(profileName)
            removePending(context, profileName)
            true
        } catch (error: Exception) {
            Log.e(TAG, "Legacy profile cleanup request failed; will retry on next browser launch", error)
            false
        }
    }

    private fun retryPending(context: Context): Int {
        check(Looper.myLooper() == Looper.getMainLooper()) {
            "Crawler ProfileStore cleanup must run on the main thread"
        }
        val pending = readPending(context)
        trace(context, "INFO", "retry_started", "pendingCount=${pending.size}")
        if (pending.isEmpty()) return 0

        val store = try {
            ProfileStore.getInstance()
        } catch (error: Exception) {
            trace(context, "ERROR", "profile_store_unavailable", "type=${error.javaClass.simpleName}")
            throw error
        }
        var failures = 0
        pending.forEach { profileName ->
            var stage = "profile_delete"
            try {
                // Do not call getProfile/getOrCreateProfile here. AndroidX forbids
                // deleting a Profile after loading its object into this process.
                // deleteProfile(false) means the named profile does not exist.
                val deleted = store.deleteProfile(profileName)
                stage = "pending_marker_commit"
                removePending(context, profileName)
                trace(
                    context,
                    "INFO",
                    "profile_cleanup_completed",
                    "profile=$profileName deleteRequested=$deleted markerRemoved=true"
                )
                Log.i(TAG, "Pending browser profile cleanup completed profile=$profileName deleted=$deleted")
            } catch (error: Exception) {
                failures++
                trace(
                    context,
                    "ERROR",
                    "profile_cleanup_failed",
                    "profile=$profileName stage=$stage type=${error.javaClass.simpleName}"
                )
                Log.w(TAG, "Pending browser profile cleanup will be retried: $profileName", error)
            }
        }
        trace(context, if (failures == 0) "INFO" else "WARN", "retry_finished", "pendingCount=${pending.size} failures=$failures")
        return failures
    }

    private fun readPending(context: Context): MutableSet<String> {
        val stored = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getStringSet(PENDING_KEY, emptySet())
            .orEmpty()
        return stored.filter { it.startsWith(PROFILE_PREFIX) }.toMutableSet()
    }

    private fun removePending(context: Context, profileName: String) {
        val pending = readPending(context)
        pending.remove(profileName)
        val committed = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putStringSet(PENDING_KEY, pending)
            .commit()
        check(committed) { "Pending browser cleanup marker commit failed" }
    }
}
