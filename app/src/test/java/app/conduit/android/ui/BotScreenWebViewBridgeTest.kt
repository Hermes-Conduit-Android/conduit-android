package app.conduit.android.ui

import android.app.Application
import android.net.Uri
import android.view.View
import android.webkit.WebView
import app.conduit.android.data.BotScreenApi
import app.conduit.android.data.BotScreenModel
import app.conduit.android.data.BotScreenStream
import app.conduit.android.data.BotScreenStreamListener
import app.conduit.android.data.BotScreenStreamOpener
import app.conduit.android.data.BotScreenStreamSocket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class BotScreenWebViewBridgeTest {
    @Before
    fun setUp() = BotScreenModel.resetForTesting()

    @After
    fun tearDown() = BotScreenModel.resetForTesting()

    @Test
    fun `viewer html shim bridges webkit handler and disables VideoDecoder before module probe`() {
        val raw = "<!doctype html><html><head><meta charset=\"utf-8\"></head><body><script type=\"module\">pi=await tn();</script></body></html>"
        val built = buildBotScreenHtml(raw)
        val shimIndex = built.indexOf("window.webkit={messageHandlers:{screen:")
        val videoDecoderIndex = built.indexOf("delete window.VideoDecoder")
        val dataImageFixIndex = built.indexOf("HTMLImageElement.prototype,'src'")
        val dataRegexIndex = built.indexOf("""/^data:\s+/i""")
        val errorHookIndex = built.indexOf("window.onerror=")
        val rejectionHookIndex = built.indexOf("unhandledrejection")
        val moduleIndex = built.indexOf("<script type=\"module\">")
        assertTrue(shimIndex > 0)
        assertTrue(videoDecoderIndex > shimIndex)
        assertTrue(dataImageFixIndex > videoDecoderIndex)
        assertTrue(dataRegexIndex > dataImageFixIndex)
        assertTrue(errorHookIndex > dataImageFixIndex)
        assertTrue(rejectionHookIndex > errorHookIndex)
        assertTrue(moduleIndex > rejectionHookIndex)
    }

    @Test
    fun `viewer sandbox loads data URLs and blocks everything else`() {
        // WebView asks for the loadDataWithBaseURL page itself as a data: URL.
        assertNull(botScreenResponse(Uri.parse("data:text/html;charset=utf-8;base64,")))
        assertEquals(204, botScreenResponse(Uri.parse("https://appassets.androidplatform.net/favicon.ico"))?.statusCode)
        listOf("https://appassets.androidplatform.net/", "https://example.com/script.js", "file:///etc/hosts").forEach {
            assertEquals(403, botScreenResponse(Uri.parse(it))?.statusCode)
        }
    }

    @Test
    fun `web bridge surfaces unclean disconnect with recorded JS error and clears error on restart`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val webView = WebView(context)
        val scripts = ArrayList<String>()
        val api = BotScreenApi { method, _, _ ->
            when (method) {
                "display.status" -> Json.parseToJsonElement(
                    """{"supported":true,"installed":true,"running":true,"geometry":"1280x800","lease":{"holder":"agent","epoch":1},"profile_key":"k"}""",
                ) as JsonObject
                "display.observe" -> Json.parseToJsonElement(
                    """{"ticket":"t1","viewer_id":"v1","path":"/api/display/ws","supported":true,"running":true,"lease":{"holder":"agent","epoch":1}}""",
                ) as JsonObject
                else -> error(method)
            }
        }
        val opener = BotScreenStreamOpener { _, _, _ ->
            object : BotScreenStreamSocket {
                override fun send(bytes: ByteArray) {}
                override fun close() {}
            }
        }
        val model = BotScreenModel("ann", api, opener, CoroutineScope(Dispatchers.Unconfined))
        val page = WebBotScreenPage(
            model = model,
            scope = CoroutineScope(Dispatchers.Unconfined),
            postToMain = { it.run() },
            evalJs = { _, script -> scripts += script },
        ).apply { this.webView = webView }

        model.load()
        page.post("""{"type":"ready"}""")
        page.post("""{"type":"connected","stream":2}""")
        assertEquals(BotScreenStream.Live, model.state.value.stream)

        // Clean disconnect does not transition to Lost.
        page.post("""{"type":"disconnected","stream":2,"clean":true}""")
        assertEquals(BotScreenStream.Live, model.state.value.stream)

        // Unclean disconnect surfaces the last recorded JS error and ignores generic 403 resource errors.
        page.recordError("RFB failure: unsupported security type")
        page.recordError("Failed to load resource: the server responded with a status of 403 (Blocked)")
        page.post("""{"type":"disconnected","stream":2,"clean":false}""")
        assertEquals(BotScreenStream.Lost("RFB failure: unsupported security type"), model.state.value.stream)

        // Starting a new stream clears the previous error; a lone 403 resource error does not pollute lastError.
        page.recordError("stale error")
        model.attach()
        val restartedTag = Regex("""stream: (\d+)""").find(scripts.last())!!.groupValues[1].toInt()
        page.recordError("Failed to load resource: the server responded with a status of 403 ()")
        page.post("""{"type":"disconnected","stream":$restartedTag,"clean":false}""")
        assertEquals(BotScreenStream.Lost("The screen's stream was lost."), model.state.value.stream)

        // syncViewport emits the resize/autoscale nudge when ready.
        val beforeSync = scripts.size
        page.syncViewport()
        assertEquals(beforeSync + 1, scripts.size)
        assertTrue(scripts.last().contains("new Event('resize')"))
        webView.destroy()
    }

    @Test
    fun `web bridge routes ready, stream open, data, and render process loss cleanly`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val webView = WebView(context)
        val scripts = ArrayList<String>()
        var streamListener: BotScreenStreamListener? = null
        val api = BotScreenApi { method, _, _ ->
            when (method) {
                "display.status" -> Json.parseToJsonElement(
                    """{"supported":true,"installed":true,"running":true,"geometry":"1280x800","lease":{"holder":"agent","epoch":1},"profile_key":"k"}""",
                ) as JsonObject
                "display.observe" -> Json.parseToJsonElement(
                    """{"ticket":"t1","viewer_id":"v1","path":"/api/display/ws","supported":true,"running":true,"lease":{"holder":"agent","epoch":1}}""",
                ) as JsonObject
                else -> error(method)
            }
        }
        val opener = BotScreenStreamOpener { _, _, listener ->
            streamListener = listener
            object : BotScreenStreamSocket {
                override fun send(bytes: ByteArray) {}
                override fun close() {}
            }
        }
        val model = BotScreenModel("ann", api, opener, CoroutineScope(Dispatchers.Unconfined))
        val page = WebBotScreenPage(
            model = model,
            scope = CoroutineScope(Dispatchers.Unconfined),
            postToMain = { it.run() },
            evalJs = { _, script -> scripts += script },
        ).apply { this.webView = webView }

        model.load()
        // Before ready, calls must not invoke evaluateJavascript.
        page.streamOpened()
        assertTrue(scripts.isEmpty())

        // Calling syncViewport before ready queues it until ready arrives, before start().
        page.syncViewport()
        assertTrue(scripts.isEmpty())

        page.post("""{"type":"ready"}""")
        assertTrue(scripts[0].contains("new Event('resize')"))
        assertEquals("conduitScreen.start({viewOnly: true, stream: 2})", scripts.last())
        val beforeBytesCount = scripts.size

        streamListener!!.onBytes("RFB 003.008\n".toByteArray())
        assertEquals(beforeBytesCount, scripts.size)
        streamListener.onOpen()
        assertEquals("conduitScreen.opened()", scripts[beforeBytesCount])
        assertEquals("conduitScreen.data('UkZCIDAwMy4wMDgK')", scripts[beforeBytesCount + 1])

        val beforeConnectedCount = scripts.size
        page.post("""{"type":"connected","stream":2}""")
        assertEquals(BotScreenStream.Live, model.state.value.stream)
        assertEquals(beforeConnectedCount + 1, scripts.size)
        assertTrue(scripts.last().contains("new Event('resize')"))

        // Renderer crash must fail to Lost with Reconnect rather than leaving a dead black box.
        page.renderProcessGone()
        assertTrue(model.state.value.stream is BotScreenStream.Lost)
        webView.destroy()
    }

    @Test
    fun `zoom container measures WebView to exact non-zero dimensions across zoom and reset`() {
        val context = RuntimeEnvironment.getApplication()
        var measuredWSpec = 0
        var measuredHSpec = 0
        var bounds = listOf(0, 0, 0, 0)
        val webView = object : WebView(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                measuredWSpec = widthMeasureSpec
                measuredHSpec = heightMeasureSpec
                setMeasuredDimension(
                    MeasureSpec.getSize(widthMeasureSpec),
                    MeasureSpec.getSize(heightMeasureSpec),
                )
            }

            @Suppress("OVERRIDE_DEPRECATION")
            override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
                bounds = listOf(l, t, r, b)
            }
        }
        val container = BotScreenZoomContainer(context, webView)

        val wSpec = View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY)
        val hSpec = View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY)
        container.measure(wSpec, hSpec)
        container.layout(0, 0, 800, 500)

        assertEquals(View.MeasureSpec.EXACTLY, View.MeasureSpec.getMode(measuredWSpec))
        assertEquals(View.MeasureSpec.EXACTLY, View.MeasureSpec.getMode(measuredHSpec))
        assertEquals(800, View.MeasureSpec.getSize(measuredWSpec))
        assertEquals(500, View.MeasureSpec.getSize(measuredHSpec))
        assertEquals(listOf(0, 0, 800, 500), bounds)
        assertFalse(container.zoom.isZoomed)

        container.zoomTo(2f, 400f, 250f)
        assertTrue(container.zoom.isZoomed)
        assertEquals(1600, View.MeasureSpec.getSize(measuredWSpec))
        assertEquals(1000, View.MeasureSpec.getSize(measuredHSpec))
        assertEquals(listOf(-400, -250, 1200, 750), bounds)

        container.resetZoom()
        assertFalse(container.zoom.isZoomed)
        assertEquals(800, View.MeasureSpec.getSize(measuredWSpec))
        assertEquals(500, View.MeasureSpec.getSize(measuredHSpec))
        assertEquals(listOf(0, 0, 800, 500), bounds)
        webView.destroy()
    }

    @Test
    fun `zoom container toggles clipToOutline with radius and size and fires viewport resize callback`() {
        val context = RuntimeEnvironment.getApplication()
        val webView = WebView(context)
        val container = BotScreenZoomContainer(context, webView)
        var resizedCalls = 0
        container.onViewportResized = { resizedCalls++ }

        // Starts unclipped at 0x0 and radius 0.
        assertFalse(container.clipToOutline)

        // Non-zero radius at 0x0 stays unclipped so empty outlines never black out the WebView.
        container.setCornerRadiusPx(12f)
        assertFalse(container.clipToOutline)

        // Measuring and laying out to non-zero size enables clipping and notifies resize callback.
        val wSpec = View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY)
        val hSpec = View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY)
        container.measure(wSpec, hSpec)
        container.layout(0, 0, 640, 400)
        assertTrue(container.clipToOutline)
        assertEquals(1, resizedCalls)

        // Full-screen radius 0 disables clipToOutline even when sized.
        container.setCornerRadiusPx(0f)
        assertFalse(container.clipToOutline)

        // Restoring non-zero radius re-enables clipToOutline.
        container.setCornerRadiusPx(10f)
        assertTrue(container.clipToOutline)

        // Collapsing back to 0x0 disables clipToOutline and does not invoke onViewportResized.
        val zeroSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.EXACTLY)
        container.measure(zeroSpec, zeroSpec)
        container.layout(0, 0, 0, 0)
        assertFalse(container.clipToOutline)
        assertEquals(1, resizedCalls)
        webView.destroy()
    }
}
