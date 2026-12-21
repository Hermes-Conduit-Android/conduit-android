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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import app.conduit.android.MainActivity
import app.conduit.android.data.AgentWidgetAction
import app.conduit.android.data.AgentWidgetBlock
import app.conduit.android.data.AgentWidgetLogic
import app.conduit.android.data.AgentWidgetParse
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
    private var webView: WebView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (AgentWidgetProvider.isLocked(this)) {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            finish(); return
        }
        val widgetId = intent.getStringExtra(AgentWidgetProvider.EXTRA_WIDGET_ID).orEmpty()
        val blockId = intent.getStringExtra(AgentWidgetProvider.EXTRA_BLOCK_ID).orEmpty()
        val record = AgentWidgetStore.get(this, widgetId)
        val action = (record?.spec?.findBlock(blockId) as? AgentWidgetBlock.Button)?.action as? AgentWidgetAction.Html
        if (record == null || action == null) { finish(); return }
        val wrappedHtml = wrapSandboxedHtml(action.html)

        setContent {
            ConduitTheme {
                Column(
                    Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.72f)).systemBarsPadding().padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(action.title ?: record.spec.title, color = ConduitColors.TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                        ConduitAccentButton(tr("Done"), onClick = { finish() }, style = AccentButtonStyle.TONAL)
                    }
                    AndroidView(
                        modifier = Modifier.fillMaxWidth().weight(1f).clip(RoundedCornerShape(22.dp)),
                        factory = { ctx -> createSandboxedWebView(ctx, record.id, record.nonce, wrappedHtml).also { webView = it } },
                    )
                }
            }
        }
    }

    override fun onDestroy() {
        webView?.apply { stopLoading(); removeJavascriptInterface("ConduitWidget"); destroy() }
        webView = null
        super.onDestroy()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createSandboxedWebView(context: Context, widgetId: String, nonce: String, html: String): WebView = WebView(context).apply {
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
        addJavascriptInterface(WidgetBridge(widgetId, nonce), "ConduitWidget")
        loadDataWithBaseURL("about:blank", html, "text/html", "utf-8", null)
    }

    private inner class WidgetBridge(private val widgetId: String, private val nonce: String) {
        @JavascriptInterface
        fun getVars(): String {
            val rec = AgentWidgetStore.get(this@AgentWidgetWebActivity, widgetId)?.takeIf { it.nonce == nonce } ?: return "{}"
            return AgentWidgetScriptCodec.encodeVars(AgentWidgetLogic.resolvedVars(rec.spec, rec.state)).toString()
        }

        @JavascriptInterface
        fun setVar(key: String, jsonValue: String) {
            if (!AgentWidgetParse.isSafeId(key) || jsonValue.length > 2048) return
            val parsed = runCatching { Json.parseToJsonElement(jsonValue) }.getOrElse { JsonPrimitive(jsonValue) }
            val updated = AgentWidgetStore.updateState(this@AgentWidgetWebActivity, widgetId, nonce) { st ->
                if (key !in st.vars && st.vars.size >= app.conduit.android.data.AgentWidgetEngine.MAX_VARS) st
                else st.copy(vars = st.vars + (key to parsed))
            }
            if (updated != null) AgentWidgetProvider.refreshRecord(this@AgentWidgetWebActivity, widgetId)
        }

        @JavascriptInterface
        fun close() = runOnUiThread { finish() }
    }

    companion object {
        private const val CSP =
            "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data:; connect-src 'none'; frame-src 'none'; form-action 'none'; object-src 'none';"

        private val HEAD_OPEN = Regex("""<head\b[^>]*>""", RegexOption.IGNORE_CASE)
        private val HTML_OPEN = Regex("""<html\b[^>]*>""", RegexOption.IGNORE_CASE)

        internal fun wrapSandboxedHtml(raw: String): String {
            val meta = """<meta http-equiv="Content-Security-Policy" content="$CSP"><meta name="viewport" content="width=device-width,initial-scale=1,user-scalable=no">"""
            val t = raw.trim()
            HEAD_OPEN.find(t)?.let { m ->
                return t.substring(0, m.range.last + 1) + meta + t.substring(m.range.last + 1)
            }
            HTML_OPEN.find(t)?.let { m ->
                return t.substring(0, m.range.last + 1) + "<head>$meta</head>" + t.substring(m.range.last + 1)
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
