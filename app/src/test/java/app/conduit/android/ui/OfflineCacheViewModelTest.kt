package app.conduit.android.ui

import app.conduit.android.data.ChatCache
import app.conduit.android.data.ChatIds
import app.conduit.android.data.Credentials
import app.conduit.android.data.InMemoryCredentialStore
import app.conduit.android.net.AuthMode
import app.conduit.android.net.DashboardHttpException
import app.conduit.android.net.RpcError
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Parse
import app.conduit.android.proto.Role
import app.conduit.android.proto.SessionSummary
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Plan 2, task 2.8: the Chats list and opened chats draw from the offline
 * copy at once, then the live answer replaces it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OfflineCacheViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var root: File
    private lateinit var cache: ChatCache
    private val store = InMemoryCredentialStore().apply {
        save(Credentials(baseUrl = "https://dash.example", mode = AuthMode.Token("t"), profile = "default"))
    }

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        root = Files.createTempDirectory("chat-cache-vm").toFile()
        cache = ChatCache(root)
    }

    @After fun tearDown() {
        Dispatchers.resetMain()
        root.deleteRecursively()
    }

    private fun row(id: String, title: String) = SessionSummary(
        id = id,
        title = title,
        preview = null,
        updatedAt = 1.0,
        profile = "default",
        archived = false,
    )

    private fun message(id: String, text: String, timestamp: Double = 1.0) = ChatMessage(
        id = id,
        role = Role.Assistant,
        text = text,
        timestamp = timestamp,
    )

    private fun connection() = FakeConnection().apply { saved = store.load() }

    @Test
    fun `the list opens from cache before the live answer lands`() = runTest {
        cache.saveList("https://dash.example", "default", listOf(row("s1", "Cached")))
        val conn = connection().apply { sessionsError = RuntimeException("offline") }
        val vm = SessionsViewModel(conn, store, cache)

        assertEquals("Cached", vm.state.value.sessions.single().title)
        assertFalse(vm.state.value.loading)

        advanceUntilIdle()
        // The live listing failed; the saved list stays on screen.
        assertEquals("Cached", vm.state.value.sessions.single().title)
    }

    @Test
    fun `a live listing replaces the saved one and is saved`() = runTest {
        cache.saveList("https://dash.example", "default", listOf(row("s1", "Cached")))
        val conn = connection().apply { sessionsResult = listOf(row("s1", "Live")) }
        val vm = SessionsViewModel(conn, store, cache)

        assertEquals("Cached", vm.state.value.sessions.single().title)
        advanceUntilIdle()

        assertEquals("Live", vm.state.value.sessions.single().title)
        assertEquals("Live", cache.loadList("https://dash.example", "default")!!.sessions.single().title)
    }

    @Test
    fun `saved pins show after a cold start when the live listing fails`() = runTest {
        cache.saveList("https://dash.example", "default", listOf(row("s1", "Plain"), row("s2", "Pinned").copy(pinned = true)))
        val conn = connection().apply { sessionsError = DashboardHttpException(503, "") }
        val vm = SessionsViewModel(conn, store, cache)
        assertEquals(listOf("s2"), vm.state.value.pinned.map { it.id })

        advanceUntilIdle()

        assertEquals(listOf("s2"), vm.state.value.pinned.map { it.id })
        assertEquals(listOf("s1"), vm.state.value.recent.map { it.id })
        assertNotNull(vm.state.value.error)
    }

    @Test
    fun `the live listing drops saved pins the host no longer has`() = runTest {
        val kept = row("s1", "Kept").copy(pinned = true)
        cache.saveList("https://dash.example", "default", listOf(kept, row("s2", "Unpinned elsewhere").copy(pinned = true)))
        val conn = connection().apply { sessionsResult = listOf(kept, row("s2", "Unpinned elsewhere")) }
        val vm = SessionsViewModel(conn, store, cache)
        assertEquals(listOf("s1", "s2"), vm.state.value.pinnedIds)

        advanceUntilIdle()

        assertEquals(listOf("s1"), vm.state.value.pinnedIds)
        assertEquals(listOf("s2"), vm.state.value.recent.map { it.id })
    }

    private val pinnedChat = row("b", "Chat").copy(pinned = true)

    private fun TestScope.unpinInChatThenReload(conn: FakeConnection, list: SessionsViewModel) {
        val chat = ChatViewModel(conn, ChatIds(live = "live-b", stored = "b"))
        advanceUntilIdle()
        assertTrue(chat.pinned.value)
        assertEquals(listOf("b"), list.state.value.pinnedIds)
        chat.togglePin()
        advanceUntilIdle()
        assertEquals(FakeConnection.PinCall("b", false, "default"), conn.pinCalls.last())
        assertTrue(list.state.value.pinned.isEmpty())
        conn.sessionsResult = listOf(pinnedChat.copy(pinned = false))
        list.refresh()
        advanceUntilIdle()
        assertEquals(emptyList<String>(), list.state.value.pinned.map { it.id })
    }

    @Test
    fun `unpin in chat clears a pin made in the list this run`() = runTest {
        val conn = connection().apply { sessionsResult = listOf(pinnedChat.copy(pinned = false)) }
        val list = SessionsViewModel(conn, store)
        advanceUntilIdle()
        list.togglePin(conn.sessionsResult.single())
        conn.sessionsResult = listOf(pinnedChat)
        advanceUntilIdle()
        unpinInChatThenReload(conn, list)
    }

    @Test
    fun `unpin in chat clears a pin learned on refresh`() = runTest {
        val conn = connection().apply { sessionsResult = listOf(pinnedChat.copy(pinned = false)) }
        val list = SessionsViewModel(conn, store)
        advanceUntilIdle()
        conn.sessionsResult = listOf(pinnedChat)
        list.refresh()
        advanceUntilIdle()
        unpinInChatThenReload(conn, list)
    }

    @Test
    fun `unpin in chat clears a pin from the saved list`() = runTest {
        val conn = connection().apply { sessionsResult = listOf(pinnedChat) }
        cache.saveList("https://dash.example", "default", conn.sessionsResult)
        val list = SessionsViewModel(conn, store, cache = cache)
        advanceUntilIdle()
        unpinInChatThenReload(conn, list)
    }

    @Test
    fun `a stale listing after an accepted chat unpin cannot put it back`() = runTest {
        val conn = connection().apply { sessionsResult = listOf(pinnedChat) }
        val list = SessionsViewModel(conn, store, cache = cache)
        val chat = ChatViewModel(conn, ChatIds(live = "live-b", stored = "b"))
        advanceUntilIdle()
        chat.togglePin()
        advanceUntilIdle()
        list.refresh()
        advanceUntilIdle()
        assertTrue(list.state.value.pinned.isEmpty())
        assertFalse(cache.loadList("https://dash.example", "default")!!.sessions.single().pinned)
    }

    @Test
    fun `a refused chat unpin leaves the pin on the list`() = runTest {
        val conn = connection().apply {
            sessionsResult = listOf(pinnedChat)
            pinError = DashboardHttpException(403, "")
        }
        val list = SessionsViewModel(conn, store)
        val chat = ChatViewModel(conn, ChatIds(live = "live-b", stored = "b"))
        advanceUntilIdle()
        chat.togglePin()
        advanceUntilIdle()
        assertEquals(listOf("b"), list.state.value.pinnedIds)
    }

    @Test
    fun `an older listing without pin flags keeps a saved pin on screen and on disk`() = runTest {
        cache.saveList("https://dash.example", "default", listOf(pinnedChat))
        val conn = connection().apply {
            sessionsResult = Parse.sessions(Json.parseToJsonElement("""[{"id":"b","title":"Chat"}]"""))
        }
        val list = SessionsViewModel(conn, store, cache = cache)
        advanceUntilIdle()
        assertEquals(listOf("b"), list.state.value.pinned.map { it.id })
        assertTrue(cache.loadList("https://dash.example", "default")!!.sessions.single().pinned)
    }

    @Test
    fun `a new pin survives a slow listing then follows an unpin on another device`() = runTest {
        val unpinned = listOf(pinnedChat.copy(pinned = false))
        val conn = connection().apply { sessionsResult = unpinned }
        val list = SessionsViewModel(conn, store)
        advanceUntilIdle()
        list.togglePin(unpinned.single())
        advanceUntilIdle()
        assertEquals(listOf("b"), list.state.value.pinnedIds)

        conn.sessionsResult = listOf(pinnedChat)
        list.refresh()
        advanceUntilIdle()
        assertEquals(listOf("b"), list.state.value.pinnedIds)
        conn.sessionsResult = unpinned
        list.refresh()
        advanceUntilIdle()
        assertTrue(list.state.value.pinnedIds.isEmpty())
    }

    @Test
    fun `a saved pin unpinned while the first listing is on its way stays unpinned`() = runTest {
        val saved = row("s1", "Pinned").copy(pinned = true)
        cache.saveList("https://dash.example", "default", listOf(saved))
        val firstListing = CompletableDeferred<Unit>()
        val unpin = CompletableDeferred<Unit>()
        val fake = connection()
        var listings = 0
        val conn = object : ConduitConnection by fake {
            override suspend fun sessions(): List<SessionSummary> {
                if (++listings > 1) return listOf(saved.copy(pinned = false))
                firstListing.await()
                return listOf(saved)
            }

            override suspend fun setPinned(sessionId: String, pinned: Boolean, profile: String) {
                fake.setPinned(sessionId, pinned, profile)
                unpin.await()
            }
        }
        val vm = SessionsViewModel(conn, store, cache)
        advanceUntilIdle()

        vm.togglePin(saved)
        firstListing.complete(Unit)
        advanceUntilIdle()
        unpin.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf(FakeConnection.PinCall("s1", false, "default")), fake.pinCalls)
        assertEquals(emptyList<String>(), vm.state.value.pinnedIds)
    }

    @Test
    fun `a saved pin pinned again on the phone stays when Hermes refuses it`() = runTest {
        val saved = row("s1", "Pinned").copy(pinned = true)
        cache.saveList("https://dash.example", "default", listOf(saved))
        val conn = connection().apply {
            sessionsResult = listOf(saved.copy(pinned = false))
            pinError = DashboardHttpException(404, "not_found")
        }
        val vm = SessionsViewModel(conn, store, cache)

        vm.togglePin(saved)
        vm.togglePin(saved)
        advanceUntilIdle()

        assertEquals(listOf("s1"), vm.state.value.pinnedIds)
    }

    @Test
    fun `sign out wipes the saved chats`() = runTest {
        cache.saveList("https://dash.example", "default", listOf(row("s1", "Cached")))
        val vm = SessionsViewModel(connection(), store, cache)
        advanceUntilIdle()

        vm.signOut()

        assertNull(cache.loadList("https://dash.example", "default"))
    }

    @Test
    fun `an opened chat draws from cache at once then the live transcript replaces it`() = runTest {
        val cached = listOf(message("a1", "cached words", timestamp = 1.0))
        cache.saveTranscript("https://dash.example", "default", "s1", cached)
        val live = listOf(message("a1", "cached words", 1.0), message("a2", "live reply", 2.0))
        val conn = connection().apply { resumeMessages = live }

        val vm = ChatViewModel(
            connection = conn,
            ids = ChatIds(live = null, stored = "s1"),
            initialMessages = cache.loadTranscript("https://dash.example", "default", "s1")!!.messages,
            source = ChatSource.Stored("s1"),
            ioDispatcher = dispatcher,
            cache = cache,
            cacheDashboard = "https://dash.example",
            cacheProfile = "default",
        )

        // The saved rows are on screen before resume answers, and the screen
        // is not a spinner (a chat opened from cache still lands at its newest row).
        assertEquals(cached, vm.state.value.messages)
        assertFalse(vm.loading.value)

        advanceUntilIdle()
        assertEquals(live, vm.state.value.messages)
        assertEquals(listOf("s1"), conn.resumeCalls)
        // Opening the chat cleared Hermes' shared read flag.
        assertEquals(
            FakeConnection.UnreadCall("s1", unread = false, profile = "default"),
            conn.unreadCalls.single(),
        )
    }

    @Test
    fun `a failed resume keeps the cached rows`() = runTest {
        val cached = listOf(message("a1", "cached words"))
        cache.saveTranscript("https://dash.example", "default", "s1", cached)
        val conn = connection().apply { resumeError = RuntimeException("offline") }

        val vm = ChatViewModel.forStored(conn, "s1", cache, dispatcher)
        assertFalse(vm.loading.value)
        advanceUntilIdle()

        assertEquals(cached, vm.state.value.messages)
        assertTrue(vm.state.value.error != null)
    }

    @Test
    fun `answered voice waits through transient resume failure for the matching chat`() = runTest {
        val conn = connection().apply { resumeError = RuntimeException("offline") }
        cache.saveTranscript("https://dash.example", "default", "s1", listOf(message("a1", "cached")))
        val vm = ChatViewModel.forStored(conn, "s1", cache, dispatcher)
        val destination = async(start = CoroutineStart.UNDISPATCHED) { vm.awaitCallDestination("s1") }
        runCurrent()
        assertFalse(vm.loading.value)
        assertFalse(destination.isCompleted)
        assertFalse(vm.awaitCallDestination("unrelated"))
        conn.resumeError = null
        conn.emitReconnected()
        assertTrue(destination.await())
        assertTrue(vm.awaitCallDestination("live-s1"))
    }

    @Test
    fun `an explicit not-found chat cannot be the voice destination`() = runTest {
        val conn = connection().apply { resumeError = RpcError(-32000, "not_found", null) }
        assertFalse(ChatViewModel.forStored(conn, "s1", cache, dispatcher).awaitCallDestination("s1"))
    }

    @Test
    fun `answered voice times out instead of hanging forever when resume never settles`() = runTest {
        val conn = connection().apply { resumeError = RuntimeException("offline") }
        val vm = ChatViewModel.forStored(conn, "s1", cache, dispatcher)
        val destination = async(start = CoroutineStart.UNDISPATCHED) { vm.awaitCallDestination("s1") }
        advanceTimeBy(ChatViewModel.CALL_DESTINATION_TIMEOUT_MS - 1)
        assertFalse(destination.isCompleted)
        advanceTimeBy(1)
        runCurrent()
        assertFalse(destination.await())
    }

    @Test
    fun `a chat just opened keeps its live rows in the cache, not the stale copy`() = runTest {
        val stale = listOf(message("a1", "stale", timestamp = 1.0))
        cache.saveTranscript("https://dash.example", "default", "s1", stale)
        val live = listOf(message("a1", "stale", 1.0), message("a2", "newer", 2.0))
        val conn = connection().apply { resumeMessages = live }

        val vm = ChatViewModel(
            connection = conn,
            ids = ChatIds(live = null, stored = "s1"),
            initialMessages = stale,
            source = ChatSource.Stored("s1"),
            ioDispatcher = dispatcher,
            cache = cache,
            cacheDashboard = "https://dash.example",
            cacheProfile = "default",
        )
        advanceUntilIdle()

        assertEquals(live, cache.loadTranscript("https://dash.example", "default", "s1")!!.messages)
    }

    @Test
    fun `a message typed while a cached chat is still opening goes out once, after resume`() = runTest {
        HeldSends.clear()
        val cached = listOf(message("a1", "cached words"))
        cache.saveTranscript("https://dash.example", "default", "s1", cached)
        val conn = connection().apply { resumeMessages = cached }
        val vm = ChatViewModel.forStored(conn, "s1", cache, dispatcher)

        vm.send("typed early")

        // No live id yet: nothing is sent, and the words wait on screen.
        assertEquals("typed early", vm.state.value.messages.last().text)
        assertTrue(vm.state.value.messages.last().pending)
        assertTrue(conn.sendCalls.isEmpty())

        advanceUntilIdle()

        assertEquals(listOf("live-s1" to "typed early"), conn.sendCalls)
        assertEquals("typed early", vm.state.value.messages.last().text)
        assertFalse(vm.state.value.messages.last().pending)
    }
}
