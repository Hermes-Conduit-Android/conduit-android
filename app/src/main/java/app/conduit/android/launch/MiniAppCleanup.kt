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
    private const val SETTLE_MS = 750L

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
        if (!MiniAppStore.delete(context, id)) {
            MiniAppStore.setLeftover(context, leftover, pending = false)
            return false
        }
        clean(context, leftover, onCleaned)
        return true
    }

    /** Retries every unfinished cleanup (at app start). */
    fun retryAll(context: Context) {
        MiniAppStore.leftovers(context).forEach { clean(context, it) }
    }

    private fun clean(context: Context, leftover: Leftover, onCleaned: (Boolean) -> Unit = {}) {
        val app = context.applicationContext
        // The icon belongs to the id. If the same id was saved again since, the new app owns it: leave it.
        val shortcutDone = MiniAppStore.get(app, leftover.id) != null || disableShortcut(app, leftover.id)
        val origin = MiniAppParse.origin(leftover.id, leftover.instance)
        runCatching { WebStorage.getInstance().deleteOrigin(origin) }
        wipeStorage(app, origin) { wiped ->
            val done = shortcutDone && wiped && MiniAppStore.setLeftover(app, leftover, pending = false)
            onCleaned(done)
        }
    }

    /**
     * Loads an empty page at [origin] in a throwaway WebView (same storage as
     * the app's viewer) and clears `localStorage`, `sessionStorage`,
     * IndexedDB and Cache Storage from inside it. IndexedDB and cache
     * deletions are asynchronous, so the WebView lingers briefly before it's
     * destroyed.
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
                }, if (ok) SETTLE_MS else 0L)
            }
            view.settings.javaScriptEnabled = true
            view.settings.domStorageEnabled = true
            view.settings.allowFileAccess = false
            view.settings.allowContentAccess = false
            view.webViewClient = object : WebViewClient() {
                override fun onPageFinished(webView: WebView, url: String?) {
                    if (finished) return
                    webView.evaluateJavascript(WIPE_SCRIPT) { result -> finish(result == "\"ok\"") }
                }
            }
            view.loadDataWithBaseURL("$origin/", "<!doctype html><title></title>", "text/html", "UTF-8", null)
            main.postDelayed({ finish(false) }, WIPE_TIMEOUT_MS)
        }
    }

    private val WIPE_SCRIPT = """
        (function(){
        try{localStorage.clear();sessionStorage.clear();}catch(e){return 'err';}
        try{if(window.indexedDB&&indexedDB.databases){indexedDB.databases().then(function(ds){ds.forEach(function(d){indexedDB.deleteDatabase(d.name);});});}}catch(e){}
        try{if(window.caches){caches.keys().then(function(ks){ks.forEach(function(k){caches.delete(k);});});}}catch(e){}
        return 'ok';})()
    """.trimIndent().replace("\n", "")
}
