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
    ) =
        HeldSends.Held(
            id = id, text = "rendered body", mode = HeldSendMode.Send,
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
}
