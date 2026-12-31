package app.conduit.android.launch

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.content.pm.ShortcutManagerCompat
import app.conduit.android.data.MiniAppParse
import app.conduit.android.data.MiniAppRecord
import app.conduit.android.data.MiniAppStore
import app.conduit.android.data.MiniAppStore.Leftover
import app.conduit.android.data.tr

/**
 * Finishes removing mini apps: greys out the home-screen icon and clears the
 * page's web storage. Each removed app stays on a persisted list
 * ([MiniAppStore.leftovers]) until both steps succeed, and the list is
 * retried every time Conduit starts, so a failure is never silently dropped.
 */
object MiniAppCleanup {
    private const val SHORTCUT_PREFIX = "mini-app:"
    private const val WIPE_TIMEOUT_MS = 10_000L

    /**
     * Clears one origin's storage from inside it, calling back with true when
     * the page reported success. Replaceable in tests (Robolectric has no real
     * WebView).
     */
    @Volatile
    var wipeStorage: (Context, String, (Boolean) -> Unit) -> Unit = ::wipeInWebView

    /** Replaceable in tests: true when the launcher icon was disabled (or there was none to disable). */
    @Volatile
    var disableShortcut: (Context, String) -> Boolean = { context, id ->
        runCatching {
            ShortcutManagerCompat.disableShortcuts(context, listOf(SHORTCUT_PREFIX + id), tr("This app was removed"))
        }.isSuccess
    }

    /** Replaceable in tests: re-enables the icon of a successor saved while the old one was being disabled. */
    @Volatile
    var restoreShortcut: (Context, MiniAppRecord) -> Unit = { context, record ->
        runCatching { ShortcutManagerCompat.enableShortcuts(context, listOf(MiniAppActivity.shortcut(context, record))) }
    }

    /**
     * Removes the app. False when nothing changed (the removal couldn't be
     * recorded or the record couldn't be deleted), so Remove can be tried
     * again. True once the app is gone; its icon and storage are then cleaned
     * up in the background, and retried at the next start if that fails.
     */
    fun remove(context: Context, id: String, instance: String, onCleaned: (Boolean) -> Unit = {}): Boolean {
        val leftover = Leftover(id, instance)
        // Record the obligation first, so a crash after the delete still gets cleaned up.
        if (!MiniAppStore.setLeftover(context, leftover, pending = true)) return false
        val saved = MiniAppStore.get(context, id)?.takeIf { it.instance == instance }
        if (!MiniAppStore.delete(context, id, instance)) {
            MiniAppStore.setLeftover(context, leftover, pending = false)
            return false
        }
        // Reminders, the refresh, notifications and an ongoing task end with the app.
        saved?.let { MiniAppScheduling.forget(context, it) }
        clean(context, leftover, onCleaned)
        return true
    }

    /** Retries every unfinished cleanup (at app start). */
    fun retryAll(context: Context) {
        MiniAppStore.leftovers(context).forEach { clean(context, it) }
    }

    private fun clean(context: Context, leftover: Leftover, onCleaned: (Boolean) -> Unit = {}) {
        val app = context.applicationContext
        val slot = MiniAppStore.slot(app, leftover.id)
        // An unreadable record may still be saved: don't wipe its data or drop the obligation.
        if (slot == MiniAppStore.Slot.Unreadable) {
            onCleaned(false)
            return
        }
        var saved = (slot as? MiniAppStore.Slot.Saved)?.record
        // The removal never got past recording: the app is still saved as this instance, so keep its data.
        if (saved?.instance == leftover.instance) {
            if (MiniAppStore.clearLeftoverIfSaved(app, leftover)) {
                onCleaned(true)
                return
            }
            // A replacement was committed while we looked: clean the old origin now.
            val now = MiniAppStore.slot(app, leftover.id)
            if (now == MiniAppStore.Slot.Unreadable) {
                onCleaned(false)
                return
            }
            saved = (now as? MiniAppStore.Slot.Saved)?.record
            if (saved?.instance == leftover.instance) {
                onCleaned(false)
                return
            }
        }
        // The icon belongs to the id. If the same id was saved again since, the new app owns it: leave it.
        MiniAppScheduling.forget(app, leftover.id, leftover.instance)
        val shortcutDone = saved != null || disableShortcut(app, leftover.id)
        if (saved == null) {
            // A successor saved and pinned while the icon was being disabled keeps its icon.
            MiniAppStore.get(app, leftover.id)?.let { restoreShortcut(app, it) }
        }
        val origin = MiniAppParse.origin(leftover.id, leftover.instance)
        runCatching { WebStorage.getInstance().deleteOrigin(origin) }
        wipeStorage(app, origin) { wiped ->
            val done = shortcutDone && wiped && MiniAppStore.setLeftover(app, leftover, pending = false)
            // A failed cleanup keeps its retry obligation even if something else cleared the marker meanwhile.
            if (!done) MiniAppStore.setLeftover(app, leftover, pending = true)
            onCleaned(done)
        }
    }

    /**
     * Loads an empty page at [origin] in a throwaway WebView (same storage as
     * the app's viewer) and clears `localStorage`, `sessionStorage`,
     * IndexedDB and Cache Storage from inside it, succeeding only once every
     * asynchronous deletion has reported success (polled, up to a timeout).
     */
    @SuppressLint("SetJavaScriptEnabled")
    private fun wipeInWebView(context: Context, origin: String, done: (Boolean) -> Unit) {
        val main = Handler(Looper.getMainLooper())
        main.post {
            var finished = false
            val view = runCatching { WebView(context.applicationContext) }.getOrNull()
            if (view == null) {
                done(false)
                return@post
            }
            fun finish(ok: Boolean) {
                if (finished) return
                finished = true
                main.postDelayed({
                    runCatching { view.destroy() }
                    done(ok)
                }, 0L)
            }
            view.settings.javaScriptEnabled = true
            view.settings.domStorageEnabled = true
            view.settings.allowFileAccess = false
            view.settings.allowContentAccess = false
            fun poll() {
                if (finished) return
                view.evaluateJavascript(POLL_WIPE) { result ->
                    when (result) {
                        "\"ok\"" -> finish(true)
                        "\"pending\"" -> main.postDelayed({ poll() }, POLL_MS)
                        else -> finish(false)
                    }
                }
            }
            var started = false
            view.webViewClient = object : WebViewClient() {
                override fun onPageFinished(webView: WebView, url: String?) {
                    if (finished || started) return
                    started = true
                    webView.evaluateJavascript(WIPE_SCRIPT) { poll() }
                }
            }
            view.loadDataWithBaseURL("$origin/", "<!doctype html><title></title>", "text/html", "UTF-8", null)
            main.postDelayed({ finish(false) }, WIPE_TIMEOUT_MS)
        }
    }

    /**
     * Clears synchronous storage at once, then waits for every IndexedDB and
     * Cache Storage deletion and sets `window.__wipe` to "ok" only if all of
     * them succeeded ("err" if any failed or was blocked). IndexedDB that
     * can't be enumerated counts as a failure, so its data is never left
     * behind while the cleanup is reported done.
     */
    internal val WIPE_SCRIPT = """
        (function(){window.__wipe='pending';
        function del(name){return new Promise(function(res,rej){var q=indexedDB.deleteDatabase(name);q.onsuccess=function(){res();};q.onerror=function(){rej();};q.onblocked=function(){rej();};});}
        try{localStorage.clear();sessionStorage.clear();}catch(e){window.__wipe='err';return;}
        var idb=!window.indexedDB?Promise.resolve():(indexedDB.databases?indexedDB.databases().then(function(ds){return Promise.all(ds.map(function(d){return del(d.name);}));}):Promise.reject());
        var cs=window.caches?caches.keys().then(function(ks){return Promise.all(ks.map(function(k){return caches.delete(k);}));}):Promise.resolve();
        Promise.all([idb,cs]).then(function(){window.__wipe='ok';},function(){window.__wipe='err';});})()
    """.trimIndent().replace("\n", "")

    private const val POLL_WIPE = "window.__wipe"
    private const val POLL_MS = 200L
}
