package app.conduit.android.ui

import app.conduit.android.data.ChatCache
import app.conduit.android.data.ChatIds
import app.conduit.android.data.Credentials
import app.conduit.android.data.OutboxStatus
import app.conduit.android.data.OutboxStorage
import app.conduit.android.data.Resumed
import app.conduit.android.net.AuthMode
import app.conduit.android.net.RpcSocketClosedException
import app.conduit.android.net.SocketState
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.RedirectOutcome
import app.conduit.android.proto.Role
import app.conduit.android.proto.SlashExecResult
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatOutboxViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private val stored = "20261218_outbox_1"
    private lateinit var cacheDir: File

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        cacheDir = Files.createTempDirectory("chat-outbox-vm-test").toFile()
        HeldSends.useStorage(null); HeldSends.clear()
    }

    @After fun tearDown() {
        HeldSends.useStorage(null); HeldSends.clear()
        cacheDir.deleteRecursively(); Dispatchers.resetMain()
    }

    private fun single() = HeldSends.all(stored).single()

    private fun heldEntry(
        id: String = "failed-1",
        status: OutboxStatus = OutboxStatus.Failed,
        subId: String = "stable-sub-1",
        possiblySent: Boolean = false,
        priorMatchingUserCount: Int? = 0,
        voiceTurn: Boolean = false,
    ) =
        HeldSends.Held(
            id = id, text = "rendered body", mode = HeldSendMode.Send, voiceTurn = voiceTurn,
            possiblySent = possiblySent,
            draftText = "draft reply", replyQuote = "quoted line",
            profile = "default", dashboard = "https://a.example",
            submissionId = subId, status = status,
            errorMessage = if (status == OutboxStatus.Failed) "session rejected" else null,
            createdAtMs = System.currentTimeMillis(),
            priorMatchingUserCount = priorMatchingUserCount,
        )

    private suspend fun TestScope.openChat(socketState: SocketState = SocketState.Open, setup: FakeConnection.() -> Unit = {}): Pair<FakeConnection, ChatViewModel> {
        val conn = FakeConnection().apply { state.value = socketState; setup() }
        return conn to ChatViewModel.open(conn, stored).also { advanceUntilIdle() }
    }

    @Test
    fun `failed entry restores draft and quote, retry keeps submissionId, and dismiss unblocks pending`() = runTest(dispatcher) {
        HeldSends.add(stored, heldEntry())
        val (conn, vm) = openChat()
        assertEquals("session rejected", vm.state.value.messages.single { it.id == "failed-1" }.sendFailedError)
        assertEquals("draft reply" to "quoted line", vm.composer.value to vm.replyReference.value?.text)
        assertTrue(conn.sendCalls.isEmpty())

        vm.retryFailedOutbox("failed-1")
        advanceUntilIdle()
        assertEquals(listOf("live-$stored" to "rendered body"), conn.sendCalls)
        assertEquals(listOf("stable-sub-1"), conn.sendSubmissionIds)
        assertTrue(HeldSends.all(stored).isEmpty() && vm.composer.value.isEmpty() && vm.replyReference.value == null)
        assertNull(vm.state.value.messages.single { it.id == "failed-1" }.sendFailedError)

        // Retry keeps user-edited composer text when offline.
        HeldSends.add(stored, heldEntry())
        val (_, offlineVm) = openChat(socketState = SocketState.Closed)
        offlineVm.onComposerChange("user edited text")
        offlineVm.retryFailedOutbox("failed-1")
        advanceUntilIdle()
        assertEquals("user edited text" to OutboxStatus.Pending, offlineVm.composer.value to single().status)

        // Dismiss removes failed row without wiping composer and flushes queued pending entry behind it.
        HeldSends.clear()
        HeldSends.add(stored, heldEntry("failed-1"))
        HeldSends.add(stored, heldEntry("queued-2", status = OutboxStatus.Pending, subId = "sub-2"))
        val (conn2, vm2) = openChat()
        vm2.dismissFailedOutbox("failed-1")
        advanceUntilIdle()
        assertTrue(HeldSends.all(stored).isEmpty() && vm2.state.value.messages.none { it.id == "failed-1" })
        assertEquals("draft reply" to listOf("sub-2"), vm2.composer.value to conn2.sendSubmissionIds)
    }

    @Test
    fun `ChatCache excludes sendFailedError rows from persisted transcripts`() {
        val cache = ChatCache(root = cacheDir)
        cache.saveTranscript(
            "https://a.example", "default", stored,
            listOf(
                ChatMessage(id = "u1", role = Role.User, text = "saved"),
                ChatMessage(id = "p1", role = Role.User, text = "pending", pending = true),
                ChatMessage(id = "f1", role = Role.User, text = "failed", sendFailedError = "boom"),
            ),
        )
        assertEquals(listOf("u1"), cache.loadTranscript("https://a.example", "default", stored)?.messages?.map { it.id })
    }

    @Test
    fun `deliverHeld marks Sending in flight, reverts on socket close or cancel, and sendOrHold keeps submissionId`() = runTest(dispatcher) {
        HeldSends.add(stored, heldEntry("eof-1"))
        val gate = CompletableDeferred<Unit>()
        val statusMidFlight = mutableListOf<OutboxStatus>()
        val (conn, vm) = openChat {
            sendHandler = { _, _, _, _ ->
                statusMidFlight += single().status
                gate.await()
                throw RpcSocketClosedException("socket closed: EOF")
            }
        }
        vm.retryFailedOutbox("eof-1")
        runCurrent()
        assertEquals(listOf(OutboxStatus.Sending), statusMidFlight)
        assertEquals(OutboxStatus.Sending, single().status)

        gate.complete(Unit)
        advanceUntilIdle()
        assertTrue(single().status == OutboxStatus.Pending && single().possiblySent)

        // Socket certainly not written keeps possiblySent = false.
        HeldSends.clear(); HeldSends.add(stored, heldEntry("not-open-1"))
        conn.sendHandler = { _, _, _, _ -> throw RpcSocketClosedException("socket is not open") }
        ChatViewModel.open(conn, stored).also { advanceUntilIdle(); it.retryFailedOutbox("not-open-1"); advanceUntilIdle() }
        assertTrue(single().status == OutboxStatus.Pending && !single().possiblySent)

        // CancellationException reverts to Pending + possiblySent without dropping row or setting error.
        HeldSends.clear(); HeldSends.add(stored, heldEntry("cancel-1"))
        conn.sendHandler = { _, _, _, _ -> throw CancellationException("cancelled mid-send") }
        val vm3 = ChatViewModel.open(conn, stored).also { advanceUntilIdle(); it.retryFailedOutbox("cancel-1"); advanceUntilIdle() }
        assertTrue(single().status == OutboxStatus.Pending && single().possiblySent)
        assertTrue(vm3.state.value.messages.any { it.id == "cancel-1" } && vm3.state.value.error == null)

        // Online send that drops mid-flight keeps the exact wire submissionId in the held entry.
        HeldSends.clear(); conn.sendSubmissionIds.clear()
        conn.sendHandler = { _, _, _, _ -> throw RpcSocketClosedException("socket closed: EOF") }
        ChatViewModel.open(conn, stored).also { advanceUntilIdle(); it.send("hello"); advanceUntilIdle() }
        val wireSubId = conn.sendSubmissionIds.single()
        assertNotNull(wireSubId)
        assertEquals(wireSubId, single().submissionId)
    }

    @Test
    fun `voice turn survives held queue, socket failure deferral, retry, and foreground replay in order`() = runTest(dispatcher) {
        // Offline hold: voice turn and typed send keep their own flags and FIFO order.
        val (connOffline, vmOffline) = openChat(socketState = SocketState.Closed) {
            saved = Credentials("https://a.example", AuthMode.Token("tok"), "default")
        }
        vmOffline.send("classic voice", voiceTurn = true)
        vmOffline.send("typed message")
        advanceUntilIdle()
        assertTrue(connOffline.sendCalls.isEmpty())
        assertEquals(listOf(true, false), HeldSends.all(stored).map { it.voiceTurn })

        connOffline.state.value = SocketState.Open
        connOffline.emitReconnected()
        advanceUntilIdle()
        assertTrue(HeldSends.all(stored).isEmpty())
        assertEquals(listOf(true, false), connOffline.sendVoiceTurns)

        // Socket failure under a live send defers it with the voice flag intact; replay keeps it.
        HeldSends.clear()
        val (connDrop, vmDrop) = openChat {
            saved = Credentials("https://a.example", AuthMode.Token("tok"), "default")
            sendHandler = { _, _, _, _ -> throw RpcSocketClosedException("socket closed: EOF") }
        }
        vmDrop.send("spoken before drop", voiceTurn = true)
        advanceUntilIdle()
        assertTrue(single().possiblySent)
        assertTrue(single().voiceTurn)
        connDrop.sendHandler = null
        connDrop.sendVoiceTurns.clear()
        connDrop.emitReconnected()
        advanceUntilIdle()
        assertTrue(HeldSends.all(stored).isEmpty())
        assertEquals(listOf(true), connDrop.sendVoiceTurns)

        // Failed row retry and foreground batch replay preserve each held entry's flag.
        HeldSends.clear()
        HeldSends.add(stored, heldEntry("voice-failed", status = OutboxStatus.Failed, voiceTurn = true))
        val (connRetry, vmRetry) = openChat()
        vmRetry.retryFailedOutbox("voice-failed")
        advanceUntilIdle()
        assertEquals(listOf(true), connRetry.sendVoiceTurns)

        HeldSends.clear()
        HeldSends.add(stored, heldEntry("voice-a", status = OutboxStatus.Pending, subId = "sub-a", voiceTurn = true))
        HeldSends.add(stored, heldEntry("typed-b", status = OutboxStatus.Pending, subId = "sub-b", voiceTurn = false))
        val (connBatch, vmBatch) = openChat {
            saved = Credentials("https://a.example", AuthMode.Token("tok"), "default")
        }
        connBatch.emitReconnected()
        advanceUntilIdle()
        assertEquals(listOf(true, false), connBatch.sendVoiceTurns)
        assertTrue(HeldSends.all(stored).isEmpty())
    }

    @Test
    fun `showHeldRow keeps idle chat idle, visible chat tracks background failure, and dismiss reconciles possiblySent successor`() = runTest(dispatcher) {
        // Restoring a Failed row on an idle chat must preserve busy = false.
        HeldSends.add(stored, heldEntry("failed-idle"))
        val (_, idleVm) = openChat()
        assertFalse(idleVm.state.value.busy)

        // Open visible chat updates immediately when background drain marks a row Failed or delivers it.
        HeldSends.clear()
        HeldSends.add(stored, heldEntry("bg-1", status = OutboxStatus.Pending))
        val (_, visibleVm) = openChat(socketState = SocketState.Closed)
        assertTrue(visibleVm.state.value.messages.single { it.id == "bg-1" }.pending)
        HeldSends.markFailed(stored, "bg-1", "quota exceeded")
        advanceUntilIdle()
        val failedRow = visibleVm.state.value.messages.single { it.id == "bg-1" }
        assertEquals("quota exceeded", failedRow.sendFailedError)
        assertFalse(failedRow.pending)
        assertEquals("draft reply", visibleVm.composer.value)

        // Dismissing a Failed row ahead of a possiblySent successor triggers resume + reconcile before sending.
        HeldSends.clear()
        HeldSends.add(stored, heldEntry("f1", status = OutboxStatus.Failed))
        HeldSends.add(stored, heldEntry("s2", status = OutboxStatus.Pending, possiblySent = true, priorMatchingUserCount = 0))
        val (conn, vm) = openChat {
            saved = Credentials("https://a.example", AuthMode.Token("tok"), "default")
            resumeMessages = listOf(ChatMessage("u1", Role.User, "rendered body"))
        }
        val resumesBefore = conn.resumeCalls.size
        vm.dismissFailedOutbox("f1")
        advanceUntilIdle()
        assertEquals(resumesBefore + 1, conn.resumeCalls.size)
        assertTrue("arrived possiblySent successor must not be resent", conn.sendCalls.isEmpty())
        assertTrue(HeldSends.all(stored).isEmpty())
    }

    @Test
    fun `storage failure keeps draft intact, foreground reconnect respects baseline, and all fallback paths keep submissionId`() = runTest(dispatcher) {
        val failingStorage = object : OutboxStorage {
            override fun get(key: String): String? = null
            override fun putSync(key: String, value: String): Boolean = false
            override fun removeSync(key: String): Boolean = false
        }
        HeldSends.useStorage(failingStorage)
        val (_, offlineVm) = openChat(socketState = SocketState.Closed)
        offlineVm.replyTo("quoted text")
        offlineVm.onComposerChange("unsent draft")
        offlineVm.sendComposer()
        advanceUntilIdle()
        assertEquals("unsent draft", offlineVm.composer.value)
        assertEquals("quoted text", offlineVm.replyReference.value?.text)
        assertTrue(offlineVm.state.value.messages.isEmpty())
        assertNotNull(offlineVm.state.value.error)

        // Foreground onReconnected with a repeated "yes" must NOT delete the new "yes" against historical "yes".
        HeldSends.useStorage(null); HeldSends.clear()
        val (connRepeat, vmRepeat) = openChat {
            saved = Credentials("https://a.example", AuthMode.Token("tok"), "default")
            resumeMessages = listOf(ChatMessage("h1", Role.User, "yes"))
            sendHandler = { _, _, _, _ -> throw RpcSocketClosedException("socket closed: EOF") }
        }
        vmRepeat.send("yes")
        advanceUntilIdle()
        assertEquals(1, single().priorMatchingUserCount)
        assertTrue(single().possiblySent)
        connRepeat.sendHandler = null
        connRepeat.sendCalls.clear()
        connRepeat.emitReconnected()
        advanceUntilIdle()
        assertEquals(listOf("live-$stored" to "yes"), connRepeat.sendCalls)

        // Notification reply, slash prompt, steer rejected fallback, and interrupt fallback all preserve submissionId.
        suspend fun verifyPreservedSubmissionId(action: (FakeConnection, ChatViewModel) -> Unit) {
            HeldSends.clear()
            val (c, v) = openChat {
                sendHandler = { _, _, _, _ -> throw RpcSocketClosedException("socket closed: EOF") }
            }
            c.sendSubmissionIds.clear()
            action(c, v)
            advanceUntilIdle()
            val wireSubId = c.sendSubmissionIds.single()
            assertNotNull(wireSubId)
            assertEquals(wireSubId, single().submissionId)
        }
        verifyPreservedSubmissionId { _, v -> v.sendNotificationReply("notif reply") }
        verifyPreservedSubmissionId { c, v ->
            c.slashExecResult = SlashExecResult.Send("slash prompt")
            v.send("/go")
        }
        verifyPreservedSubmissionId { c, v ->
            c.redirectOutcome = RedirectOutcome.Rejected
            v.steer("steer fallback")
        }
        verifyPreservedSubmissionId { _, v ->
            v.submitInMode("interrupt fallback", app.conduit.android.data.BusyInputMode.Interrupt)
        }
    }

    @Test
    fun `orphaned ChatViewModel observer does not throw when Main is reset before HeldSends clear or unrelated session writes`() {
        val conn = FakeConnection().apply { state.value = SocketState.Closed }
        ChatViewModel(conn, ChatIds(live = "live-$stored", stored = stored))
        Dispatchers.resetMain()
        // Unrelated session updates do not notify the orphaned VM, and clear drops observers before bumping revision.
        HeldSends.add("other-session", heldEntry("other-1", status = OutboxStatus.Pending))
        HeldSends.clear()
        runTest {
            assertTrue(HeldSends.all(stored).isEmpty())
            assertTrue(HeldSends.all("other-session").isEmpty())
        }
    }

    @Test
    fun `opening flush respects Failed head order, evicted rows are dropped not marked sent, and markSending or settlement failures stop batch`() = runTest(dispatcher) {
        // Finding 10: newly typed message while opening must NOT jump ahead of an existing Failed head.
        val cache = ChatCache(root = cacheDir)
        cache.saveTranscript("https://a.example", "default", stored, listOf(ChatMessage("m1", Role.User, "old")))
        HeldSends.add(stored, heldEntry("failed-head", status = OutboxStatus.Failed))
        val resumeGate = CompletableDeferred<Unit>()
        val connOpen = FakeConnection().apply {
            saved = Credentials("https://a.example", AuthMode.Token("tok"), "default")
            resumeHandler = { s, _ -> Resumed(ChatIds("live-$s", s), listOf(ChatMessage("m1", Role.User, "old")), false) }
        }
        // Hold resume open so VM stays in `opening = true`, type a new message, then let resume complete.
        val slowConn = object : ConduitConnection by connOpen {
            override suspend fun resume(stored: String, profile: String?, expectedGeneration: Int?): Resumed {
                resumeGate.await()
                return connOpen.resume(stored, profile, expectedGeneration)
            }
        }
        val openingVm = ChatViewModel.forStored(slowConn, stored, cache = cache, ioDispatcher = dispatcher)
        runCurrent()
        openingVm.send("typed-while-opening")
        runCurrent()
        resumeGate.complete(Unit)
        advanceUntilIdle()
        assertTrue("typed message must not jump ahead of Failed head", connOpen.sendCalls.isEmpty())
        assertEquals(2, HeldSends.all(stored).size)

        // Finding 11: expired/evicted pending row is dropped from transcript instead of appearing sent.
        HeldSends.clear()
        var nowMs = 1_000_000L
        val mem = object : OutboxStorage {
            private val m = mutableMapOf<String, String>()
            var failWrites = false
            override fun get(key: String) = m[key]
            override fun putSync(key: String, value: String): Boolean { if (failWrites) return false; m[key] = value; return true }
            override fun removeSync(key: String): Boolean { if (failWrites) return false; m.remove(key); return true }
        }
        HeldSends.useStorage(mem, now = { nowMs })
        HeldSends.add(stored, heldEntry("exp-1", status = OutboxStatus.Pending).copy(createdAtMs = nowMs))
        val (_, expVm) = openChat(socketState = SocketState.Closed)
        assertTrue(expVm.state.value.messages.any { it.id == "exp-1" && it.pending })
        nowMs += HeldSends.MAX_AGE_MS + 1_000L
        HeldSends.add("other-chat", heldEntry("trigger-prune", status = OutboxStatus.Pending).copy(createdAtMs = nowMs))
        advanceUntilIdle()
        assertTrue("expired message must be dropped, never shown as sent", expVm.state.value.messages.none { it.id == "exp-1" })

        // Finding 12: markSending failure stops the foreground batch instead of sending B out of order.
        HeldSends.clear()
        HeldSends.add(stored, heldEntry("a-head", status = OutboxStatus.Pending, subId = "sub-a").copy(createdAtMs = nowMs))
        HeldSends.add(stored, heldEntry("b-second", status = OutboxStatus.Pending, subId = "sub-b").copy(createdAtMs = nowMs))
        val (connOrder, vmOrder) = openChat(socketState = SocketState.Open) {
            saved = Credentials("https://a.example", AuthMode.Token("tok"), "default")
        }
        mem.failWrites = true
        connOrder.emitReconnected()
        advanceUntilIdle()
        assertTrue("must not send b-second when markSending failed on a-head", connOrder.sendCalls.isEmpty())
        assertNotNull(vmOrder.state.value.error)

        // Finding 5: foreground settlement remove() failure stops batch, does not mark delivered, and recovers without repeating RPC.
        mem.failWrites = false
        HeldSends.clear()
        HeldSends.add(stored, heldEntry("s-head", status = OutboxStatus.Pending, subId = "sub-s1").copy(createdAtMs = nowMs))
        HeldSends.add(stored, heldEntry("s-tail", status = OutboxStatus.Pending, subId = "sub-s2").copy(createdAtMs = nowMs))
        val (connSettle, vmSettle) = openChat(socketState = SocketState.Open) {
            saved = Credentials("https://a.example", AuthMode.Token("tok"), "default")
            sendHandler = { _, _, _, subId -> if (subId == "sub-s1") mem.failWrites = true }
        }
        connSettle.emitReconnected()
        advanceUntilIdle()
        assertEquals(listOf("sub-s1"), connSettle.sendSubmissionIds)
        assertTrue("row must remain pending until removal persists", vmSettle.state.value.messages.single { it.id == "s-head" }.pending)
        assertNotNull(vmSettle.state.value.error)

        // Storage recovers -> next reconnect flushes removal without repeating sub-s1 and delivers sub-s2.
        mem.failWrites = false
        connSettle.emitReconnected()
        advanceUntilIdle()
        assertEquals(listOf("sub-s1", "sub-s2"), connSettle.sendSubmissionIds)
        assertTrue(HeldSends.all(stored).isEmpty())
    }

    @Test
    fun `failed rekey keeps old outbox key bound and retries migration once storage recovers`() = runTest(dispatcher) {
        val mem = object : OutboxStorage {
            private val m = mutableMapOf<String, String>()
            var failWrites = false
            override fun get(key: String) = m[key]
            override fun putSync(key: String, value: String): Boolean { if (failWrites) return false; m[key] = value; return true }
            override fun removeSync(key: String): Boolean { if (failWrites) return false; m.remove(key); return true }
        }
        HeldSends.useStorage(mem)
        val hookKey = "hook-session-1"
        val realStored = "20261218_real_stored"
        HeldSends.add(hookKey, heldEntry("rekey-1", status = OutboxStatus.Pending, subId = "sub-rekey"))
        mem.failWrites = true

        val conn = FakeConnection().apply {
            state.value = SocketState.Open
            saved = Credentials("https://a.example", AuthMode.Token("tok"), "default")
            resumeResult = Resumed(ChatIds(live = "live-real", stored = realStored), emptyList(), running = false)
        }
        val vm = ChatViewModel.forStored(conn, hookKey, ioDispatcher = dispatcher)
        advanceUntilIdle()
        // rekey() failed: queue stays under hookKey, chat remains bound to hookKey (still visible & blocked from bg drain).
        assertEquals(realStored, vm.ids.stored)
        assertEquals(1, HeldSends.all(hookKey).size)
        assertTrue(HeldSends.all(realStored).isEmpty())
        assertTrue("row must remain visible under old key", vm.state.value.messages.any { it.id == "rekey-1" && it.pending })
        assertFalse("open chat must still block background drain on old key", HeldSends.hasPendingForDashboard("https://a.example", includeOpen = false))

        // Storage recovers -> next reconnect completes rekey to realStored and delivers the message once.
        mem.failWrites = false
        conn.emitReconnected()
        advanceUntilIdle()
        assertTrue(HeldSends.all(hookKey).isEmpty())
        assertTrue(HeldSends.all(realStored).isEmpty())
        assertEquals(listOf("sub-rekey"), conn.sendSubmissionIds)
    }

    @Test
    fun `open chat defers rekey while background drain holds old key and completes immediately on drain release`() = runTest(dispatcher) {
        val hookKey = "hook-claimed-1"
        val realStored = "20261218_canonical_1"
        HeldSends.add(hookKey, heldEntry("rekey-live-1", status = OutboxStatus.Pending, subId = "sub-live"))

        // Simulate background drain claiming hookKey before the chat screen opens.
        assertEquals(hookKey, HeldSends.claimForDrain("https://a.example", emptySet()))
        assertTrue(HeldSends.markSending(hookKey, "rekey-live-1"))

        val conn = FakeConnection().apply {
            state.value = SocketState.Closed
            saved = Credentials("https://a.example", AuthMode.Token("tok"), "default")
            resumeResult = Resumed(ChatIds(live = "live-canonical", stored = realStored), emptyList(), running = false)
        }
        val vm = ChatViewModel.forStored(conn, hookKey, ioDispatcher = dispatcher)
        // Open socket and resume so canonical ID resolves while drain still holds hookKey.
        conn.state.value = SocketState.Open
        vm.refresh()
        advanceUntilIdle()

        // Rekey must defer while drain holds hookKey / Sending entry.
        assertEquals(realStored, vm.ids.stored)
        assertEquals(1, HeldSends.all(hookKey).size)
        assertTrue(HeldSends.all(realStored).isEmpty())

        // Background drain reverts to Pending and releases claim -> open chat completes rekey immediately via syncHeldRowsFromStore.
        assertTrue(HeldSends.markPending(hookKey, "rekey-live-1", possiblySent = false))
        HeldSends.releaseDrain(hookKey)
        advanceUntilIdle()

        assertTrue(HeldSends.all(hookKey).isEmpty())
        assertEquals(listOf("rekey-live-1"), HeldSends.all(realStored).map { it.id })
    }

    @Test
    fun `onReconnected stops with error if settlement flush fails and delivers successor immediately once flush succeeds`() = runTest(dispatcher) {
        val mem = object : OutboxStorage {
            private val m = mutableMapOf<String, String>()
            var failWrites = false
            override fun get(key: String) = m[key]
            override fun putSync(key: String, value: String): Boolean { if (failWrites) return false; m[key] = value; return true }
            override fun removeSync(key: String): Boolean { if (failWrites) return false; m.remove(key); return true }
        }
        HeldSends.useStorage(mem)
        HeldSends.add(stored, heldEntry("ack-a", status = OutboxStatus.Pending, subId = "sub-a"))
        HeldSends.add(stored, heldEntry("next-b", status = OutboxStatus.Pending, subId = "sub-b"))

        val (conn, vm) = openChat(socketState = SocketState.Open) {
            saved = Credentials("https://a.example", AuthMode.Token("tok"), "default")
            sendHandler = { _, _, _, subId -> if (subId == "sub-a") mem.failWrites = true }
        }
        conn.emitReconnected()
        advanceUntilIdle()
        assertEquals(listOf("sub-a"), conn.sendSubmissionIds)
        assertEquals(OutboxStatus.Sending, HeldSends.all(stored).first().status)

        // Reconnect while storage is still failing: must show persistence error and NOT deliver B or repeat A.
        conn.emitReconnected()
        advanceUntilIdle()
        assertEquals(listOf("sub-a"), conn.sendSubmissionIds)
        assertNotNull(vm.state.value.error)

        // Storage recovers: single reconnect flushes A's pending removal BEFORE batch selection and delivers B immediately.
        mem.failWrites = false
        conn.emitReconnected()
        advanceUntilIdle()
        assertEquals(listOf("sub-a", "sub-b"), conn.sendSubmissionIds)
        assertTrue(HeldSends.all(stored).isEmpty())
        assertNull(vm.state.value.error)
    }

    @Test
    fun `refused foreground send keeps draft recoverable as Failed when dismissal cannot persist`() = runTest(dispatcher) {
        val mem = object : OutboxStorage {
            private val m = mutableMapOf<String, String>()
            var failWrites = false
            override fun get(key: String) = m[key]
            override fun putSync(key: String, value: String): Boolean { if (failWrites) return false; m[key] = value; return true }
            override fun removeSync(key: String): Boolean { if (failWrites) return false; m.remove(key); return true }
        }
        HeldSends.useStorage(mem)
        HeldSends.add(stored, heldEntry("refused-1", status = OutboxStatus.Pending, subId = "sub-refused"))

        val (conn, vm) = openChat(socketState = SocketState.Open) {
            saved = Credentials("https://a.example", AuthMode.Token("tok"), "default")
            sendHandler = { _, _, _, _ ->
                mem.failWrites = true
                throw app.conduit.android.net.RpcError(4001, "message refused", null)
            }
        }
        conn.emitReconnected()
        advanceUntilIdle()

        // Even though remove() failed to persist, the draft and reply quote are restored into the empty composer.
        assertEquals("draft reply", vm.composer.value)
        assertEquals("quoted line", vm.replyReference.value?.text)
        assertNotNull(vm.state.value.error)

        // When storage recovers, flushing settles the entry as Failed (never silently deleting it).
        mem.failWrites = false
        conn.emitReconnected()
        advanceUntilIdle()
        val persisted = HeldSends.all(stored).single()
        assertEquals("refused-1", persisted.id)
        assertEquals(OutboxStatus.Failed, persisted.status)
        assertEquals("Failed to send: message refused", vm.state.value.messages.single { it.id == "refused-1" }.sendFailedError)
    }

    @Test
    fun `ambiguous entry marked Failed offers in-chat Retry and Dismiss to unblock queued successors`() = runTest(dispatcher) {
        HeldSends.add(stored, heldEntry("ambig-1", status = OutboxStatus.Pending, subId = "sub-ambig", possiblySent = true, priorMatchingUserCount = 0))
        HeldSends.add(stored, heldEntry("after-2", status = OutboxStatus.Pending, subId = "sub-after"))

        // Background reconciliation (allowTextHeuristic = false) sees matching text without submissionId proof -> marks Failed.
        HeldSends.reconcileArrived(
            stored,
            listOf(ChatMessage("u1", Role.User, "rendered body")),
            dashboardScope = "https://a.example",
            profile = "default",
            allowTextHeuristic = false,
        )
        assertEquals(OutboxStatus.Failed, HeldSends.all(stored).first().status)

        val (conn, vm) = openChat(socketState = SocketState.Open) {
            saved = Credentials("https://a.example", AuthMode.Token("tok"), "default")
        }
        val row = vm.state.value.messages.single { it.id == "ambig-1" }
        assertEquals("Could not confirm delivery. Check above, then Retry or Dismiss.", row.sendFailedError)
        assertFalse(row.pending)

        // Dismissing the ambiguous Failed row unblocks and delivers the queued successor.
        vm.dismissFailedOutbox("ambig-1")
        advanceUntilIdle()
        assertEquals(listOf("sub-after"), conn.sendSubmissionIds)
        assertTrue(HeldSends.all(stored).isEmpty())
    }

    @Test
    fun `open chat wakes immediately when drain releases destination key it is waiting to rekey into`() = runTest(dispatcher) {
        val aliasKey = "alias-dest-waiter"
        val canonicalKey = "20261218_canonical_dest"
        HeldSends.add(aliasKey, heldEntry("alias-msg", status = OutboxStatus.Pending, subId = "sub-alias"))
        HeldSends.add(canonicalKey, heldEntry("dest-msg", status = OutboxStatus.Pending, subId = "sub-dest"))

        // Background drain claims ONLY the destination canonicalKey.
        assertEquals(canonicalKey, HeldSends.claimForDrain("https://a.example", setOf(aliasKey)))

        val conn = FakeConnection().apply {
            state.value = SocketState.Closed
            saved = Credentials("https://a.example", AuthMode.Token("tok"), "default")
            resumeResult = Resumed(ChatIds(live = "live-dest", stored = canonicalKey), emptyList(), running = false)
        }
        val vm = ChatViewModel.forStored(conn, aliasKey, ioDispatcher = dispatcher)
        conn.state.value = SocketState.Open
        vm.refresh()
        advanceUntilIdle()

        // Rekey into drain-claimed destination must defer, keeping aliasKey intact.
        assertEquals(canonicalKey, vm.ids.stored)
        assertEquals(listOf("alias-msg"), HeldSends.all(aliasKey).map { it.id })
        assertEquals(listOf("dest-msg"), HeldSends.all(canonicalKey).map { it.id })

        // Releasing drain on destination canonicalKey wakes the screen waiting to rekey into it.
        HeldSends.releaseDrain(canonicalKey)
        advanceUntilIdle()

        assertTrue("aliasKey should be emptied immediately on destination drain release", HeldSends.all(aliasKey).isEmpty())
        assertEquals(listOf("dest-msg", "alias-msg"), HeldSends.all(canonicalKey).map { it.id })
    }
}
