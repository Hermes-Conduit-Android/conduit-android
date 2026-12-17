package app.conduit.android.ui

import android.app.Application
import app.conduit.android.data.BotWorkApi
import app.conduit.android.data.BotWorkStore
import app.conduit.android.data.BotWorkTransport
import app.conduit.android.proto.BotChatLookupRow
import app.conduit.android.proto.BotMode
import app.conduit.android.proto.BotProfile
import app.conduit.android.proto.BotRosterSnapshot
import app.conduit.android.push.NotificationActions
import app.conduit.android.push.PushTap
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Where a bot-workstream approval tap lands (#145): the Bot Chat that owns
 * the workstream when it can be confirmed, and nowhere (the caller falls
 * back to the workstream's own chat and its resume chain) otherwise.
 *
 * Robolectric for `roomTapRoute`: its group-room route encodes the id with
 * `android.net.Uri.encode`, which the plain JVM test runtime does not mock.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PushTapRoutingTest {

    private fun connWithBots(vararg names: String): FakeConnection {
        val conn = FakeConnection()
        conn.botRosterResult = BotRosterSnapshot(bots = names.map { BotProfile(name = it) })
        return conn
    }

    @Test
    fun `a workstream tap resolves the owning bot chat by its canonical row`() = runBlocking {
        val conn = connWithBots("mira")
        conn.botChatRows = listOf(
            BotChatLookupRow(id = "botchat-1", title = BotMode.CANONICAL_CHAT_TITLE),
        )

        assertEquals("botchat-1", resolveBotChatForWorkstream(conn, "mira"))
        assertEquals(listOf("mira"), conn.botChatFindCalls)
        assertTrue(conn.botChatCreateCalls.isEmpty())
    }

    @Test
    fun `a workstream tap with no such bot resolves no bot chat`() = runBlocking {
        val conn = connWithBots("other")

        assertNull(resolveBotChatForWorkstream(conn, "mira"))
        assertTrue(conn.botChatFindCalls.isEmpty())
        assertTrue(conn.botChatCreateCalls.isEmpty())
    }

    @Test
    fun `a workstream tap creates the bot chat only once its absence is confirmed`() = runBlocking {
        val conn = connWithBots("mira")
        conn.botChatRows = emptyList()
        conn.botChatCreateResult = "botchat-new"

        assertEquals("botchat-new", resolveBotChatForWorkstream(conn, "mira"))
        assertEquals(listOf("mira"), conn.botChatCreateCalls)
    }

    @Test
    fun `no profile resolves no bot chat`() = runBlocking {
        val conn = connWithBots("mira")

        assertNull(resolveBotChatForWorkstream(conn, null))
        assertNull(resolveBotChatForWorkstream(conn, "  "))
        assertTrue(conn.botChatFindCalls.isEmpty())
    }

    @Test
    fun `workstream push with sessionId opens workstream session directly without singleTop or card reveal`() = runBlocking {
        var botChatLookups = 0
        val tap = PushTap(
            sessionId = "ws-session-42",
            profile = "mira",
            type = "input.needed",
            workRef = "W4",
        )
        val decision = resolveWorkstreamPushDecision(tap) {
            botChatLookups += 1
            "botchat-1"
        }

        assertEquals(
            WorkstreamPushDecision.OpenWorkstreamSession(
                route = ChatStoredRoute.build("ws-session-42", "mira"),
                launchSingleTop = false,
                revealsCard = false,
                skipCatalogRefresh = true,
            ),
            decision,
        )
        assertEquals(0, botChatLookups)
    }

    @Test
    fun `workstream push without sessionId opens Bot Chat with Work panel`() = runBlocking {
        val tap = PushTap(
            sessionId = NotificationActions.SURFACE_SESSION_ID,
            profile = "mira",
            type = "input.needed",
            workRef = "W4",
        )
        val decision = resolveWorkstreamPushDecision(tap) { "botchat-1" }

        assertEquals(
            WorkstreamPushDecision.OpenBotChatWithWorkPanel(
                route = ChatStoredRoute.build("botchat-1", "mira"),
                profile = "mira",
            ),
            decision,
        )
    }

    @Test
    fun `workstream push without sessionId or resolvable Bot Chat falls back to home`() = runBlocking {
        val tap = PushTap(
            sessionId = NotificationActions.SURFACE_SESSION_ID,
            profile = "missing",
            workRef = "W4",
        )
        val decision = resolveWorkstreamPushDecision(tap) { null }

        assertEquals(WorkstreamPushDecision.OpenHomeSurface, decision)
    }

    @Test
    fun `push for known workstream session without workRef still routes as direct workstream open`() = runBlocking {
        val transport = BotWorkTransport { _, _, _, _, _, _ ->
            Json.parseToJsonElement(
                """{"ok":true,"policy":"lookups","bot":"Mira","workstream_sessions":["ws-known-9"],"work":[]}""",
            ) as JsonObject
        }
        val store = BotWorkStore(api = { BotWorkApi(transport) })
        store.refresh("mira")

        val tap = PushTap(sessionId = "ws-known-9", profile = "mira", type = "response.ready")
        val decision = resolveWorkstreamPushDecision(tap, botWorkStore = store) { null }

        val opened = decision as WorkstreamPushDecision.OpenWorkstreamSession
        assertEquals(ChatStoredRoute.build("ws-known-9", "mira"), opened.route)
        assertFalse(opened.launchSingleTop)
        assertFalse(opened.revealsCard)
        assertTrue(opened.skipCatalogRefresh)
    }

    @Test
    fun `ordinary non-workstream push returns null so normal push routing handles it`() = runBlocking {
        val tap = PushTap(sessionId = "ordinary-chat-1", profile = "default", type = "response.ready")
        assertNull(resolveWorkstreamPushDecision(tap) { "botchat-1" })
    }

    @Test
    fun `routingTap allows session-less workstream notification via surface sentinel`() {
        val routing = Json.parseToJsonElement(
            """{"type":"input.needed","profile":"mira","work":"W7"}""",
        ) as JsonObject
        val tap = NotificationActions.routingTap(routing)
        assertEquals(NotificationActions.SURFACE_SESSION_ID, tap?.sessionId)
        assertEquals("W7", tap?.workRef)
        assertEquals("mira", tap?.profile)
    }

    @Test
    fun `a room push keeps the room id beside its member chat`() {
        val routing = Json.parseToJsonElement(
            """{"type":"response.ready","room":{"id":"room-1"},"session_id":"s-1"}""",
        ) as JsonObject
        val tap = NotificationActions.routingTap(routing)!!
        assertEquals("room-1", tap.roomId)
        assertEquals("s-1", tap.sessionId)
        assertTrue(roomTapRoute(tap)!!.contains("room-1"))
    }

    @Test
    fun `a room named as a plain string still lands on the room`() {
        val routing = Json.parseToJsonElement(
            """{"type":"response.ready","room":"room-2","session_id":"s-2"}""",
        ) as JsonObject
        val tap = NotificationActions.routingTap(routing)!!
        assertEquals("room-2", tap.roomId)
    }

    @Test
    fun `a push with no room routes nowhere special`() {
        val routing = Json.parseToJsonElement(
            """{"type":"response.ready","session_id":"s-3"}""",
        ) as JsonObject
        val tap = NotificationActions.routingTap(routing)!!
        assertNull(tap.roomId)
        assertNull(roomTapRoute(tap))
    }

    @Test
    fun `a room invite keeps landing on the home surface`() {
        val routing = Json.parseToJsonElement(
            """{"type":"room.invite","room":{"id":"room-3"}}""",
        ) as JsonObject
        val tap = NotificationActions.routingTap(routing)!!
        assertEquals("room-3", tap.roomId)
        assertNull(roomTapRoute(tap))
    }
}
