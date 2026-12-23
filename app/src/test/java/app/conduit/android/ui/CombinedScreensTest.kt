package app.conduit.android.ui

import app.conduit.android.data.ArtifactItem
import app.conduit.android.data.ArtifactKind
import app.conduit.android.data.ArtifactPage
import app.conduit.android.data.ArtifactParse
import app.conduit.android.data.ArtifactSource
import app.conduit.android.data.BotWorkStore
import app.conduit.android.data.CombinedDashboard
import app.conduit.android.data.Connection
import app.conduit.android.data.DashboardMark
import app.conduit.android.data.DashboardRegistry
import app.conduit.android.data.InMemoryRegistryStorage
import app.conduit.android.data.KeptCredentialStore
import app.conduit.android.data.KeptDashboard
import app.conduit.android.data.SessionsFilter
import app.conduit.android.net.DashboardHttpException
import app.conduit.android.net.SocketState
import app.conduit.android.proto.BotCanonicalSession
import app.conduit.android.proto.BotProfile
import app.conduit.android.proto.BotRosterSnapshot
import app.conduit.android.proto.SessionSummary
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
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

    @Test fun `without a group the list is this dashboard's alone`() = runTest(dispatcher) {
        group.value = emptyList()
        val vm = bots()
        advanceUntilIdle()
        assertNull(vm.state.value.combined)
        assertEquals(listOf("atlas", "nova"), vm.shown())
    }

    // --- Artifacts ---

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
