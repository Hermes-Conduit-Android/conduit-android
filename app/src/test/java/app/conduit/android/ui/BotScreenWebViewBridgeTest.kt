package app.conduit.android.ui

import android.app.Application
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
        val moduleIndex = built.indexOf("<script type=\"module\">")
        assertTrue(shimIndex > 0)
        assertTrue(videoDecoderIndex > shimIndex)
        assertTrue(moduleIndex > videoDecoderIndex)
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

        page.post("""{"type":"ready"}""")
        assertEquals("conduitScreen.start({viewOnly: true, stream: 2})", scripts.last())
        val beforeBytesCount = scripts.size

        streamListener!!.onBytes("RFB 003.008\n".toByteArray())
        assertEquals(beforeBytesCount, scripts.size)
        streamListener.onOpen()
        assertEquals("conduitScreen.opened()", scripts[beforeBytesCount])
        assertEquals("conduitScreen.data('UkZCIDAwMy4wMDgK')", scripts[beforeBytesCount + 1])

        page.post("""{"type":"connected","stream":2}""")
        assertEquals(BotScreenStream.Live, model.state.value.stream)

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
}
