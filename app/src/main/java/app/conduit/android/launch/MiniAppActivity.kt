package app.conduit.android.launch

import android.annotation.SuppressLint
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
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.compose.ui.graphics.toArgb
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.createBitmap
import androidx.core.graphics.drawable.IconCompat
import androidx.core.net.toUri
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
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
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.drop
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
 * storage (its origin is unique to the app instance). It can't open windows
 * or leave its page: a tapped link opens in the browser, and any other
 * top-level navigation (a form POST included) reloads the app.
 *
 * `hermes.ask(prompt)` reaches Conduit through a web message listener that
 * Android only exposes to the app's own origin, top frame only, so iframes
 * and other pages can't call it. Each call is bound to the instance the page
 * loaded: once the app is removed or replaced, the running page loses its
 * access, and the runner closes.
 */
class MiniAppActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var webView: WebView? = null

    /** The app as this page loaded it; calls only go through while the store still holds this instance. */
    private var loaded: MiniAppRecord? = null

    /** Calls share one Hermes chat, so they run one at a time and each reply matches its call. */
    private val askLock = Mutex()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent?.data
        val wanted = parseInstance(uri)
        val record = MiniAppStore.get(this, parseLink(uri).orEmpty())?.takeIf { wanted == null || it.instance == wanted }
        if (record == null) {
            Toast.makeText(this, tr("This app was removed"), Toast.LENGTH_LONG).show()
            finishAndRemoveTask()
            return
        }
        // App Lock guards everything the agent wrote, checked against the
        // dashboard the app was saved on, not only the active one.
        if (raiseLockFor(record)) {
            Toast.makeText(this, tr("Unlock Conduit, then open the app again"), Toast.LENGTH_LONG).show()
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            finishAndRemoveTask()
            return
        }
        loaded = record
        @Suppress("DEPRECATION")
        setTaskDescription(ActivityManager.TaskDescription(record.spec.title, icon(record), iconColor(record)))
        val view = buildWebView(record)
        webView = view
        setContentView(FrameLayout(this).apply {
            fitsSystemWindows = true
            setBackgroundColor(Color.BLACK)
            addView(view)
        })
        // Removed or replaced while running (from the card or Settings): close or reload.
        scope.launch {
            MiniAppStore.revision.drop(1).collect { checkStillCurrent() }
        }
    }

    override fun onResume() {
        super.onResume()
        checkStillCurrent()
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
            stopLoading()
            destroy()
        }
        webView = null
        super.onDestroy()
    }

    /** True when the app's dashboard needs an unlock first; raises the lock so Conduit asks. */
    private fun raiseLockFor(record: MiniAppRecord): Boolean {
        val app = application as ConduitApp
        if (app.appLock.locked.value) return true
        val saved = app.dashboardRegistry.entry(record.dashboardId)?.credentials()
        val guarded = saved ?: app.credentialStore.load()
        if (!app.appLock.needsUnlock(guarded)) return false
        app.appLock.lockIfNeeded(guarded)
        return true
    }

    /** Closes the runner if its app was removed or replaced, and reloads it if its page changed. */
    private fun checkStillCurrent() {
        val shown = loaded ?: return
        val now = MiniAppStore.get(this, shown.id)
        when {
            now == null || now.instance != shown.instance -> finishAndRemoveTask()
            now.spec.html != shown.spec.html -> recreate()
        }
    }

    private fun isCurrent(instance: MiniAppRecord): Boolean =
        MiniAppStore.get(this, instance.id)?.instance == instance.instance

    @SuppressLint("SetJavaScriptEnabled", "RequiresFeature")
    private fun buildWebView(record: MiniAppRecord) = WebView(this).apply {
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.javaScriptCanOpenWindowsAutomatically = false
        settings.setSupportMultipleWindows(false)
        settings.mediaPlaybackRequiresUserGesture = true
        val origin = MiniAppParse.origin(record.id, record.instance)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.addWebMessageListener(this, BRIDGE, setOf(origin)) { _, message, sourceOrigin, isMainFrame, reply ->
                // Only this app's own top-level page may ask; never an iframe, never another page.
                if (!isMainFrame || sourceOrigin.toString().trimEnd('/') != origin) return@addWebMessageListener
                val request = runCatching { JSONObject(message.data.orEmpty()) }.getOrNull() ?: return@addWebMessageListener
                val callId = request.optString("id")
                val prompt = request.optString("prompt")
                scope.launch {
                    val (ok, text) = askLock.withLock { answer(record, prompt) }
                    val out = JSONObject().put("id", callId).put("ok", ok).put("text", text)
                    runCatching { reply.postMessage(out.toString()) }
                }
            }
        }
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

            /**
             * [shouldOverrideUrlLoading] never sees POST navigations, so this
             * is the real boundary: any top-level page other than the app's
             * own is stopped and the app reloaded.
             */
            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                val target = url?.toUri() ?: return
                val web = target.scheme.equals("http", ignoreCase = true) || target.scheme.equals("https", ignoreCase = true)
                // Other schemes (data:, about:) get an opaque origin, which the bridge never answers.
                if (web && !url.startsWith("$origin/") && url != origin) {
                    view.stopLoading()
                    loadApp(view, record)
                }
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                finishAndRemoveTask()
                return true
            }
        }
        loadApp(this, record)
    }

    private fun loadApp(view: WebView, record: MiniAppRecord) {
        val html = MiniAppParse.withBridge(record.spec.html, BRIDGE)
        view.loadDataWithBaseURL(MiniAppParse.origin(record.id, record.instance) + "/", html, "text/html", "UTF-8", null)
    }

    private suspend fun answer(record: MiniAppRecord, prompt: String): Pair<Boolean, String> = try {
        askAgent(record, prompt)
    } catch (_: IOException) {
        false to tr("Couldn't save the app's usage. Try again.")
    }

    private suspend fun askAgent(loadedRecord: MiniAppRecord, prompt: String): Pair<Boolean, String> {
        val app = application as ConduitApp
        val record = withContext(Dispatchers.IO) { MiniAppStore.get(this@MiniAppActivity, loadedRecord.id) }
            ?.takeIf { it.instance == loadedRecord.instance }
            ?: return false to tr("This app was removed")
        fun allowed() = AgentWidgetLogic.ownsDashboard(record.dashboardId, app.dashboardRegistry.activeId()) && isCurrent(record)
        if (!allowed()) return false to tr("Sign in to the dashboard this app was saved on")
        val text = prompt.trim().take(AgentWidgetParse.MAX_PROMPT)
        if (text.isEmpty()) return false to tr("Nothing to send")
        when (withContext(Dispatchers.IO) { MiniAppStore.reserveCall(this@MiniAppActivity, record.id, record.instance) }) {
            MiniAppStore.Reservation.RESERVED -> Unit
            MiniAppStore.Reservation.DAILY_LIMIT -> return false to tr("Daily limit reached")
            MiniAppStore.Reservation.GONE -> return false to tr("This app was removed")
            MiniAppStore.Reservation.NOT_SAVED -> return false to tr("Couldn't save the app's usage. Try again.")
        }
        val reply = MiniAppPrompt.ask(app, record, text) { allowed() }
            ?: return false to tr("The agent didn't answer in time")
        withContext(Dispatchers.IO) {
            MiniAppStore.noteSession(this@MiniAppActivity, record.id, record.instance, reply.sessionId, reply.reused)
        }
        return true to reply.text
    }

    companion object {
        const val BRIDGE = "ConduitMiniApp"
        private const val HOST = "mini-app"
        private const val SHORTCUT_PREFIX = "mini-app:"
        private const val ICON_PX = 216

        fun link(id: String, instance: String? = null): Uri =
            "conduit://$HOST/$id".toUri().buildUpon()
                .apply { if (!instance.isNullOrBlank()) appendQueryParameter("instance", instance) }
                .build()

        /** The app id in a `conduit://mini-app/<id>` link; null for anything else. */
        fun parseLink(uri: Uri?): String? {
            if (uri?.scheme != "conduit" || uri.host != HOST) return null
            return uri.pathSegments.singleOrNull()?.takeIf(MiniAppParse::isSafeId)
        }

        /** The instance a link names, so an icon for a replaced app doesn't open its successor. */
        fun parseInstance(uri: Uri?): String? {
            if (parseLink(uri) == null) return null
            return uri?.getQueryParameter("instance")?.takeIf { it.isNotEmpty() && it.all(Char::isLetterOrDigit) }
        }

        fun intent(context: Context, id: String, instance: String? = null): Intent =
            Intent(Intent.ACTION_VIEW, link(id, instance), context, MiniAppActivity::class.java)

        fun open(context: Context, id: String, instance: String? = null) {
            context.startActivity(intent(context, id, instance).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }

        fun shortcut(context: Context, record: MiniAppRecord): ShortcutInfoCompat =
            ShortcutInfoCompat.Builder(context, SHORTCUT_PREFIX + record.id)
                .setShortLabel(record.spec.title.take(25))
                .setLongLabel(record.spec.title)
                .setIcon(IconCompat.createWithAdaptiveBitmap(icon(record)))
                .setIntent(intent(context, record.id, record.instance))
                .build()

        /**
         * Asks the launcher to place the app's icon; false when it can't. A
         * removed app's icon was disabled, so it's enabled again first, or
         * the launcher would refuse to pin the same id.
         */
        fun pin(context: Context, record: MiniAppRecord): Boolean {
            if (!ShortcutManagerCompat.isRequestPinShortcutSupported(context)) return false
            runCatching { ShortcutManagerCompat.enableShortcuts(context, listOf(shortcut(context, record))) }
            return runCatching { ShortcutManagerCompat.requestPinShortcut(context, shortcut(context, record), null) }
                .getOrDefault(false)
        }

        /** Redraws an icon already on the home screen after the app changed (its title or icon). */
        fun refreshShortcut(context: Context, record: MiniAppRecord) {
            runCatching { ShortcutManagerCompat.updateShortcuts(context, listOf(shortcut(context, record))) }
        }

        /**
         * Deletes the app ([MiniAppCleanup.remove]). False when nothing
         * changed, so Remove can be tried again. Once it's gone, a running
         * copy closes itself, and its icon and web storage are cleared in the
         * background, retried at the next start until they succeed.
         */
        fun remove(context: Context, record: MiniAppRecord): Boolean =
            MiniAppCleanup.remove(context, record.id, record.instance)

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
