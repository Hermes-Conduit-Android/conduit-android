package app.conduit.android.ui

import app.conduit.android.data.ChatCache
import app.conduit.android.data.ChatIds
import app.conduit.android.data.OutboxStatus
import app.conduit.android.net.RpcSocketClosedException
import app.conduit.android.net.SocketState
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatOutboxViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private val stored = "20261218_outbox_1"
    private val ids = ChatIds(live = "live-$stored", stored = stored)
    private lateinit var cacheDir: File

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        cacheDir = Files.createTempDirectory("chat-outbox-vm-test").toFile()
        HeldSends.useStorage(null)
        HeldSends.clear()
    }

    @After
    fun tearDown() {
        HeldSends.useStorage(null)
        HeldSends.clear()
        cacheDir.deleteRecursively()
        Dispatchers.resetMain()
    }

    private fun failedEntry(
        id: String = "failed-1",
        submissionId: String = "stable-sub-1",
        draftText: String? = "draft reply",
        replyQuote: String? = "quoted line",
    ) = HeldSends.Held(
        id = id,
        text = "rendered body",
        mode = HeldSendMode.Send,
        draftText = draftText,
        replyQuote = replyQuote,
        profile = "default",
        dashboard = "https://a.example",
        submissionId = submissionId,
        status = OutboxStatus.Failed,
        errorMessage = "session rejected",
        createdAtMs = System.currentTimeMillis(),
    )

    @Test
    fun `opening chat with failed entry shows failed row and restores draft and reply quote`() = runTest(dispatcher) {
        HeldSends.add(stored, failedEntry())
        val conn = FakeConnection()
        conn.state.value = SocketState.Open

        val vm = ChatViewModel.open(conn, stored)
        advanceUntilIdle()

        val row = vm.state.value.messages.single { it.id == "failed-1" }
        assertEquals("session rejected", row.sendFailedError)
        assertEquals("draft reply", vm.composer.value)
        assertEquals("quoted line", vm.replyReference.value?.text)
        assertTrue(conn.sendCalls.isEmpty())
    }

    @Test
    fun `retryFailedOutbox keeps submissionId, clears unchanged restored draft, and delivers when open`() = runTest(dispatcher) {
        HeldSends.add(stored, failedEntry())
        val conn = FakeConnection()
        conn.state.value = SocketState.Open

        val vm = ChatViewModel.open(conn, stored)
        advanceUntilIdle()

        vm.retryFailedOutbox("failed-1")
        advanceUntilIdle()

        assertEquals(listOf("live-$stored" to "rendered body"), conn.sendCalls)
        assertEquals(listOf("stable-sub-1"), conn.sendSubmissionIds)
        assertTrue(HeldSends.all(stored).isEmpty())
        assertEquals("", vm.composer.value)
        assertNull(vm.replyReference.value)
        val row = vm.state.value.messages.single { it.id == "failed-1" }
        assertNull(row.sendFailedError)
    }

    @Test
    fun `retryFailedOutbox keeps edited composer text`() = runTest(dispatcher) {
        HeldSends.add(stored, failedEntry())
        val conn = FakeConnection()
        conn.state.value = SocketState.Closed

        val vm = ChatViewModel.open(conn, stored)
        advanceUntilIdle()
        vm.onComposerChange("user edited text")

        vm.retryFailedOutbox("failed-1")
        advanceUntilIdle()

        assertEquals("user edited text", vm.composer.value)
        assertEquals(OutboxStatus.Pending, HeldSends.all(stored).single().status)
    }

    @Test
    fun `dismissFailedOutbox removes row and outbox entry without wiping composer`() = runTest(dispatcher) {
        HeldSends.add(stored, failedEntry())
        val conn = FakeConnection()
        conn.state.value = SocketState.Open

        val vm = ChatViewModel.open(conn, stored)
        advanceUntilIdle()

        vm.dismissFailedOutbox("failed-1")
        advanceUntilIdle()

        assertTrue(HeldSends.all(stored).isEmpty())
        assertTrue(vm.state.value.messages.none { it.id == "failed-1" })
        assertEquals("draft reply", vm.composer.value)
    }

    @Test
    fun `ChatCache excludes sendFailedError rows from persisted transcripts`() {
        val cache = ChatCache(root = cacheDir)
        cache.saveTranscript(
            dashboard = "https://a.example",
            profile = "default",
            sessionId = stored,
            messages = listOf(
                ChatMessage(id = "u1", role = Role.User, text = "saved"),
                ChatMessage(id = "p1", role = Role.User, text = "pending", pending = true),
                ChatMessage(id = "f1", role = Role.User, text = "failed", sendFailedError = "boom"),
            ),
        )

        val loaded = cache.loadTranscript("https://a.example", "default", stored)
        assertEquals(listOf("u1"), loaded?.messages?.map { it.id })
    }

    @Test
    fun `deliverHeld marks Sending while in flight and reverts to Pending on RpcSocketClosedException`() = runTest(dispatcher) {
        HeldSends.add(stored, failedEntry(id = "eof-1"))
        val gate = CompletableDeferred<Unit>()
        val statusMidFlight = mutableListOf<OutboxStatus>()
        val conn = FakeConnection()
        conn.state.value = SocketState.Open
        conn.sendHandler = { _, _, _, _ ->
            statusMidFlight += HeldSends.all(stored).single().status
            gate.await()
            throw RpcSocketClosedException("socket closed: EOF")
        }

        val vm = ChatViewModel.open(conn, stored)
        advanceUntilIdle()

        vm.retryFailedOutbox("eof-1")
        runCurrent()
        assertEquals(listOf(OutboxStatus.Sending), statusMidFlight)
        assertEquals(OutboxStatus.Sending, HeldSends.all(stored).single().status)

        gate.complete(Unit)
        advanceUntilIdle()
        val afterEof = HeldSends.all(stored).single()
        assertEquals(OutboxStatus.Pending, afterEof.status)
        assertTrue(afterEof.possiblySent)

        // When the socket was certainly not written, possiblySent stays false.
        HeldSends.clear()
        HeldSends.add(stored, failedEntry(id = "not-open-1"))
        conn.sendHandler = { _, _, _, _ -> throw RpcSocketClosedException("socket is not open") }
        val vm2 = ChatViewModel.open(conn, stored)
        advanceUntilIdle()
        vm2.retryFailedOutbox("not-open-1")
        advanceUntilIdle()
        val afterNotOpen = HeldSends.all(stored).single()
        assertEquals(OutboxStatus.Pending, afterNotOpen.status)
        assertFalse(afterNotOpen.possiblySent)
    }

    @Test
    fun `deliverHeld restores Pending with possiblySent on CancellationException without dropping row`() = runTest(dispatcher) {
        HeldSends.add(stored, failedEntry(id = "cancel-1"))
        val conn = FakeConnection()
        conn.state.value = SocketState.Open
        conn.sendHandler = { _, _, _, _ -> throw CancellationException("cancelled mid-send") }

        val vm = ChatViewModel.open(conn, stored)
        advanceUntilIdle()

        vm.retryFailedOutbox("cancel-1")
        advanceUntilIdle()

        val entry = HeldSends.all(stored).single()
        assertEquals(OutboxStatus.Pending, entry.status)
        assertTrue(entry.possiblySent)
        assertTrue(vm.state.value.messages.any { it.id == "cancel-1" })
        assertNull(vm.state.value.error)
    }
}
