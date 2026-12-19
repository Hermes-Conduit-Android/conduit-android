package app.conduit.android.data

import app.conduit.android.net.AuthMode
import app.conduit.android.net.DashboardHttp
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Pulse's feed, settings and learned answers, after iOS PulseFeed.swift and PulseSettings.swift. */
class PulseTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    private fun api() = PulseApi(
        DashboardHttp(server.url("/").toString().trimEnd('/'), AuthMode.Token("tok"), OkHttpClient()),
    )

    private val feedJson = """
        {
          "cards": [
            {
              "id": 7, "kind": "brief", "level": "screen", "brief": "2026-12-10",
              "title": "Morning brief", "news": "Two things are open.",
              "created_at": 1765334400, "seen_at": null,
              "look": {
                "shape": "brief", "line": "", "detail": "",
                "facts": {"summary": "Two things are open.", "today": ["Standup at 09:00"], "open": ["Call Ana"], "counts": {"held": 1}},
                "actions": []
              }
            },
            {
              "id": 8, "kind": "noticed", "level": "brief", "brief": "2026-12-10",
              "topic": "deadline", "item_id": 41, "news": "The report is due Friday.",
              "quote": "You'll have it Friday", "profile": "default", "chat_id": "s1", "chat_title": "Ana",
              "created_at": 1765334400, "seen_at": null,
              "look": {
                "shape": "due", "line": "Report due Friday", "detail": "",
                "facts": {"due": "2026-12-12T17:00", "noticed": "2026-12-10"},
                "actions": [{"does": "ask", "label": "Ask Hermes", "say": "Help me finish the report"}]
              }
            },
            {
              "id": 9, "kind": "followup", "level": "screen",
              "news": "You said you'd send the invoice.", "item_id": 12,
              "profile": "default", "chat_id": "s2", "chat_title": "Work",
              "created_at": 1765248000, "seen_at": 1765248000,
              "done_at": 1765300000, "done_by": "user"
            },
            {"id": "junk", "kind": "followup"}
          ],
          "unseen": 2,
          "levels": {"followup": "push", "report": "brief", "nonsense": "loud"},
          "home_chat_id": "pulse-home",
          "profile": "default",
          "quiet_now": "until",
          "quiet_ends_at": 1765500000,
          "night": ["22:00", "07:00"],
          "brief_time": "07:00"
        }
    """.trimIndent()

    @Test
    fun `a feed page parses its cards, levels and quiet spell`() {
        val page = PulseParse.feedPage(Json.parseToJsonElement(feedJson).jsonObject)!!
        // The junk card (a non-integer id) is dropped, the rest kept in order.
        assertEquals(listOf(7, 8, 9), page.cards.map { it.id })
        assertEquals(2, page.unseen)
        assertEquals(PulseLevel.PUSH, page.levels["followup"])
        assertEquals(PulseLevel.BRIEF, page.levels["report"])
        assertNull(page.levels["nonsense"])
        assertEquals("pulse-home", page.homeChatId)
        assertEquals(PulseQuietReason.UNTIL, page.quietNow)
        assertNotNull(page.quietEndsAt)
        assertEquals(22 * 60, page.night?.start)
        assertEquals(7 * 60, page.briefTime)

        val brief = page.cards[0]
        assertEquals("brief", brief.kind)
        assertEquals("Two things are open.", (brief.look?.body as? PulseLookBody.Brief)?.summary)
        assertEquals(1, (brief.look?.body as? PulseLookBody.Brief)?.held)

        val noticed = page.cards[1]
        assertTrue(noticed.isNoticed)
        assertEquals("Deadline", noticed.heading)
        assertTrue(noticed.isHeld)
        assertEquals("Ask Hermes", noticed.look?.ask?.label)
        assertEquals("Help me finish the report", noticed.look?.ask?.value)
        val due = noticed.look?.body as? PulseLookBody.Due
        assertNotNull(due)
        assertTrue(due?.hasTime == true)

        val done = page.cards[2]
        assertTrue(done.isCleared)
        assertEquals("Done", done.clearedTitle)
    }

    @Test
    fun `a feed answer without a cards list is no feed page`() {
        val page = PulseParse.feedPage(Json.parseToJsonElement("""{"unseen":1}""").jsonObject)
        assertNull(page)
    }

    @Test
    fun `the layout groups a brief with its cards and clears the done one`() {
        val page = PulseParse.feedPage(Json.parseToJsonElement(feedJson).jsonObject)!!
        val layout = PulseLayout.of(page.cards)
        assertEquals(1, layout.briefs.size)
        assertEquals(7, layout.briefs[0].id)
        assertEquals(listOf(8), layout.briefs[0].items.map { it.id })
        assertEquals(1, layout.briefs[0].left)
        assertFalse(layout.briefs[0].isHandled)
        assertTrue(layout.open.isEmpty())
        assertEquals(listOf(9), layout.cleared.map { it.id })
        assertEquals(1, layout.clearedCount)
        assertFalse(layout.isCaughtUp)
    }

    @Test
    fun `feed asks for proposals and looks on the plugin's route`() = runBlocking {
        server.enqueue(MockResponse().setBody(feedJson))
        val page = api().feed()
        val req = server.takeRequest()
        assertEquals("GET", req.method)
        assertEquals("/api/plugins/conduit_push/pulse/feed?proposals=1&looks=1", req.path)
        assertEquals(3, page.cards.size)
    }

    @Test
    fun `state parses the main options and update puts them`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "enabled": true, "running": true, "stale_build": false,
                  "home_chat": {"id": "pulse-home", "title": "Pulse", "pinned": true},
                  "home_title": "Reports",
                  "profile": "default",
                  "daily_report": true, "report_times": ["17:30", "junk"],
                  "brief_time": "07:00", "memory": true, "inbox_deadlines": true,
                  "look_first": false, "where": true, "where_ready": true, "spots": false,
                  "private_pushes": true, "followups": true,
                  "nudge": "eager", "memory_counts": {"promise": 3},
                  "quiet_days": [6, 0, 0, 9], "night": ["22:00", "07:00"]
                }
                """.trimIndent(),
            ),
        )
        val state = api().state()
        assertEquals("/api/plugins/conduit_push/pulse", server.takeRequest().path)
        assertTrue(state.enabled)
        assertTrue(state.running)
        assertFalse(state.hermesTooOld)
        assertEquals("pulse-home", state.homeChat?.id)
        assertTrue(state.homeChat?.pinned == true)
        assertEquals("Reports", state.homeTitle)
        assertEquals(listOf("17:30"), state.reportTimes)
        assertEquals("eager", state.nudge)
        assertEquals(true, state.inboxDeadlines)
        assertEquals(false, state.lookFirst)
        assertEquals(true, state.whereYouAre)
        assertTrue(state.whereReady)
        assertEquals(false, state.walkingPast)
        assertEquals(true, state.followups)
        assertEquals(mapOf("promise" to 3), state.memoryCounts)
        assertEquals(listOf(0, 6), state.quietDays)

        server.enqueue(MockResponse().setBody("""{"enabled":false,"running":false}"""))
        val changed = api().update(buildJsonObject { put("enabled", false) })
        val put = server.takeRequest()
        assertEquals("PUT", put.method)
        assertEquals("/api/plugins/conduit_push/pulse", put.path)
        assertEquals("""{"enabled":false}""", put.body.readUtf8())
        assertFalse(changed.enabled)
        // A plugin that names no home title: Set up Pulse titles the chat "Pulse".
        assertEquals("Pulse", changed.homeTitle)
        // An older plugin says none of where/spots: they stay unknown, not off.
        assertNull(changed.whereYouAre)
        assertFalse(changed.whereReady)
        assertNull(changed.walkingPast)
    }

    @Test
    fun `a rating posts its reason and reads the lessons back`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"learned":[{"id":3,"kind":"followup","what":"part","value":"evening"}],"rest_until":1765500000}""",
            ),
        )
        val rated = api().rate(8, up = false, reason = PulseDownReason.WRONG_TIME)
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/api/plugins/conduit_push/pulse/rate", req.path)
        assertEquals("""{"card":8,"rating":"down","reason":"wrong_time"}""", req.body.readUtf8())
        assertEquals(1, rated.lessons.size)
        assertEquals("evening", rated.lessons[0].value)
        assertNotNull(rated.restUntil)
    }

    @Test
    fun `learned and left out parse`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "lessons": [{"id":1,"kind":"deadline","what":"level","value":"push"}],
                  "levels": {"noticed": "screen"},
                  "preferences": [{"scope":"kind","value":"deadline","effect":1.2,"useful":3.0,"votes":4.0},
                                  {"scope":"bogus","effect":1.0}]
                }
                """.trimIndent(),
            ),
        )
        val learned = api().learned()
        assertEquals("/api/plugins/conduit_push/pulse/learned", server.takeRequest().path)
        assertEquals(1, learned.lessons.size)
        assertEquals(PulseLevel.SCREEN, learned.levels["noticed"])
        assertEquals(1, learned.preferences.size)
        assertEquals("“Deadlines” cards", learned.preferences[0].subject)

        server.enqueue(
            MockResponse().setBody(
                """{"left_out":[{"id":5,"kind":"date","text":"Ana's birthday","decision":"off","chat_title":"Ana","from":"report"}]}""",
            ),
        )
        val left = api().leftOut()
        assertEquals("/api/plugins/conduit_push/pulse/left_out", server.takeRequest().path)
        assertEquals(5, left[0].id)
        assertTrue(left[0].isKeptOut)
        assertEquals("You turned this kind off", left[0].reason)
    }

    @Test
    fun `proposal add, undo, and dismiss post to their routes and parse ids`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"proposal":{"id":42,"kind":"add_event","line":"Dentist Tue 10:00","state":"adding","change_id":"ch_add42"}}""",
            ),
        )
        val added = api().addProposal(42)
        val addReq = server.takeRequest()
        assertEquals("POST", addReq.method)
        assertEquals("/api/plugins/conduit_push/pulse/proposals/42/add", addReq.path)
        assertEquals(PulseProposal.State.ADDING, added.state)
        assertEquals("ch_add42", added.changeId)

        server.enqueue(
            MockResponse().setBody(
                """{"proposal":{"id":42,"kind":"add_event","line":"Dentist Tue 10:00","state":"removing","undo_id":"ch_undo42"}}""",
            ),
        )
        val undone = api().undoProposal(42)
        val undoReq = server.takeRequest()
        assertEquals("POST", undoReq.method)
        assertEquals("/api/plugins/conduit_push/pulse/proposals/42/undo", undoReq.path)
        assertEquals(PulseProposal.State.REMOVING, undone.state)
        assertEquals("ch_undo42", undone.undoId)

        server.enqueue(
            MockResponse().setBody(
                """{"proposal":{"id":42,"kind":"add_event","line":"Dentist Tue 10:00","state":"not_added"}}""",
            ),
        )
        val dismissed = api().dismissProposal(42)
        val dismissReq = server.takeRequest()
        assertEquals("POST", dismissReq.method)
        assertEquals("/api/plugins/conduit_push/pulse/proposals/42/dismiss", dismissReq.path)
        assertEquals(PulseProposal.State.NOT_ADDED, dismissed.state)
    }

    private val bothCaps = NotifierPluginCapabilities.reported(setOf("pulse_acted_chat", "pulse_do_it_elsewhere"))
    private val chat = PulseActedChat(profile = "bot", id = "s1")

    private fun actedKeys(chat: PulseActedChat?, newChat: Boolean, caps: NotifierPluginCapabilities = bothCaps) =
        PulseApi.actedBody(7, chat, newChat, caps).keys

    @Test
    fun actedBodyFollowsIosRulesAndCapabilities() {
        assertEquals(setOf("card"), actedKeys(null, false))
        assertEquals(setOf("card", "chat"), actedKeys(chat, false))
        assertEquals(setOf("card", "new_chat"), actedKeys(null, true))
        assertEquals(setOf("card", "chat"), actedKeys(chat, true))
        val body = PulseApi.actedBody(7, chat, false, bothCaps)
        assertEquals("""{"card":7,"chat":{"profile":"bot","id":"s1"}}""", body.toString())
        // Older servers (unknown, predates, or not reporting) get only the card.
        for (caps in listOf(NotifierPluginCapabilities(), NotifierPluginCapabilities.reported(emptySet()))) {
            assertEquals(setOf("card"), actedKeys(chat, false, caps))
            assertEquals(setOf("card"), actedKeys(null, true, caps))
        }
    }

    @Test
    fun actedPostsOnlyTheCardByDefault() = runBlocking {
        server.enqueue(MockResponse().setBody("{}"))
        api().acted(7)
        val req = server.takeRequest()
        assertEquals("/api/plugins/conduit_push/pulse/acted", req.path)
        assertEquals("""{"card":7}""", req.body.readUtf8())
    }
}
