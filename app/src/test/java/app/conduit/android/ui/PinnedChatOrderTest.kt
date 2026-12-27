package app.conduit.android.ui

import android.app.Application
import android.os.Looper
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.performClick
import app.conduit.android.data.ChatCache
import app.conduit.android.data.Credentials
import app.conduit.android.data.DashboardRegistry
import app.conduit.android.data.InMemoryCredentialStore
import app.conduit.android.data.InMemoryRegistryStorage
import app.conduit.android.data.PinnedChatOrders
import app.conduit.android.data.RegistryCredentialStore
import app.conduit.android.net.AuthMode
import app.conduit.android.net.DashboardHttpException
import app.conduit.android.net.SocketState
import app.conduit.android.proto.SessionSummary
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Reorder pinned chats: a move takes the chat it names, whatever else is pinned, and the order stays. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PinnedChatOrderTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val folder = TemporaryFolder()

    private val store = InMemoryCredentialStore()
    private val connection = FakeConnection()
    private val prefs = PinnedChatOrders.prefs(RuntimeEnvironment.getApplication())

    @Before
    fun signIn() = useProfile("default")

    private fun useProfile(profile: String) {
        store.save(Credentials("https://dash.example", AuthMode.Token("t"), profile))
        connection.saved = store.load()
    }

    private fun chat(id: String, archived: Boolean = false, root: String? = null, pinned: Boolean = true) =
        SessionSummary(
            id = id, title = id, preview = null, updatedAt = 1_000.0,
            profile = "default", archived = archived, pinned = pinned, source = "gui", lineageRootId = root,
        )

    /** Pinned on the host, but left out of the list, as Pulse's home chat and a workstream's chat are. */
    private fun hidden(id: String) = chat(id, archived = true)

    /** [compose] would wait two seconds for a screen, and most tests here draw none. */
    private fun settle() = shadowOf(Looper.getMainLooper()).idle()

    /** The app started anew: only what the phone keeps is left of the last run. */
    private fun open(vararg rows: SessionSummary, cache: ChatCache? = null): SessionsViewModel {
        connection.sessionsResult = rows.toList()
        return SessionsViewModel(connection, store, cache, pinOrders = PinnedChatOrders(prefs))
            .also { settle() }
    }

    /** The order c, a, b is set; [then] happens; a full listing afterwards still has it. */
    private fun assertOrderSurvives(then: () -> Unit) {
        open(chat("a"), chat("b"), chat("c")).movePinned("c", 0)
        then()
        connection.sessionsError = null
        connection.state.value = SocketState.Open
        assertEquals(listOf("c", "a", "b"), open(chat("a"), chat("b"), chat("c")).shown())
    }

    private fun savedList(vararg rows: SessionSummary) =
        ChatCache(folder.newFolder()).apply { saveList("https://dash.example", "default", rows.toList()) }

    private fun SessionsViewModel.listNow(vararg rows: SessionSummary) {
        connection.sessionsResult = rows.toList()
        refresh()
        settle()
    }

    private fun SessionsViewModel.shown() = state.value.pinnedAll.map { it.id }

    @Test
    fun `the arrows move the chat they sit beside when pinned chats the list leaves out are above it`() {
        val vm = open(hidden("x"), chat("a"), chat("b"), hidden("y"), chat("c"), chat("d"), chat("e"))
        compose.setContent {
            val state by vm.state.collectAsState()
            ReorderPinnedSheet(state.pinnedAll, vm::movePinned, {})
        }

        compose.onAllNodesWithContentDescription("Move up")[4].performClick()
        compose.waitForIdle()
        assertEquals(listOf("a", "b", "c", "e", "d"), vm.shown())

        compose.onAllNodesWithContentDescription("Move down")[0].performClick()
        compose.waitForIdle()
        assertEquals(listOf("b", "a", "c", "e", "d"), vm.shown())
    }

    @Test
    fun `a move lands where asked with hidden pins above, between and below, at both ends too`() {
        val vm = open(hidden("x"), chat("a"), hidden("y"), chat("b"), chat("c"), hidden("z"))

        vm.movePinned("c", 0)
        assertEquals(listOf("c", "a", "b"), vm.shown())
        vm.movePinned("c", 2)
        assertEquals(listOf("a", "b", "c"), vm.shown())
        vm.movePinned("b", 0)
        assertEquals(listOf("b", "a", "c"), vm.shown())
        vm.movePinned("b", -1)
        vm.movePinned("c", 3)
        assertEquals(listOf("b", "a", "c"), vm.shown())
        assertEquals(setOf("x", "y", "z", "a", "b", "c"), vm.state.value.pinnedIds.toSet())
    }

    @Test
    fun `the order is still there after a restart, with a chat pinned elsewhere on top`() {
        open(chat("a"), chat("b"), chat("c")).movePinned("c", 0)

        assertEquals(listOf("c", "a", "b"), open(chat("a"), chat("b"), chat("c")).shown())
        assertEquals(listOf("new", "c", "a", "b"), open(chat("a"), chat("b"), chat("new"), chat("c")).shown())
    }

    @Test
    fun `a chat compacted into a new id keeps its place and still moves`() {
        val vm = open(chat("a"), chat("b"), chat("c"))
        vm.movePinned("c", 0)

        vm.listNow(chat("a"), chat("b2", root = "b"), chat("c"))
        assertEquals(listOf("c", "a", "b2"), vm.shown())
        vm.movePinned("b2", 0)
        assertEquals(listOf("b2", "c", "a"), vm.shown())

        assertEquals(listOf("b3", "c", "a"), open(chat("a"), chat("b3", root = "b"), chat("c")).shown())
    }

    @Test
    fun `a pinned chat missing from a listing comes back to its place`() {
        open(chat("a"), chat("b"), chat("c")).movePinned("c", 0)
        open(chat("a"), chat("b")).movePinned("b", 0)

        assertEquals(listOf("c", "b", "a"), open(chat("a"), chat("b"), chat("c")).shown())
    }

    @Test
    fun `a chat unpinned elsewhere leaves the order, so pinning it there again puts it on top`() {
        open(chat("a"), chat("b"), chat("c")).movePinned("c", 0)

        val vm = open(chat("a"), chat("b", pinned = false), chat("c"))
        assertEquals(listOf("c", "a"), vm.shown())
        vm.movePinned("a", 0)
        assertEquals(listOf("a", "c"), vm.shown())

        assertEquals(listOf("b", "a", "c"), open(chat("a"), chat("b"), chat("c")).shown())
    }

    @Test
    fun `a saved pin unpinned elsewhere while the app runs leaves the order too`() {
        open(chat("a"), chat("b"), chat("c")).movePinned("c", 0)
        val vm = open(chat("a"), chat("b"), chat("c"), cache = savedList(chat("a"), chat("b"), chat("c")))

        vm.listNow(chat("a"), chat("b", pinned = false), chat("c"))
        assertEquals(listOf("c", "a"), vm.shown())
        vm.listNow(chat("a"), chat("b"), chat("c"))
        assertEquals(listOf("b", "c", "a"), vm.shown())
    }

    @Test
    fun `a chat unpinned and pinned again here goes on top`() {
        val vm = open(chat("a"), chat("b"), chat("c"))
        vm.movePinned("c", 0)
        connection.sessionsResult = listOf(chat("a"), chat("b", pinned = false), chat("c"))
        vm.togglePin(chat("b"))
        settle()
        assertEquals(listOf("c", "a"), vm.shown())
        connection.sessionsResult = listOf(chat("a"), chat("b"), chat("c"))
        vm.togglePin(chat("b"))
        settle()

        assertEquals(listOf("b", "c", "a"), open(chat("a"), chat("b"), chat("c")).shown())
    }

    @Test
    fun `a failed listing takes no place away`() = assertOrderSurvives {
        connection.sessionsError = DashboardHttpException(503, "")
        open(chat("a"), chat("b", pinned = false))
    }

    @Test
    fun `a list still loading takes no place away`() = assertOrderSurvives {
        connection.state.value = SocketState.Connecting
        open(chat("a"), chat("b", pinned = false))
    }

    @Test
    fun `the saved list takes no place away`() = assertOrderSurvives {
        connection.state.value = SocketState.Connecting
        val vm = open(cache = savedList(chat("a"), chat("b", pinned = false), chat("c")))
        assertEquals(listOf("c", "a"), vm.shown())
    }

    @Test
    fun `a listing that marks nothing pinned takes no place away`() = assertOrderSurvives {
        open(chat("a", pinned = false), chat("b", pinned = false), chat("c", pinned = false))
    }

    @Test
    fun `a saved pin that drops off the listing keeps its place`() = assertOrderSurvives {
        open(chat("a"), chat("b"), cache = savedList(chat("a"), chat("b"), chat("c")))
    }

    @Test
    fun `a refused unpin leaves the chat its place`() {
        val vm = open(chat("a"), chat("b"), chat("c"))
        vm.movePinned("c", 0)
        connection.pinError = DashboardHttpException(403, "")
        vm.togglePin(chat("a"))
        settle()
        connection.pinError = null

        assertEquals(listOf("c", "a", "b"), open(chat("a"), chat("b"), chat("c")).shown())
    }

    @Test
    fun `a late answer to an older unpin leaves a newer place alone`() {
        val vm = open(chat("a"), chat("b"), chat("c"))
        vm.movePinned("c", 0)
        val answer = CompletableDeferred<Unit>()
        connection.pinGate = answer
        vm.togglePin(chat("b"))
        settle()
        connection.pinGate = null
        vm.togglePin(chat("b"))
        settle()
        vm.movePinned("b", 1)

        answer.complete(Unit)
        settle()

        assertEquals(listOf("c", "b", "a"), open(chat("a"), chat("b"), chat("c")).shown())
    }

    @Test
    fun `an unpin answered after a dashboard switch leaves its own dashboard's order`() {
        var made = 0
        val registry = DashboardRegistry(InMemoryRegistryStorage()) { "id${++made}" }
        val signIns = RegistryCredentialStore(store, registry)
        registry.upsert(Credentials("https://other.example", AuthMode.Token("t"), "default"))
        signIns.save(Credentials("https://dash.example", AuthMode.Token("t"), "default"))
        connection.sessionsResult = listOf(chat("a"), chat("b"), chat("c"))
        val vm = SessionsViewModel(connection, signIns, pinOrders = PinnedChatOrders(prefs))
        settle()
        vm.movePinned("c", 0)
        val answer = CompletableDeferred<Unit>()
        connection.pinGate = answer
        vm.togglePin(chat("c"))
        settle()

        registry.setActive("id1")
        answer.complete(Unit)
        settle()

        assertEquals("a\nb", prefs.getString("id2|default", null))
    }

    @Test
    fun `a pin kept on the phone only holds its place through listings`() {
        val vm = open(chat("a"), chat("b", pinned = false))
        connection.pinError = DashboardHttpException(403, "")
        vm.togglePin(chat("b", pinned = false))
        settle()
        vm.movePinned("b", 1)

        vm.listNow(chat("a"), chat("b", pinned = false))
        assertEquals(listOf("a", "b"), vm.shown())
    }

    @Test
    fun `a move while a profile switch is pending changes nothing`() {
        val vm = open(chat("a"), chat("b"))
        vm.switchProfile("work")
        vm.movePinned("b", 0)

        assertEquals(listOf("a", "b"), vm.shown())
        assertEquals(emptyMap<String, Any?>(), prefs.all)
    }

    @Test
    fun `each profile keeps its own order`() {
        useProfile("work")
        open(chat("a"), chat("b")).movePinned("b", 0)
        useProfile("home")
        assertEquals(listOf("a", "b"), open(chat("a"), chat("b")).shown())

        useProfile("work")
        assertEquals(listOf("b", "a"), open(chat("a"), chat("b")).shown())
    }

    @Test
    fun `each dashboard keeps its own order until it is removed`() {
        val orders = PinnedChatOrders(prefs)
        val chats = listOf(chat("a"), chat("b"))
        fun order(dashboard: String) = orders.arrange(dashboard, "work", listOf("a", "b"), chats)
        orders.save("one", "work", chats.reversed())
        orders.save("two", "work", chats)

        assertEquals(listOf("b", "a"), order("one"))
        assertEquals(listOf("a", "b"), order("two"))

        orders.save("two", "work", chats.reversed())
        PinnedChatOrders.forgetDashboard(prefs, "one")
        assertEquals(listOf("a", "b"), order("one"))
        assertEquals(listOf("b", "a"), order("two"))
    }
}
