package app.conduit.android.ui.cards

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** What a card's program needs of the runtime; tests play it themselves. Use from the main thread. */
interface CardRuntimeHost {
    /** Makes the page, or waits for the one being made; false when it can't start. */
    suspend fun prepare(): Boolean

    fun listen(card: String, reply: (CardReply) -> Unit)

    /** Stops the card's worker. */
    fun forget(card: String)

    fun post(card: String, message: JsonObject)
}

/** What a card's worker said: its answer, that it failed and is gone, or that the page went down with every worker. */
sealed interface CardReply {
    data class Answer(val answer: JsonObject) : CardReply
    data object Failed : CardReply
    data object PageLost : CardReply
}

/**
 * Where interactive cards' code runs (iOS `CardRuntime.swift`): one hidden
 * WebView whose page starts a Web Worker per card from `cards/runtime.js`,
 * the file every Conduit runs. The page's policy lets a worker eval the
 * card's code and reach nothing: no network, no storage, no navigation, and
 * the app's one bridge is the page's, never a worker's. A worker that takes
 * too long is terminated; a renderer that dies takes the page down, not the
 * app, and the next ask makes a new one.
 */
class CardRuntime private constructor(private val context: Context) : CardRuntimeHost {
    private val main = Handler(Looper.getMainLooper())
    private val listeners = mutableMapOf<String, (CardReply) -> Unit>()
    private var view: WebView? = null
    private var ready = CompletableDeferred<Boolean>()

    override suspend fun prepare(): Boolean {
        val page = view ?: try {
            makePage()
        } catch (_: Exception) {
            // No WebView on this phone (disabled, or being updated).
            return false
        }
        val started = ready
        // A page that never says it's ready is lost, so the cards waiting on it stop.
        val up = withTimeoutOrNull(START_MS) { started.await() } ?: false
        if (!up && view === page) lose(page)
        return up && view === page
    }

    override fun listen(card: String, reply: (CardReply) -> Unit) {
        listeners[card] = reply
    }

    override fun forget(card: String) {
        listeners.remove(card)
        send(card) { put("op", "stop") }
    }

    override fun post(card: String, message: JsonObject) {
        // A card stopped meanwhile has no listener: its load would start a worker nothing stops.
        if (card in listeners) send(card) { put("message", message) }
    }

    private fun send(card: String, fields: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) {
        val text = buildJsonObject {
            put("card", card)
            fields()
        }.toString()
        // The JSON goes in as a string literal, so nothing in a card can run as the page's script.
        view?.evaluateJavascript("window.conduitCard&&conduitCard(${JsonPrimitive(text)})", null)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun makePage(): WebView {
        val runtime = context.assets.open("cards/runtime.js").bufferedReader().use { it.readText() }
        ready = CompletableDeferred()
        val page = WebView(context)
        page.settings.apply {
            javaScriptEnabled = true
            blockNetworkLoads = true
            allowFileAccess = false
            allowContentAccess = false
            domStorageEnabled = false
            databaseEnabled = false
            javaScriptCanOpenWindowsAutomatically = false
            cacheMode = WebSettings.LOAD_NO_CACHE
        }
        page.addJavascriptInterface(Bridge { text -> main.post { heard(page, text) } }, BRIDGE)
        page.webViewClient = object : WebViewClient() {
            // The page is the string it was given: it goes nowhere.
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true

            override fun onRenderProcessGone(gone: WebView, detail: RenderProcessGoneDetail): Boolean {
                lose(page)
                return true
            }
        }
        view = page
        page.loadDataWithBaseURL(PAGE_URL, pageHtml(pageScript(runtime)), "text/html", "UTF-8", null)
        return page
    }

    private fun heard(page: WebView, text: String) {
        if (view !== page) return
        val message = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return
        val card = (message["card"] as? JsonPrimitive)?.content ?: return
        if (card.isEmpty()) {
            ready.complete(true)
            return
        }
        val listener = listeners[card] ?: return
        val answer = message["answer"] as? JsonObject
        if (answer != null) {
            listener(CardReply.Answer(answer))
        } else {
            listeners.remove(card)
            listener(CardReply.Failed)
        }
    }

    /** The page is gone: every card hears it, and the next ask makes a new page. */
    private fun lose(page: WebView) {
        if (view !== page) return
        view = null
        ready.complete(false)
        page.destroy()
        val heard = listeners.values.toList()
        listeners.clear()
        heard.forEach { it(CardReply.PageLost) }
    }

    private class Bridge(private val post: (String) -> Unit) {
        @JavascriptInterface
        fun post(text: String) = post.invoke(text)
    }

    companion object {
        private const val BRIDGE = "ConduitCards"
        private const val PAGE_URL = "https://card-runtime.invalid/"
        private const val START_MS = 5_000L

        /** An answer larger than this is the card misbehaving: it fails, and the app never holds it. */
        private const val MAX_ANSWER_BYTES = 2 * 1024 * 1024

        @SuppressLint("StaticFieldLeak") // Holds the application, never a screen.
        private var shared: CardRuntime? = null

        fun get(context: Context): CardRuntime =
            shared ?: CardRuntime(context.applicationContext).also { shared = it }

        /**
         * The page's one script: a worker per card from the runtime's source,
         * and the messages between this side and it (iOS `pageScript`). Each
         * ask gets one answer: anything else a card's code posts goes no further.
         */
        internal fun pageScript(runtime: String): String {
            val source = JsonPrimitive(runtime).toString().replace("<", "\\u003c")
            return "(()=>{const SOURCE=$source;const MAX=$MAX_ANSWER_BYTES;" +
                "const url=URL.createObjectURL(new Blob([SOURCE],{type:\"text/javascript\"}));const workers=new Map();" +
                "const post=text=>window.$BRIDGE.post(text);" +
                "const tell=(card,data)=>post(JSON.stringify(Object.assign({card},data)));" +
                "const stop=card=>{const held=workers.get(card);if(held){held.w.terminate();workers.delete(card)}};" +
                "const fail=card=>{stop(card);tell(card,{failed:true})};" +
                "const answer=(card,held,data)=>{if(workers.get(card)!==held||!data||!held.asked.delete(data.id))return;" +
                "let text=\"\";try{text=JSON.stringify({card,answer:data})}catch(e){return fail(card)}" +
                "if(text.length>MAX||new TextEncoder().encode(text).length>MAX)return fail(card);post(text)};" +
                "window.conduitCard=text=>{const m=JSON.parse(text);if(!m||typeof m.card!==\"string\")return;" +
                "if(m.op===\"stop\")return stop(m.card);let held=workers.get(m.card);" +
                "if(!held){const made={w:new Worker(url),asked:new Set()};held=made;" +
                "made.w.onmessage=ev=>answer(m.card,made,ev.data);" +
                "made.w.onerror=ev=>{ev.preventDefault();if(workers.get(m.card)===made)fail(m.card)};workers.set(m.card,made)}" +
                "held.asked.add(m.message.id);held.w.postMessage(m.message)};tell(\"\",{ready:true})})()"
        }

        /** Only the page's own script runs, and the card code it evals in a worker started from a blob. */
        internal fun pageHtml(script: String): String {
            val hash = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(script.toByteArray()))
            val policy = "default-src 'none'; script-src 'sha256-$hash' 'unsafe-eval'; worker-src blob:; " +
                "base-uri 'none'; form-action 'none'"
            return "<!doctype html><meta charset=\"utf-8\">" +
                "<meta http-equiv=\"Content-Security-Policy\" content=\"$policy\">" +
                "<title>Card runtime</title><script>$script</script>"
        }
    }
}
