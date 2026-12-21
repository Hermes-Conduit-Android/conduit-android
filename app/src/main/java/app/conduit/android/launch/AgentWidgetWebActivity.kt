package app.conduit.android.launch

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color as AndroidColor
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import app.conduit.android.ConduitApp
import app.conduit.android.MainActivity
import app.conduit.android.data.AgentWidgetAction
import app.conduit.android.data.AgentWidgetBlock
import app.conduit.android.data.AgentWidgetLogic
import app.conduit.android.data.AgentWidgetParse
import app.conduit.android.data.AgentWidgetRecord
import app.conduit.android.data.AgentWidgetScriptCodec
import app.conduit.android.data.AgentWidgetStore
import app.conduit.android.data.tr
import app.conduit.android.ui.ConduitTheme
import app.conduit.android.ui.theme.AccentButtonStyle
import app.conduit.android.ui.theme.ConduitAccentButton
import app.conduit.android.ui.theme.ConduitColors
import java.io.ByteArrayInputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive

/**
 * Sandboxed 60fps HTML5 Canvas / interactive mini-app overlay launched from a
 * widget button (`action: {kind: "html"}`). Blocks network/file/form/navigation
 * via CSP + WebViewClient while exposing a safe `window.ConduitWidget` bridge
 * synced to the widget's persisted local `vars`.
 */
class AgentWidgetWebActivity : ComponentActivity() {
    private data class Target(
        val widgetId: String,
        val nonce: String,
        val blockId: String,
        val actionKey: String,
        val title: String,
        val wrappedHtml: String,
        val seq: Int,
    )

    private var target by mutableStateOf<Target?>(null)
    private var launchSeq = 0
    private var webView: WebView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!applyIntent(intent)) return

        setContent {
            ConduitTheme {
                LaunchedEffect(Unit) {
                    (application as? ConduitApp)?.appLock?.locked?.collect { if (it) finish() }
                }
                val cur = target ?: return@ConduitTheme
                Column(
                    Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.72f)).systemBarsPadding().padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(cur.title, color = ConduitColors.TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                        ConduitAccentButton(tr("Done"), onClick = { finish() }, style = AccentButtonStyle.TONAL)
                    }
                    key(cur.seq) {
                        AndroidView(
                            modifier = Modifier.fillMaxWidth().weight(1f).clip(RoundedCornerShape(22.dp)),
                            factory = { ctx -> createSandboxedWebView(ctx, cur.widgetId, cur.nonce, cur.blockId, cur.actionKey, cur.wrappedHtml).also { webView = it } },
                            onRelease = { view -> destroyWebView(view) },
                        )
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (AgentWidgetProvider.isLocked(this)) finish()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyIntent(intent)
    }

    private fun applyIntent(intent: Intent): Boolean {
        if (AgentWidgetProvider.isLocked(this)) {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            finish()
            return false
        }
        val widgetId = intent.getStringExtra(AgentWidgetProvider.EXTRA_WIDGET_ID).orEmpty()
        val blockId = intent.getStringExtra(AgentWidgetProvider.EXTRA_BLOCK_ID).orEmpty()
        val record = AgentWidgetStore.get(this, widgetId)
        val action = (record?.spec?.findBlock(blockId) as? AgentWidgetBlock.Button)?.action as? AgentWidgetAction.Html
        if (record == null || action == null) {
            finish()
            return false
        }
        target = Target(
            record.id, record.nonce, blockId, htmlActionKey(blockId, action),
            action.title ?: record.spec.title, wrapSandboxedHtml(action.html), ++launchSeq,
        )
        return true
    }

    private fun destroyWebView(view: WebView?) {
        view?.apply { stopLoading(); removeJavascriptInterface("ConduitWidget"); destroy() }
        if (webView === view) webView = null
    }

    override fun onDestroy() {
        destroyWebView(webView)
        super.onDestroy()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createSandboxedWebView(
        context: Context, widgetId: String, nonce: String, blockId: String, actionKey: String, html: String,
    ): WebView = WebView(context).apply {
        setBackgroundColor(AndroidColor.TRANSPARENT)
        settings.apply {
            javaScriptEnabled = true; javaScriptCanOpenWindowsAutomatically = false; domStorageEnabled = false
            allowFileAccess = false; allowContentAccess = false; blockNetworkLoads = true
            setSupportMultipleWindows(false); builtInZoomControls = false; displayZoomControls = false
        }
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                if (request.url?.scheme?.lowercase() in setOf("about", "data")) null
                else WebResourceResponse("text/plain", "utf-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(ByteArray(0)))
        }
        addJavascriptInterface(WidgetBridge(widgetId, nonce, blockId, actionKey), "ConduitWidget")
        loadDataWithBaseURL("about:blank", html, "text/html", "utf-8", null)
    }

    private inner class WidgetBridge(
        private val widgetId: String,
        private val nonce: String,
        private val blockId: String,
        private val actionKey: String,
    ) {
        @JavascriptInterface
        fun getVars(): String {
            val rec = canAccessHtmlBridge(this@AgentWidgetWebActivity, widgetId, nonce, blockId, actionKey) ?: return "{}"
            return AgentWidgetScriptCodec.encodeVars(AgentWidgetLogic.resolvedVars(rec.spec, rec.state)).toString()
        }

        @JavascriptInterface
        fun setVar(key: String, jsonValue: String) {
            if (writeBridgeVar(this@AgentWidgetWebActivity, widgetId, nonce, blockId, actionKey, key, jsonValue)) {
                AgentWidgetProvider.refreshRecord(this@AgentWidgetWebActivity, widgetId)
            }
        }

        @JavascriptInterface
        fun close() = runOnUiThread { finish() }
    }

    companion object {
        private const val CSP =
            "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data:; connect-src 'none'; frame-src 'none'; form-action 'none'; object-src 'none';"

        internal fun htmlActionKey(blockId: String, action: AgentWidgetAction.Html): String =
            AgentWidgetLogic.actionKey("$blockId\u0000${action.html}", action.title)

        internal fun canAccessHtmlBridge(
            context: Context, widgetId: String, nonce: String, blockId: String, actionKey: String,
        ): AgentWidgetRecord? {
            if (AgentWidgetProvider.isLocked(context)) return null
            val rec = AgentWidgetStore.get(context, widgetId)?.takeIf { it.nonce == nonce } ?: return null
            val act = (rec.spec.findBlock(blockId) as? AgentWidgetBlock.Button)?.action as? AgentWidgetAction.Html ?: return null
            return rec.takeIf { htmlActionKey(blockId, act) == actionKey }
        }

        internal fun writeBridgeVar(
            context: Context, widgetId: String, nonce: String, blockId: String, actionKey: String, key: String, jsonValue: String,
        ): Boolean {
            if (!AgentWidgetParse.isSafeId(key) || jsonValue.length > 2048) return false
            if (AgentWidgetProvider.isLocked(context)) return false
            val parsed = runCatching { Json.parseToJsonElement(jsonValue) }.getOrElse { JsonPrimitive(jsonValue) }
            var mutated = false
            AgentWidgetStore.update(context, widgetId, nonce) { rec ->
                val act = (rec.spec.findBlock(blockId) as? AgentWidgetBlock.Button)?.action as? AgentWidgetAction.Html
                if (act == null || htmlActionKey(blockId, act) != actionKey) return@update rec
                val st = rec.state
                if (key !in st.vars && st.vars.size >= app.conduit.android.data.AgentWidgetEngine.MAX_VARS) rec
                else {
                    mutated = true
                    rec.copy(state = st.copy(vars = st.vars + (key to parsed)))
                }
            }
            return mutated
        }

        private fun skipPreamble(s: String, start: Int): Int {
            var i = start
            while (i < s.length) {
                while (i < s.length && s[i].isWhitespace()) i++
                if (s.startsWith("<!--", i)) {
                    val end = s.indexOf("-->", i + 4)
                    if (end < 0) return s.length
                    i = end + 3
                } else break
            }
            return i
        }

        private fun isTagBoundary(s: String, idx: Int): Boolean =
            idx < s.length && (s[idx] == '>' || s[idx] == '/' || s[idx].isWhitespace())

        internal fun wrapSandboxedHtml(raw: String): String {
            val meta = """<meta http-equiv="Content-Security-Policy" content="$CSP"><meta name="viewport" content="width=device-width,initial-scale=1,user-scalable=no">"""
            val t = raw.trim()
            var i = skipPreamble(t, 0)
            if (t.regionMatches(i, "<!doctype", 0, 9, ignoreCase = true) && isTagBoundary(t, i + 9)) {
                val gt = t.indexOf('>', i)
                if (gt >= 0) i = skipPreamble(t, gt + 1)
            }
            var htmlEnd = -1
            if (t.regionMatches(i, "<html", 0, 5, ignoreCase = true) && isTagBoundary(t, i + 5)) {
                val gt = t.indexOf('>', i)
                if (gt >= 0) {
                    htmlEnd = gt + 1
                    i = skipPreamble(t, htmlEnd)
                }
            }
            if (t.regionMatches(i, "<head", 0, 5, ignoreCase = true) && isTagBoundary(t, i + 5)) {
                val gt = t.indexOf('>', i)
                if (gt >= 0) return t.substring(0, gt + 1) + meta + t.substring(gt + 1)
            }
            if (htmlEnd >= 0) {
                return t.substring(0, htmlEnd) + "<head>$meta</head>" + t.substring(htmlEnd)
            }
            return """<!doctype html><html><head>$meta<style>html,body{margin:0;padding:0;width:100%;height:100%;overflow:hidden;background:#0b0d12;color:#f5f5f7;font-family:sans-serif;touch-action:none;}</style></head><body>$t</body></html>"""
        }

        fun launch(context: Context, widgetId: String, blockId: String) {
            runCatching {
                context.startActivity(Intent(context, AgentWidgetWebActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    putExtra(AgentWidgetProvider.EXTRA_WIDGET_ID, widgetId)
                    putExtra(AgentWidgetProvider.EXTRA_BLOCK_ID, blockId)
                })
            }
        }
    }
}
