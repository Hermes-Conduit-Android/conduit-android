package app.conduit.android.ui

import app.conduit.android.data.ArtifactItem
import app.conduit.android.data.ArtifactKind
import app.conduit.android.data.ArtifactPage
import app.conduit.android.data.ArtifactParse
import app.conduit.android.data.ArtifactSource
import app.conduit.android.data.ArtifactsApi
import app.conduit.android.data.BotLastReply
import app.conduit.android.data.BotWorkItem
import app.conduit.android.data.BotWorkSnapshot
import app.conduit.android.data.BotWorkStore
import app.conduit.android.data.CombinedDashboard
import app.conduit.android.data.Connection
import app.conduit.android.data.DashboardMark
import app.conduit.android.data.DashboardRegistry
import app.conduit.android.data.InMemoryRegistryStorage
import app.conduit.android.data.KeptCredentialStore
import app.conduit.android.data.KeptDashboard
import app.conduit.android.data.PulseApi
import app.conduit.android.data.SessionSource
import app.conduit.android.data.SessionsFilter
import app.conduit.android.net.AuthMode
import app.conduit.android.net.DashboardHttp
import app.conduit.android.net.DashboardHttpException
import app.conduit.android.net.SocketState
import app.conduit.android.proto.BotCanonicalSession
import app.conduit.android.proto.BotChatLookupRow
import app.conduit.android.proto.BotProfile
import app.conduit.android.proto.BotRosterSnapshot
import app.conduit.android.proto.SessionSummary
import app.conduit.android.push.ChatReplyHandoff
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Combine Dashboards (#420) on Bots Home, Chats > All and Artifacts. */
@OptIn(ExperimentalCoroutinesApi::class)
class CombinedScreensTest {
    private val dispatcher = StandardTestDispatcher()
    /** Not the test clock: a kept dashboard polls for as long as it is kept. */
    private val scope = CoroutineScope(Dispatchers.Default)

    @Before fun setUp() = Dispatchers.setMain(dispatcher)

    @After fun tearDown() {
        scope.cancel()
        Dispatchers.resetMain()
    }

    private val homeLink = FakeConnection()
    private val workLink = FakeConnection()
    private val home = CombinedDashboard(DashboardMark("home", "Home", "H", 0), homeLink)
    private val work = CombinedDashboard(DashboardMark("work", "Work", "W", 1), workLink, kept("work"))
    private val group = MutableStateFlow(listOf(home, work))

    /** Stands for a kept dashboard; the screens talk to it over the fake link beside it. */
    private fun kept(id: String): KeptDashboard {
        val store = KeptCredentialStore(DashboardRegistry(InMemoryRegistryStorage()), id)
        return KeptDashboard(id, "https://$id.example", Connection(store, OkHttpClient(), scope), BotWorkStore(), store, scope)
    }

    // --- Chats > All ---

    private fun chat(id: String, at: Double, pinned: Boolean = false) =
        SessionSummary(id, "Chat $id", null, at, null, archived = false, pinned = pinned)

    private fun chats(): CombinedChatsViewModel {
        homeLink.profilesResult = listOf("default", "atlas")
        homeLink.profileChatsResult = mapOf("default" to listOf(chat("h1", 40.0)), "atlas" to listOf(chat("h2", 10.0)))
        workLink.profilesResult = listOf("default")
        workLink.profileChatsResult = mapOf("default" to listOf(chat("w1", 30.0, pinned = true)))
        return CombinedChatsViewModel(group)
    }

    private fun CombinedChatsViewModel.ids() = state.value.chats.map { it.session.id }

    @Test fun `every profile of every dashboard is listed, newest first`() = runTest(dispatcher) {
        val vm = chats()
        advanceUntilIdle()
        assertEquals(listOf("h1", "w1", "h2"), vm.ids())
        assertEquals(listOf("Home", "Work", "Home"), vm.state.value.chats.map { it.mark.name })
        assertEquals("atlas", vm.state.value.chats.last().profile)
        val work = vm.state.value.shown(SessionsFilter.All, LocalChatFilter.None, "", dashboardId = "work")
        assertEquals(listOf("w1"), work.map { it.session.id })
    }

    @Test fun `each chat follows the hidden sources of its own dashboard, unless its source is chosen`() = runTest(dispatcher) {
        val vm = chats()
        fun telegram(id: String, at: Double, pinned: Boolean = false) = chat(id, at, pinned).copy(source = "telegram")
        homeLink.profileChatsResult = mapOf("default" to listOf(chat("h1", 40.0), telegram("h2", 30.0), telegram("h3", 20.0, pinned = true)))
        workLink.profileChatsResult = mapOf("default" to listOf(telegram("w1", 10.0)))
        advanceUntilIdle()
        fun shown(query: String = "", vararg sources: SessionSource) =
            vm.state.value.shown(SessionsFilter.All, LocalChatFilter.None, query, sources = sources.toSet()) { chat ->
                if (chat.mark.dashboardId == "home") setOf(SessionSource.Telegram) else emptySet()
            }.map { it.session.id }
        assertEquals(listOf("h1", "h3", "w1"), shown())
        assertEquals("a search finds a hidden one", listOf("h2"), shown("Chat h2"))
        assertEquals(listOf("h2", "h3", "w1"), shown("", SessionSource.Telegram))
        assertEquals(setOf(SessionSource.Chat, SessionSource.Telegram), vm.state.value.listedSources)
    }

    @Test fun `a dashboard that stops answering keeps what it showed`() = runTest(dispatcher) {
        val vm = chats()
        advanceUntilIdle()
        workLink.sessionsError = DashboardHttpException(503, "")
        homeLink.profileChatsResult = mapOf("default" to listOf(chat("h3", 50.0)))
        vm.refresh()
        advanceUntilIdle()
        assertEquals(listOf("h3", "w1"), vm.ids())
    }

    @Test fun `an offline dashboard holds no other up`() = runTest(dispatcher) {
        workLink.state.value = SocketState.Closed
        val vm = chats()
        advanceUntilIdle()
        assertEquals(listOf("h1", "h2"), vm.ids())
        assertTrue(vm.state.value.loaded)
    }

    @Test fun `a pin goes to the chat's own dashboard and profile`() = runTest(dispatcher) {
        val vm = chats()
        advanceUntilIdle()
        vm.setPinned(vm.state.value.chats.first { it.session.id == "w1" }, false)
        vm.setPinned(vm.state.value.chats.first { it.session.id == "h2" }, true)
        advanceUntilIdle()
        assertEquals(listOf(FakeConnection.PinCall("w1", false, "default")), workLink.pinCalls)
        assertEquals(listOf(FakeConnection.PinCall("h2", true, "atlas")), homeLink.pinCalls)
        assertEquals(listOf("h2"), vm.state.value.shown(SessionsFilter.All, LocalChatFilter.Pinned, "").map { it.session.id })
    }

    @Test fun `a refused change comes back and names its dashboard`() = runTest(dispatcher) {
        val vm = chats()
        advanceUntilIdle()
        workLink.deleteError = DashboardHttpException(500, "")
        vm.delete(vm.state.value.chats.first { it.session.id == "w1" })
        advanceUntilIdle()
        assertTrue("w1" in vm.ids())
        assertTrue(vm.state.value.error!!.startsWith("Work: "))
    }

    @Test fun `a pin and an unpin that cross leave the row as the host kept it`() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        workAnswers(object : ConduitConnection by workLink {
            override suspend fun setPinned(sessionId: String, pinned: Boolean, profile: String) {
                if (pinned) gate.await()
                workLink.setPinned(sessionId, pinned, profile)
            }
        })
        val vm = chats()
        advanceUntilIdle()
        vm.setPinned(vm.row("w1"), true)
        vm.setPinned(vm.row("w1"), false)
        runCurrent() // Not until idle: the pin would time out.
        assertEquals(listOf(FakeConnection.PinCall("w1", false, "default")), workLink.pinCalls)
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals("the pin landed last, so the row is pinned", true, vm.row("w1").session.pinned)
    }

    @Test fun `a rename shows the title the host kept`() = runTest(dispatcher) {
        val vm = chats()
        advanceUntilIdle()
        homeLink.renameResult = "Kept by Hermes"
        vm.rename(vm.row("h1"), "What I typed")
        advanceUntilIdle()
        assertEquals("Kept by Hermes", vm.row("h1").session.title)
    }

    private fun CombinedChatsViewModel.done() = state.value.chats.filter { it.done }.map { it.session.id }

    @Test fun `Done marks the host answers with all count, not only this chat's`() = runTest(dispatcher) {
        val vm = chats()
        homeLink.profileChatsResult = mapOf("default" to listOf(chat("h1", 40.0), chat("h3", 20.0)))
        advanceUntilIdle()
        homeLink.doneWriteResult = setOf("h1", "h3")
        vm.setDone(vm.row("h1"), true)
        advanceUntilIdle()
        assertEquals(listOf("h1", "h3"), vm.done())
    }

    @Test fun `Done marks are read again when the host answers with none`() = runTest(dispatcher) {
        val vm = chats()
        homeLink.profileChatsResult = mapOf("default" to listOf(chat("h1", 40.0), chat("h3", 20.0)))
        advanceUntilIdle()
        homeLink.doneIdsResult = setOf("h1", "h3")
        vm.setDone(vm.row("h1"), true)
        advanceUntilIdle()
        assertEquals(listOf("h1", "h3"), vm.done())
    }

    @Test fun `a source only a copied row has is still offered in All`() = runTest(dispatcher) {
        val vm = chats()
        advanceUntilIdle()
        workLink.profileChatsResult = mapOf("default" to listOf(chat("h1", 40.0).copy(source = "telegram")))
        vm.refresh()
        advanceUntilIdle()
        assertTrue(SessionSource.Telegram in vm.state.value.listedSources)
        fun shown(vararg sources: SessionSource) =
            vm.state.value.shown(SessionsFilter.All, LocalChatFilter.None, "", sources = sources.toSet()).map { it.mark.name to it.session.id }
        assertEquals("and picking it lists that copy", listOf("Work" to "h1"), shown(SessionSource.Telegram))
        assertEquals("a chat is still listed once", listOf("Home" to "h1", "Home" to "h2"), shown(SessionSource.Telegram, SessionSource.Chat))
    }

    /** Work's Hermes with chats w1 and w2; [answer] and [read] can hold back what it had already looked up. */
    private fun marking(
        answer: suspend (ids: List<String>, marks: Set<String>) -> Set<String>?,
        read: suspend () -> Unit = {},
    ): CombinedChatsViewModel {
        val vm = chats()
        val marks = mutableSetOf<String>()
        workLink.profileChatsResult = mapOf("default" to listOf(chat("w1", 30.0), chat("w2", 20.0)))
        workAnswers(object : ConduitConnection by workLink {
            override suspend fun doneIds(profile: String) = marks.toSet().also { read() }
            override suspend fun setDone(sessionIds: List<String>, done: Boolean, profile: String): Set<String>? {
                if (done) marks += sessionIds else marks -= sessionIds.toSet()
                return answer(sessionIds, marks.toSet())
            }
        })
        return vm
    }

    @Test fun `an older Done answer takes no newer mark away`() = runTest(dispatcher) {
        val first = CompletableDeferred<Unit>()
        val vm = marking(answer = { ids, marks -> if ("w1" in ids) first.await(); marks })
        advanceUntilIdle()
        vm.setDone(vm.row("w1"), true)
        runCurrent()
        vm.setDone(vm.row("w2"), true)
        runCurrent()
        first.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("w1", "w2"), vm.done())
    }

    @Test fun `Done marks read before a newer change don't undo it`() = runTest(dispatcher) {
        val slow = CompletableDeferred<Unit>()
        var hold = false
        val vm = marking(answer = { _, _ -> null }, read = { if (hold) slow.await() })
        advanceUntilIdle()
        hold = true
        vm.setDone(vm.row("w1"), true)
        runCurrent()
        hold = false
        vm.setDone(vm.row("w1"), false)
        runCurrent()
        slow.complete(Unit)
        advanceUntilIdle()
        assertEquals(emptyList<String>(), vm.done())
    }

    @Test fun `one Hermes saved at two addresses lists a chat once`() = runTest(dispatcher) {
        val vm = chats()
        workLink.profileChatsResult = homeLink.profileChatsResult
        advanceUntilIdle()
        assertEquals(listOf("h1", "h2"), vm.ids())
        assertEquals(setOf("Home"), vm.state.value.chats.mapTo(HashSet()) { it.mark.name })
    }

    @Test fun `a dashboard that leaves the group takes its chats along`() = runTest(dispatcher) {
        val vm = chats()
        advanceUntilIdle()
        group.value = listOf(home)
        advanceUntilIdle()
        assertEquals(listOf("h1", "h2"), vm.ids())
    }

    private fun CombinedChatsViewModel.row(id: String) = state.value.chats.first { it.session.id == id }

    /** [workLink] with some answers of its own. */
    private fun workAnswers(link: ConduitConnection) { group.value = listOf(home, work.copy(link = link)) }

    @Test fun `chats show while their Done marks never come`() = runTest(dispatcher) {
        workAnswers(object : ConduitConnection by workLink {
            override suspend fun doneIds(profile: String): Set<String> = awaitCancellation()
        })
        val vm = chats()
        runCurrent()
        assertEquals(listOf("h1", "w1", "h2"), vm.ids())
        vm.refresh()
        runCurrent()
        assertFalse("the marks don't hold the refresh up", vm.state.value.refreshing)
    }

    @Test fun `a profile that never answers holds no other up`() = runTest(dispatcher) {
        val vm = chats()
        workLink.profilesResult = listOf("silent", "default")
        workAnswers(object : ConduitConnection by workLink {
            override suspend fun profileChats(profile: String, limit: Int) =
                if (profile == "silent") awaitCancellation() else workLink.profileChats(profile, limit)
        })
        runCurrent()
        assertEquals(listOf("h1", "w1", "h2"), vm.ids())
    }

    @Test fun `Done marks stay when they can't be read again`() = runTest(dispatcher) {
        workLink.doneIdsResult = setOf("w1")
        val vm = chats()
        advanceUntilIdle()
        assertTrue(vm.row("w1").done)
        workLink.doneIdsError = DashboardHttpException(503, "")
        vm.refresh()
        advanceUntilIdle()
        assertTrue(vm.row("w1").done)
        workLink.doneIdsError = null
        workLink.doneIdsResult = emptySet()
        vm.refresh()
        advanceUntilIdle()
        assertFalse("an empty answer clears them", vm.row("w1").done)
    }

    @Test fun `a refused delete returns even when the list can't be read again`() = runTest(dispatcher) {
        val vm = chats()
        advanceUntilIdle()
        workLink.deleteError = DashboardHttpException(500, "")
        workLink.sessionsError = DashboardHttpException(503, "")
        vm.delete(vm.row("w1"))
        runCurrent()
        advanceUntilIdle()
        assertEquals(listOf("h1", "w1", "h2"), vm.ids())
    }

    @Test fun `a read begun before a change doesn't undo it`() = runTest(dispatcher) {
        val vm = chats()
        advanceUntilIdle()
        val answer = CompletableDeferred<Unit>()
        var slow = true
        workAnswers(object : ConduitConnection by workLink {
            override suspend fun profileChats(profile: String, limit: Int): List<SessionSummary> {
                val before = workLink.profileChats(profile, limit)
                if (slow) { slow = false; answer.await() }
                return before
            }
        })
        runCurrent()
        vm.setPinned(vm.row("w1"), false)
        runCurrent()
        workLink.sessionsError = DashboardHttpException(503, "")   // the read after the change can't tell
        answer.complete(Unit)
        advanceUntilIdle()
        assertFalse(vm.row("w1").session.pinned)
    }

    @Test fun `a chat a bot turns out to be working in leaves the list`() = runTest(dispatcher) {
        val works = BotWorkStore()
        homeLink.profilesResult = listOf("default")
        homeLink.profileChatsResult = mapOf("default" to listOf(chat("h1", 40.0), chat("job", 50.0)))
        group.value = listOf(home)
        val vm = CombinedChatsViewModel(group, workOf = { works })
        advanceUntilIdle()
        assertEquals(listOf("job", "h1"), vm.ids())
        works.setSnapshot(BotWorkSnapshot(profile = "default", items = listOf(BotWorkItem(ref = "W1", status = "running", sessionId = "job"))))
        advanceUntilIdle()
        assertEquals(listOf("h1"), vm.ids())
    }

    @Test fun `Pulse's own chat isn't listed`() = runBlocking {
        Dispatchers.setMain(Dispatchers.Default.limitedParallelism(1))   // a real answer, on real time
        val asked = CountDownLatch(1)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                asked.await(5, TimeUnit.SECONDS)
                return MockResponse().setBody("""{"cards":[],"home_chat_id":"w1","profile":"default"}""")
            }
        }
        server.start()
        try {
            val pulse = PulseApi(DashboardHttp(server.url("/").toString().trimEnd('/'), AuthMode.Token("t"), OkHttpClient()))
            workAnswers(object : ConduitConnection by workLink { override fun pulseApi() = pulse })
            val vm = chats()
            suspend fun lists(vararg ids: String) = withTimeout(5_000) { vm.state.first { state -> state.chats.map { it.session.id } == ids.toList() } }
            lists("h1", "w1", "h2")
            asked.countDown()   // only now does Hermes say which chat is Pulse's
            lists("h1", "h2")
            Unit
        } finally {
            server.shutdown()
        }
    }

    @Test fun `a chat's double that arrives late shows under its dashboard's chip`() = runTest(dispatcher) {
        val vm = chats()
        advanceUntilIdle()
        val before = vm.state.value
        workLink.profileChatsResult = mapOf("default" to listOf(chat("w1", 30.0, pinned = true), chat("h1", 40.0)))
        vm.refresh()
        advanceUntilIdle()
        val after = vm.state.value
        assertEquals("All lists it once, as before", before.chats, after.chats)
        assertEquals(listOf("h1", "w1"), after.shown(SessionsFilter.All, LocalChatFilter.None, "", dashboardId = "work").map { it.session.id })
        assertNotEquals("the list drawn for the old state isn't kept", before, after)
    }

    @Test fun `a chat on two dashboards shows under each one's chip`() = runTest(dispatcher) {
        val vm = chats()
        workLink.profileChatsResult = homeLink.profileChatsResult
        advanceUntilIdle()
        fun shown(dashboard: String?) =
            vm.state.value.shown(SessionsFilter.All, LocalChatFilter.None, "", dashboard).map { "${it.mark.dashboardId} ${it.session.id}" }
        assertEquals(listOf("home h1", "home h2"), shown(null))
        assertEquals(listOf("work h1"), shown("work"))
    }

    @Test fun `Done, archive and delete clear what the phone shows of the chat, a refused one doesn't`() = runTest(dispatcher) {
        chats()
        val cleared = mutableListOf<String>()
        val deleted = mutableListOf<String>()
        val vm = CombinedChatsViewModel(
            group,
            onCleared = { member, chat, gone -> cleared += "${member.id} ${chat.session.id} $gone" },
            onDeleted = { deleted += "${it.mark.dashboardId} ${it.session.id}" },
        )
        advanceUntilIdle()
        vm.setDone(vm.row("h1"), true)
        vm.setDone(vm.row("h2"), false)
        vm.archive(vm.row("w1"))
        advanceUntilIdle()
        assertEquals(listOf("home h1 false", "work w1 true"), cleared)
        assertEquals("an archived chat's pin goes too", listOf(FakeConnection.PinCall("w1", false, "default")), workLink.pinCalls)

        homeLink.deleteError = DashboardHttpException(500, "")
        vm.delete(vm.row("h2"))
        advanceUntilIdle()
        assertEquals(2, cleared.size)
        assertEquals("an archived chat keeps its category", emptyList<String>(), deleted)

        homeLink.deleteError = null
        vm.delete(vm.row("h2"))
        advanceUntilIdle()
        assertEquals(listOf("home h2"), deleted)
    }

    // --- Bots Home ---

    private class Order(var names: List<String> = emptyList()) : BotOrderStore {
        override fun load() = names
        override fun save(names: List<String>) { this.names = names }
    }

    private fun bot(name: String) = BotProfile(name = name, canonicalSession = BotCanonicalSession("$name-chat", null, null, null))

    private fun bots(order: BotOrderStore = Order()): BotsViewModel {
        homeLink.botRosterResult = BotRosterSnapshot(listOf(bot("atlas"), bot("nova")))
        workLink.botRosterResult = BotRosterSnapshot(listOf(bot("atlas")))
        return BotsViewModel(homeLink, group = group, groupOrderStore = order, botsOf = { BotsViewModel(workLink) })
    }

    private fun BotsViewModel.shown() = state.value.let { state -> state.shown.map(state::orderKey) }

    @Test fun `the group's bots share one list, each with its dashboard's badge`() = runTest(dispatcher) {
        val vm = bots()
        advanceUntilIdle()
        assertEquals(listOf("home\u001Fatlas", "home\u001Fnova", "work\u001Fatlas"), vm.shown())
        val state = vm.state.value
        assertEquals(listOf("H", "H", "W"), state.shown.map { state.combined!!.mark(it)!!.letter })
        assertEquals("two bots of one name are two rows", 3, state.shown.map { it.key }.toSet().size)
    }

    @Test fun `a moved bot stays there after a restart and leaves each dashboard's own order alone`() = runTest(dispatcher) {
        val order = Order()
        val vm = bots(order)
        advanceUntilIdle()
        vm.moveBot("work\u001Fatlas", "home\u001Fatlas", vm.shown())
        val moved = listOf("work\u001Fatlas", "home\u001Fatlas", "home\u001Fnova")
        assertEquals(moved, vm.shown())
        assertTrue(vm.state.value.order.names.isEmpty())

        val again = bots(order)
        advanceUntilIdle()
        assertEquals(moved, again.shown())
    }

    @Test fun `a dashboard that can't list its bots leaves the others`() = runTest(dispatcher) {
        workLink.botRosterError = DashboardHttpException(503, "")
        val vm = bots()
        advanceUntilIdle()
        assertEquals(listOf("home\u001Fatlas", "home\u001Fnova"), vm.shown())
    }

    @Test fun `a bot's chat opens over its own dashboard`() = runTest(dispatcher) {
        val vm = bots()
        advanceUntilIdle()
        workLink.state.value = SocketState.Closed   // so the chat its roster names opens at once
        val far = vm.state.value.shown.last()
        var opened: Pair<String, String?>? = null
        vm.openChat(far) { id, profile -> opened = id to profile }
        advanceUntilIdle()
        assertEquals("atlas-chat" to "atlas", opened)
        assertTrue("nothing asked the dashboard on screen", homeLink.botChatFindCalls.isEmpty())
    }

    @Test fun `a bot whose dashboard went away is never mistaken for this one's`() = runTest(dispatcher) {
        val vm = bots()
        advanceUntilIdle()
        val far = vm.state.value.shown.last()
        group.value = listOf(home)
        advanceUntilIdle()
        assertNull(vm.on("work"))
        vm.setHidden(far, true)
        vm.openChat(far) { _, _ -> throw AssertionError("opened this dashboard's atlas") }
        advanceUntilIdle()
        assertTrue(homeLink.botChatFindCalls.isEmpty())
        assertEquals(listOf("atlas", "nova"), vm.shown())
    }

    @Test fun `each dashboard is asked for its own bots' work alone`() = runTest(dispatcher) {
        homeLink.botRosterResult = BotRosterSnapshot(listOf(bot("atlas"), bot("shy").copy(isHiddenByMeta = true)))
        workLink.botRosterResult = BotRosterSnapshot(listOf(bot("atlas"), bot("workonly")))
        val asked = mutableListOf<String>()
        val vm = BotsViewModel(
            homeLink, group = group, botsOf = { BotsViewModel(workLink) },
            workFeed = { asked += it; null }, servesBotWorkstreamsProvider = { true },
        )
        advanceUntilIdle()
        vm.refreshStatuses()
        advanceUntilIdle()
        assertEquals(listOf("atlas"), asked)
    }

    @Test fun `an Ask goes to the bot's own dashboard`() = runTest(dispatcher) {
        homeLink.botRosterResult = BotRosterSnapshot(emptyList())
        workLink.botRosterResult = BotRosterSnapshot(listOf(bot("atlas")))
        listOf(homeLink, workLink).forEach { it.botChatRows = listOf(BotChatLookupRow("atlas-chat", title = "Bot Chat")) }
        val sent = mutableListOf<String>()
        fun sender(name: String): (String, String) -> Unit = { stored, text -> sent += "$name $stored: $text" }
        val vm = BotsViewModel(
            homeLink, group = group, sendToChat = sender("home"),
            botsOf = {
                BotsViewModel(workLink, sendToChat = sender("work"), lastReply = { _, _ -> BotLastReply("Done.", 1.0) })
            },
        )
        advanceUntilIdle()
        val far = vm.state.value.shown.single()
        vm.on(far.dashboardId)!!.askDrafts["atlas"] = "Move dinner"
        vm.ask(far)
        assertTrue(vm.state.value.combined?.opening == null || vm.state.value.opensChat)
        advanceUntilIdle()
        assertEquals(AskedChat("atlas", "atlas-chat", "work"), vm.state.value.combined!!.asked)
        assertEquals(AskedChat("atlas", "atlas-chat", "work"), vm.takeAsked())
        assertEquals(listOf("work atlas-chat: Move dinner"), sent)
        assertTrue(homeLink.botChatFindCalls.isEmpty())

        vm.refreshLastReply(far)
        advanceUntilIdle()
        assertEquals("Done.", vm.state.value.lastReplyOf(far)?.text)
        assertNull("this dashboard's atlas said nothing", vm.state.value.lastReplyOf(bot("atlas")))
    }

    @Test fun `without a group the list is this dashboard's alone`() = runTest(dispatcher) {
        group.value = emptyList()
        val vm = bots()
        advanceUntilIdle()
        assertNull(vm.state.value.combined)
        assertEquals(listOf("atlas", "nova"), vm.shown())
    }

    // --- cards in another dashboard's chat ---

    @Test fun `a card acts for the profile of its own chat, never the one on screen's`() {
        val far = kept("work")
        assertEquals("research", farAuthorProfile(far, "research"))
        assertEquals("default", farAuthorProfile(far, " "))
    }

    @Test fun `a reply waits for its chat on its own dashboard`() {
        ChatReplyHandoff.put("home", "s1", "Yes")
        assertNull(ChatReplyHandoff.take("work", "s1"))
        assertEquals("Yes", ChatReplyHandoff.take("home", "s1"))
        assertNull("once", ChatReplyHandoff.take("home", "s1"))
    }

    // --- Artifacts ---

    private val hosts = mutableListOf<MockWebServer>()

    /** A dashboard's artifacts, dated by [before] and [answer]ed as JSON; null never answers. */
    private fun feed(id: String, link: FakeConnection = FakeConnection(), answer: (before: Int?) -> String?): ArtifactFeed {
        val host = MockWebServer().also { hosts += it }
        host.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                answer(request.requestUrl!!.queryParameter("before")?.toInt())?.let { MockResponse().setBody(it) }
                    ?: MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
        }
        host.start()
        link.state.value = SocketState.Open
        val client = OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).build()
        val api = ArtifactsApi(DashboardHttp(host.url("/").toString().trimEnd('/'), AuthMode.Token("t"), client))
        return ArtifactFeed(object : ConduitConnection by link { override fun artifactsApi() = api }, "default", DashboardMark(id, id, "X", 0))
    }

    private fun answer(id: Int, next: Int?) =
        """{"ok":true,"items":[{"kind":"file","source":"written","name":"f$id","path":"/f$id","exists":true,"session_id":"s","session_title":"t","message_id":$id,"timestamp":$id}],"next_before":$next}"""

    /** A dashboard that answers [answer] while [up], and refuses otherwise. */
    private fun flakyFeed(id: String, up: (before: Int?) -> Boolean, answer: (before: Int?) -> String): ArtifactFeed {
        val host = MockWebServer().also { hosts += it }
        host.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val before = request.requestUrl!!.queryParameter("before")?.toInt()
                return if (up(before)) MockResponse().setBody(answer(before)) else MockResponse().setResponseCode(500)
            }
        }
        host.start()
        val link = FakeConnection().apply { state.value = SocketState.Open }
        val client = OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).build()
        val api = ArtifactsApi(DashboardHttp(host.url("/").toString().trimEnd('/'), AuthMode.Token("t"), client))
        return ArtifactFeed(object : ConduitConnection by link { override fun artifactsApi() = api }, "default", DashboardMark(id, id, "X", 0))
    }

    private fun ArtifactsController.names() = items.map { it.name }

    private fun onHosts(test: suspend CoroutineScope.() -> Unit) = runBlocking {
        try { withTimeout(20_000) { test() } } finally { hosts.forEach { runCatching { it.shutdown() } } }
    }

    private suspend fun until(what: () -> Boolean) = withTimeout(5_000) { while (!what()) delay(10) }

    @Test fun `a dashboard that never answers holds back no other's pages`() = onHosts {
        val controller = ArtifactsController(
            listOf(feed("a") { before -> if (before == null) answer(9, 5) else answer(4, null) }, feed("b") { null }),
            sessionIds = emptyList(), chatScoped = false,
        )
        val reading = launch { controller.reload() }
        until { controller.names() == listOf("f9") }
        assertFalse(controller.loadingMore)
        controller.loadMore()
        assertEquals(listOf("f9", "f4"), controller.names())
        reading.cancel()
    }

    @Test fun `a list read again during a page goes on paging`() = onHosts {
        val page = CountDownLatch(1)
        val controller = ArtifactsController(
            listOf(feed("a") { before -> if (before == null) answer(9, 5) else { page.await(5, TimeUnit.SECONDS); answer(4, null) } }),
            sessionIds = emptyList(), chatScoped = false,
        )
        controller.reload()
        val more = launch { controller.loadMore() }
        until { controller.loadingMore }
        controller.reload()
        page.countDown()
        more.join()
        assertFalse(controller.loadingMore)
        assertEquals("the page of the older list is dropped", listOf("f9"), controller.names())
        controller.loadMore()
        assertEquals(listOf("f9", "f4"), controller.names())
    }

    @Test fun `a dashboard that goes away stops hiding the others' older files`() = onHosts {
        val gone = FakeConnection()
        val controller = ArtifactsController(
            listOf(feed("a", gone) { answer(70, 5) }, feed("b") { answer(60, null) }),
            sessionIds = emptyList(), chatScoped = false,
        )
        controller.reload()
        assertEquals("older than what a has read", listOf("f70"), controller.names())
        gone.state.value = SocketState.Closed
        controller.loadMore()
        assertEquals(listOf("f70", "f60"), controller.names())
        assertEquals(listOf("a"), controller.unread)
        assertTrue("it can be asked again", controller.loadMoreError != null)
        gone.state.value = SocketState.Open
        controller.retry()
        assertNull(controller.loadMoreError)
        assertTrue(controller.unread.isEmpty())
    }

    @Test fun `Try Again reads again a dashboard that failed its first read`() = onHosts {
        var aMore = false
        var bUp = false
        val controller = ArtifactsController(
            listOf(
                flakyFeed("a", { before -> before == null || aMore }) { before -> if (before == null) answer(90, 5) else answer(80, null) },
                flakyFeed("b", { bUp }) { answer(70, null) },
            ),
            sessionIds = emptyList(), chatScoped = false,
        )
        controller.reload()
        assertEquals("b failed its first read", listOf("b"), controller.unread)
        controller.loadMore()
        assertEquals("a's next page failed too", listOf("a", "b"), controller.unread.sorted())
        assertTrue(controller.loadMoreError != null)

        aMore = true
        bUp = true
        controller.retry()
        assertTrue("b is read again, not forgotten", controller.unread.isEmpty())
        assertEquals(listOf("f90", "f80", "f70"), controller.names())
    }

    private fun page(dashboard: String, nextBefore: Int?, vararg dates: Double) = ArtifactPage(
        dates.map { date ->
            ArtifactItem(
                kind = ArtifactKind.File, source = ArtifactSource.Written, name = "f", path = "/f$date", url = null, host = null,
                exists = true, size = null, sessionId = "s", sessionTitle = "", messageId = 1, date = date, dashboardId = dashboard,
            )
        },
        nextBefore,
    )

    @Test fun `artifacts of several dashboards read as one list down to where each has been read`() {
        val home = page("home", nextBefore = 5, 90.0, 70.0)
        val work = page("work", nextBefore = null, 80.0, 60.0)
        assertEquals(listOf(90.0, 80.0, 70.0), ArtifactParse.combine(listOf(home, work)).map { it.date })
        assertEquals(
            "with nothing left to read, all of it shows",
            listOf(90.0, 80.0, 70.0, 60.0),
            ArtifactParse.combine(listOf(home.copy(nextBefore = null), work)).map { it.date },
        )
        assertEquals("the same path on two dashboards is two files", 2, listOf(page("home", null, 1.0), page("work", null, 1.0))
            .flatMap { it.items }.map { it.id }.toSet().size)
    }
}
