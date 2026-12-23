package app.conduit.android.ui

import app.conduit.android.data.ChatCache
import app.conduit.android.net.SocketState
import app.conduit.android.proto.BotChatLookupRow
import app.conduit.android.proto.BotRosterParse
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Bots before the socket opens: the saved roster shows and a bot's chat opens at once. */
@OptIn(ExperimentalCoroutinesApi::class)
class BotsOfflineTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var root: File
    private val dashboard = "https://one.example"
    private val roster = BotRosterParse.roster(
        Json.parseToJsonElement("""{"profiles":[{"name":"atlas","canonical_session":{"id":"s1","resolved_id":"s2"}}]}"""),
    )!!

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        root = Files.createTempDirectory("bots-offline-test").toFile()
    }

    @After fun tearDown() {
        Dispatchers.resetMain()
        root.deleteRecursively()
    }

    @Test
    fun `a saved roster shows and opens its chat before the socket opens`() = runTest(dispatcher) {
        val cache = ChatCache(root).apply { saveBots(dashboard, roster) }
        val conn = FakeConnection().apply { state.value = SocketState.Connecting }
        val vm = BotsViewModel(conn, rosterCache = cache, rosterDashboard = { dashboard })
        advanceUntilIdle()

        assertEquals(listOf("atlas"), vm.state.value.roster.map { it.name })
        assertFalse(vm.state.value.loading)
        var opened: Pair<String, String?>? = null
        vm.openChat(vm.state.value.roster.single()) { id, profile -> opened = id to profile }
        assertEquals("s2" to "atlas", opened)
        assertTrue(conn.botChatFindCalls.isEmpty())
    }

    @Test
    fun `an ask found while no screen shows waits for the next one and is sent once`() = runTest(dispatcher) {
        val conn = FakeConnection().apply { botChatRows = listOf(BotChatLookupRow("s1", title = "Bot Chat")) }
        val sent = mutableListOf<String>()
        val vm = BotsViewModel(conn, sendToChat = { stored, text -> sent += "$stored: $text" })
        vm.askDrafts["atlas"] = "Move dinner"
        vm.ask(roster.bots.single())
        advanceUntilIdle()
        assertTrue(sent.isEmpty())
        assertEquals("Move dinner", vm.askDrafts["atlas"])

        assertEquals(AskedChat("atlas", "s1"), vm.takeAsked())
        assertEquals(null, vm.takeAsked())
        assertEquals(listOf("s1: Move dinner"), sent)
        assertEquals(null, vm.askDrafts["atlas"])
    }

    @Test
    fun `a live roster is saved for the next launch`() = runTest(dispatcher) {
        val cache = ChatCache(root)
        val conn = FakeConnection().apply { botRosterResult = roster }
        BotsViewModel(conn, rosterCache = cache, rosterDashboard = { dashboard })
        advanceUntilIdle()

        assertEquals(listOf("atlas"), cache.loadBots(dashboard)?.bots?.map { it.name })
    }
}
