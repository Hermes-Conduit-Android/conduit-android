package app.conduit.android.ui

import app.conduit.android.data.ChatIds
import app.conduit.android.data.Credentials
import app.conduit.android.data.Resumed
import app.conduit.android.net.AuthMode
import app.conduit.android.proto.ContextBreakdown
import app.conduit.android.proto.ContextCategory
import app.conduit.android.proto.ContextReading
import app.conduit.android.proto.PromptCacheReading
import app.conduit.android.proto.SessionCompress
import app.conduit.android.proto.SessionUsage
import app.conduit.android.proto.SessionUsageReadout
import app.conduit.android.proto.StreamEvent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Plan 2 task 2.7 slice A: the composer's context meter and the Context
 * sheet's reads (plan2.md §8-§10).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ContextMeterTest {

    private val dispatcher = StandardTestDispatcher()
    // One chat per test: a finished compression waits in [Compressions] for
    // any screen of its chat, and earlier tests' view models stay alive.
    private val stored = "20261201_144719_" + java.util.UUID.randomUUID().toString().take(6)
    private val live = "live-$stored"

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        HeldSends.clear()
        Compressions.clear()
        Compressions.scope = CoroutineScope(SupervisorJob() + dispatcher)
    }

    /** A chat screen that can be left: clearing its store ends the view model, as leaving the chat does. */
    private class Screen(val vm: ChatViewModel) {
        private val store = ViewModelStore()

        init {
            ViewModelProvider(
                store,
                object : ViewModelProvider.Factory {
                    @Suppress("UNCHECKED_CAST")
                    override fun <T : ViewModel> create(modelClass: Class<T>): T = vm as T
                },
            )[ChatViewModel::class.java]
        }

        fun leave() = store.clear()
    }

    @After fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun connection() = FakeConnection().apply {
        saved = Credentials(baseUrl = "https://dash.example", mode = AuthMode.Token("t"), profile = "default")
    }

    private fun breakdown() = ContextBreakdown(
        categories = listOf(ContextCategory("conversation", "Conversation", 1200, "amber")),
        contextMax = 8000,
        contextPercent = 15.0,
        contextUsed = 1200,
        estimatedTotal = 1200,
        model = "test/model",
    )

    @Test
    fun `usage ticks update the meter and ignore another chat`() = runTest {
        val conn = connection()
        val vm = ChatViewModel.forStored(conn, stored)
        advanceUntilIdle()

        conn.emitEvent(
            StreamEvent.UsageTick(
                sessionId = live,
                context = ContextReading(percent = 4.0, used = 19902, max = 524288),
                promptCache = PromptCacheReading.Until(1796109440.0),
            ),
        )
        advanceUntilIdle()
        assertEquals(19902, vm.contextMeter.value.used)
        assertEquals(524288, vm.contextMeter.value.max)
        assertEquals(1796109440.0, vm.contextMeter.value.promptCacheWarmUntil!!, 0.0)

        conn.emitEvent(StreamEvent.ContextUpdated("someone-else", 90.0, 9, 10))
        conn.emitEvent(
            StreamEvent.UsageTick(
                sessionId = "someone-else",
                context = ContextReading(90.0, 9, 10),
                promptCache = PromptCacheReading.Unknown,
            ),
        )
        advanceUntilIdle()
        assertEquals(19902, vm.contextMeter.value.used)
        assertEquals(1796109440.0, vm.contextMeter.value.promptCacheWarmUntil!!, 0.0)
    }

    @Test
    fun `context updates take the token totals`() = runTest {
        val conn = connection()
        val vm = ChatViewModel.forStored(conn, stored)
        advanceUntilIdle()
        conn.emitEvent(StreamEvent.ContextUpdated(live, percent = 25.0, used = 2000, max = 8000))
        advanceUntilIdle()
        assertEquals(25.0, vm.contextMeter.value.percent, 0.0)
        assertEquals(2000, vm.contextMeter.value.used)
        assertEquals(8000, vm.contextMeter.value.max)
    }

    @Test
    fun `a resume seeds the window and the cache deadline`() = runTest {
        val conn = connection()
        conn.resumeResult = Resumed(
            ids = ChatIds(live = live, stored = stored),
            messages = emptyList(),
            running = false,
            context = ContextReading(percent = 4.0, used = 19902, max = 524288),
            promptCacheWarmUntil = 1796109440.0,
        )
        val vm = ChatViewModel.forStored(conn, stored)
        advanceUntilIdle()
        assertEquals(19902, vm.contextMeter.value.used)
        assertEquals(524288, vm.contextMeter.value.max)
        assertEquals(1796109440.0, vm.contextMeter.value.promptCacheWarmUntil!!, 0.0)
    }

    @Test
    fun `context breakdown reads the live chat`() = runTest {
        val conn = connection()
        conn.contextBreakdownResult = breakdown()
        val vm = ChatViewModel.forStored(conn, stored)
        advanceUntilIdle()
        val read = vm.loadContextBreakdown()
        assertNotNull(read)
        assertEquals("test/model", read!!.model)
        assertEquals(listOf(live), conn.contextBreakdownCalls)
    }

    @Test
    fun `compress now runs session compress and shows its headline`() = runTest {
        val conn = connection()
        conn.compressResult = SessionCompress(
            status = "compressed",
            removed = 0,
            beforeMessages = 4,
            afterMessages = 4,
            headline = "No changes from compression: 4 messages",
        )
        conn.contextBreakdownResult = breakdown()
        val vm = ChatViewModel.forStored(conn, stored)
        advanceUntilIdle()

        vm.compressNow()
        advanceUntilIdle()

        assertEquals(listOf(live), conn.compressCalls)
        assertTrue(vm.state.value.messages.any { it.text == "No changes from compression: 4 messages" })
        assertFalse(vm.contextMeter.value.compressing)
        assertEquals(listOf(live), conn.contextBreakdownCalls)
        assertEquals(15.0, vm.contextMeter.value.percent, 0.0)
    }

    @Test
    fun `compress now says it is compressing until the answer lands`() = runTest {
        val conn = connection()
        conn.compressGate = kotlinx.coroutines.CompletableDeferred()
        conn.compressResult = SessionCompress(headline = "Compressed: 40 → 12 messages")
        val vm = ChatViewModel.forStored(conn, stored)
        advanceUntilIdle()

        vm.compressNow()
        advanceUntilIdle()
        assertTrue(vm.contextMeter.value.compressing)
        assertFalse(vm.canCompress)

        conn.compressGate!!.complete(Unit)
        advanceUntilIdle()
        assertFalse(vm.contextMeter.value.compressing)
        assertTrue(vm.state.value.messages.any { it.text == "Compressed: 40 → 12 messages" })
    }

    @Test
    fun `compression leaves a visible reply eligible behind its local note without queuing a write`() = runTest {
        val conn = connection()
        conn.compressGate = CompletableDeferred()
        conn.compressResult = SessionCompress(headline = "Compressed")
        val vm = ChatViewModel.forStored(conn, stored)
        advanceUntilIdle()
        vm.compressNow()
        conn.events.emit(StreamEvent.MessageComplete(live, "reply", "Hello"))
        advanceUntilIdle()
        val reply = vm.state.value.messages.last()
        vm.replyVisible(reply)
        conn.compressGate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals("Compressed", vm.state.value.messages.last().text)
        assertEquals(1, conn.unreadCalls.size)
        vm.replyVisible(reply)
        advanceUntilIdle()
        assertEquals(2, conn.unreadCalls.size)
    }

    @Test
    fun `a socket drop during compress leaves a note, not an error`() = runTest {
        val conn = connection()
        conn.compressError = app.conduit.android.net.RpcSocketClosedException("socket closed")
        val vm = ChatViewModel.forStored(conn, stored)
        advanceUntilIdle()

        vm.compressNow()
        advanceUntilIdle()

        assertFalse(vm.contextMeter.value.compressing)
        assertEquals(null, vm.state.value.error)
        assertTrue(vm.state.value.messages.any { it.text.orEmpty().contains("connection dropped while compressing") })
    }

    @Test
    fun `leaving the chat mid compress keeps it running and the reopened chat shows it`() = runTest {
        val conn = connection()
        conn.compressGate = CompletableDeferred()
        conn.compressResult = SessionCompress(
            headline = "Compressed: 134 → 49 messages",
            messages = listOf(
                app.conduit.android.proto.ChatMessage(id = "kept", role = app.conduit.android.proto.Role.User, text = "kept"),
            ),
        )
        val first = Screen(ChatViewModel.forStored(conn, stored))
        advanceUntilIdle()
        first.vm.compressNow()
        advanceUntilIdle()
        first.leave()
        advanceUntilIdle()

        val marksBefore = conn.unreadCalls.size

        // Opened again while Hermes still compresses: «Compressing…» again, and no second run.
        val again = ChatViewModel.forStored(conn, stored)
        advanceUntilIdle()
        assertTrue(again.contextMeter.value.compressing)
        assertFalse(again.canCompress)
        again.compressNow()
        advanceUntilIdle()
        assertEquals(1, conn.compressCalls.size)
        // No read mark meanwhile: it moves the chat's revision, and the
        // compression's commit is fenced on it (revision_conflict).
        assertEquals(marksBefore, conn.unreadCalls.size)

        // It ends with this screen open: the record lands, the transcript is the compressed one.
        conn.compressGate!!.complete(Unit)
        advanceUntilIdle()
        assertFalse(again.contextMeter.value.compressing)
        // ...and the read mark the reopen held goes out now.
        assertEquals(marksBefore + 1, conn.unreadCalls.size)
        val rows = again.state.value.messages
        assertTrue(rows.any { it.id == "kept" })
        assertTrue(rows.any { it.text == "Compressed: 134 → 49 messages" && it.id.startsWith("slash-") })
    }

    @Test
    fun `a compress that ends while its chat is closed leaves its note for the chat`() = runTest {
        val conn = connection()
        conn.compressGate = CompletableDeferred()
        conn.compressResult = SessionCompress(
            headline = "Compressed: 134 → 49 messages",
            messages = listOf(
                app.conduit.android.proto.ChatMessage(id = "stale", role = app.conduit.android.proto.Role.User, text = "stale"),
            ),
        )
        val first = Screen(ChatViewModel.forStored(conn, stored))
        advanceUntilIdle()
        first.vm.compressNow()
        advanceUntilIdle()
        first.leave()
        conn.compressGate!!.complete(Unit)
        advanceUntilIdle()

        // Another chat doesn't take it.
        val other = ChatViewModel.forStored(conn, "20261201_000000_other")
        advanceUntilIdle()
        assertTrue(other.state.value.messages.none { it.text == "Compressed: 134 → 49 messages" })

        val again = ChatViewModel.forStored(conn, stored)
        advanceUntilIdle()
        assertFalse(again.contextMeter.value.compressing)
        val rows = again.state.value.messages
        assertTrue(rows.any { it.text == "Compressed: 134 → 49 messages" })
        // The resume that opened it is newer than the run's transcript.
        assertTrue(rows.none { it.id == "stale" })
        // Taken once: a later screen of the chat doesn't repeat it.
        val later = ChatViewModel.forStored(conn, stored)
        advanceUntilIdle()
        assertTrue(later.state.value.messages.none { it.text == "Compressed: 134 → 49 messages" })
    }

    @Test
    fun `a failed compress is said in its chat, also when it is opened later`() = runTest {
        val conn = connection()
        conn.compressGate = CompletableDeferred()
        conn.compressError = app.conduit.android.net.RpcError(code = -32000, message = "summary model unavailable", data = null)
        val first = Screen(ChatViewModel.forStored(conn, stored))
        advanceUntilIdle()
        first.vm.compressNow()
        advanceUntilIdle()
        first.leave()
        conn.compressGate!!.complete(Unit)
        advanceUntilIdle()

        val again = ChatViewModel.forStored(conn, stored)
        advanceUntilIdle()
        assertTrue(again.state.value.messages.any { it.text.orEmpty().startsWith("⚠️ Compression failed:") })
        assertTrue(again.canCompress)
    }

    @Test
    fun `compress now is off while a turn runs`() = runTest {
        val conn = connection()
        conn.resumeRunning = true
        val vm = ChatViewModel.forStored(conn, stored)
        advanceUntilIdle()
        assertFalse(vm.canCompress)
        vm.compressNow()
        advanceUntilIdle()
        assertTrue(conn.compressCalls.isEmpty())
    }

    @Test
    fun `usage reads the chat's plugin row`() = runTest {
        val conn = connection()
        val usage = SessionUsage(
            input = 14186,
            output = 55,
            cacheRead = 0,
            apiCalls = 2,
            model = "upstage/solar-mini4:free",
            costStatus = SessionUsage.CostStatus.Unknown,
        )
        conn.sessionUsageReadout = SessionUsageReadout.Loaded(usage)
        val vm = ChatViewModel.forStored(conn, stored)
        advanceUntilIdle()
        val read = vm.loadSessionUsage()
        assertTrue(read is SessionUsageReadout.Loaded)
        assertEquals(14186, (read as SessionUsageReadout.Loaded).usage.input)
        assertEquals(listOf(stored to "default"), conn.sessionUsageCalls)
    }
}
