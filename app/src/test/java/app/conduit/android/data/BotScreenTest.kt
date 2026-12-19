package app.conduit.android.data

import app.conduit.android.net.RpcError
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

/** The Bot Screen's models and lease rules, after iOS BotScreen.swift. */
class BotScreenTest {
    @Before
    fun setUp() = BotScreenModel.resetForTesting()

    @After
    fun tearDown() = BotScreenModel.resetForTesting()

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
        var installed = true
        var epoch = 1
        var lease = """{"holder":"agent","epoch":1}"""
        val calls = ArrayList<String>()
        val paramsLog = ArrayList<Pair<String, JsonObject>>()
        var tickets = 0
        val sockets = ArrayList<FakeSocket>()
        val listeners = ArrayList<BotScreenStreamListener>()
        val events = MutableSharedFlow<BotScreenEvent>(extraBufferCapacity = 64)
        val pendingSudo = LinkedHashMap<String, String>()
        val sudoReplies = ArrayList<Pair<String, String>>()
        var sudoShouldSucceed = true
        var installStarted = true
        var installGate: CompletableDeferred<Boolean>? = null
        var acquireGate: CompletableDeferred<Unit>? = null
        var releaseGate: CompletableDeferred<Unit>? = null
        var releaseFailuresRemaining = 0
        var releaseError: Exception? = null
        var openSynchronously = false

        fun status() = """{"supported":true,"installed":$installed,"running":$running,"geometry":"1000x500","lease":$lease,"profile_key":"k"}"""

        val api = BotScreenApi(
            events = events,
            respondToDisplaySudo = { id, password ->
                sudoReplies += id to password
                if (sudoShouldSucceed) {
                    pendingSudo.remove(id)
                    true
                } else {
                    false
                }
            },
            pendingDisplaySudo = { pendingSudo.toMap() },
        ) { method, params, _ ->
            calls += method
            paramsLog += method to params
            val viewer = (params["viewer_id"] as? JsonPrimitive)?.content
            when (method) {
                "display.status" -> Json.parseToJsonElement(status()) as JsonObject
                "display.start" -> { running = true; Json.parseToJsonElement(status()) as JsonObject }
                "display.stop" -> { running = false; Json.parseToJsonElement(status()) as JsonObject }
                "display.install" -> {
                    val started = installGate?.await() ?: installStarted
                    Json.parseToJsonElement("""{"started":$started}""") as JsonObject
                }
                "display.switchSandboxImage" -> Json.parseToJsonElement(status()) as JsonObject
                "display.observe" -> Json.parseToJsonElement("""{"ticket":"t${++tickets}","viewer_id":"${viewer ?: "v1"}","path":"/api/display/ws","supported":true,"installed":$installed,"running":true,"lease":$lease,"profile_key":"k"}""") as JsonObject
                "display.lease.acquire" -> {
                    acquireGate?.await()
                    lease = """{"holder":"human","viewer_hash":"${BotScreenLease.hash(viewer!!)}","epoch":${++epoch}}"""
                    Json.parseToJsonElement("""{"lease":$lease}""") as JsonObject
                }
                "display.lease.release" -> {
                    releaseGate?.await()
                    if (releaseFailuresRemaining > 0) {
                        releaseFailuresRemaining--
                        throw releaseError ?: IOException("offline")
                    }
                    lease = """{"holder":"agent","epoch":${++epoch}}"""
                    Json.parseToJsonElement("""{"lease":$lease}""") as JsonObject
                }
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
            val sock = FakeSocket().also { sockets += it }
            if (openSynchronously) listener.onOpen()
            sock
        }
    }

    private fun model(
        host: FakeHost,
        scope: CoroutineScope = CoroutineScope(Dispatchers.Unconfined),
        releaseScope: CoroutineScope = scope,
        retryDelaysMs: List<Long> = listOf(1L, 1L, 1L),
    ) = BotScreenModel("ann", host.api, host.opener, scope, releaseScope, retryDelaysMs = retryDelaysMs)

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

    @Test
    fun `status parses image_switch and ignores missing or empty target_image`() {
        val withSwitch = BotScreenStatus.parse(
            obj("""{"supported":true,"image_switch":{"current_image":"base:1","target_image":"desktop:2"}}"""),
        )!!
        assertEquals(BotScreenStatus.ImageSwitch("base:1", "desktop:2"), withSwitch.imageSwitch)

        val emptyTarget = BotScreenStatus.parse(
            obj("""{"supported":true,"image_switch":{"current_image":"base:1","target_image":""}}"""),
        )!!
        assertNull(emptyTarget.imageSwitch)

        val missingTarget = BotScreenStatus.parse(
            obj("""{"supported":true,"image_switch":{"current_image":"base:1"}}"""),
        )!!
        assertNull(missingTarget.imageSwitch)
    }

    @Test
    fun `stream buffer holds early bytes behind open and chunks large bursts`() {
        val buffer = BotScreenStreamBuffer(pieceBytes = 3)
        assertFalse(buffer.append(byteArrayOf(1, 2)))
        assertTrue(buffer.drain().isEmpty())
        val initial = buffer.markOpenedAndDrain()
        assertEquals(listOf("AQI="), initial)
        assertTrue(buffer.append(byteArrayOf(3, 4, 5, 6, 7)))
        assertEquals(listOf("AwQF", "Bgc="), buffer.drain())
    }

    @Test
    fun `stream buffer default piece size is 64 KB and splits larger payloads`() {
        assertEquals(64 * 1024, BotScreenStreamBuffer.DEFAULT_PIECE_BYTES)
        val buffer = BotScreenStreamBuffer()
        val payload = ByteArray(BotScreenStreamBuffer.DEFAULT_PIECE_BYTES * 2 + 10) { it.toByte() }
        buffer.append(payload)
        val pieces = buffer.markOpenedAndDrain()
        assertEquals(3, pieces.size)
        val reassembled = pieces.flatMap { java.util.Base64.getDecoder().decode(it).toList() }.toByteArray()
        assertTrue(payload.contentEquals(reassembled))
    }

    @Test
    fun `unclean page disconnect transitions to Lost while clean disconnect is benign`() = runBlocking {
        val host = FakeHost(); val page = FakePage(); val model = model(host)
        model.load(); model.pageReady(page)
        model.pageConnected(page.tag)
        assertEquals(BotScreenStream.Live, model.state.value.stream)

        // Clean disconnect stays benign.
        model.pageDisconnected(clean = true, tag = page.tag, reason = "ignored")
        assertEquals(BotScreenStream.Live, model.state.value.stream)

        // Stale tag is ignored.
        model.pageDisconnected(clean = false, tag = page.tag + 1, reason = "stale")
        assertEquals(BotScreenStream.Live, model.state.value.stream)

        // Unclean disconnect with a reason surfaces it and detaches the socket.
        model.pageDisconnected(clean = false, tag = page.tag, reason = "RFB failure: unsupported")
        assertEquals(BotScreenStream.Lost("RFB failure: unsupported"), model.state.value.stream)
        assertTrue(host.sockets[0].closed)

        // Unclean disconnect with blank reason falls back to the generic lost message.
        model.attach()
        model.pageDisconnected(clean = false, tag = page.tag, reason = "   ")
        assertEquals(BotScreenStream.Lost("The screen's stream was lost."), model.state.value.stream)
    }

    @Test
    fun `synchronous onOpen inside opener still delivers streamOpened after socket is bound`() = runBlocking {
        val host = FakeHost().apply { openSynchronously = true }
        val page = FakePage()
        val model = model(host)
        model.load()
        model.pageReady(page)
        assertTrue(page.log.contains("opened"))
        model.pageSent("BAUG", page.tag)
        assertEquals(listOf<Byte>(4, 5, 6), host.sockets[0].sent[0].toList())
    }

    @Test
    fun `install streams log capped at 400 lines and handles done codes and late RPC reply`() = runBlocking {
        val host = FakeHost().apply { installed = false; running = false }
        val gate = CompletableDeferred<Boolean>()
        host.installGate = gate
        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        val model = model(host, scope)
        model.load()

        val installJob = scope.launch { model.install() }
        repeat(410) { i ->
            host.events.emit(BotScreenEvent.Display("display.install.log", obj("""{"profile_key":"k","line":"line-$i"}""")))
        }
        assertTrue(model.state.value.isInstalling)
        assertEquals(BotScreenModel.MAX_LOG_LINES, model.state.value.installLog.size)
        assertEquals("line-10", model.state.value.installLog.first())
        assertEquals("line-409", model.state.value.installLog.last())

        // Done with code 0 clears log and applies updated status; late RPC reply must not flip isInstalling back.
        host.events.emit(
            BotScreenEvent.Display(
                "display.install.done",
                obj("""{"profile_key":"k","code":0,"status":{"supported":true,"installed":true,"running":false,"profile_key":"k"}}"""),
            ),
        )
        assertFalse(model.state.value.isInstalling)
        assertTrue(model.state.value.installLog.isEmpty())
        assertTrue(model.state.value.status!!.isInstalled)

        gate.complete(true)
        installJob.join()
        assertFalse(model.state.value.isInstalling)

        // Code -2 sets no-sudo message; other non-zero keeps log + failure message.
        host.events.emit(BotScreenEvent.Display("display.install.log", obj("""{"profile_key":"k","line":"err"}""")))
        host.events.emit(BotScreenEvent.Display("display.install.done", obj("""{"profile_key":"k","code":-2}""")))
        assertEquals("This host has no sudo. Run the install command on the host yourself.", model.state.value.error)
        assertEquals(listOf("err"), model.state.value.installLog)

        host.events.emit(BotScreenEvent.Display("display.install.done", obj("""{"profile_key":"k","code":1}""")))
        assertEquals("The install didn't finish. Its log is below.", model.state.value.error)

        model.continueAfterInstall()
        assertTrue(model.state.value.installLog.isEmpty())
        assertNull(model.state.value.error)
        scope.cancel()
    }

    @Test
    fun `sudo prompt buffers before load, recovers on reopen, restores on failure, and clears on cancel`() = runBlocking {
        val host = FakeHost().apply { installed = false; running = false }
        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        val model = model(host, scope)

        // Buffered before load().
        host.events.emit(BotScreenEvent.SudoRequested("req-1", "k"))
        assertNull(model.state.value.sudoRequestId)
        model.load()
        assertEquals("req-1", model.state.value.sudoRequestId)
        assertTrue(model.state.value.isInstalling)

        // Failed answerSudo restores sudoRequestId only when still pending and installing.
        host.pendingSudo["req-1"] = "k"
        host.sudoShouldSucceed = false
        model.answerSudo("bad")
        assertEquals("req-1", model.state.value.sudoRequestId)

        // Successful answerSudo clears sudoRequestId and sends password.
        host.sudoShouldSucceed = true
        model.answerSudo("secret")
        assertNull(model.state.value.sudoRequestId)
        assertEquals("req-1" to "secret", host.sudoReplies.last())

        // Cancelled sudo clears active and buffered prompts.
        host.events.emit(BotScreenEvent.SudoRequested("req-2", "k"))
        assertEquals("req-2", model.state.value.sudoRequestId)
        host.events.emit(BotScreenEvent.SudoCancelled("req-2"))
        assertNull(model.state.value.sudoRequestId)

        // Reopen picks up an open sudo request from pendingDisplaySudo.
        host.pendingSudo["req-3"] = "k"
        val reopened = model(host, scope)
        reopened.load()
        assertEquals("req-3", reopened.state.value.sudoRequestId)
        assertTrue(reopened.state.value.isInstalling)
        scope.cancel()
    }

    @Test
    fun `switchImage sends approve flag and live display events filter by profile_key`() = runBlocking {
        val host = FakeHost().apply { running = false }
        val page = FakePage()
        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        val model = model(host, scope)
        model.load()
        model.pageReady(page)

        model.switchImage(approve = true)
        model.switchImage(approve = false)
        val switches = host.paramsLog.filter { it.first == "display.switchSandboxImage" }
        assertEquals(true, (switches[0].second["approve"] as? JsonPrimitive)?.booleanOrNull)
        assertEquals(false, (switches[1].second["approve"] as? JsonPrimitive)?.booleanOrNull)

        // Wrong profile_key ignored.
        host.events.emit(BotScreenEvent.Display("display.lease", obj("""{"profile_key":"other","lease":{"holder":"human","viewer_hash":"x","epoch":9}}""")))
        assertEquals(1, model.state.value.status!!.lease.epoch)

        // Matching profile_key updates lease respecting epoch monotonicity.
        host.events.emit(BotScreenEvent.Display("display.lease", obj("""{"profile_key":"k","lease":{"holder":"human","viewer_hash":"x","epoch":5}}""")))
        assertEquals(5, model.state.value.status!!.lease.epoch)
        host.events.emit(BotScreenEvent.Display("display.lease", obj("""{"profile_key":"k","lease":{"holder":"agent","epoch":3}}""")))
        assertEquals(5, model.state.value.status!!.lease.epoch)

        // Matching display.status flipping running to true auto-attaches.
        host.running = true
        host.events.emit(BotScreenEvent.Display("display.status", obj("""{"supported":true,"installed":true,"running":true,"geometry":"1280x800","lease":{"holder":"agent","epoch":6},"profile_key":"k"}""")))
        assertEquals(BotScreenStream.Connecting, model.state.value.stream)
        scope.cancel()
    }

    @Test
    fun `owed hand-back retries on transport and -32603 errors, clears on refusal, and drains on load`() = runBlocking {
        val host = FakeHost()
        val page = FakePage()
        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        val model = model(host, scope, retryDelaysMs = listOf(0L, 0L, 0L))
        model.load(); model.pageReady(page); model.takeOver()

        // First handBack fails with -32603, then retry succeeds and clears error + owed release.
        host.releaseFailuresRemaining = 1
        host.releaseError = RpcError(BotScreenApi.INTERNAL_ERROR, "internal", null)
        model.handBack()
        assertNull(model.state.value.error)
        assertNull(BotScreenModel.owedReleaseFor(model.stateKey))
        assertFalse(model.state.value.iHold)

        // Non--32603 RpcError (4003 refusal) clears owed release immediately and does not retry.
        host.releaseError = null
        model.takeOver()
        val callsBefore = host.calls.count { it == "display.lease.release" }
        host.releaseFailuresRemaining = 1
        host.releaseError = RpcError(4003, "not holder", null)
        model.handBack()
        assertEquals(callsBefore + 1, host.calls.count { it == "display.lease.release" })
        assertNull(BotScreenModel.owedReleaseFor(model.stateKey))

        // Exhausted retries leave owed release; next load() drains release before display.status.
        host.releaseError = null
        model.takeOver()
        host.releaseFailuresRemaining = 10
        host.releaseError = IOException("offline")
        model.close(reconnecting = false)
        assertNotNull(BotScreenModel.owedReleaseFor(model.stateKey))

        host.releaseFailuresRemaining = 0
        host.releaseError = null
        host.calls.clear()
        val nextModel = model(host, scope)
        nextModel.load()
        assertEquals("display.lease.release", host.calls[0])
        assertEquals("display.status", host.calls[1])
        assertNull(BotScreenModel.owedReleaseFor(nextModel.stateKey))
        scope.cancel()
    }

    @Test
    fun `takeOver cancels owed release, post-close takeOver releases, and close(reconnecting) keeps hold`() = runBlocking {
        val host = FakeHost()
        val page = FakePage()
        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        val model = model(host, scope, retryDelaysMs = emptyList())
        model.load(); model.pageReady(page); model.takeOver()

        // close(reconnecting = true) detaches without releasing or marking owed; viewerId persists.
        val releasesBefore = host.calls.count { it == "display.lease.release" }
        model.close(reconnecting = true)
        assertEquals(releasesBefore, host.calls.count { it == "display.lease.release" })
        assertNull(BotScreenModel.owedReleaseFor(model.stateKey))
        assertEquals("v1", BotScreenModel.viewerIdFor(model.stateKey))

        // Failed close marks owed release; subsequent takeOver cancels it.
        host.releaseFailuresRemaining = 1
        model.close(reconnecting = false)
        assertEquals("v1", BotScreenModel.owedReleaseFor(model.stateKey))
        host.releaseFailuresRemaining = 0
        model.takeOver()
        assertNull(BotScreenModel.owedReleaseFor(model.stateKey))

        // takeOver answered after close() immediately sends owed release.
        val gate = CompletableDeferred<Unit>()
        host.acquireGate = gate
        val takeOverJob = scope.launch { model.takeOver() }
        model.close(reconnecting = false)
        val releasesBeforeResume = host.calls.count { it == "display.lease.release" }
        gate.complete(Unit)
        takeOverJob.join()
        assertTrue(host.calls.count { it == "display.lease.release" } > releasesBeforeResume)
        scope.cancel()
    }

    @Test
    fun `cancelled handBack spawns owed release on releaseScope and foregrounded reports prior away state`() = runBlocking {
        val host = FakeHost()
        val page = FakePage()
        val uiScope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        val releaseScope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        val model = model(host, uiScope, releaseScope, retryDelaysMs = emptyList())
        model.load(); model.pageReady(page); model.takeOver()

        assertFalse(model.foregrounded())
        model.backgrounded()
        assertTrue(model.foregrounded())
        assertFalse(model.foregrounded())
        model.load()
        model.takeOver()

        val releaseGate = CompletableDeferred<Unit>()
        host.releaseGate = releaseGate
        val releasesBefore = host.calls.count { it == "display.lease.release" }
        val handBackJob = uiScope.launch { model.handBack() }
        // Cancel the UI scope while handBack is suspended; owed release must still complete on releaseScope.
        host.releaseGate = null
        handBackJob.cancel()
        assertNull(BotScreenModel.owedReleaseFor(model.stateKey))
        assertEquals(releasesBefore + 2, host.calls.count { it == "display.lease.release" })
        uiScope.cancel()
        releaseScope.cancel()
    }
}
