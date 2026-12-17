package app.conduit.android.ui

import app.conduit.android.data.ChatCache
import app.conduit.android.data.ChatIds
import app.conduit.android.data.ChatReducer
import app.conduit.android.data.ChatState
import app.conduit.android.data.Credentials
import app.conduit.android.data.Resumed
import app.conduit.android.net.RpcSocketClosedException
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.InputPromptActivity
import app.conduit.android.proto.InputPromptKind
import app.conduit.android.proto.InputPromptStatus
import app.conduit.android.proto.Role
import app.conduit.android.proto.StreamEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class InputPromptFlowTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val mainDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun saveLoginPrompt(id: String = "srq-1", sessionId: String = "live-1") = InputPromptActivity(
        requestId = id,
        sessionId = sessionId,
        kind = InputPromptKind.VaultSaveLogin,
        origin = "https://login.getsling.com",
        site = "login.getsling.com",
    )

    @Test
    fun `reducer upserts settles fails expires and never re-arms settled cards`() {
        val ids = ChatIds(live = "live-1", stored = "stored-1")
        val prompt = saveLoginPrompt()
        var state = ChatReducer.reduce(ChatState.EMPTY, ids, StreamEvent.InputPromptRequest("live-1", prompt))
        assertEquals(1, state.inputPrompts.size)
        assertEquals(InputPromptStatus.Pending, state.inputPrompts.single().status)

        state = ChatReducer.beginInputPromptAnswer(state, "srq-1")
        assertFalse(state.busy)
        assertEquals(InputPromptStatus.Submitting, state.inputPrompts.single().status)

        // Failure makes it retryable
        state = ChatReducer.failInputPromptAnswer(state, "srq-1", "try again")
        assertEquals(InputPromptStatus.Error, state.inputPrompts.single().status)
        assertTrue(state.inputPrompts.single().isAnswerable)

        // Retry and settle
        state = ChatReducer.beginInputPromptAnswer(state, "srq-1")
        state = ChatReducer.settleInputPromptAnswer(state, "srq-1", skipped = false)
        assertEquals(InputPromptStatus.Submitted, state.inputPrompts.single().status)
        assertFalse(state.inputPrompts.single().isAnswerable)

        // Re-delivery never re-arms a submitted card
        val replayed = ChatReducer.upsertInputPrompt(state, prompt, authoritative = true)
        assertEquals(InputPromptStatus.Submitted, replayed.inputPrompts.single().status)
    }

    @Test
    fun `viewModel sends login answer skips on null and retries after socket error`() = runTest {
        val conn = FakeConnection()
        val vm = ChatViewModel.new(conn, ChatIds(live = "live-1", stored = "stored-1"))
        advanceUntilIdle()

        conn.events.tryEmit(StreamEvent.InputPromptRequest("live-1", saveLoginPrompt("srq-1")))
        advanceUntilIdle()

        conn.inputPromptError = RpcSocketClosedException("socket is not open")
        vm.respondToInputPrompt("srq-1", """{"identifier":"a","password":"b"}""")
        advanceUntilIdle()
        assertEquals(InputPromptStatus.Error, vm.state.value.inputPrompts.single().status)
        assertFalse(vm.state.value.busy)

        conn.inputPromptError = null
        vm.respondToInputPrompt("srq-1", """{"identifier":"a","password":"b"}""")
        advanceUntilIdle()
        assertEquals(InputPromptStatus.Submitted, vm.state.value.inputPrompts.single().status)
        assertEquals(2, conn.inputPromptCalls.size)

        // Second prompt skipped sends empty string
        conn.events.tryEmit(StreamEvent.InputPromptRequest("live-1", saveLoginPrompt("srq-2")))
        advanceUntilIdle()
        vm.respondToInputPrompt("srq-2", value = null)
        advanceUntilIdle()
        assertEquals("srq-2" to "", conn.inputPromptCalls.last())
        assertEquals(InputPromptStatus.Skipped, vm.state.value.inputPrompts.last().status)
    }

    @Test
    fun `mid-flight withdrawal settles card as expired instead of submitted`() = runTest {
        val conn = FakeConnection()
        val vm = ChatViewModel.new(conn, ChatIds(live = "live-1", stored = "stored-1"))
        advanceUntilIdle()

        conn.events.tryEmit(StreamEvent.InputPromptRequest("live-1", saveLoginPrompt("srq-1")))
        advanceUntilIdle()

        conn.inputPromptDuringCall = {
            conn.events.tryEmit(StreamEvent.InputPromptExpired("live-1", "srq-1", reason = "timeout"))
            advanceUntilIdle()
        }
        vm.respondToInputPrompt("srq-1", """{"identifier":"a","password":"b"}""")
        advanceUntilIdle()

        val card = vm.state.value.inputPrompts.single()
        assertEquals(InputPromptStatus.Expired, card.status)
        assertTrue(card.error.orEmpty().contains("stopped waiting"))
    }

    @Test
    fun `resume seeds open_requests input prompts and cache never writes them to disk`() = runTest {
        val conn = FakeConnection()
        val prompt = saveLoginPrompt("srq-open")
        conn.resumeResult = Resumed(
            ids = ChatIds(live = "live-1", stored = "stored-1"),
            messages = listOf(ChatMessage("m1", Role.User, "log in")),
            running = true,
            pendingInputPrompts = listOf(prompt),
        )
        val cache = ChatCache(tmp.newFolder("cache"))
        val vm = ChatViewModel.forStored(conn, "stored-1", cache = cache, ioDispatcher = mainDispatcher)
        advanceUntilIdle()

        assertEquals(listOf("srq-open"), vm.state.value.inputPrompts.map { it.requestId })

        cache.saveTranscript("https://h.test", "default", "stored-1", vm.state.value.messages)
        val loaded = cache.loadTranscript("https://h.test", "default", "stored-1")!!
        assertEquals(1, loaded.messages.size)
        assertTrue(loaded.messages.none { it.role == Role.InputPrompt })
    }

    @Test
    fun `profile switch expires card before send and mid-flight without sticking in Submitting`() = runTest {
        val conn = FakeConnection().apply { saved = Credentials("https://h.test", mode = null, profile = "work") }
        val vm = ChatViewModel.new(conn, ChatIds(live = "live-1", stored = "stored-1"))
        advanceUntilIdle()

        // Pre-send mismatch expires immediately and never touches the socket.
        conn.events.tryEmit(StreamEvent.InputPromptRequest("live-1", saveLoginPrompt("srq-pre")))
        advanceUntilIdle()
        conn.saved = Credentials("https://h.test", mode = null, profile = "personal")
        vm.respondToInputPrompt("srq-pre", """{"identifier":"a","password":"b"}""")
        advanceUntilIdle()
        assertEquals(InputPromptStatus.Expired, vm.state.value.inputPrompts.single().status)
        assertTrue(conn.inputPromptCalls.isEmpty())

        // Mid-flight profile switch expires the Submitting card instead of leaving it stuck.
        conn.events.tryEmit(StreamEvent.InputPromptRequest("live-1", saveLoginPrompt("srq-mid")))
        advanceUntilIdle()
        conn.inputPromptDuringCall = {
            conn.saved = Credentials("https://h.test", mode = null, profile = "work")
        }
        vm.respondToInputPrompt("srq-mid", """{"identifier":"a","password":"b"}""")
        advanceUntilIdle()
        assertEquals(InputPromptStatus.Expired, vm.state.value.inputPrompts.last().status)
    }

    @Test
    fun `refresh and reconnect never re-arm a settled prompt and resume gap holds request edges`() = runTest {
        val conn = FakeConnection()
        val prompt = saveLoginPrompt("srq-1")
        conn.resumeResult = Resumed(
            ids = ChatIds(live = "live-1", stored = "stored-1"),
            messages = listOf(ChatMessage("m1", Role.User, "log in")),
            running = true,
            pendingInputPrompts = listOf(prompt),
        )
        val vm = ChatViewModel.forStored(conn, "stored-1", ioDispatcher = mainDispatcher)
        advanceUntilIdle()

        vm.respondToInputPrompt("srq-1", """{"identifier":"a","password":"b"}""")
        advanceUntilIdle()
        assertEquals(InputPromptStatus.Submitted, vm.state.value.inputPrompts.single().status)

        // Refresh while open_requests still lists srq-1 must keep it Submitted.
        vm.refresh()
        advanceUntilIdle()
        assertEquals(InputPromptStatus.Submitted, vm.state.value.inputPrompts.single().status)

        // Reconnect while open_requests still lists srq-1 must also keep it Submitted.
        conn.reconnected.tryEmit(Unit)
        advanceUntilIdle()
        assertEquals(InputPromptStatus.Submitted, vm.state.value.inputPrompts.single().status)

        // Request and cancel emitted mid-resume are held by withResumeGap and applied after seeding.
        val late = saveLoginPrompt("srq-gap")
        conn.resumeResult = Resumed(
            ids = ChatIds(live = "live-1", stored = "stored-1"),
            messages = listOf(ChatMessage("m1", Role.User, "log in")),
            running = true,
            pendingInputPrompts = listOf(late),
        )
        conn.resumeEmits = listOf(StreamEvent.InputPromptExpired("live-1", "srq-gap", reason = "timeout"))
        vm.refresh()
        advanceUntilIdle()
        assertEquals(InputPromptStatus.Expired, vm.state.value.inputPrompts.single().status)
    }
}
