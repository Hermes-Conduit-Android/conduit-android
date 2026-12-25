package app.conduit.android.ui

import app.conduit.android.data.BotWorkApi
import app.conduit.android.data.BotWorkStore
import app.conduit.android.data.BotWorkTransport
import app.conduit.android.launch.ConduitSessionLink
import app.conduit.android.launch.PendingLink
import app.conduit.android.launch.SessionLinkBus
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SessionLinkRouteTest {

    private val id = "20261009_160855_d213a4"

    @After
    fun tearDown() {
        SessionLinkBus.consume()
        VoiceLaunch.clear()
    }

    private fun waiting() = SessionLinkBus.pending.value!!

    @Test
    fun routeIsTheStoredChatRoute() {
        assertEquals(ChatStoredRoute.build(id), sessionLinkRoute(ConduitSessionLink(id, null), onScreenStored = null))
        assertEquals(
            ChatStoredRoute.build(id, "bot"),
            sessionLinkRoute(ConduitSessionLink(id, "bot"), onScreenStored = "20261009_150000_bot000"),
        )
    }

    @Test
    fun noRouteWhenThatChatIsOnScreen() {
        assertNull(sessionLinkRoute(ConduitSessionLink(id, "bot"), onScreenStored = id))
    }

    @Test
    fun busSetAndConsume() {
        val link = ConduitSessionLink(id, "bot")
        SessionLinkBus.set(link)
        assertEquals(PendingLink(link), SessionLinkBus.pending.value)
        SessionLinkBus.consume()
        assertNull(SessionLinkBus.pending.value)
    }

    @Test
    fun openNavigatesAndConsumes() {
        SessionLinkBus.set(ConduitSessionLink(id, "bot"))
        val opened = mutableListOf<String>()
        openSessionLink(waiting(), onScreenStored = null) { opened += it }
        assertEquals(listOf(ChatStoredRoute.build(id, "bot")), opened)
        assertNull(SessionLinkBus.pending.value)
    }

    @Test
    fun aNewerLinkIsNeitherOpenedNorDroppedByTheOneBeforeIt() {
        SessionLinkBus.set(ConduitSessionLink(id, "bot"), dashboard = "work")
        val first = waiting()
        val newer = ConduitSessionLink("20261009_170000_abc123", "bot")
        SessionLinkBus.set(newer, dashboard = "home")
        val opened = mutableListOf<String>()
        openSessionLink(first, onScreenStored = null) { opened += it }
        assertEquals("the chat of the link whose dashboard was looked up", listOf(ChatStoredRoute.build(id, "bot")), opened)
        assertEquals(PendingLink(newer, "home"), SessionLinkBus.pending.value)
    }

    @Test
    fun openConsumesEvenWhenTheChatIsAlreadyOnScreen() {
        SessionLinkBus.set(ConduitSessionLink(id, "bot"))
        val opened = mutableListOf<String>()
        openSessionLink(waiting(), onScreenStored = id) { opened += it }
        assertEquals(emptyList<String>(), opened)
        assertNull(SessionLinkBus.pending.value)
    }

    @Test
    fun workstreamSessionLinkSkipsCatalogRefresh() = runBlocking {
        val transport = BotWorkTransport { _, _, _, _, _, _ ->
            Json.parseToJsonElement(
                """{"ok":true,"policy":"lookups","bot":"Furina","workstream_sessions":["$id"],"work":[]}""",
            ) as JsonObject
        }
        val store = BotWorkStore(api = { BotWorkApi(transport) })
        store.refresh("furina")

        SessionLinkBus.set(ConduitSessionLink(id, "furina", dashboard = "dash-1"))
        var refreshes = 0
        val opened = mutableListOf<String>()
        openSessionLink(
            waiting(),
            onScreenStored = null,
            botWorkStore = store,
            onCatalogRefresh = { refreshes += 1 },
        ) { opened += it }

        assertEquals(0, refreshes)
        assertEquals(listOf(ChatStoredRoute.build(id, "furina")), opened)
        assertNull(SessionLinkBus.pending.value)
    }

    @Test
    fun ordinarySessionLinkStillTriggersCatalogRefreshHook() = runBlocking {
        val store = BotWorkStore(api = { null })
        SessionLinkBus.set(ConduitSessionLink(id, "default"))
        var refreshes = 0
        val opened = mutableListOf<String>()
        openSessionLink(
            waiting(),
            onScreenStored = null,
            botWorkStore = store,
            onCatalogRefresh = { refreshes += 1 },
        ) { opened += it }

        assertEquals(1, refreshes)
        assertEquals(listOf(ChatStoredRoute.build(id, "default")), opened)
    }

    @Test
    fun openNotifiesWhenChatIsAlreadyOnScreen() {
        val link = ConduitSessionLink(id, "bot")
        SessionLinkBus.set(link)
        val opened = mutableListOf<String>()
        var alreadyOnScreen: ConduitSessionLink? = null
        openSessionLink(
            waiting(),
            onScreenStored = id,
            onAlreadyOnScreen = { alreadyOnScreen = it },
        ) { opened += it }
        assertEquals(emptyList<String>(), opened)
        assertEquals(link, alreadyOnScreen)
        assertNull(SessionLinkBus.pending.value)
    }

    @Test
    fun aChatOfTheSameIdOnAnotherDashboardIsNotTheOneOnScreen() {
        val route = ChatStoredRoute.PATTERN
        val far = "far/{dashboard}/$route"
        assertEquals(id, chatOnScreen(route, id, dashboard = null, farId = null))
        assertEquals(id, chatOnScreen(far, id, dashboard = "work", farId = "work"))
        assertNull(chatOnScreen(route, id, dashboard = null, farId = "work"))
        assertNull(chatOnScreen(far, id, dashboard = "work", farId = null))
        assertNull(chatOnScreen(far, id, dashboard = "work", farId = "third"))
        assertNull(chatOnScreen("sessions", id, dashboard = null, farId = null))
    }

    @Test
    fun aChatOfTheSameIdInAnotherProfileIsNotTheOneOnScreen() {
        val far = "far/{dashboard}/${ChatStoredRoute.PATTERN}"
        fun open(openProfile: String?, profile: String?) = chatOnScreen(far, id, "work", "work", openProfile, profile)
        assertNull(open("atlas", "mira"))
        assertEquals(id, open("atlas", "atlas"))
        assertEquals("a link without a profile", id, open("atlas", null))
        assertEquals("a chat opened without one", id, open(null, "mira"))
    }

    @Test
    fun alreadyOnScreenVoiceLaunchLeavesRequestPendingUntilDestinationSubscribes() = runBlocking {
        val link = ConduitSessionLink(id, "work", dashboard = "dash-1")
        VoiceLaunch.request(profile = "work", dashboardId = "dash-1", sessionId = id)

        // No receiver subscribed (e.g. target chat still loading): request must stay pending.
        dispatchAlreadyOnScreenVoiceLaunch(link, "dash-1")
        assertEquals(true, VoiceLaunch.matchesPending(profile = "work", dashboardId = "dash-1", sessionId = id))

        // Once subscribed, emit the session id without consuming it before broadcast.
        val emitted = mutableListOf<String>()
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            VoiceLaunch.sessionRequests.collect { emitted += it }
        }
        try {
            dispatchAlreadyOnScreenVoiceLaunch(link, "dash-1")
            yield()
            assertEquals(listOf(id), emitted)
            assertEquals(true, VoiceLaunch.matchesPending(profile = "work", dashboardId = "dash-1", sessionId = id))
            assertEquals(false, VoiceLaunch.take(profile = "work", dashboardId = "dash-1", sessionId = "other-chat"))
            assertEquals(true, VoiceLaunch.take(profile = "work", dashboardId = "dash-1", sessionId = id))
        } finally {
            job.cancel()
        }
    }
}
