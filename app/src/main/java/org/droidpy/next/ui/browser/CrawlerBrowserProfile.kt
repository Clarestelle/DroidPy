package org.droidpy.next.ui.browser

import android.content.Context
import android.os.Looper
import android.util.Log
import android.webkit.CookieManager
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewFeature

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

    data class Session(
        val name: String,
        val pendingCleanupFailures: Int
    )

    fun begin(context: Context): Session {
        check(isSupported()) {
            "目前的 Android System WebView 不支援獨立瀏覽資料區。為避免沿用舊登入資料，請先更新 Android System WebView。"
        }

        val pendingFailures = retryPending(context)
        // A stable profile preserves cookies and Web Storage after WebView
        // destruction and across app restarts. It is deliberately not disposable.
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
        Log.i(TAG, "App-exit browser cleanup journal saved=$saved")
        return saved
    }

    /** Called only after the owning Activity is genuinely finishing. */
    fun cleanupForAppExit(context: Context): Boolean {
        if (!isSupported()) {
            Log.i(TAG, "App-exit browser cleanup skipped reason=multi_profile_unsupported")
            return true
        }
        prepareForAppExit(context)
        return try {
            val store = ProfileStore.getInstance()
            if (store.getProfile(PROFILE_NAME) != null) {
                store.deleteProfile(PROFILE_NAME)
            }
            removePending(context, PROFILE_NAME)
            Log.i(TAG, "App-exit browser profile deleted profile=$PROFILE_NAME")
            true
        } catch (error: Exception) {
            Log.w(TAG, "App-exit browser profile cleanup deferred to next launch", error)
            false
        }
    }

    /** Retry an interrupted exit cleanup even if the browser is not opened again. */
    fun recoverPendingCleanup(context: Context): Int {
        if (!isSupported()) return 0
        val failures = retryPending(context)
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
        val pending = readPending(context)
        if (pending.isEmpty()) return 0

        val store = ProfileStore.getInstance()
        var failures = 0
        pending.forEach { profileName ->
            try {
                store.deleteProfile(profileName)
                removePending(context, profileName)
                Log.i(TAG, "Pending browser profile cleanup completed profile=$profileName")
            } catch (error: Exception) {
                failures++
                Log.w(TAG, "Pending browser profile cleanup will be retried: $profileName", error)
            }
        }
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
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putStringSet(PENDING_KEY, pending)
            .commit()
    }
}
