package app.conduit.android.launch

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Bundle
import android.os.Message
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.graphics.createBitmap
import androidx.core.net.toUri
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import app.conduit.android.ConduitApp
import app.conduit.android.MainActivity
import app.conduit.android.data.AgentWidgetLogic
import app.conduit.android.data.AgentWidgetParse
import app.conduit.android.data.MiniAppLogic
import app.conduit.android.data.MiniAppParse
import app.conduit.android.data.MiniAppRecord
import app.conduit.android.data.MiniAppStore
import app.conduit.android.data.tr
import app.conduit.android.ui.theme.ConduitColors
import androidx.compose.ui.graphics.toArgb
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * One mini app, full screen (`conduit://mini-app/<id>`). Each app opens in its
 * own task, so it sits in Recents under its own name like an installed app.
 *
 * The page runs its own scripts, can use the internet, and keeps its own
 * storage (its origin is unique to the app). It can't open windows or
 * navigate away: a tapped link opens in the browser. `hermes.ask(prompt)`
 * sends a one-shot prompt to the agent on the dashboard and profile it was
 * saved on, counted against a daily cap.
 */
class MiniAppActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var webView: WebView? = null
    private var appId: String = ""

    /** Calls share one Hermes chat, so they run one at a time and each reply matches its call. */
    private val askLock = Mutex()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        appId = parseLink(intent?.data).orEmpty()
        val record = MiniAppStore.get(this, appId)
        if (record == null) {
            Toast.makeText(this, tr("This app was removed"), Toast.LENGTH_LONG).show()
            finish()
            return
        }
        val app = application as ConduitApp
        // App Lock guards everything the agent wrote: unlock in Conduit first.
        if (app.appLock.locked.value || app.appLock.needsUnlock(app.credentialStore.load())) {
            Toast.makeText(this, tr("Unlock Conduit, then open the app again"), Toast.LENGTH_LONG).show()
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            finish()
            return
        }
        @Suppress("DEPRECATION")
        setTaskDescription(ActivityManager.TaskDescription(record.spec.title, icon(record), iconColor(record)))
        val view = buildWebView(record)
        webView = view
        setContentView(FrameLayout(this).apply {
            fitsSystemWindows = true
            setBackgroundColor(Color.BLACK)
            addView(view)
        })
    }

    /**
     * The icon or card opened this app again while its task was alive
     * (`documentLaunchMode="intoExisting"`): reload, since the page may have
     * been updated or removed meanwhile.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        recreate()
    }

    override fun onDestroy() {
        scope.cancel()
        webView?.apply {
            removeJavascriptInterface(BRIDGE)
            stopLoading()
            destroy()
        }
        webView = null
        super.onDestroy()
    }

    private fun buildWebView(record: MiniAppRecord) = WebView(this).apply {
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.javaScriptCanOpenWindowsAutomatically = false
        settings.setSupportMultipleWindows(false)
        settings.mediaPlaybackRequiresUserGesture = true
        addJavascriptInterface(Bridge(), BRIDGE)
        webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message?) = false
        }
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val scheme = request.url.scheme?.lowercase()
                if (request.isForMainFrame && request.hasGesture() && (scheme == "http" || scheme == "https")) {
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, request.url)) }
                }
                return true
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                finish()
                return true
            }
        }
        val html = MiniAppParse.withBridge(record.spec.html, BRIDGE)
        loadDataWithBaseURL(MiniAppParse.origin(record.id) + "/", html, "text/html", "UTF-8", null)
    }

    /** What the page can call; methods land on WebView's bridge thread. */
    private inner class Bridge {
        @JavascriptInterface
        fun ask(callId: String, prompt: String) {
            scope.launch {
                val (ok, text) = askLock.withLock { answer(prompt) }
                val js = "window.__conduitDone(${JSONObject.quote(callId)},$ok,${JSONObject.quote(text)})"
                webView?.evaluateJavascript(js, null)
            }
        }
    }

    private suspend fun answer(prompt: String): Pair<Boolean, String> {
        val app = application as ConduitApp
        val record = withContext(Dispatchers.IO) { MiniAppStore.get(this@MiniAppActivity, appId) }
            ?: return false to tr("This app was removed")
        fun owned() = AgentWidgetLogic.ownsDashboard(record.dashboardId, app.dashboardRegistry.activeId())
        if (!owned()) return false to tr("Sign in to the dashboard this app was saved on")
        val text = prompt.trim().take(AgentWidgetParse.MAX_PROMPT)
        if (text.isEmpty()) return false to tr("Nothing to send")
        if (!withContext(Dispatchers.IO) { MiniAppStore.reserveCall(this@MiniAppActivity, record.id) }) {
            return false to tr("Daily limit reached")
        }
        val reply = MiniAppPrompt.ask(app, record, text) { owned() }
            ?: return false to tr("The agent didn't answer in time")
        withContext(Dispatchers.IO) { MiniAppStore.noteSession(this@MiniAppActivity, record.id, reply.sessionId, reply.reused) }
        return true to reply.text
    }

    companion object {
        const val BRIDGE = "ConduitMiniApp"
        private const val HOST = "mini-app"
        private const val SHORTCUT_PREFIX = "mini-app:"
        private const val ICON_PX = 216

        fun link(id: String): Uri = "conduit://$HOST/$id".toUri()

        /** The app id in a `conduit://mini-app/<id>` link; null for anything else. */
        fun parseLink(uri: Uri?): String? {
            if (uri?.scheme != "conduit" || uri.host != HOST) return null
            return uri.pathSegments.singleOrNull()?.takeIf(MiniAppParse::isSafeId)
        }

        fun intent(context: Context, id: String): Intent =
            Intent(Intent.ACTION_VIEW, link(id), context, MiniAppActivity::class.java)

        fun open(context: Context, id: String) {
            context.startActivity(intent(context, id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }

        fun shortcut(context: Context, record: MiniAppRecord): ShortcutInfoCompat =
            ShortcutInfoCompat.Builder(context, SHORTCUT_PREFIX + record.id)
                .setShortLabel(record.spec.title.take(25))
                .setLongLabel(record.spec.title)
                .setIcon(IconCompat.createWithAdaptiveBitmap(icon(record)))
                .setIntent(intent(context, record.id))
                .build()

        /** Asks the launcher to place the app's icon; false when it can't. */
        fun pin(context: Context, record: MiniAppRecord): Boolean =
            ShortcutManagerCompat.isRequestPinShortcutSupported(context) &&
                runCatching { ShortcutManagerCompat.requestPinShortcut(context, shortcut(context, record), null) }
                    .getOrDefault(false)

        /** Redraws an icon already on the home screen after the app changed (its title or icon). */
        fun refreshShortcut(context: Context, record: MiniAppRecord) {
            runCatching { ShortcutManagerCompat.updateShortcuts(context, listOf(shortcut(context, record))) }
        }

        /** Deletes the app, greys out its home-screen icon, and clears what its page stored. */
        fun remove(context: Context, id: String) {
            MiniAppStore.delete(context, id)
            runCatching {
                ShortcutManagerCompat.disableShortcuts(context, listOf(SHORTCUT_PREFIX + id), tr("This app was removed"))
            }
            runCatching { WebStorage.getInstance().deleteOrigin(MiniAppParse.origin(id)) }
        }

        fun iconColor(record: MiniAppRecord): Int = record.spec.color ?: ConduitColors.Accent.toArgb()

        /**
         * An adaptive icon: the app's color with its emoji or first letter,
         * sized to stay inside the launcher's mask (the middle two thirds).
         */
        fun icon(record: MiniAppRecord): Bitmap {
            val bitmap = createBitmap(ICON_PX, ICON_PX)
            val canvas = Canvas(bitmap)
            canvas.drawColor(iconColor(record))
            val glyph = record.spec.icon ?: record.spec.title.trim().take(1).uppercase()
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = MiniAppLogic.glyphColor(iconColor(record))
                textAlign = Paint.Align.CENTER
                textSize = ICON_PX * 0.32f
            }
            val y = ICON_PX / 2f - (paint.descent() + paint.ascent()) / 2f
            canvas.drawText(glyph, ICON_PX / 2f, y, paint)
            return bitmap
        }
    }
}
