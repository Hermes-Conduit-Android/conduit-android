package app.conduit.android.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Bot Screen's models and lease rules, after iOS BotScreen.swift. */
class BotScreenTest {
    private fun obj(text: String) = Json.parseToJsonElement(text) as JsonObject

    @Test
    fun `status reads support, install, running, geometry and the lease`() {
        val status = BotScreenStatus.parse(
            obj("""{"supported":true,"profile":"ann","installed":false,"missing":["xvfb","x11vnc"],"running":false,"geometry":"1280x800","install_command":"sudo apt install xvfb","blocker":"","lease":{"holder":"human","viewer_hash":"abc","epoch":4},"profile_key":"k"}"""),
        )!!
        assertTrue(status.isSupported)
        assertEquals(listOf("xvfb", "x11vnc"), status.missing)
        assertEquals("sudo apt install xvfb", status.installCommand)
        assertNull(status.blocker)
        assertEquals(1.6f, status.aspectRatio, 0.001f)
        assertEquals(BotScreenLease("human", "abc", 4), status.lease)
        assertEquals("k", status.profileKey)
        assertNull(BotScreenStatus.parse(obj("""{"profile":"ann"}""")))
        assertEquals(1.6f, BotScreenStatus.parse(obj("""{"supported":true,"geometry":"bad"}"""))!!.aspectRatio, 0.001f)
        assertEquals(1.5f, BotScreenStatus.parse(obj("""{"supported":true,"geometry":"1500x1000"}"""))!!.aspectRatio, 0.001f)
    }

    @Test
    fun `a lease is held only by the viewer whose hash it carries`() {
        val lease = BotScreenLease("human", BotScreenLease.hash("viewer-1"), 1)
        assertTrue(lease.isHeld(BotScreenLease.hash("viewer-1")))
        assertFalse(lease.isHeld(BotScreenLease.hash("viewer-2")))
        assertFalse(lease.isHeld(null))
        assertFalse(BotScreenLease("agent", BotScreenLease.hash("viewer-1"), 1).isHeld(BotScreenLease.hash("viewer-1")))
        assertEquals("ba7816bf8f01", BotScreenLease.hash("abc"))
        assertEquals(BotScreenLease(), BotScreenLease.parse(null))
    }

    @Test
    fun `keysyms follow the type bar rules`() {
        assertEquals(listOf(0x61, 0xFF0D, 0xFF09, 0xE9, 0x0100_0000 + 0x4E2D, 0x0100_0000 + 0x1F600), BotScreenKey.keysyms("a\n\té中😀"))
        assertEquals(listOf(0xFF0D), BotScreenKey.keysyms("\r\n"))
        assertEquals(0xFF08, BotScreenKey.Backspace.keysym)
        assertEquals(0x0100_0000 + 0x7F, BotScreenKey.keysym(0x7F))
    }

    @Test
    fun `page messages parse by type`() {
        assertEquals(BotScreenPageMessage.Ready, BotScreenPageMessage.parse(obj("""{"type":"ready"}""")))
        assertEquals(BotScreenPageMessage.Send(3, "AAEC"), BotScreenPageMessage.parse(obj("""{"type":"send","stream":3,"data":"AAEC"}""")))
        assertEquals(BotScreenPageMessage.Disconnected(3, true), BotScreenPageMessage.parse(obj("""{"type":"disconnected","stream":3,"clean":true}""")))
        assertEquals(BotScreenPageMessage.Failed(null, "x"), BotScreenPageMessage.parse(obj("""{"type":"failed","reason":"x"}""")))
        assertNull(BotScreenPageMessage.parse(obj("""{"type":"send"}""")))
        assertNull(BotScreenPageMessage.parse(obj("""{"type":"other"}""")))
    }

    // --- the model ---

    private class FakePage : BotScreenPage {
        val log = ArrayList<String>()
        var tag = -1
        val keys = ArrayList<List<Int>>()
        override fun startStream(viewOnly: Boolean, tag: Int) { this.tag = tag; log += "start viewOnly=$viewOnly" }
        override fun streamOpened() { log += "opened" }
        override fun streamData(base64: String) { log += "data $base64" }
        override fun streamClosed(code: Int) { log += "closed $code" }
        override fun stopStream() { log += "stop" }
        override fun setViewOnly(viewOnly: Boolean) { log += "viewOnly=$viewOnly" }
        override fun sendKeysyms(keysyms: List<Int>) { keys += keysyms }
    }

    private class FakeHost {
        var running = true
        var lease = """{"holder":"agent","epoch":1}"""
        val calls = ArrayList<String>()
        var tickets = 0
        val sockets = ArrayList<FakeSocket>()
        val listeners = ArrayList<BotScreenStreamListener>()

        fun status() = """{"supported":true,"installed":true,"running":$running,"geometry":"1000x500","lease":$lease,"profile_key":"k"}"""

        val api = BotScreenApi { method, params, _ ->
            calls += method
            val viewer = (params["viewer_id"] as? JsonPrimitive)?.content
            when (method) {
                "display.status" -> Json.parseToJsonElement(status()) as JsonObject
                "display.start" -> { running = true; Json.parseToJsonElement(status()) as JsonObject }
                "display.stop" -> { running = false; Json.parseToJsonElement(status()) as JsonObject }
                "display.observe" -> Json.parseToJsonElement("""{"ticket":"t${++tickets}","viewer_id":"${viewer ?: "v1"}","path":"/api/display/ws","supported":true,"running":true,"lease":$lease}""") as JsonObject
                "display.lease.acquire" -> { lease = """{"holder":"human","viewer_hash":"${BotScreenLease.hash(viewer!!)}","epoch":2}"""; Json.parseToJsonElement("""{"lease":$lease}""") as JsonObject }
                "display.lease.release" -> { lease = """{"holder":"agent","epoch":3}"""; Json.parseToJsonElement("""{"lease":$lease}""") as JsonObject }
                else -> error(method)
            }
        }

        class FakeSocket : BotScreenStreamSocket {
            val sent = ArrayList<ByteArray>()
            var closed = false
            override fun send(bytes: ByteArray) { sent += bytes }
            override fun close() { closed = true }
        }

        val opener = BotScreenStreamOpener { _, ticket, listener ->
            calls += "open $ticket"
            listeners += listener
            FakeSocket().also { sockets += it }
        }
    }

    private fun model(host: FakeHost) = BotScreenModel("ann", host.api, host.opener, CoroutineScope(Dispatchers.Unconfined))

    @Test
    fun `a running screen attaches once a page is ready and goes live when the page connects`() = runBlocking {
        val host = FakeHost(); val page = FakePage(); val model = model(host)
        model.load()
        assertEquals(BotScreenAvailability.Available, model.state.value.availability)
        assertTrue(host.calls.none { it.startsWith("open") })
        model.pageReady(page)
        assertEquals(listOf("display.status", "display.observe", "open t1"), host.calls)
        assertEquals(BotScreenStream.Connecting, model.state.value.stream)
        assertTrue(page.log.contains("start viewOnly=true"))
        host.listeners[0].onOpen()
        assertTrue(page.log.contains("opened"))
        model.pageConnected(page.tag)
        assertEquals(BotScreenStream.Live, model.state.value.stream)
        host.listeners[0].onBytes(byteArrayOf(1, 2, 3))
        assertTrue(page.log.contains("data AQID"))
        model.pageSent("BAUG", page.tag)
        assertEquals(listOf<Byte>(4, 5, 6), host.sockets[0].sent[0].toList())
        model.pageSent("BAUG", page.tag + 1)
        assertEquals(1, host.sockets[0].sent.size)
    }

    @Test
    fun `bytes arriving before the page is told the stream opened are held and flushed behind it`() = runBlocking {
        val host = FakeHost(); val page = FakePage(); val model = model(host)
        model.load(); model.pageReady(page)
        // The RFB banner is the server's first bytes and can reach the listener before the
        // open callback runs on the main scope; the page would drop it there.
        host.listeners[0].onBytes(byteArrayOf(1, 2, 3))
        assertFalse(page.log.contains("data AQID"))
        host.listeners[0].onOpen()
        val openedAt = page.log.indexOf("opened")
        val dataAt = page.log.indexOf("data AQID")
        assertTrue(openedAt >= 0 && dataAt > openedAt)
        host.listeners[0].onBytes(byteArrayOf(4))
        assertTrue(page.log.contains("data BA=="))
    }

    @Test
    fun `unsupported hosts and hermes without display offer nothing`() = runBlocking {
        val host = FakeHost()
        val unsupported = BotScreenModel("ann", BotScreenApi { _, _, _ -> Json.parseToJsonElement("""{"supported":false}""") as JsonObject }, host.opener, CoroutineScope(Dispatchers.Unconfined))
        unsupported.load()
        assertEquals(BotScreenAvailability.Unsupported, unsupported.state.value.availability)
        val old = BotScreenModel("ann", BotScreenApi { _, _, _ -> throw app.conduit.android.net.RpcError(BotScreenApi.METHOD_NOT_FOUND, "no", null) }, host.opener, CoroutineScope(Dispatchers.Unconfined))
        old.load()
        assertEquals(BotScreenAvailability.Unsupported, old.state.value.availability)
    }

    @Test
    fun `taking over lets the keyboard type and handing back stops it`() = runBlocking {
        val host = FakeHost(); val page = FakePage(); val model = model(host)
        model.load(); model.pageReady(page)
        model.type("hi")
        assertTrue(page.keys.isEmpty())
        model.takeOver()
        assertTrue(model.state.value.iHold)
        assertFalse(model.state.value.someoneElseHolds)
        assertTrue(page.log.last() == "viewOnly=false")
        model.type("hi\n")
        assertEquals(listOf(listOf(0x68, 0x69, 0xFF0D)), page.keys)
        model.press(BotScreenKey.Escape)
        assertEquals(listOf(0xFF1B), page.keys.last())
        model.handBack()
        assertFalse(model.state.value.iHold)
        assertTrue(page.log.last() == "viewOnly=true")
    }

    @Test
    fun `another device's hold is seen and a stale answer never undoes a newer lease`() = runBlocking {
        val host = FakeHost(); val page = FakePage(); val model = model(host)
        host.lease = """{"holder":"human","viewer_hash":"zzz","epoch":5}"""
        model.load(); model.pageReady(page)
        assertTrue(model.state.value.someoneElseHolds)
        // A status read that predates it keeps the newer lease.
        host.lease = """{"holder":"agent","epoch":2}"""
        model.load()
        assertEquals(5, model.state.value.status!!.lease.epoch)
        assertTrue(model.state.value.someoneElseHolds)
    }

    @Test
    fun `control taken by another device watches again a few times then gives up`() = runBlocking {
        val host = FakeHost(); val page = FakePage(); val model = model(host)
        model.load(); model.pageReady(page)
        repeat(3) { n ->
            host.listeners.last().onClosed(BotScreenApi.CONTROL_TAKEN_CODE)
            assertEquals("attach ${n + 1}", n + 2, host.sockets.size)
        }
        host.listeners.last().onClosed(BotScreenApi.CONTROL_TAKEN_CODE)
        assertEquals(4, host.sockets.size)
        assertTrue(model.state.value.stream is BotScreenStream.Lost)
    }

    @Test
    fun `a failed handshake or a lost stream says so, a clean close is idle`() = runBlocking {
        val host = FakeHost(); val page = FakePage(); val model = model(host)
        model.load(); model.pageReady(page)
        model.pageFailed("refused", page.tag)
        assertEquals(BotScreenStream.Lost("refused"), model.state.value.stream)
        assertNotNull(host.sockets[0]); assertTrue(host.sockets[0].closed)
        model.attach()
        // The screen stopped meanwhile: the read after the close finds nothing to watch.
        host.running = false
        host.listeners.last().onClosed(1000)
        assertEquals(BotScreenStream.Idle, model.state.value.stream)
    }

    @Test
    fun `stop detaches and close hands a hold back`() = runBlocking {
        val host = FakeHost(); val page = FakePage(); val model = model(host)
        model.load(); model.pageReady(page); model.takeOver()
        model.close()
        assertTrue(host.calls.contains("display.lease.release"))
        assertEquals(BotScreenStream.Idle, model.state.value.stream)
        val other = FakeHost(); val p2 = FakePage(); val m2 = model(other)
        m2.load(); m2.pageReady(p2)
        m2.stop()
        assertEquals(BotScreenStream.Idle, m2.state.value.stream)
        assertFalse(m2.state.value.status!!.isRunning)
    }
}
