package app.conduit.android.ui

import app.conduit.android.data.ChatCache
import app.conduit.android.data.ChatIds
import app.conduit.android.data.Credentials
import app.conduit.android.data.Resumed
import app.conduit.android.net.RpcError
import app.conduit.android.net.RpcSocketClosedException
import app.conduit.android.net.SocketState
import app.conduit.android.data.BusyInputMode
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.ConnectionActivity
import app.conduit.android.proto.ConnectionAnswer
import app.conduit.android.proto.Role
import app.conduit.android.proto.StreamEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Issue #367: the connect card in a chat, from Hermes' frame to the answer (iOS `ConnectionCardTests`). */
@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionCardFlowTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val mainDispatcher = StandardTestDispatcher()
    private val conn = FakeConnection()

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
        HeldSends.clear()
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun card(seq: Int, state: String = "pending", settled: Boolean = false) = ConnectionActivity.from(
        Json.parseToJsonElement(
            """{"op_id":"op1","seq":$seq,"settled":$settled,"targets":[{"name":"github","kind":"mcp","action":"install","state":"$state"}]}""",
        ).jsonObject,
    )!!

    private fun TestScope.send(card: ConnectionActivity) {
        conn.events.tryEmit(StreamEvent.Connection("live-1", card))
        advanceUntilIdle()
    }

    private fun TestScope.openChat(): ChatViewModel =
        ChatViewModel.new(conn, ChatIds(live = "live-1", stored = "stored-1")).also { advanceUntilIdle() }

    private fun resumedWith(pending: ConnectionActivity?) = Resumed(
        ids = ChatIds(live = "live-2", stored = "stored-1"),
        messages = listOf(ChatMessage("m1", Role.User, "connect github")),
        running = true,
        pendingConnection = pending,
    )

    private val ChatViewModel.shown get() = state.value.connections.single()

    @Test
    fun `the card opens, holds its buttons while an answer is out, and settles`() = runTest {
        val vm = openChat()
        send(card(1))
        assertTrue(vm.shown.needsUser)

        vm.answerConnection("op1", ConnectionAnswer.Skip("github"))
        advanceUntilIdle()
        assertEquals("live-1" to ConnectionAnswer.Skip("github"), conn.connectionAnswers.single())
        assertFalse(vm.shown.needsUser)
        vm.answerConnection("op1", ConnectionAnswer.Continue)
        advanceUntilIdle()
        assertEquals("a second tap waits for Hermes", 1, conn.connectionAnswers.size)

        send(card(2, "skipped", settled = true))
        assertTrue(vm.shown.settled)
        send(card(3))
        assertTrue("no frame reopens it", vm.shown.settled)
    }

    @Test
    fun `an operation that settled before the chat showed it opens no card`() = runTest {
        val vm = openChat()
        send(card(5, "connected", settled = true))
        assertTrue(vm.state.value.connections.isEmpty())
    }

    @Test
    fun `a lost answer can be sent again and a gone operation settles`() = runTest {
        val vm = openChat()
        send(card(1))
        conn.connectionAnswerDuringCall = { throw RpcSocketClosedException("socket is not open") }
        vm.answerConnection("op1", ConnectionAnswer.Continue)
        advanceUntilIdle()
        assertTrue(vm.shown.failed)
        assertTrue(vm.shown.needsUser)

        conn.connectionAnswerDuringCall = { throw RpcError(4004, "No open operation with that op_id.", null) }
        vm.answerConnection("op1", ConnectionAnswer.Continue)
        advanceUntilIdle()
        assertTrue(vm.shown.settled)
    }

    @Test
    fun `a late failure leaves a card that moved on alone`() = runTest {
        val vm = openChat()
        send(card(1))
        conn.connectionAnswerDuringCall = {
            send(card(2, "initiated"))
            throw RpcSocketClosedException("socket is not open")
        }
        vm.answerConnection("op1", ConnectionAnswer.Approve("github"))
        advanceUntilIdle()
        assertTrue(vm.shown.needsUser)
        assertFalse(vm.shown.failed)
    }

    @Test
    fun `reopening the chat brings an open card back and never saves it`() = runTest {
        conn.resumeResult = resumedWith(card(2))
        val cache = ChatCache(tmp.newFolder("cache"))
        val vm = ChatViewModel.forStored(conn, "stored-1", cache = cache, ioDispatcher = mainDispatcher)
        advanceUntilIdle()
        assertTrue(vm.shown.needsUser)

        cache.saveTranscript("https://h.test", "default", "stored-1", vm.state.value.messages)
        assertEquals(listOf(Role.User), cache.loadTranscript("https://h.test", "default", "stored-1")!!.messages.map { it.role })

        // A reconnect while the answer is out: the buttons keep waiting.
        vm.answerConnection("op1", ConnectionAnswer.Continue)
        advanceUntilIdle()
        conn.reconnected.tryEmit(Unit)
        advanceUntilIdle()
        assertFalse(vm.shown.needsUser)
        assertEquals("live-2", conn.connectionAnswers.single().first)

        conn.resumeResult = resumedWith(null)
        vm.refresh()
        advanceUntilIdle()
        assertTrue("Hermes no longer waits", vm.state.value.connections.isEmpty())
    }

    @Test
    fun `a message sent behind the card continues it`() = runTest {
        val vm = openChat()
        send(card(1))
        vm.submitInMode("use the other account", BusyInputMode.Queue)
        advanceUntilIdle()
        assertEquals(ConnectionAnswer.Continue, conn.connectionAnswers.single().second)

        send(card(2))
        vm.submitInMode("never mind", BusyInputMode.Steer)
        advanceUntilIdle()
        assertEquals(2, conn.connectionAnswers.size)
    }

    @Test
    fun `a failed page check never fails the answer sent after it`() = runTest {
        val vm = openChat()
        send(card(1))
        conn.connectionAnswerDuringCall = {
            conn.connectionAnswerDuringCall = null
            vm.answerConnection("op1", ConnectionAnswer.Continue)
            advanceUntilIdle()
            throw RpcSocketClosedException("socket is not open")
        }
        vm.answerConnection("op1", ConnectionAnswer.PageClosed)
        advanceUntilIdle()
        assertEquals(2, conn.connectionAnswers.size)
        assertFalse(vm.shown.failed)
        assertFalse(vm.shown.needsUser)
    }

    @Test
    fun `a message held while offline leaves a card the user has not seen alone`() = runTest {
        val vm = ChatViewModel.forStored(conn.apply { resumeResult = resumedWith(null) }, "stored-1", ioDispatcher = mainDispatcher)
        advanceUntilIdle()
        conn.state.value = SocketState.Closed
        vm.send("one more thing")
        advanceUntilIdle()

        conn.resumeResult = resumedWith(card(1))
        conn.state.value = SocketState.Open
        conn.reconnected.tryEmit(Unit)
        advanceUntilIdle()
        assertEquals(listOf("one more thing"), conn.sendCalls.map { it.second })
        assertTrue(vm.shown.needsUser)
        assertTrue(conn.connectionAnswers.isEmpty())
    }

    @Test
    fun `a card from before a profile switch never sends`() = runTest {
        conn.saved = Credentials("https://h.test", mode = null, profile = "work")
        val vm = openChat()
        send(card(1))
        conn.saved = Credentials("https://h.test", mode = null, profile = "home")
        vm.answerConnection("op1", ConnectionAnswer.Continue)
        advanceUntilIdle()
        assertTrue(conn.connectionAnswers.isEmpty())
        assertFalse(vm.shown.needsUser)
    }
}
