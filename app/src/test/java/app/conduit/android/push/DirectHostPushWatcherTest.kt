package app.conduit.android.push

import app.conduit.android.data.FeedsApi
import app.conduit.android.net.DashboardHttpException
import app.conduit.android.proto.HermesCallSettings
import app.conduit.android.proto.HermesCallsStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class DirectHostPushWatcherTest {

    private fun json(raw: String): JsonObject = Json.parseToJsonElement(raw).jsonObject

    @Test
    fun `pollOnce parses waiting approvals, open questions, replies, and push-level pulse cards with deduplication`() = runBlocking {
        val waitingPayload = json(
            """
            {
              "waiting": [
                {
                  "id": "apr-1",
                  "kind": "approval",
                  "title": "Deploy script",
                  "summary": "Run ./deploy.sh prod",
                  "session_ids": ["sess-1"]
                },
                {
                  "id": "call-1",
                  "kind": "call",
                  "title": "Status check",
                  "call": {"kind": "done", "title": "Nightly build"},
                  "session_ids": ["sess-2"]
                },
                {
                  "id": "ignored-1",
                  "kind": "unknown_kind",
                  "title": "Skip me"
                }
              ],
              "questions": [
                {
                  "id": "q-open",
                  "status": "open",
                  "chat_title": "Release prep",
                  "text": "Which region first?",
                  "session_ids": ["sess-3"]
                },
                {
                  "id": "q-closed",
                  "status": "answered",
                  "chat_title": "Old chat",
                  "text": "Already handled"
                }
              ],
              "replies": [
                {
                  "id": "rep-1",
                  "session_id": "sess-4",
                  "session_title": "Architecture",
                  "body": "Here is the summary."
                }
              ]
            }
            """.trimIndent(),
        )
        val pulsePayload = json(
            """
            {
              "cards": [
                {
                  "id": 101,
                  "kind": "noticed",
                  "level": "push",
                  "title": "Build turned green",
                  "news": "CI passed on main.",
                  "chat_id": "pulse-chat-1"
                },
                {
                  "id": 102,
                  "kind": "noticed",
                  "level": "quiet",
                  "title": "Low priority",
                  "news": "Should not notify."
                },
                {
                  "id": 103,
                  "kind": "brief",
                  "level": "push",
                  "seen_at": "2026-12-10T08:00:00Z",
                  "title": "Already seen"
                },
                {
                  "id": 104,
                  "kind": "followup",
                  "level": "push",
                  "private": true,
                  "title": "Private reminder",
                  "why": "Secret personal info"
                }
              ]
            }
            """.trimIndent(),
        )

        val requests = mutableListOf<Pair<String, String>>()
        val dashboard = DashboardRequest { _, path, profile, _, _ ->
            requests += path to profile
            when (path) {
                DirectHostPushWatcher.WAITING_PATH -> waitingPayload
                DirectHostPushWatcher.PULSE_FEED_PATH -> pulsePayload
                else -> JsonObject(emptyMap())
            }
        }
        val announced = mutableListOf<DirectAlert>()
        val memory = DirectPollMemory(InMemoryPushStore())
        val watcher = DirectHostPushWatcher(
            dashboard = dashboard,
            activeProfile = { "work" },
            isSignedIn = { true },
            memory = memory,
            onAlert = { announced += it },
        )

        val firstCount = watcher.pollOnce()
        assertEquals(6, firstCount)
        assertEquals(6, announced.size)

        // Waiting, rings, profile sessions, workstreams, and feed reports are profile-scoped ("work" here);
        // pulse feed, room invites/approvals, and link asks are strictly root-scoped ("default").
        assertEquals(
            listOf(
                DirectHostPushWatcher.WAITING_PATH to "work",
                DirectHostPushWatcher.RINGS_PATH to "work",
                DirectHostPushWatcher.PULSE_FEED_PATH to "default",
                DirectHostPushWatcher.PROFILE_SESSIONS_PATH to "work",
                DirectHostPushWatcher.WORKSTREAMS_PATH to "work",
                DirectHostPushWatcher.ROOM_INVITES_PATH to "default",
                DirectHostPushWatcher.ROOM_APPROVALS_PATH to "default",
                DirectHostPushWatcher.LINK_ASKS_PATH to "default",
                DirectHostPushWatcher.FEED_REPORTS_PATH to "work",
            ),
            requests,
        )

        assertEquals("approval.needed", announced[0].type)
        assertEquals("sess-1", announced[0].sessionId)
        assertEquals("call.requested", announced[1].type)
        assertEquals("input.needed", announced[2].type)
        assertEquals("Which region first?", announced[2].body)
        assertEquals("response.ready", announced[3].type)
        assertEquals("pulse.noticed", announced[4].type)
        assertEquals("Build turned green", announced[4].title)
        assertEquals("pulse.followup", announced[5].type)
        assertTrue(announced[5].isPrivatePulse)

        // Second sweep produces zero duplicate notifications.
        val secondCount = watcher.pollOnce()
        assertEquals(0, secondCount)
        assertEquals(6, announced.size)
    }

    @Test
    fun `parseWaitingAlerts keeps a workstream wait's work ref, every session id, durable id and command`() {
        val alerts = DirectHostPushWatcher.parseWaitingAlerts(
            json(
                """
                {"waiting": [
                  {"id": "apr-work", "kind": "approval", "title": "Deploy", "summary": "Run it?",
                   "work": "W3", "session_ids": ["hook-1", " local-turn-1 ", "hook-1", ""],
                   "stored_session_id": "local-turn-1", "command": "deploy --prod",
                   "decision": {"kind": "approval", "session_key": "hook-1", "command": "deploy --prod"}}
                ]}
                """.trimIndent(),
            ),
            "mira",
        )
        assertEquals(1, alerts.size)
        val alert = alerts[0]
        assertEquals("approval.needed", alert.type)
        assertEquals("hook-1", alert.sessionId)
        assertEquals(listOf("hook-1", "local-turn-1"), alert.sessionIds)
        assertEquals("W3", alert.workRef)
        assertEquals("local-turn-1", alert.durableSessionId)
        assertEquals("deploy --prod", alert.command)
        assertEquals("hook-1", alert.decision?.get("session_key")?.jsonPrimitive?.content)
    }

    @Test
    fun `parseWaitingAlerts without work or session ids keeps the legacy fallback and nulls`() {
        val alerts = DirectHostPushWatcher.parseWaitingAlerts(
            json(
                """
                {"waiting": [
                  {"id": "apr-plain", "kind": "approval", "title": "Deploy", "summary": "Run it?",
                   "session_id": "sess-plain"}
                ]}
                """.trimIndent(),
            ),
            "default",
        )
        assertEquals(1, alerts.size)
        assertEquals("sess-plain", alerts[0].sessionId)
        assertEquals(emptyList<String>(), alerts[0].sessionIds)
        assertNull(alerts[0].workRef)
        assertNull(alerts[0].command)
        assertNull(alerts[0].durableSessionId)
    }

    @Test
    fun `404 endpoint backs off quietly while remaining endpoint keeps polling`() = runBlocking {
        var nowMs = 1_000L
        var waitingCalls = 0
        var pulseCalls = 0
        val dashboard = DashboardRequest { _, path, _, _, _ ->
            when (path) {
                DirectHostPushWatcher.WAITING_PATH -> {
                    waitingCalls += 1
                    throw DashboardHttpException(404, "Not found")
                }
                DirectHostPushWatcher.PULSE_FEED_PATH -> {
                    pulseCalls += 1
                    json("""{"cards":[]}""")
                }
                else -> JsonObject(emptyMap())
            }
        }
        val watcher = DirectHostPushWatcher(
            dashboard = dashboard,
            activeProfile = { "default" },
            isSignedIn = { true },
            memory = DirectPollMemory(),
            onAlert = {},
            unsupportedBackoffMs = 60_000L,
            clock = { nowMs },
        )

        assertEquals(0, watcher.pollOnce())
        assertEquals(1, waitingCalls)
        assertEquals(1, pulseCalls)

        // Within backoff window: waiting endpoint is skipped without spamming.
        nowMs += 10_000L
        assertEquals(0, watcher.pollOnce())
        assertEquals(1, waitingCalls)
        assertEquals(2, pulseCalls)

        // After backoff expires: waiting endpoint is retried once.
        nowMs += 60_000L
        assertEquals(0, watcher.pollOnce())
        assertEquals(2, waitingCalls)
        assertEquals(3, pulseCalls)
    }

    @Test
    fun `transient network failures apply exponential backoff and reset on recovery`() = runBlocking {
        var shouldFail = true
        val dashboard = DashboardRequest { _, _, _, _, _ ->
            if (shouldFail) throw IOException("offline")
            JsonObject(emptyMap())
        }
        val watcher = DirectHostPushWatcher(
            dashboard = dashboard,
            activeProfile = { "default" },
            isSignedIn = { true },
            memory = DirectPollMemory(),
            onAlert = {},
            pollIntervalMs = { 10_000L },
            maxBackoffMs = 80_000L,
        )

        assertEquals(10_000L, watcher.nextDelayMs())
        watcher.pollOnce()
        assertEquals(20_000L, watcher.nextDelayMs())
        watcher.pollOnce()
        assertEquals(40_000L, watcher.nextDelayMs())
        watcher.pollOnce()
        assertEquals(80_000L, watcher.nextDelayMs())
        watcher.pollOnce()
        assertEquals(80_000L, watcher.nextDelayMs())

        shouldFail = false
        watcher.pollOnce()
        assertEquals(10_000L, watcher.nextDelayMs())
    }

    @Test
    fun `formatDirectAlert honors Generic, ChatNames, and Previews lock-screen privacy`() {
        val alert = DirectAlert(
            id = "wait:work:1",
            type = "approval.needed",
            profile = "work",
            sessionId = "s-1",
            sessionTitle = "Deploy DB",
            title = "Deploy DB",
            body = "rm -rf /tmp/old",
        )

        val generic = PushNotifier.formatDirectAlert(alert, NotificationDetail.Generic)
        assertEquals("Approval needed", generic.title)
        assertNull(generic.subtitle)
        assertFalse(generic.body.orEmpty().contains("rm -rf"))
        assertFalse(generic.title.orEmpty().contains("Deploy DB"))

        val chatNames = PushNotifier.formatDirectAlert(alert, NotificationDetail.ChatNames)
        assertTrue(chatNames.title.orEmpty().contains("Deploy DB"))
        assertEquals("Work", chatNames.subtitle)
        assertFalse(chatNames.body.orEmpty().contains("rm -rf"))

        val previews = PushNotifier.formatDirectAlert(alert, NotificationDetail.Previews)
        assertTrue(previews.title.orEmpty().contains("Deploy DB"))
        assertEquals("rm -rf /tmp/old", previews.body)

        // Private Pulse card never leaks title or body even in Previews mode (including generic pulse.card).
        val privatePulse = DirectAlert(
            id = "pulse:5",
            type = "pulse.card",
            profile = "default",
            sessionId = null,
            title = "Secret birthday gift",
            body = "Sensitive lab result",
            isPrivatePulse = true,
        )
        val formattedPulse = PushNotifier.formatDirectAlert(privatePulse, NotificationDetail.Previews)
        assertEquals("Pulse", formattedPulse.title)
        assertFalse(formattedPulse.title.orEmpty().contains("Secret"))
        assertEquals("Pulse has something for you.", formattedPulse.body)
        assertFalse(formattedPulse.body.orEmpty().contains("Sensitive"))
    }

    // --- Rings feed (Direct bot-profile calls) ---

    private fun ringRow(
        id: String,
        kind: String?,
        at: Double,
        changed: Double = at,
        state: String = "ringing",
        title: String = "Nightly build",
        reason: String = "Build finished",
        sessions: List<String> = listOf("sess-9"),
        name: String = "Cortana",
        heading: String = "Cortana wants to talk",
        body: String = "Build finished.",
    ): String {
        val kindJson = kind?.let { "\"kind\":\"$it\"," } ?: ""
        val sessionsJson = sessions.joinToString(",") { "\"$it\"" }
        return """{"id":"$id",$kindJson"title":"$title","reason":"$reason","session_ids":[$sessionsJson],""" +
            """"name":"$name","heading":"$heading","body":"$body","at":$at,"changed":$changed,"state":"$state"}"""
    }

    /** A fake host rings feed: rows with `changed > after`, like `store.rings`. */
    private class RingFeedFake(var rows: List<String>, var now: Double) {
        val afters = mutableListOf<Double?>()
        fun answer(query: List<Pair<String, String>>): JsonObject {
            val after = query.firstOrNull { it.first == "after" }?.second?.toDoubleOrNull()
            afters += after
            val kept = rows.filter { row ->
                if (after == null) return@filter true
                val marker = "\"changed\":"
                val at = row.indexOf(marker)
                val changed = if (at < 0) 0.0 else row.drop(at + marker.length)
                    .takeWhile { it.isDigit() || it == '.' || it == 'e' || it == 'E' || it == '+' || it == '-' }
                    .toDoubleOrNull() ?: 0.0
                changed > after
            }
            return Json.parseToJsonElement("""{"rings":[${kept.joinToString(",")}],"now":$now,"paired":false}""").jsonObject
        }
    }

    @Test
    fun `parseRingRows keeps valid ringing and settled rows and drops junk`() {
        val page = DirectHostPushWatcher.parseRingRows(
            json(
                """
                {"now": 1800000100.0, "paired": false, "rings": [
                  ${ringRow("b2c3d4e5f6a7b8c9d0e1f2a3", "approval", 1800000005.0)},
                  ${ringRow("a1b2c3d4e5f6a7b8c9d0e1f2", "done", 1800000000.0)},
                  ${ringRow("c3d4e5f6a7b8c9d0e1f2a3b4", null, 1800000002.0, state = "answered")},
                  {"kind":"done","at":1800000001.0,"state":"ringing"},
                  {"id":"x","kind":"done","at":1800000001.0,"state":"ringing"},
                  ${ringRow("d4e5f6a7b8c9d0e1f2a3b4c5", "bogus-kind", 1800000003.0)},
                  ${ringRow("e5f6a7b8c9d0e1f2a3b4c5d6", "done", 1800000004.0, state = "maybe")},
                  {"id":"f6a7b8c9d0e1f2a3b4c5d6e7","kind":"done","state":"ringing"},
                  42,
                  "junk"
                ]}
                """.trimIndent(),
            ),
        )

        assertEquals(1800000100.0, page.nowSeconds)
        // Oldest change first, whatever the host's order was.
        assertEquals(
            listOf("a1b2c3d4e5f6a7b8c9d0e1f2", "c3d4e5f6a7b8c9d0e1f2a3b4", "b2c3d4e5f6a7b8c9d0e1f2a3"),
            page.rows.map { it.id },
        )
        val settled = page.rows[1]
        assertEquals("answered", settled.state)
        assertNull(settled.kindWire)

        // The still-ringing row becomes the relay path's call object.
        val alert = DirectHostPushWatcher.ringAlert(page.rows[0], "conduit-chan")
        assertEquals("call.requested", alert.type)
        assertEquals("conduit-chan", alert.profile)
        assertEquals("sess-9", alert.sessionId)
        assertEquals("Cortana", alert.profileName)
        assertEquals(1800000000.0, alert.sentAtSeconds)
        val call = alert.call ?: error("no call object")
        assertEquals("a1b2c3d4e5f6a7b8c9d0e1f2", call["id"]!!.jsonPrimitive.content)
        assertEquals("done", call["kind"]!!.jsonPrimitive.content)
        assertEquals("Nightly build", call["title"]!!.jsonPrimitive.content)
    }

    @Test
    fun `pollOnce rings bot-profile calls from the feed once and advances the cursor past handled rows`() = runBlocking {
        val feed = RingFeedFake(
            rows = listOf(
                ringRow("a1b2c3d4e5f6a7b8c9d0e1f2", "done", 1800000000.0),
                ringRow("b2c3d4e5f6a7b8c9d0e1f2a3", "approval", 1800000005.0, title = "", reason = "Approve deploy?"),
            ),
            now = 1800000100.0,
        )
        val dashboard = DashboardRequest { _, path, profile, query, _ ->
            when (path) {
                DirectHostPushWatcher.RINGS_PATH -> {
                    assertEquals("conduit-chan", profile)
                    feed.answer(query)
                }
                else -> json("""{"waiting":[],"questions":[],"replies":[],"cards":[]}""")
            }
        }
        val announced = mutableListOf<DirectAlert>()
        val watcher = DirectHostPushWatcher(
            dashboard = dashboard,
            activeProfile = { "conduit-chan" },
            isSignedIn = { true },
            memory = DirectPollMemory(InMemoryPushStore()),
            onAlert = { announced += it },
            callsStatus = { HermesCallsStatus(paired = false, settings = HermesCallSettings(enabled = true)) },
        )

        // First sweep has no cursor; both ringing rows dispatch as calls.
        assertEquals(2, watcher.pollOnce())
        assertEquals(listOf(null), feed.afters)
        assertEquals(listOf("call.requested", "call.requested"), announced.map { it.type })
        assertEquals(1800000000.0, announced[0].sentAtSeconds)
        assertEquals("conduit-chan", announced[1].profile)

        // Second sweep passes the newest handled row's changed time and the
        // host answers nothing new: no re-ring.
        assertEquals(0, watcher.pollOnce())
        assertEquals(1800000005.0, feed.afters[1])

        // The first call settles elsewhere: offered again as settled, claimed
        // under the shared call-id key, never dispatched, cursor moves past it.
        feed.rows = listOf(
            ringRow("a1b2c3d4e5f6a7b8c9d0e1f2", "done", 1800000000.0, changed = 1800000030.0, state = "answered"),
        )
        assertEquals(0, watcher.pollOnce())
        assertEquals(2, announced.size)
        assertEquals(0, watcher.pollOnce())
        assertEquals(1800000030.0, feed.afters.last())
    }

    @Test
    fun `pollOnce polls rings for every roster profile, not only the active one`() = runBlocking {
        val feed = RingFeedFake(
            rows = listOf(ringRow("a1b2c3d4e5f6a7b8c9d0e1f2", "done", 1800000000.0)),
            now = 1800000100.0,
        )
        val queried = mutableListOf<String>()
        val dashboard = DashboardRequest { _, path, profile, query, _ ->
            when (path) {
                DirectHostPushWatcher.RINGS_PATH -> {
                    queried += profile
                    if (profile == "conduit-chan") feed.answer(query)
                    else json("""{"rings":[],"now":1800000100.0,"paired":false}""")
                }
                else -> json("""{"waiting":[],"questions":[],"replies":[],"cards":[]}""")
            }
        }
        val announced = mutableListOf<DirectAlert>()
        val watcher = DirectHostPushWatcher(
            dashboard = dashboard,
            activeProfile = { "default" },
            isSignedIn = { true },
            memory = DirectPollMemory(InMemoryPushStore()),
            onAlert = { announced += it },
            callsStatus = { HermesCallsStatus(paired = false, settings = HermesCallSettings(enabled = true)) },
            ringProfiles = { listOf("default", "conduit-chan") },
        )

        // The active bot is default, but conduit-chan's ring is polled and
        // rings: its feed is the only way a bot profile's call is heard.
        assertEquals(1, watcher.pollOnce())
        assertEquals(listOf("default", "conduit-chan"), queried)
        assertEquals(1, announced.size)
        assertEquals("conduit-chan", announced[0].profile)

        // Each profile's cursor is its own: the next sweep re-polls both
        // and neither rings again.
        assertEquals(0, watcher.pollOnce())
        assertEquals(listOf("default", "conduit-chan", "default", "conduit-chan"), queried)
    }

    @Test
    fun `pollRingsOnce fetches another profile's ring at once and only once`() = runBlocking {
        val feed = RingFeedFake(
            rows = listOf(ringRow("a1b2c3d4e5f6a7b8c9d0e1f2", "done", 1800000000.0)),
            now = 1800000100.0,
        )
        val dashboard = DashboardRequest { _, path, _, query, _ ->
            if (path == DirectHostPushWatcher.RINGS_PATH) feed.answer(query)
            else json("""{"waiting":[],"cards":[]}""")
        }
        val announced = mutableListOf<DirectAlert>()
        val watcher = DirectHostPushWatcher(
            dashboard = dashboard,
            activeProfile = { "default" },
            isSignedIn = { true },
            memory = DirectPollMemory(InMemoryPushStore()),
            onAlert = { announced += it },
            dashboardIdProvider = { "origin" },
        )

        // No calls-settings gate and no active-profile limit: the test
        // call's own fetch, by name, dispatching the recorded ring.
        assertEquals(1, watcher.pollRingsOnce("conduit-chan"))
        assertEquals("origin", announced.single().dashboardId)
        assertEquals(1, announced.size)
        assertEquals("conduit-chan", announced[0].profile)

        assertEquals(0, watcher.pollRingsOnce("conduit-chan"))
        assertEquals(listOf(null, 1800000000.0), feed.afters)
        assertEquals(1, announced.size)
    }

    @Test
    fun `pollOnce does not poll rings while calls are disabled for the profile`() = runBlocking {
        var enabled = false
        var ringsCalls = 0
        var waitingCalls = 0
        val dashboard = DashboardRequest { _, path, _, query, _ ->
            when (path) {
                DirectHostPushWatcher.RINGS_PATH -> {
                    ringsCalls += 1
                    RingFeedFake(listOf(ringRow("a1b2c3d4e5f6a7b8c9d0e1f2", "done", 1800000000.0)), 1800000100.0).answer(query)
                }
                DirectHostPushWatcher.WAITING_PATH -> {
                    waitingCalls += 1
                    json("""{"waiting":[]}""")
                }
                else -> json("""{"cards":[]}""")
            }
        }
        val watcher = DirectHostPushWatcher(
            dashboard = dashboard,
            activeProfile = { "conduit-chan" },
            isSignedIn = { true },
            memory = DirectPollMemory(),
            onAlert = {},
            callsStatus = { HermesCallsStatus(paired = false, settings = HermesCallSettings(enabled = enabled)) },
        )

        // Calls off (and host-unpaired, the bot shape): rings never polled,
        // the rest of the sweep still runs.
        assertEquals(0, watcher.pollOnce())
        assertEquals(0, ringsCalls)
        assertEquals(1, waitingCalls)

        // Calls on for the same host-unpaired profile: rings poll and ring.
        enabled = true
        val announced = mutableListOf<DirectAlert>()
        val watcher2 = DirectHostPushWatcher(
            dashboard = dashboard,
            activeProfile = { "conduit-chan" },
            isSignedIn = { true },
            memory = DirectPollMemory(),
            onAlert = { announced += it },
            callsStatus = { HermesCallsStatus(paired = false, settings = HermesCallSettings(enabled = true)) },
        )
        assertEquals(1, watcher2.pollOnce())
        assertEquals(1, ringsCalls)
        assertEquals(1, announced.size)
    }

    @Test
    fun `rings 404 backs off quietly while the rest of the sweep keeps polling`() = runBlocking {
        var nowMs = 1_000L
        var ringsCalls = 0
        val dashboard = DashboardRequest { _, path, _, _, _ ->
            when (path) {
                DirectHostPushWatcher.RINGS_PATH -> {
                    ringsCalls += 1
                    throw DashboardHttpException(404, "Not found")
                }
                else -> json("""{"waiting":[],"cards":[]}""")
            }
        }
        val watcher = DirectHostPushWatcher(
            dashboard = dashboard,
            activeProfile = { "default" },
            isSignedIn = { true },
            memory = DirectPollMemory(),
            onAlert = {},
            unsupportedBackoffMs = 60_000L,
            clock = { nowMs },
        )

        assertEquals(0, watcher.pollOnce())
        assertEquals(1, ringsCalls)

        nowMs += 10_000L
        assertEquals(0, watcher.pollOnce())
        assertEquals(1, ringsCalls)

        nowMs += 60_000L
        assertEquals(0, watcher.pollOnce())
        assertEquals(2, ringsCalls)
    }

    @Test
    fun `a failed ring dispatch leaves the cursor short of that row for the next sweep`() = runBlocking {
        val feed = RingFeedFake(
            rows = listOf(
                ringRow("a1b2c3d4e5f6a7b8c9d0e1f2", "done", 1800000000.0),
                ringRow("b2c3d4e5f6a7b8c9d0e1f2a3", "done", 1800000005.0),
            ),
            now = 1800000100.0,
        )
        var failSecond = true
        val announced = mutableListOf<DirectAlert>()
        val dashboard = DashboardRequest { _, path, _, query, _ ->
            if (path == DirectHostPushWatcher.RINGS_PATH) feed.answer(query) else json("""{"waiting":[],"cards":[]}""")
        }
        val watcher = DirectHostPushWatcher(
            dashboard = dashboard,
            activeProfile = { "conduit-chan" },
            isSignedIn = { true },
            memory = DirectPollMemory(),
            onAlert = { alert ->
                // Full row-2 id as suffix: row 1's id contains "b2c3d4e5" as a
                // substring, so a substring check would fail row 1 instead.
                if (failSecond && alert.id.endsWith("b2c3d4e5f6a7b8c9d0e1f2a3")) throw IOException("handler down")
                announced += alert
            },
        )

        // First sweep rings row 1, fails on row 2: cursor stops at row 1.
        assertEquals(1, watcher.pollOnce())
        assertEquals(1, announced.size)

        // Next sweep re-offers row 2 (after=row1.changed) and rings it once.
        failSecond = false
        assertEquals(1, watcher.pollOnce())
        assertEquals(1800000000.0, feed.afters[1])
        assertEquals(2, announced.size)
        assertTrue(announced[1].id.endsWith("b2c3d4e5f6a7b8c9d0e1f2a3"))
    }

    @Test
    fun `waiting workstream rows notify as input needed and re-notify when at advances`() = runBlocking {
        var workAt = 1800000100.5
        val dashboard = DashboardRequest { _, path, _, _, _ ->
            when (path) {
                DirectHostPushWatcher.WAITING_PATH -> json(
                    """
                    {
                      "waiting": [
                        {
                          "id": "work-W3",
                          "kind": "workstream",
                          "reason": "screen",
                          "work": "W3",
                          "session_ids": ["sess-w3"],
                          "title": "Finish release build",
                          "summary": "Click Allow on the macOS prompt",
                          "at": $workAt
                        }
                      ]
                    }
                    """.trimIndent(),
                )
                else -> json("""{"rings":[],"sessions":[],"cards":[]}""")
            }
        }
        val announced = mutableListOf<DirectAlert>()
        val watcher = DirectHostPushWatcher(
            dashboard = dashboard,
            activeProfile = { "default" },
            isSignedIn = { true },
            memory = DirectPollMemory(),
            onAlert = { announced += it },
        )

        assertEquals(1, watcher.pollOnce())
        assertEquals("input.needed", announced[0].type)
        assertEquals("sess-w3", announced[0].sessionId)
        assertEquals("Finish release build", announced[0].sessionTitle)
        assertEquals("Click Allow on the macOS prompt", announced[0].body)

        // Same wait timestamp: deduplicated.
        assertEquals(0, watcher.pollOnce())

        // Later wait on the same workstream ref with a newer `at`: notifies again.
        workAt = 1800000900.0
        assertEquals(1, watcher.pollOnce())
        assertEquals(2, announced.size)
        assertEquals("direct-wait-default-work-W3", announced[1].collapseId)
    }

    @Test
    fun `pollReplies seeds silently, skips user turns, notifies on assistant replies, and survives restart`() = runBlocking {
        val store = InMemoryPushStore()
        val memory = DirectPollMemory(store)
        var sessionsPayload = json(
            """
            {
              "sessions": [
                {
                  "id": "old-chat",
                  "title": "Existing chat",
                  "profile": "default",
                  "message_count": 4,
                  "archived": false,
                  "hidden": 0,
                  "last_active": 1765279900.0
                },
                {
                  "id": "other-profile-chat",
                  "title": "Other profile",
                  "profile": "work",
                  "message_count": 2,
                  "last_active": 1765279999.0
                }
              ]
            }
            """.trimIndent(),
        )
        var previewsPayload = json("""{"sessions":{}}""")
        var quietPayload = json("""{"turn":{"session_id":"old-chat","quiet":false,"age_s":4.0,"place":"Conduit"}}""")
        val seenSessionQueries = mutableListOf<List<Pair<String, String>>>()

        val dashboard = DashboardRequest { _, path, _, query, _ ->
            when (path) {
                DirectHostPushWatcher.PROFILE_SESSIONS_PATH -> {
                    seenSessionQueries += query
                    sessionsPayload
                }
                DirectHostPushWatcher.LATEST_PREVIEW_PATH -> previewsPayload
                DirectHostPushWatcher.QUIET_TURNS_PATH -> quietPayload
                DirectHostPushWatcher.MUTED_CHATS_PATH -> json("""{"chats":[]}""")
                else -> json("""{"waiting":[],"rings":[],"cards":[]}""")
            }
        }

        val announced = mutableListOf<DirectAlert>()
        fun newWatcher() = DirectHostPushWatcher(
            dashboard = dashboard,
            activeProfile = { "default" },
            isSignedIn = { true },
            memory = memory,
            onAlert = { announced += it },
            readReplyCursor = { store.directReplyCursors[it] },
            writeReplyCursor = { k, v -> store.directReplyCursors = store.directReplyCursors + (k to v) },
        )

        val watcher1 = newWatcher()

        // First sweep seeds watermark at 1765279900.0 (ignoring the "work" row) with zero notifications.
        assertEquals(0, watcher1.pollOnce())
        assertEquals(1765279900.0, store.directReplyCursors["default"]!!, 0.0001)
        assertTrue(seenSessionQueries.first().contains("profile" to "default"))

        // User sends a slow prompt at t=1765280000.0: role is "user", so no notification.
        sessionsPayload = json(
            """
            {
              "sessions": [
                {
                  "id": "old-chat",
                  "title": "Existing chat",
                  "profile": "default",
                  "message_count": 5,
                  "archived": false,
                  "hidden": 0,
                  "last_active": 1765280000.0
                }
              ]
            }
            """.trimIndent(),
        )
        previewsPayload = json(
            """
            {
              "sessions": {
                "old-chat": {"role": "user", "text": "wait 120 seconds, then reply OK", "at": 1765280000.0}
              }
            }
            """.trimIndent(),
        )
        assertEquals(0, watcher1.pollOnce())
        assertEquals(1765280000.0, store.directReplyCursors["default"]!!, 0.0001)

        // Simulate process death & DirectPushJobService wake with a fresh watcher instance:
        // Hermes finishes the turn at t=1765280120.5 with "OK".
        val watcher2 = newWatcher()
        sessionsPayload = json(
            """
            {
              "sessions": [
                {
                  "id": "old-chat",
                  "title": "Existing chat",
                  "profile": "default",
                  "message_count": 6,
                  "archived": false,
                  "hidden": 0,
                  "last_active": 1765280120.5
                }
              ]
            }
            """.trimIndent(),
        )
        previewsPayload = json(
            """
            {
              "sessions": {
                "old-chat": {"role": "assistant", "text": "OK", "at": 1765280120.5}
              }
            }
            """.trimIndent(),
        )

        assertEquals(1, watcher2.pollOnce())
        assertEquals(1, announced.size)
        assertEquals("response.ready", announced[0].type)
        assertEquals("old-chat", announced[0].sessionId)
        assertEquals("Existing chat", announced[0].sessionTitle)
        assertEquals("OK", announced[0].body)
        assertEquals("Conduit", announced[0].place)
        assertEquals("direct-reply-default-old-chat", announced[0].collapseId)

        // Subsequent poll produces zero duplicate notifications.
        assertEquals(0, watcher2.pollOnce())
        assertEquals(1, announced.size)
    }

    @Test
    fun `pollReplies skips stale assistant previews behind silent or picture-only activity`() = runBlocking {
        val store = InMemoryPushStore().apply { directReplyCursors = mapOf("default" to 1765280000.0) }
        val dashboard = DashboardRequest { _, path, _, _, _ ->
            when (path) {
                DirectHostPushWatcher.PROFILE_SESSIONS_PATH -> json(
                    """
                    {
                      "sessions": [
                        {
                          "id": "chat-1",
                          "title": "Quiet chat",
                          "profile": "default",
                          "message_count": 8,
                          "archived": false,
                          "hidden": 0,
                          "last_active": 1765280050.0
                        }
                      ]
                    }
                    """.trimIndent(),
                )
                // latest-preview skipped the [SILENT] / hidden row and returned the pre-cursor reply.
                DirectHostPushWatcher.LATEST_PREVIEW_PATH -> json(
                    """
                    {
                      "sessions": {
                        "chat-1": {"role": "assistant", "text": "Old answer", "at": 1765279950.0}
                      }
                    }
                    """.trimIndent(),
                )
                else -> json("""{"waiting":[],"rings":[],"cards":[]}""")
            }
        }
        val announced = mutableListOf<DirectAlert>()
        val watcher = DirectHostPushWatcher(
            dashboard = dashboard,
            activeProfile = { "default" },
            isSignedIn = { true },
            memory = DirectPollMemory(store),
            onAlert = { announced += it },
            readReplyCursor = { store.directReplyCursors[it] },
            writeReplyCursor = { k, v -> store.directReplyCursors = store.directReplyCursors + (k to v) },
        )

        assertEquals(0, watcher.pollOnce())
        assertTrue(announced.isEmpty())
        assertEquals(1765280050.0, store.directReplyCursors["default"]!!, 0.0001)
    }

    @Test
    fun `pollReplies keeps a reply held while the app is in use, behind its cursor, and announces it once after`() = runBlocking {
        val store = InMemoryPushStore()
        var inUse = true
        val dashboard = DashboardRequest { _, path, _, _, _ ->
            when (path) {
                DirectHostPushWatcher.PROFILE_SESSIONS_PATH -> json(
                    """{"sessions":[{"id":"chat-a","title":"A","profile":"default","message_count":3,"last_active":1765280010.0}]}""",
                )
                DirectHostPushWatcher.LATEST_PREVIEW_PATH -> json(
                    """{"sessions":{"chat-a":{"role":"assistant","text":"Done.","at":1765280010.0}}}""",
                )
                DirectHostPushWatcher.QUIET_TURNS_PATH -> json("""{"turn":{"session_id":"chat-a","quiet":false,"age_s":4.0}}""")
                DirectHostPushWatcher.MUTED_CHATS_PATH -> json("""{"chats":[]}""")
                else -> json("""{"waiting":[],"rings":[],"cards":[]}""")
            }
        }
        val announced = mutableListOf<DirectAlert>()
        val watcher = DirectHostPushWatcher(
            dashboard = dashboard,
            activeProfile = { "default" },
            isSignedIn = { true },
            memory = DirectPollMemory(store),
            onAlert = { announced += it },
            isHeld = { inUse },
            readReplyCursor = { store.directReplyCursors[it] },
            writeReplyCursor = { k, v -> store.directReplyCursors = store.directReplyCursors + (k to v) },
        )
        store.directReplyCursors = mapOf("default" to 1765280000.0)

        assertEquals(0, watcher.pollOnce("default"))
        assertTrue(announced.isEmpty())
        assertEquals(1765280000.0, store.directReplyCursors["default"]!!, 0.0)

        inUse = false
        assertEquals(1, watcher.pollOnce("default"))
        assertEquals(1765280010.0, store.directReplyCursors["default"]!!, 0.0)
        assertEquals(0, watcher.pollOnce("default"))
        assertEquals(1, announced.size)
    }

    @Test
    fun `pollReplies reads a held reply at the cursor's own time again once the app is left`() = runBlocking {
        val store = InMemoryPushStore()
        var inUse = false
        var count = 2
        var lastActive = 1765280000.0
        val dashboard = DashboardRequest { _, path, _, _, _ ->
            when (path) {
                DirectHostPushWatcher.PROFILE_SESSIONS_PATH -> json(
                    """{"sessions":[{"id":"chat-a","title":"A","profile":"default","message_count":$count,"last_active":$lastActive}]}""",
                )
                DirectHostPushWatcher.LATEST_PREVIEW_PATH -> json(
                    """{"sessions":{"chat-a":{"role":"assistant","text":"Done.","at":$lastActive}}}""",
                )
                DirectHostPushWatcher.QUIET_TURNS_PATH -> json("""{"turn":{"session_id":"chat-a","quiet":false,"age_s":4.0}}""")
                DirectHostPushWatcher.MUTED_CHATS_PATH -> json("""{"chats":[]}""")
                else -> json("""{"waiting":[],"rings":[],"cards":[]}""")
            }
        }
        val announced = mutableListOf<DirectAlert>()
        val watcher = DirectHostPushWatcher(
            dashboard = dashboard,
            activeProfile = { "default" },
            isSignedIn = { true },
            memory = DirectPollMemory(store),
            onAlert = { announced += it },
            isHeld = { inUse },
            readReplyCursor = { store.directReplyCursors[it] },
            writeReplyCursor = { k, v -> store.directReplyCursors = store.directReplyCursors + (k to v) },
        )
        // The first check notes where the chat stands; the reply then lands in the same second.
        watcher.pollOnce("default")
        count = 3
        inUse = true
        assertEquals(0, watcher.pollOnce("default"))
        inUse = false
        assertEquals(1, watcher.pollOnce("default"))
        assertEquals(1, announced.size)
    }

    /** Two chats on a host without the replies feed; chat-a's last activity is later than its reply. */
    private class HeldReplies(private val json: (String) -> JsonObject) {
        val store = InMemoryPushStore().apply { directReplyCursors = mapOf("default" to 100.0) }
        val announced = mutableListOf<DirectAlert>()
        var inUse = true
        var muted = ""
        var muteLookupDown = false
        var waiting = """{"waiting":[]}"""
        var duringQuietLookup: () -> Unit = {}
        val watcher: DirectHostPushWatcher = DirectHostPushWatcher(
            dashboard = DashboardRequest { _, path, _, _, _ ->
                when (path) {
                    DirectHostPushWatcher.WAITING_PATH -> json(waiting)
                    DirectHostPushWatcher.PROFILE_SESSIONS_PATH -> json(
                        """{"sessions":[
                          {"id":"chat-a","title":"A","profile":"default","message_count":3,"last_active":200.0},
                          {"id":"chat-b","title":"B","profile":"default","message_count":3,"last_active":175.0}]}""",
                    )
                    DirectHostPushWatcher.LATEST_PREVIEW_PATH -> json(
                        """{"sessions":{"chat-a":{"role":"assistant","text":"Done.","at":150.0},"chat-b":{"role":"user","text":"Hi","at":175.0}}}""",
                    )
                    DirectHostPushWatcher.QUIET_TURNS_PATH -> {
                        duringQuietLookup()
                        json("""{"turn":{"session_id":"chat-a","quiet":false,"age_s":4.0}}""")
                    }
                    DirectHostPushWatcher.MUTED_CHATS_PATH -> {
                        check(!muteLookupDown) { "host unreachable" }
                        json("""{"chats":[$muted]}""")
                    }
                    else -> json("""{"waiting":[],"rings":[],"cards":[]}""")
                }
            },
            activeProfile = { "default" },
            isSignedIn = { true },
            memory = DirectPollMemory(store),
            onAlert = { announced += it },
            isHeld = { inUse },
            readReplyCursor = { store.directReplyCursors[it] },
            writeReplyCursor = { k, v -> store.directReplyCursors = store.directReplyCursors + (k to v) },
        )
    }

    @Test
    fun `opening a feed reply settles it when the next sweep falls back to sessions`() = runBlocking {
        val host = HeldReplies(::json)
        host.waiting = """{"now":100,"replies":[]}"""
        host.watcher.pollOnce("default")
        host.waiting = """{"now":160,"replies":[{"kind":"reply","id":"r","session_id":"chat-a","at":150,"body":"Done."}]}"""
        host.watcher.pollOnce("default")
        host.watcher.chatOpened(OpenedChat("default", listOf("chat-a")))
        host.inUse = false
        host.waiting = """{"now":800,"replies":[]}"""
        host.watcher.pollOnce("default")
        assertTrue(host.announced.isEmpty())
        assertEquals(200.0, host.store.directReplyCursors["default"]!!, 0.0)
    }

    @Test
    fun `pollReplies announces a held reply written before its chat's last activity`() = runBlocking {
        val host = HeldReplies(::json)
        host.watcher.pollOnce("default")
        host.watcher.pollOnce("default")
        assertTrue(host.announced.isEmpty())
        host.inUse = false
        host.watcher.pollOnce("default")
        host.watcher.pollOnce("default")
        assertEquals(listOf("chat-a"), host.announced.map { it.sessionId })
    }

    @Test
    fun `pollReplies drops a held reply whose chat is opened during the quiet-turn lookup`() = runBlocking {
        val host = HeldReplies(::json)
        host.watcher.pollOnce("default")
        host.inUse = false
        host.duringQuietLookup = { host.watcher.chatOpened(OpenedChat("default", listOf("chat-a"))) }
        host.watcher.pollOnce("default")
        host.watcher.pollOnce("default")
        assertTrue(host.announced.isEmpty())
    }

    @Test
    fun `pollReplies keeps a held reply when the mute lookup fails`() = runBlocking {
        val host = HeldReplies(::json)
        host.watcher.pollOnce("default")
        host.inUse = false
        host.muted = """{"session_id":"chat-a"}"""
        host.muteLookupDown = true
        host.watcher.pollOnce("default")
        assertTrue("not announced on an unknown mute", host.announced.isEmpty())
        host.muteLookupDown = false
        host.watcher.pollOnce("default")
        assertTrue("muted, as the next lookup says", host.announced.isEmpty())
    }

    @Test
    fun `pollReplies suppresses quiet turns and muted chats, and fails open when quiet-turns is 404`() = runBlocking {
        val store = InMemoryPushStore().apply { directReplyCursors = mapOf("work" to 100.0) }
        var quietThrows404 = false
        val dashboard = DashboardRequest { _, path, _, query, _ ->
            when (path) {
                DirectHostPushWatcher.PROFILE_SESSIONS_PATH -> json(
                    """
                    {
                      "sessions": [
                        {"id": "muted-chat", "title": "Muted", "profile": "work", "message_count": 2, "last_active": 110.0},
                        {"id": "quiet-chat", "title": "Quiet", "profile": "work", "message_count": 2, "last_active": 120.0},
                        {"id": "loud-chat", "title": "Loud", "profile": "work", "message_count": 2, "last_active": 130.0}
                      ]
                    }
                    """.trimIndent(),
                )
                DirectHostPushWatcher.LATEST_PREVIEW_PATH -> json(
                    """
                    {
                      "sessions": {
                        "muted-chat": {"role": "assistant", "text": "Ignored muted", "at": 110.0},
                        "quiet-chat": {"role": "assistant", "text": "Ignored quiet", "at": 120.0},
                        "loud-chat": {"role": "assistant", "text": "Deliver me", "at": 130.0}
                      }
                    }
                    """.trimIndent(),
                )
                DirectHostPushWatcher.MUTED_CHATS_PATH -> json(
                    """{"chats":[{"session_ids":["ancestor-id","muted-chat"]}]}""",
                )
                DirectHostPushWatcher.QUIET_TURNS_PATH -> {
                    if (quietThrows404) throw DashboardHttpException(404, "Not found")
                    val id = query.firstOrNull { it.first == "session_id" }?.second
                    when (id) {
                        "quiet-chat" -> json("""{"turn":{"session_id":"quiet-chat","quiet":true,"age_s":3.0}}""")
                        else -> json("""{"turn":null}""")
                    }
                }
                else -> json("""{"waiting":[],"rings":[],"cards":[]}""")
            }
        }
        val announced = mutableListOf<DirectAlert>()
        val watcher = DirectHostPushWatcher(
            dashboard = dashboard,
            activeProfile = { "work" },
            isSignedIn = { true },
            memory = DirectPollMemory(store),
            onAlert = { announced += it },
            readReplyCursor = { store.directReplyCursors[it] },
            writeReplyCursor = { k, v -> store.directReplyCursors = store.directReplyCursors + (k to v) },
        )

        assertEquals(1, watcher.pollOnce())
        assertEquals(listOf("loud-chat"), announced.map { it.sessionId })

        // Verify 404 on quiet-turns still lets a new reply through (fail-open).
        quietThrows404 = true
        store.directReplyCursors = mapOf("work" to 125.0)
        val announced2 = mutableListOf<DirectAlert>()
        val watcher2 = DirectHostPushWatcher(
            dashboard = dashboard,
            activeProfile = { "work" },
            isSignedIn = { true },
            memory = DirectPollMemory(),
            onAlert = { announced2 += it },
            readReplyCursor = { store.directReplyCursors[it] },
            writeReplyCursor = { k, v -> store.directReplyCursors = store.directReplyCursors + (k to v) },
        )
        assertEquals(1, watcher2.pollOnce())
        assertEquals(listOf("loud-chat"), announced2.map { it.sessionId })
    }

    @Test
    fun `pollReplies keeps cursor short of a failed dispatch without dropping same-timestamp ties`() = runBlocking {
        val store = InMemoryPushStore().apply { directReplyCursors = mapOf("default" to 100.0) }
        val dashboard = DashboardRequest { _, path, _, _, _ ->
            when (path) {
                DirectHostPushWatcher.PROFILE_SESSIONS_PATH -> json(
                    """
                    {
                      "sessions": [
                        {"id": "chat-a", "title": "A", "profile": "default", "message_count": 2, "last_active": 200.0},
                        {"id": "chat-b", "title": "B", "profile": "default", "message_count": 2, "last_active": 200.0}
                      ]
                    }
                    """.trimIndent(),
                )
                DirectHostPushWatcher.LATEST_PREVIEW_PATH -> json(
                    """
                    {
                      "sessions": {
                        "chat-a": {"role": "assistant", "text": "Reply A", "at": 200.0},
                        "chat-b": {"role": "assistant", "text": "Reply B", "at": 200.0}
                      }
                    }
                    """.trimIndent(),
                )
                DirectHostPushWatcher.MUTED_CHATS_PATH -> json("""{"chats":[]}""")
                DirectHostPushWatcher.QUIET_TURNS_PATH -> json("""{"turn":null}""")
                else -> json("""{"waiting":[],"rings":[],"cards":[]}""")
            }
        }
        var failB = true
        val announced = mutableListOf<DirectAlert>()
        val watcher = DirectHostPushWatcher(
            dashboard = dashboard,
            activeProfile = { "default" },
            isSignedIn = { true },
            memory = DirectPollMemory(store),
            onAlert = { alert ->
                if (failB && alert.sessionId == "chat-b") throw IOException("handler down")
                announced += alert
            },
            readReplyCursor = { store.directReplyCursors[it] },
            writeReplyCursor = { k, v -> store.directReplyCursors = store.directReplyCursors + (k to v) },
        )

        // First sweep announces chat-a and fails on chat-b at the same timestamp: cursor stays at 100.0.
        assertEquals(1, watcher.pollOnce())
        assertEquals(100.0, store.directReplyCursors["default"]!!, 0.0001)
        assertEquals(listOf("chat-a"), announced.map { it.sessionId })

        // Next sweep skips already-claimed chat-a, announces chat-b, and advances cursor to 200.0.
        failB = false
        assertEquals(1, watcher.pollOnce())
        assertEquals(200.0, store.directReplyCursors["default"]!!, 0.0001)
        assertEquals(listOf("chat-a", "chat-b"), announced.map { it.sessionId })
    }

    @Test
    fun `replies 404 backs off quietly while waiting and pulse keep polling`() = runBlocking {
        var nowMs = 1_000L
        var sessionsCalls = 0
        var waitingCalls = 0
        val dashboard = DashboardRequest { _, path, _, _, _ ->
            when (path) {
                DirectHostPushWatcher.PROFILE_SESSIONS_PATH -> {
                    sessionsCalls += 1
                    throw DashboardHttpException(404, "Not found")
                }
                DirectHostPushWatcher.WAITING_PATH -> {
                    waitingCalls += 1
                    json("""{"waiting":[]}""")
                }
                else -> json("""{"rings":[],"cards":[]}""")
            }
        }
        val watcher = DirectHostPushWatcher(
            dashboard = dashboard,
            activeProfile = { "default" },
            isSignedIn = { true },
            memory = DirectPollMemory(),
            onAlert = {},
            unsupportedBackoffMs = 60_000L,
            clock = { nowMs },
        )

        assertEquals(0, watcher.pollOnce())
        assertEquals(1, sessionsCalls)
        assertEquals(1, waitingCalls)

        nowMs += 10_000L
        assertEquals(0, watcher.pollOnce())
        assertEquals(1, sessionsCalls)
        assertEquals(2, waitingCalls)

        nowMs += 60_000L
        assertEquals(0, watcher.pollOnce())
        assertEquals(2, sessionsCalls)
        assertEquals(3, waitingCalls)
    }

    @Test
    fun `formatDirectAlert forwards place into ChatNames and Previews titles`() {
        val alert = DirectAlert(
            id = "sessionreply:default:s-1:1000",
            type = "response.ready",
            profile = "default",
            sessionId = "s-1",
            sessionTitle = "Fix login bug",
            title = "Fix login bug",
            body = "OK",
            place = "Conduit",
        )

        val chatNames = PushNotifier.formatDirectAlert(alert, NotificationDetail.ChatNames)
        assertEquals("Conduit · Fix login bug", chatNames.title)
        assertFalse(chatNames.body.orEmpty().contains("OK"))

        val previews = PushNotifier.formatDirectAlert(alert, NotificationDetail.Previews)
        assertEquals("Conduit · Fix login bug", previews.title)
        assertEquals("OK", previews.body)
    }

    @Test
    fun `pollReplies keeps cursor intact when latest-preview lacks a sessions object`() = runBlocking {
        val store = InMemoryPushStore().apply { directReplyCursors = mapOf("default" to 100.0) }
        var malformedPreview = true
        val dashboard = DashboardRequest { _, path, _, _, _ ->
            when (path) {
                DirectHostPushWatcher.PROFILE_SESSIONS_PATH -> json(
                    """
                    {
                      "sessions": [
                        {"id": "chat-1", "title": "Build", "profile": "default", "message_count": 2, "last_active": 200.0}
                      ]
                    }
                    """.trimIndent(),
                )
                DirectHostPushWatcher.LATEST_PREVIEW_PATH -> if (malformedPreview) {
                    json("""{"ok": false}""")
                } else {
                    json("""{"sessions":{"chat-1":{"role":"assistant","text":"Ready","at":200.0}}}""")
                }
                DirectHostPushWatcher.MUTED_CHATS_PATH -> json("""{"chats":[]}""")
                DirectHostPushWatcher.QUIET_TURNS_PATH -> json("""{"turn":null}""")
                else -> json("""{"waiting":[],"rings":[],"cards":[]}""")
            }
        }
        val announced = mutableListOf<DirectAlert>()
        val watcher = DirectHostPushWatcher(
            dashboard = dashboard,
            activeProfile = { "default" },
            isSignedIn = { true },
            memory = DirectPollMemory(store),
            onAlert = { announced += it },
            readReplyCursor = { store.directReplyCursors[it] },
            writeReplyCursor = { k, v -> store.directReplyCursors = store.directReplyCursors + (k to v) },
        )

        // Malformed latest-preview must NOT advance the cursor.
        assertEquals(0, watcher.pollOnce())
        assertEquals(100.0, store.directReplyCursors["default"]!!, 0.0001)
        assertTrue(announced.isEmpty())

        // Next healthy sweep delivers the reply and advances cursor.
        malformedPreview = false
        assertEquals(1, watcher.pollOnce())
        assertEquals(200.0, store.directReplyCursors["default"]!!, 0.0001)
        assertEquals(listOf("chat-1"), announced.map { it.sessionId })
    }

    @Test
    fun `pollReplies drops in-flight dispatch and cursor write if clearReplyCursors runs mid-sweep`() = runBlocking {
        val store = InMemoryPushStore().apply { directReplyCursors = mapOf("default" to 100.0) }
        val announced = mutableListOf<DirectAlert>()
        lateinit var watcher: DirectHostPushWatcher
        val dashboard = DashboardRequest { _, path, _, _, _ ->
            when (path) {
                DirectHostPushWatcher.PROFILE_SESSIONS_PATH -> json(
                    """
                    {
                      "sessions": [
                        {"id": "chat-1", "title": "Build", "profile": "default", "message_count": 2, "last_active": 200.0}
                      ]
                    }
                    """.trimIndent(),
                )
                DirectHostPushWatcher.LATEST_PREVIEW_PATH -> {
                    // Simulate disabling Direct while the HTTP request is in flight.
                    store.directReplyCursors = emptyMap()
                    watcher.clearReplyCursors()
                    json("""{"sessions":{"chat-1":{"role":"assistant","text":"Ready","at":200.0}}}""")
                }
                else -> json("""{"waiting":[],"rings":[],"cards":[]}""")
            }
        }
        watcher = DirectHostPushWatcher(
            dashboard = dashboard,
            activeProfile = { "default" },
            isSignedIn = { true },
            memory = DirectPollMemory(store),
            onAlert = { announced += it },
            readReplyCursor = { store.directReplyCursors[it] },
            writeReplyCursor = { k, v -> store.directReplyCursors = store.directReplyCursors + (k to v) },
        )

        assertEquals(0, watcher.pollOnce())
        assertTrue(announced.isEmpty())
        assertTrue(store.directReplyCursors.isEmpty())
    }

    @Test
    fun `parseSessionSnapshots drops excluded sources client-side and tolerates float message_count`() {
        val rows = DirectHostPushWatcher.parseSessionSnapshots(
            json(
                """
                {
                  "sessions": [
                    {"id": "local-chat", "profile": "default", "source": "local", "message_count": 3.0, "last_active": 150.0},
                    {"id": "cron-run", "profile": "default", "source": "cron", "message_count": 2, "last_active": 160.0},
                    {"id": "kanban-run", "profile": "default", "source": "kanban", "message_count": 2, "last_active": 170.0}
                  ]
                }
                """.trimIndent(),
            ),
            "default",
        )
        assertEquals(listOf("local-chat"), rows.map { it.id })
        assertEquals(3, rows.single().messageCount)
    }

    @Test
    fun `issue 162 - legacy session polling admits hidden canonical Bot Chat while excluding Pulse and other hidden chats`() = runBlocking {
        val store = InMemoryPushStore().apply {
            directReplyCursors = mapOf("atlas" to 100.0)
        }
        val dashboard = DashboardRequest { _, path, _, query, _ ->
            when (path) {
                DirectHostPushWatcher.PROFILE_SESSIONS_PATH -> json(
                    """
                    {
                      "sessions": [
                        {"id": "bot-chat-1", "title": "Bot Chat", "profile": "atlas", "hidden": true, "message_count": 4, "last_active": 150.0},
                        {"id": "pulse-home-1", "title": "Pulse", "profile": "atlas", "hidden": true, "message_count": 10, "last_active": 160.0},
                        {"id": "internal-hidden", "title": "Scratchpad", "profile": "atlas", "hidden": true, "message_count": 2, "last_active": 170.0}
                      ]
                    }
                    """.trimIndent(),
                )
                DirectHostPushWatcher.LATEST_PREVIEW_PATH -> json(
                    """
                    {
                      "sessions": {
                        "bot-chat-1": {"role": "assistant", "text": "Workstream report ready!", "at": 150.0}
                      }
                    }
                    """.trimIndent(),
                )
                DirectHostPushWatcher.MUTED_CHATS_PATH -> json("""{"chats":[]}""")
                DirectHostPushWatcher.QUIET_TURNS_PATH -> json("""{"turn":{"session_id":"bot-chat-1","quiet":false,"age_s":2.0}}""")
                else -> json("""{"waiting":[],"rings":[],"cards":[]}""")
            }
        }
        val announced = mutableListOf<DirectAlert>()
        val watcher = DirectHostPushWatcher(
            dashboard = dashboard,
            activeProfile = { "atlas" },
            isSignedIn = { true },
            memory = DirectPollMemory(store),
            onAlert = { announced += it },
            readReplyCursor = { store.directReplyCursors[it] },
            writeReplyCursor = { k, v -> store.directReplyCursors = store.directReplyCursors + (k to v) },
            readProfileName = { if (it == "atlas") "Atlas" else null },
        )

        assertEquals(1, watcher.pollOnce())
        assertEquals(1, announced.size)
        val alert = announced.single()
        assertEquals("response.ready", alert.type)
        assertEquals("bot-chat-1", alert.sessionId)
        assertNull(alert.sessionTitle)
        assertEquals("Atlas", alert.profileName)
        assertEquals("Workstream report ready!", alert.body)
        assertTrue(alert.canReply)

        // NotificationCopy titles the Bot Chat reply with the bot's name (iOS parity).
        val preview = PushNotifier.formatDirectAlert(alert, NotificationDetail.Previews)
        assertEquals("Atlas", preview.title)
        assertEquals("Workstream report ready!", preview.body)
    }

    @Test
    fun `waiting replies feed on conduit_push 0_255_2+ seeds silently, delivers Bot Chat replies with preview, and skips legacy session polling`() = runBlocking {
        val store = InMemoryPushStore()
        var sessionPolls = 0
        var waitingResponse = json(
            """
            {
              "waiting": [],
              "replies": [
                {"id": "old-1", "kind": "reply", "session_id": "bot-chat-1", "session_ids": ["bot-chat-1"], "stored_session_id": "bot-chat-1", "at": 1000.0, "session_title": "Bot Chat"}
              ],
              "now": 1005.0
            }
            """.trimIndent(),
        )
        val dashboard = DashboardRequest { _, path, _, _, _ ->
            when (path) {
                DirectHostPushWatcher.WAITING_PATH -> waitingResponse
                DirectHostPushWatcher.PROFILE_SESSIONS_PATH -> {
                    sessionPolls += 1
                    json("""{"sessions":[]}""")
                }
                DirectHostPushWatcher.LATEST_PREVIEW_PATH -> json(
                    """{"sessions":{"bot-chat-1":{"role":"assistant","text":"Finished your daily report.","at":1020.0}}}""",
                )
                else -> json("""{"rings":[],"cards":[]}""")
            }
        }
        val announced = mutableListOf<DirectAlert>()
        val watcher = DirectHostPushWatcher(
            dashboard = dashboard,
            activeProfile = { "default" },
            isSignedIn = { true },
            memory = DirectPollMemory(store),
            onAlert = { announced += it },
            readReplyCursor = { store.directReplyCursors[it] },
            writeReplyCursor = { k, v -> store.directReplyCursors = store.directReplyCursors + (k to v) },
            readProfileName = { "Hermes" },
        )

        // First sweep seeds cursor at 1000.0 without spamming historical replies and skips /api/profiles/sessions.
        assertEquals(0, watcher.pollOnce())
        assertEquals(0, sessionPolls)
        assertEquals(1000.0, store.directReplyCursors["wait:default"]!!, 0.0001)

        // New Bot Chat reply lands at t=1020.0: delivered with enriched body and zero session-list calls.
        waitingResponse = json(
            """
            {
              "waiting": [],
              "replies": [
                {"id": "bot-chat-1-1020000", "kind": "reply", "session_id": "bot-chat-1", "session_ids": ["bot-chat-1"], "stored_session_id": "bot-chat-1", "at": 1020.0, "session_title": "Bot Chat", "place": "Daily Digest"}
              ],
              "now": 1025.0
            }
            """.trimIndent(),
        )
        assertEquals(1, watcher.pollOnce())
        assertEquals(0, sessionPolls)
        assertEquals(1020.0, store.directReplyCursors["wait:default"]!!, 0.0001)
        val alert = announced.single()
        assertEquals("response.ready", alert.type)
        assertEquals("bot-chat-1", alert.sessionId)
        assertEquals("Daily Digest", alert.place)
        assertEquals("Finished your daily report.", alert.body)
        assertTrue(alert.canReply)
    }

    @Test
    fun `pollOnce polls all host profiles and surfaces room invites, room approvals, feed reports, link asks, and workstream finishes`() = runBlocking {
        val store = InMemoryPushStore()
        var workstreamsPayload = json(
            """{"ok":true,"work":[{"ref":"W7","title":"Build release","status":"working","session_id":"ws-7"}]}""",
        )
        val nowSeconds = System.currentTimeMillis() / 1000.0
        var feedReportsPayload = json(
            """{"reports":[{"id":"r_0000000000000001","feed":"f_000000000001","feed_name":"CI","at":${nowSeconds - 60},"title":"Old report","body":"","severity":"info","read":false,"links":[]}],"next":null}""",
        )
        val dashboard = DashboardRequest { _, path, profile, _, _ ->
            when (path) {
                DirectHostPushWatcher.WAITING_PATH -> if (profile == "work") {
                    json("""{"waiting":[{"id":"apr-work","kind":"approval","title":"Run deploy","summary":"Deploy to staging","command":"./deploy.sh","session_ids":["w-sess"]}]}""")
                } else {
                    json("""{"waiting":[]}""")
                }
                DirectHostPushWatcher.ROOM_INVITES_PATH -> json(
                    """{"invites":[{"link":"lnk1","room_id":"room-42","name":"Launch War Room","from":"Alex","status":"waiting"}]}""",
                )
                DirectHostPushWatcher.ROOM_APPROVALS_PATH -> json(
                    """{"approvals":[{"run_id":"run-1","request_id":"req-1","room_id":"room-42","room":"Launch War Room","agent":{"profile":"atlas","display_name":"Atlas"},"description":"Run tests","command":"pytest\n"}]}""",
                )
                DirectHostPushWatcher.FEED_REPORTS_PATH -> if (profile == "work") feedReportsPayload else json("""{"reports":[],"next":null}""")
                FeedsApi.PATH -> json("""{"feeds":[{"id":"f_000000000001","name":"CI","push":"time-sensitive","muted":false}]}""")
                DirectHostPushWatcher.LINK_ASKS_PATH -> json(
                    """{"asks":[{"id":"ask-1","name":"Sam","asked":"Are you free at 3pm?","profile":"default","status":"held"}]}""",
                )
                DirectHostPushWatcher.WORKSTREAMS_PATH -> if (profile == "default") workstreamsPayload else json("""{"ok":true,"work":[]}""")
                else -> json("""{"rings":[],"cards":[],"sessions":[]}""")
            }
        }
        val announced = mutableListOf<DirectAlert>()
        val watcher = DirectHostPushWatcher(
            dashboard = dashboard,
            activeProfile = { "default" },
            isSignedIn = { true },
            memory = DirectPollMemory(store),
            onAlert = { announced += it },
            ringProfiles = { listOf("default", "work") },
        )

        // First sweep: work approval (from non-active profile!), room invite, room approval, link ask;
        // feed reports and workstreams seed silently.
        assertEquals(4, watcher.pollOnce())
        assertTrue(announced.any { it.type == "approval.needed" && it.profile == "work" && it.allowsPushAnswers })
        assertTrue(announced.any { it.type == "room.invite" && it.roomId == "room-42" })
        val roomApproval = announced.first { it.roomApprovalRunId == "run-1" }
        assertEquals("atlas", roomApproval.profile)
        assertEquals("Atlas", roomApproval.profileName)
        assertEquals("pytest\n", roomApproval.command)
        assertNull(roomApproval.sessionId)
        assertTrue(announced.any { it.type == "phone.changes" && it.id == "linkask:ask-1" })

        // Second sweep: workstream finishes (real Hermes `work` + `session_id` + `result` schema) and new critical feed report arrives.
        workstreamsPayload = json(
            """{"ok":true,"work":[{"ref":"W7","title":"Build release","status":"done","result":"All green","session_id":"ws-7","updated_at":1700000100.0}]}""",
        )
        feedReportsPayload = json(
            """{"reports":[{"id":"r_0000000000000002","feed":"f_000000000001","feed_name":"CI","at":$nowSeconds,"title":"Production alert","body":"","severity":"critical","read":false,"links":[]}],"next":null}""",
        )
        assertEquals(2, watcher.pollOnce())
        val wsAlert = announced.first { it.type == "background_task.finished" && it.workRef == "W7" }
        assertEquals("ws-7", wsAlert.sessionId)
        assertEquals("All green", wsAlert.body)
        assertTrue(announced.any { it.type == "feed.report" && it.level == "time-sensitive" && it.profile == "work" })
    }

    @Test
    fun `idle waiting polls past 9 minutes do not degrade to legacy session polling`() = runBlocking {
        val store = InMemoryPushStore()
        var sessionPolls = 0
        var hostNow = 1000.0
        val dashboard = DashboardRequest { _, path, _, _, _ ->
            when (path) {
                DirectHostPushWatcher.WAITING_PATH -> json("""{"waiting":[],"replies":[],"now":$hostNow}""")
                DirectHostPushWatcher.PROFILE_SESSIONS_PATH -> {
                    sessionPolls += 1
                    json("""{"sessions":[]}""")
                }
                else -> json("""{"rings":[],"cards":[]}""")
            }
        }
        val watcher = DirectHostPushWatcher(
            dashboard = dashboard,
            activeProfile = { "default" },
            isSignedIn = { true },
            memory = DirectPollMemory(store),
            onAlert = {},
            readReplyCursor = { store.directReplyCursors[it] },
            writeReplyCursor = { k, v -> store.directReplyCursors = store.directReplyCursors + (k to v) },
        )

        // Seed at t=1000, then poll every 300s up to t=2200 (1200s > 540s idle with zero replies).
        assertEquals(0, watcher.pollOnce())
        for (step in 1..4) {
            hostNow += 300.0
            assertEquals(0, watcher.pollOnce())
        }
        assertEquals(0, sessionPolls)
    }

    @Test
    fun `pulse feed runs before pollReplies and persists pulseHomeChatId to block cold-start leaks`() = runBlocking {
        val store = InMemoryPushStore().apply {
            directReplyCursors = mapOf("default" to 100.0)
        }
        val callOrder = mutableListOf<String>()
        val announced = mutableListOf<DirectAlert>()
        val dashboard = DashboardRequest { _, path, _, _, _ ->
            callOrder += path
            when (path) {
                DirectHostPushWatcher.PULSE_FEED_PATH -> json("""{"home_chat_id":"pulse-custom-id","cards":[]}""")
                DirectHostPushWatcher.PROFILE_SESSIONS_PATH -> json(
                    """{"sessions":[{"id":"pulse-custom-id","title":"Bot Chat","profile":"default","hidden":true,"message_count":3,"last_active":200.0}]}""",
                )
                DirectHostPushWatcher.LATEST_PREVIEW_PATH -> json(
                    """{"sessions":{"pulse-custom-id":{"role":"assistant","text":"Should stay hidden","at":200.0}}}""",
                )
                else -> json("""{"waiting":[],"rings":[]}""")
            }
        }
        val watcher = DirectHostPushWatcher(
            dashboard = dashboard,
            activeProfile = { "default" },
            isSignedIn = { true },
            memory = DirectPollMemory(store),
            onAlert = { announced += it },
            readReplyCursor = { store.directReplyCursors[it] },
            writeReplyCursor = { k, v -> store.directReplyCursors = store.directReplyCursors + (k to v) },
            readPulseHomeChatId = { store.directPulseHomeChats["dash"] },
            writePulseHomeChatId = { store.directPulseHomeChats = mapOf("dash" to it) },
        )

        assertEquals(0, watcher.pollOnce())
        assertTrue(announced.isEmpty())
        assertEquals("pulse-custom-id", store.directPulseHomeChats["dash"])
        assertTrue(callOrder.indexOf(DirectHostPushWatcher.PULSE_FEED_PATH) < callOrder.indexOf(DirectHostPushWatcher.PROFILE_SESSIONS_PATH))
    }

    /** A Pulse turn as the host lists it: a reply in Pulse's hidden chat, and then its card. */
    private class PulseTurns(running: Boolean = true) {
        var replies = """{"id":"seed","session_id":"pulse-home","at":1000.0}"""
        var cards = ""
        var now = 1001.0
        var hostDown = false
        private var elapsedMs = 0L
        val announced = mutableListOf<DirectAlert>()
        private val store = InMemoryPushStore()
        val watcher = DirectHostPushWatcher(
            dashboard = DashboardRequest { _, path, _, _, _ ->
                if (hostDown) throw IOException("host unreachable")
                Json.parseToJsonElement(
                    when (path) {
                        DirectHostPushWatcher.WAITING_PATH -> """{"waiting":[],"replies":[$replies],"now":$now}"""
                        DirectHostPushWatcher.PULSE_FEED_PATH -> """{"profile":"scout","home_chat_id":"pulse-home","cards":[$cards]}"""
                        else -> """{"rings":[],"sessions":[]}"""
                    },
                ).jsonObject
            },
            activeProfile = { "default" },
            isSignedIn = { true },
            memory = DirectPollMemory(store),
            onAlert = { announced += it },
            readReplyCursor = { store.directReplyCursors[it] },
            writeReplyCursor = { k, v -> store.directReplyCursors = store.directReplyCursors + (k to v) },
            pollIntervalMs = { 300_000L },
            elapsedClock = { elapsedMs },
        ).also { watcher ->
            // A loop that never gets to run: only the test's own sweeps do.
            if (running) watcher.start(CoroutineScope(StandardTestDispatcher()))
        }

        fun sweep(at: Double): List<String> = runBlocking {
            elapsedMs += ((at - now) * 1000).toLong()
            now = at
            announced.clear()
            watcher.pollOnce()
            announced.map { it.id }
        }

        fun reply(id: String, at: Double) = """{"id":"$id","session_id":"pulse-home","body":"Words","at":$at}"""

        fun card(id: Int, at: Double, kind: String = "brief", updated: Double? = null) =
            """{"id":$id,"kind":"$kind","level":"push","news":"Words","chat_id":"pulse-home","created_at":$at,"updated_at":$updated}"""
    }

    @Test
    fun `a Pulse turn alerts once, by its card, with Pulse's bot picture`() {
        val pulse = PulseTurns()
        pulse.sweep(1001.0)

        // The reply is listed before Pulse has made the card: nothing yet.
        pulse.replies = pulse.reply("brief", 1010.0)
        assertEquals(emptyList<String>(), pulse.sweep(1012.0))
        pulse.cards = pulse.card(1, 1030.0)
        assertEquals(listOf("pulse:1"), pulse.sweep(1032.0))
        assertEquals("scout", pulse.announced.single().avatarProfile)
        assertEquals(emptyList<String>(), pulse.sweep(1200.0))

        // Card already there when the reply is first read, for a follow-up and a noticed item,
        // the second stamped a moment before its reply.
        listOf("followup", "noticed").forEachIndexed { index, kind ->
            val at = 2000.0 + index * 1000
            pulse.replies = pulse.reply(kind, at)
            pulse.cards = pulse.card(index + 2, if (index == 0) at + 20 else at - 1, kind)
            assertEquals(listOf("pulse:${index + 2}"), pulse.sweep(at + 25))
            assertEquals(emptyList<String>(), pulse.sweep(at + 200))
        }
    }

    @Test
    fun `a Pulse chat reply with no new card is still alerted`() {
        val pulse = PulseTurns()
        pulse.sweep(1001.0)

        pulse.replies = pulse.reply("chat", 1010.0)
        assertEquals(emptyList<String>(), pulse.sweep(1012.0))
        // The loop comes back for it within Pulse's tick, not at its own five minutes.
        assertEquals(30_000L, pulse.watcher.nextDelayMs())
        assertEquals(listOf("reply:default:chat"), pulse.sweep(1110.0))

        // A follow-up retold on a card the phone already had is not notified by the card again.
        pulse.replies = pulse.reply("first", 2000.0)
        pulse.cards = pulse.card(1, 2020.0, "followup")
        assertEquals(listOf("pulse:1"), pulse.sweep(2025.0))
        pulse.replies = pulse.reply("retold", 3000.0)
        pulse.cards = pulse.card(1, 3020.0, "followup")
        assertEquals(emptyList<String>(), pulse.sweep(3025.0))
        assertEquals(listOf("reply:default:retold"), pulse.sweep(3100.0))

        // A report that rewrites an older card and adds one: the reply speaks for the rewrite.
        pulse.replies = pulse.reply("report", 3500.0)
        pulse.cards = pulse.card(1, 3020.0, "noticed", updated = 3520.0) + "," + pulse.card(7, 3520.0, "noticed")
        assertEquals(listOf("pulse:7", "reply:default:report"), pulse.sweep(3525.0))

        // A card answers only for the reply just before it, not for an earlier chat reply.
        pulse.replies = pulse.reply("asked", 4000.0) + "," + pulse.reply("turn", 4030.0)
        pulse.cards = pulse.card(2, 4029.0)
        assertEquals(listOf("pulse:2"), pulse.sweep(4060.0))
        assertEquals(listOf("reply:default:asked"), pulse.sweep(4100.0))
    }

    @Test
    fun `a held Pulse chat reply is announced when the host cannot be read again`() {
        val pulse = PulseTurns()
        pulse.sweep(1001.0)
        pulse.replies = pulse.reply("chat", 1010.0)
        assertEquals(emptyList<String>(), pulse.sweep(1012.0))

        pulse.hostDown = true
        assertEquals(emptyList<String>(), pulse.sweep(1060.0))
        assertEquals(listOf("reply:default:chat"), pulse.sweep(1110.0))
        assertEquals("Words", pulse.announced.single().body)

        // Once only, also when the host answers again and still lists it.
        pulse.hostDown = false
        assertEquals(emptyList<String>(), pulse.sweep(1140.0))

        // Or when the host is back too late to list it at all.
        pulse.replies = pulse.reply("late", 2000.0)
        assertEquals(emptyList<String>(), pulse.sweep(2002.0))
        pulse.replies = ""
        assertEquals(listOf("reply:default:late"), pulse.sweep(2700.0))
        assertEquals(emptyList<String>(), pulse.sweep(2730.0))
    }

    @Test
    fun `a held Pulse chat reply is announced when the loop stops, unless disarmed`() {
        fun held() = PulseTurns().apply {
            sweep(1001.0)
            replies = reply("chat", 1010.0)
            assertEquals(emptyList<String>(), sweep(1012.0))
        }

        val left = held()
        left.watcher.stop()
        assertEquals(listOf("reply:default:chat"), left.announced.map { it.id })

        val disarmed = held()
        disarmed.watcher.stop(announceHeld = false)
        assertEquals(emptyList<String>(), disarmed.announced.map { it.id })
    }

    @Test
    fun `a Pulse chat reply is not held when the loop is not running`() {
        val pulse = PulseTurns(running = false)
        pulse.sweep(1001.0)
        pulse.replies = pulse.reply("chat", 1010.0)
        assertEquals(listOf("reply:default:chat"), pulse.sweep(1012.0))
    }

    @Test
    fun `pollReplies skips tool-only sessions omitted by latest-preview without head-of-line deadlock and catches same-tick replies`() = runBlocking {
        val store = InMemoryPushStore().apply {
            directReplyCursors = mapOf("default" to 100.0)
        }
        var sessionsJson = """{"sessions":[{"id":"tool-only","title":"Tool","profile":"default","message_count":2,"last_active":140.0},{"id":"c1","title":"Chat","profile":"default","message_count":2,"last_active":150.0}]}"""
        var previewsJson: String? = null // null triggers transient IO error first
        val announced = mutableListOf<DirectAlert>()
        val dashboard = DashboardRequest { _, path, _, _, _ ->
            when (path) {
                DirectHostPushWatcher.PROFILE_SESSIONS_PATH -> json(sessionsJson)
                DirectHostPushWatcher.LATEST_PREVIEW_PATH -> previewsJson?.let(::json) ?: throw IOException("transient preview error")
                DirectHostPushWatcher.MUTED_CHATS_PATH -> json("""{"chats":[]}""")
                DirectHostPushWatcher.QUIET_TURNS_PATH -> json("""{"turn":{"quiet":false}}""")
                else -> json("""{"waiting":[],"rings":[],"cards":[]}""")
            }
        }
        val watcher = DirectHostPushWatcher(
            dashboard = dashboard,
            activeProfile = { "default" },
            isSignedIn = { true },
            memory = DirectPollMemory(store),
            onAlert = { announced += it },
            readReplyCursor = { store.directReplyCursors[it] },
            writeReplyCursor = { k, v -> store.directReplyCursors = store.directReplyCursors + (k to v) },
        )

        // 1. Transient preview transport error must NOT advance cursor past 100.0.
        assertEquals(0, watcher.pollOnce())
        assertEquals(100.0, store.directReplyCursors["default"]!!, 0.0001)

        // 2. HTTP 200 omitting "tool-only" (no visible messages) must NOT block "c1" at t=150.0.
        previewsJson = """{"sessions":{"c1":{"role":"user","text":"hi","at":150.0}}}"""
        assertEquals(0, watcher.pollOnce())
        assertEquals(150.0, store.directReplyCursors["default"]!!, 0.0001)

        // 3. Assistant replies within the SAME timestamp tick (t=150.0, message_count=3) -> still announced!
        sessionsJson = """{"sessions":[{"id":"tool-only","title":"Tool","profile":"default","message_count":2,"last_active":140.0},{"id":"c1","title":"Chat","profile":"default","message_count":3,"last_active":150.0}]}"""
        previewsJson = """{"sessions":{"c1":{"role":"assistant","text":"Hello back!","at":150.0}}}"""
        assertEquals(1, watcher.pollOnce())
        assertEquals("Hello back!", announced.single().body)
    }

    @Test
    fun `isSilentBody matches exact SILENT token without suppressing normal sentences ending in SILENT`() {
        assertTrue(DirectHostPushWatcher.isSilentBody("[SILENT]"))
        assertTrue(DirectHostPushWatcher.isSilentBody("  [silent]  "))
        assertFalse(DirectHostPushWatcher.isSilentBody("Use the token [SILENT]"))
        assertFalse(DirectHostPushWatcher.isSilentBody("Normal reply"))
    }

    @Test
    fun `parseWaitingAlerts honors decision push_answers=false and raw untrimmed command`() {
        val alerts = DirectHostPushWatcher.parseWaitingAlerts(
            json(
                """
                {
                  "waiting": [
                    {
                      "id": "w1",
                      "kind": "approval",
                      "command": "echo hi\n",
                      "decision": {"kind": "approval", "push_answers": false}
                    }
                  ]
                }
                """.trimIndent(),
            ),
            "default",
        )
        val alert = alerts.single()
        assertEquals("echo hi\n", alert.command)
        assertFalse(alert.allowsPushAnswers)
    }

    @Test
    fun `issue 187 - throwing onAlert isolates failures across feeds, stops failing feed, and retries unclaimed alerts`() = runBlocking {
        val nowSeconds = System.currentTimeMillis() / 1000.0
        val memory = DirectPollMemory(InMemoryPushStore())
        val empty = json("""{"rings":[],"sessions":[],"approvals":[]}""")
        val feeds = mutableMapOf(
            DirectHostPushWatcher.FEED_REPORTS_PATH to json("""{"reports":[{"id":"r_0000000000000001","feed":"f_000000000001","feed_name":"CI","at":${nowSeconds - 60},"title":"Seed","severity":"info","read":false}]}"""),
            FeedsApi.PATH to json("""{"feeds":[{"id":"f_000000000001","name":"CI","push":"notify"}]}"""),
            DirectHostPushWatcher.WORKSTREAMS_PATH to json("""{"ok":true,"work":[{"ref":"W9","title":"Nightly","status":"working","session_id":"ws-9"}]}"""),
        )
        val failingIds = mutableSetOf(
            "wait:default:apr-2", "reply:default:rep-187", "pulse:card-187",
            "roominvite:lnk-187:room-187", "feedreport:f_000000000001:r_0000000000000187", "workstream:default:W9:done:1700000200000",
        )
        val expectedRetryIds = failingIds + "wait:default:apr-3"
        val attempted = mutableListOf<String>()
        val announced = mutableListOf<String>()
        val watcher = DirectHostPushWatcher(
            dashboard = DashboardRequest { _, path, _, _, _ -> feeds[path] ?: empty },
            activeProfile = { "default" }, isSignedIn = { true }, memory = memory,
            onAlert = { alert ->
                attempted += alert.id
                if (alert.id in failingIds) throw IOException("post failed: ${alert.id}")
                announced += alert.id
            },
        )

        assertEquals(0, watcher.pollOnce()) // seed feed reports + active workstream

        feeds[DirectHostPushWatcher.WAITING_PATH] = json("""{"waiting":[{"id":"apr-1","kind":"approval","title":"A1","summary":"s1"},{"id":"apr-2","kind":"approval","title":"A2","summary":"s2"},{"id":"apr-3","kind":"approval","title":"A3","summary":"s3"}],"replies":[{"id":"rep-187","kind":"reply","session_id":"s-2","text":"Legacy"}]}""")
        feeds[DirectHostPushWatcher.PULSE_FEED_PATH] = json("""{"cards":[{"id":"card-187","kind":"noticed","level":"push","title":"Pulse","news":"News"}]}""")
        feeds[DirectHostPushWatcher.ROOM_INVITES_PATH] = json("""{"invites":[{"link":"lnk-187","room_id":"room-187","name":"Ops","from":"Alex","status":"waiting"}]}""")
        feeds[DirectHostPushWatcher.FEED_REPORTS_PATH] = json("""{"reports":[{"id":"r_0000000000000187","feed":"f_000000000001","feed_name":"CI","at":$nowSeconds,"title":"Alert","severity":"warning","read":false}]}""")
        feeds[DirectHostPushWatcher.WORKSTREAMS_PATH] = json("""{"ok":true,"work":[{"ref":"W9","title":"Nightly","status":"done","result":"Passed","session_id":"ws-9","updated_at":1700000200.0}]}""")
        feeds[DirectHostPushWatcher.LINK_ASKS_PATH] = json("""{"asks":[{"id":"ask-187","name":"Sam","asked":"Ping?","profile":"default","status":"held"}]}""")

        assertEquals(2, watcher.pollOnce())
        assertEquals(listOf("wait:default:apr-1", "linkask:ask-187"), announced)
        assertFalse("wait:default:apr-3" in attempted)
        expectedRetryIds.forEach { assertFalse(it, memory.hasSeen(it)) }

        failingIds.clear()
        assertEquals(7, watcher.pollOnce())
        assertEquals(expectedRetryIds + setOf("wait:default:apr-1", "linkask:ask-187"), announced.toSet())
        assertEquals(9, announced.size)
        assertEquals(0, watcher.pollOnce())
    }

    @Test
    fun `issue 187 - start loop and checkNow survive pollOnce exceptions while cancellation propagates`() = runBlocking {
        val dashboard = DashboardRequest { _, path, _, _, _ ->
            if (path == DirectHostPushWatcher.WAITING_PATH) json("""{"waiting":[{"id":"apr-loop","kind":"approval","title":"Ok","summary":"Polling"}]}""")
            else json("""{"rings":[],"cards":[],"sessions":[]}""")
        }
        fun watcher(profile: () -> String = { "default" }, onAlert: (DirectAlert) -> Unit = {}) = DirectHostPushWatcher(
            dashboard = dashboard, activeProfile = profile, isSignedIn = { true },
            memory = DirectPollMemory(), onAlert = onAlert, pollIntervalMs = { 10L }, maxBackoffMs = 20L,
        )
        var calls = 0
        val delivered = CompletableDeferred<DirectAlert>()
        val loopWatcher = watcher(profile = { if (++calls == 1) error("transient") else "default" }, onAlert = { delivered.complete(it) })
        val scope = CoroutineScope(coroutineContext + Job())
        try {
            loopWatcher.start(scope)
            assertEquals("wait:default:apr-loop", withTimeout(5_000L) { delivered.await().id })
            assertTrue(loopWatcher.isRunning && calls >= 2)
            loopWatcher.stop()
            assertFalse(loopWatcher.isRunning)

            var checkRan = false
            watcher(profile = { checkRan = true; error("checkNow boom") }).checkNow(scope)
            withTimeout(5_000L) { scope.coroutineContext[Job]!!.children.forEach { it.join() } }
            assertTrue(checkRan && scope.coroutineContext[Job]!!.isActive)
        } finally {
            loopWatcher.stop()
            scope.cancel()
        }
        assertTrue(runCatching { watcher(onAlert = { throw CancellationException("cancelled") }).pollOnce() }.exceptionOrNull() is CancellationException)
    }

    /** Issue #208: a loop watcher whose `/waiting` reads record the virtual time of each sweep. */
    private fun TestScope.cadenceWatcher(
        sweeps: MutableList<Long>,
        fail: () -> Boolean = { false },
        rings: MutableList<Long>? = null,
        interval: () -> Long,
    ) = DirectHostPushWatcher(
        dashboard = DashboardRequest { _, path, _, _, _ ->
            if (path == DirectHostPushWatcher.WAITING_PATH) {
                sweeps += testScheduler.currentTime
            }
            if (path == DirectHostPushWatcher.RINGS_PATH) rings?.add(testScheduler.currentTime)
            if (fail()) throw IOException("offline")
            JsonObject(emptyMap())
        },
        activeProfile = { "default" },
        isSignedIn = { true },
        memory = DirectPollMemory(),
        onAlert = {},
        pollIntervalMs = interval,
        ringsPollIntervalMs = { 20_000L },
        clock = { testScheduler.currentTime },
    )

    @Test
    fun `issue 208 - off screen with the socket up sweeps every 5 min, on screen every 20 s`() = runTest {
        val background = mutableListOf<Long>()
        val bg = cadenceWatcher(background) { directPollIntervalMs(false, socketConnected = true, powerSave = false, metered = false) }
        bg.start(backgroundScope)
        advanceTimeBy(20_001L)
        assertEquals(listOf(0L), background)
        advanceTimeBy(280_000L)
        assertEquals(listOf(0L, 300_000L), background)
        bg.stop()

        val foreground = mutableListOf<Long>()
        val fg = cadenceWatcher(foreground) { directPollIntervalMs(true, socketConnected = true, powerSave = false, metered = false) }
        val t0 = testScheduler.currentTime
        fg.start(backgroundScope)
        advanceTimeBy(40_001L)
        assertEquals(listOf(t0, t0 + 20_000L, t0 + 40_000L), foreground)
        fg.stop()
    }

    @Test
    fun `issue 208 - wake ends a background wait at once and the next wait takes the new interval`() = runTest {
        var onScreen = false
        val sweeps = mutableListOf<Long>()
        val watcher = cadenceWatcher(sweeps) { directPollIntervalMs(onScreen, socketConnected = true, powerSave = false, metered = false) }
        watcher.start(backgroundScope)
        advanceTimeBy(60_000L)
        onScreen = true
        // Repeated wakes (a flapping socket, several activities starting) are conflated: one sweep.
        watcher.wake()
        watcher.wake()
        watcher.wake()
        runCurrent()
        assertEquals(listOf(0L, 60_000L), sweeps)
        advanceTimeBy(20_001L)
        assertEquals(listOf(0L, 60_000L, 80_000L), sweeps)
        watcher.stop()
    }

    @Test
    fun `issue 208 - fresh start with wakeIfRunning sweeps once while already-running start wakes`() = runTest {
        var onScreen = false
        val sweeps = mutableListOf<Long>()
        val watcher = cadenceWatcher(sweeps) { directPollIntervalMs(onScreen, socketConnected = true, powerSave = false, metered = false) }
        watcher.start(backgroundScope, wakeIfRunning = true)
        runCurrent()
        assertEquals(listOf(0L), sweeps)

        advanceTimeBy(60_000L)
        onScreen = true
        watcher.start(backgroundScope, wakeIfRunning = true)
        runCurrent()
        assertEquals(listOf(0L, 60_000L), sweeps)
        advanceTimeBy(20_001L)
        assertEquals(listOf(0L, 60_000L, 80_000L), sweeps)
        watcher.stop()
    }

    @Test
    fun `issue 208 - a wake from before start does not make a second sweep at start`() = runTest {
        val sweeps = mutableListOf<Long>()
        val watcher = cadenceWatcher(sweeps) { DirectHostPushWatcher.DEFAULT_POLL_INTERVAL_MS }
        watcher.wake()
        watcher.start(backgroundScope)
        advanceTimeBy(20_000L)
        assertEquals(listOf(0L), sweeps)
        advanceTimeBy(1L)
        assertEquals(listOf(0L, 20_000L), sweeps)
        watcher.stop()
    }

    @Test
    fun `issue 208 - failures back off from the base, capped at the larger of the cap and the base`() = runTest {
        val onScreen = mutableListOf<Long>()
        val fg = cadenceWatcher(onScreen, fail = { true }) { DirectHostPushWatcher.DEFAULT_POLL_INTERVAL_MS }
        fg.start(backgroundScope)
        advanceTimeBy(280_001L)
        assertEquals(listOf(0L, 40_000L, 120_000L, 280_000L), onScreen)
        fg.stop()

        val t0 = testScheduler.currentTime
        val offScreen = mutableListOf<Long>()
        val rings = mutableListOf<Long>()
        val bg = cadenceWatcher(offScreen, fail = { true }, rings = rings) { DirectHostPushWatcher.BACKGROUND_CONNECTED_POLL_INTERVAL_MS }
        bg.updateCallsEnabled("default", true)
        bg.start(backgroundScope)
        advanceTimeBy(600_001L)
        assertEquals(listOf(t0, t0 + 300_000L, t0 + 600_000L), offScreen)
        assertEquals(offScreen, rings)
        bg.stop()

        assertEquals(DirectHostPushWatcher.DEFAULT_POLL_INTERVAL_MS, cadenceWatcher(mutableListOf()) { error("binder died") }.nextDelayMs())
        assertEquals(DirectHostPushWatcher.DEFAULT_POLL_INTERVAL_MS, cadenceWatcher(mutableListOf()) { 0L }.nextDelayMs())
    }

    @Test
    fun `issue 208 - per-profile 404 does not poison other profiles or sessions`() = runBlocking {
        var nowMs = 1_000L
        var sessionAt = 200.0
        val hits = mutableListOf<Pair<String, String>>()
        val dashboard = DashboardRequest { _, path, profile, _, _ ->
            hits += path to profile
            when {
                profile == "bot-off" && path in setOf(
                    DirectHostPushWatcher.WAITING_PATH,
                    DirectHostPushWatcher.WORKSTREAMS_PATH,
                    DirectHostPushWatcher.LATEST_PREVIEW_PATH,
                ) -> throw DashboardHttpException(404, "Plugin not found")
                path == DirectHostPushWatcher.PROFILE_SESSIONS_PATH && profile == "bot-off" ->
                    json("""{"sessions":[{"id":"s1","profile":"bot-off","title":"Chat","last_active":$sessionAt,"message_count":2}]}""")
                path == DirectHostPushWatcher.WAITING_PATH -> json("""{"waiting":[],"replies":[],"now":200.0}""")
                else -> json("""{"work":[],"cards":[],"rings":[]}""")
            }
        }
        val watcher = DirectHostPushWatcher(
            dashboard = dashboard, activeProfile = { "default" }, isSignedIn = { true },
            memory = DirectPollMemory(), onAlert = {},
            ringProfiles = { listOf("default", "bot-off", "bot-on") },
            unsupportedBackoffMs = 60_000L, clock = { nowMs },
        )

        watcher.pollOnce()
        assertEquals(listOf("default", "bot-off", "bot-on"), hits.filter { it.first == DirectHostPushWatcher.WAITING_PATH }.map { it.second })
        assertEquals(listOf("default", "bot-off", "bot-on"), hits.filter { it.first == DirectHostPushWatcher.WORKSTREAMS_PATH }.map { it.second })

        // Sweep 2 advances bot-off's session so LATEST_PREVIEW_PATH 404s; default/bot-on keep polling,
        // and PROFILE_SESSIONS_PATH stays supported for bot-off on sweep 3 while LATEST_PREVIEW_PATH backs off.
        hits.clear(); nowMs += 20_000L; sessionAt = 250.0
        watcher.pollOnce()
        assertEquals(listOf("default", "bot-on"), hits.filter { it.first == DirectHostPushWatcher.WAITING_PATH }.map { it.second })
        assertEquals(listOf("default", "bot-on"), hits.filter { it.first == DirectHostPushWatcher.WORKSTREAMS_PATH }.map { it.second })
        assertTrue((DirectHostPushWatcher.LATEST_PREVIEW_PATH to "bot-off") in hits)

        hits.clear(); nowMs += 10_000L; sessionAt = 300.0
        watcher.pollOnce()
        assertTrue((DirectHostPushWatcher.PROFILE_SESSIONS_PATH to "bot-off") in hits)
        assertFalse((DirectHostPushWatcher.LATEST_PREVIEW_PATH to "bot-off") in hits)

        hits.clear(); watcher.resetBackoff(); watcher.pollOnce()
        assertTrue((DirectHostPushWatcher.WAITING_PATH to "bot-off") in hits)
    }

    @Test
    fun `issue 208 - pollWaitingOnly hits only waiting when active and falls back to sessions on 404`() = runBlocking {
        val paths = mutableListOf<String>()
        var waiting404 = false
        val watcher = DirectHostPushWatcher(
            dashboard = DashboardRequest { _, path, _, _, _ ->
                paths += path
                if (path == DirectHostPushWatcher.WAITING_PATH) {
                    if (waiting404) throw DashboardHttpException(404, "Not found")
                    json("""{"waiting":[],"replies":[],"now":1000.0}""")
                } else json("""{"sessions":[]}""")
            },
            activeProfile = { "default" }, isSignedIn = { true }, memory = DirectPollMemory(), onAlert = {},
        )
        watcher.pollWaitingOnly("default")
        assertEquals(listOf(DirectHostPushWatcher.WAITING_PATH), paths)

        paths.clear(); waiting404 = true
        watcher.pollWaitingOnly("default")
        assertEquals(listOf(DirectHostPushWatcher.WAITING_PATH, DirectHostPushWatcher.PROFILE_SESSIONS_PATH), paths)
    }

    @Test
    fun `issue 208 - mixed-case calls cache preserves casing, prunes removed profiles, expires TTL, and beats in-flight reads`() = runBlocking {
        var nowMs = 1_000L
        var roster = listOf("default", "Atlas")
        val ringProfilesSeen = mutableListOf<String>()
        val alerts = mutableListOf<DirectAlert>()
        val ringRowJson = """{"rings":[{"id":"a1b2c3d4e5f6a7b8c9d0e1f2","kind":"done","state":"ringing","at":1800000000.0,"changed":1800000000.0}],"now":1800000005.0}"""
        val gateStarted = CompletableDeferred<Unit>()
        val gateRelease = CompletableDeferred<Unit>()
        var blockNextCallsStatus = false

        lateinit var watcher: DirectHostPushWatcher
        watcher = DirectHostPushWatcher(
            dashboard = DashboardRequest { _, path, profile, _, _ ->
                when (path) {
                    DirectHostPushWatcher.RINGS_PATH -> {
                        ringProfilesSeen += profile
                        if (profile == "Atlas") json(ringRowJson) else json("""{"rings":[],"now":1800000005.0}""")
                    }
                    DirectHostPushWatcher.WAITING_PATH -> json("""{"waiting":[],"replies":[],"now":1800000005.0}""")
                    else -> json("""{"cards":[],"work":[]}""")
                }
            },
            activeProfile = { "default" }, isSignedIn = { true }, memory = DirectPollMemory(),
            onAlert = { alerts += it },
            ringProfiles = { roster },
            clock = { nowMs },
            callsStatus = { p ->
                if (blockNextCallsStatus && p == "Atlas") {
                    gateStarted.complete(Unit)
                    gateRelease.await()
                }
                HermesCallsStatus(paired = false, settings = HermesCallSettings(enabled = p == "Atlas"))
            },
        )

        // Mixed-case "Atlas" rings once in pollOnce and does NOT double-ring or lowercase in pollRingsOnly.
        assertEquals(1, watcher.pollOnce())
        assertEquals(0, watcher.pollRingsOnly())
        assertEquals(listOf("Atlas", "Atlas"), ringProfilesSeen)
        assertEquals(1, alerts.size)

        // Past TTL: pollRingsOnly skips stale cached entry until next full sweep refreshes it.
        ringProfilesSeen.clear()
        nowMs += DirectHostPushWatcher.CALLS_STATUS_CACHE_MS
        assertEquals(0, watcher.pollRingsOnly())
        assertTrue(ringProfilesSeen.isEmpty())

        // In-flight ringsGateAllows returning enabled=true cannot overwrite updateCallsEnabled("Atlas", false).
        blockNextCallsStatus = true
        val inFlight = async { watcher.ringsGateAllows("Atlas", nowMs) }
        gateStarted.await()
        watcher.updateCallsEnabled("Atlas", enabled = false)
        gateRelease.complete(Unit)
        assertTrue(inFlight.await())
        assertEquals(0, watcher.pollRingsOnly())
        assertTrue(ringProfilesSeen.isEmpty())

        // Removed profile is pruned from callsStatusCache on next full sweep.
        blockNextCallsStatus = false
        watcher.updateCallsEnabled("Atlas", enabled = true)
        roster = listOf("default")
        nowMs += DirectHostPushWatcher.RINGS_PROFILES_REFRESH_MS
        watcher.pollOnce()
        ringProfilesSeen.clear()
        assertEquals(0, watcher.pollRingsOnly())
        assertTrue(ringProfilesSeen.isEmpty())
    }

    @Test
    fun `issue 208 - lastFullSweepElapsedMs ignores failed sweeps and mid-flight clearReplyCursors`() = runBlocking {
        var nowMs = 50_000L
        var fail = true
        var clearDuringPoll = false
        lateinit var watcher: DirectHostPushWatcher
        watcher = DirectHostPushWatcher(
            dashboard = DashboardRequest { _, _, _, _, _ ->
                if (clearDuringPoll) { clearDuringPoll = false; watcher.clearReplyCursors() }
                if (fail) throw IOException("offline")
                json("""{"waiting":[],"replies":[],"now":100.0,"cards":[],"work":[]}""")
            },
            activeProfile = { "default" }, isSignedIn = { true }, memory = DirectPollMemory(), onAlert = {},
            clock = { nowMs },
        )

        // Offline failure leaves lastFullSweepElapsedMs unset so JobScheduler can still recover.
        watcher.pollOnce()
        assertEquals(0L, watcher.lastFullSweepElapsedMs)

        // Successful sweep stamps lastFullSweepElapsedMs.
        fail = false; nowMs = 60_000L
        watcher.pollOnce()
        assertEquals(60_000L, watcher.lastFullSweepElapsedMs)

        // Dashboard switch (clearReplyCursors) mid-sweep leaves lastFullSweepElapsedMs reset to 0L.
        clearDuringPoll = true; nowMs = 70_000L
        watcher.pollOnce()
        assertEquals(0L, watcher.lastFullSweepElapsedMs)
    }

    @Test
    fun `issue 208 - callsStatus backs off on 404, caches per profile, and drives rings-only ticks`() = runTest {
        var statusMode = "404"
        var callsStatusFetches = 0
        val waitingTimes = mutableListOf<Long>()
        val ringTimes = mutableListOf<Long>()
        val watcher = DirectHostPushWatcher(
            dashboard = DashboardRequest { _, path, _, _, _ ->
                when (path) {
                    DirectHostPushWatcher.WAITING_PATH -> {
                        waitingTimes += testScheduler.currentTime
                        json("""{"waiting":[],"replies":[],"now":${testScheduler.currentTime / 1000.0 + 100.0}}""")
                    }
                    DirectHostPushWatcher.RINGS_PATH -> {
                        ringTimes += testScheduler.currentTime
                        json("""{"rings":[],"now":${testScheduler.currentTime / 1000.0 + 100.0}}""")
                    }
                    else -> json("""{"cards":[],"work":[]}""")
                }
            },
            activeProfile = { "default" }, isSignedIn = { true }, memory = DirectPollMemory(), onAlert = {},
            pollIntervalMs = { DirectHostPushWatcher.BACKGROUND_CONNECTED_POLL_INTERVAL_MS },
            ringsPollIntervalMs = { DirectHostPushWatcher.DEFAULT_POLL_INTERVAL_MS },
            clock = { testScheduler.currentTime },
            callsStatus = {
                callsStatusFetches += 1
                if (statusMode == "404") throw DashboardHttpException(404, "Not found")
                HermesCallsStatus(paired = false, settings = HermesCallSettings(enabled = statusMode == "on"))
            },
        )

        // 404 on GET /calls backs off across subsequent sweeps; zero rings ticks.
        watcher.start(backgroundScope)
        advanceTimeBy(20_000L)
        watcher.wake(); runCurrent()
        assertEquals(1, callsStatusFetches)
        assertTrue(ringTimes.isEmpty())

        // After resetBackoff, disabled callsStatus caches for 5 min with zero rings ticks.
        statusMode = "off"
        watcher.resetBackoff(); watcher.wake(); runCurrent()
        advanceTimeBy(40_000L)
        assertEquals(2, callsStatusFetches)
        assertTrue(ringTimes.isEmpty())

        // Enabling via settings updates cache, clears 404 backoff, auto-wakes, and runs 20 s rings-only ticks.
        statusMode = "on"
        watcher.updateCallsEnabled("default", enabled = true)
        runCurrent()
        advanceTimeBy(60_001L)
        assertEquals(listOf(0L, 20_000L, 20_000L, 60_000L), waitingTimes)
        assertEquals(listOf(60_000L, 80_000L, 100_000L, 120_000L), ringTimes)
        assertEquals(2, callsStatusFetches)
        watcher.stop()
    }

    @Test
    fun `background wait refreshes aged callsStatus cache at expiry instead of sleeping blind`() = runTest {
        var foreground = true
        var callsEnabled = true
        var callsStatusFetches = 0
        val waitingTimes = mutableListOf<Long>()
        val ringTimes = mutableListOf<Long>()
        val watcher = DirectHostPushWatcher(
            dashboard = DashboardRequest { _, path, _, _, _ ->
                when (path) {
                    DirectHostPushWatcher.WAITING_PATH -> {
                        waitingTimes += testScheduler.currentTime
                        json("""{"waiting":[],"replies":[],"now":${testScheduler.currentTime / 1000.0 + 100.0}}""")
                    }
                    DirectHostPushWatcher.RINGS_PATH -> {
                        ringTimes += testScheduler.currentTime
                        json("""{"rings":[],"now":${testScheduler.currentTime / 1000.0 + 100.0}}""")
                    }
                    else -> json("""{"cards":[],"work":[]}""")
                }
            },
            activeProfile = { "default" }, isSignedIn = { true }, memory = DirectPollMemory(), onAlert = {},
            pollIntervalMs = {
                if (foreground) DirectHostPushWatcher.DEFAULT_POLL_INTERVAL_MS
                else DirectHostPushWatcher.BACKGROUND_CONNECTED_POLL_INTERVAL_MS
            },
            ringsPollIntervalMs = { DirectHostPushWatcher.DEFAULT_POLL_INTERVAL_MS },
            clock = { testScheduler.currentTime },
            elapsedClock = { testScheduler.currentTime },
            callsStatus = {
                callsStatusFetches += 1
                HermesCallsStatus(paired = false, settings = HermesCallSettings(enabled = callsEnabled))
            },
        )

        // Foreground for 4m40s: callsStatus is cached from t=0 and still valid at t=280s.
        watcher.start(backgroundScope)
        runCurrent()
        advanceTimeBy(260_000L)
        runCurrent()
        assertEquals(1, callsStatusFetches)

        // Switch to background just before the 280s sweep so a 5-min wait starts with 20s left on the cache.
        foreground = false
        advanceTimeBy(20_000L)
        runCurrent()
        assertEquals(1, callsStatusFetches)

        // Cache expires at t=300s: watcher must refresh GET /calls and keep polling /calls/rings every 20s.
        ringTimes.clear()
        advanceTimeBy(60_000L)
        runCurrent()
        assertEquals(2, callsStatusFetches)
        assertEquals(listOf(300_000L, 320_000L, 340_000L), ringTimes)

        // Disabled calls keep the full 5-min background sleep with no extra GET /calls or /calls/rings.
        callsEnabled = false
        waitingTimes.clear()
        advanceTimeBy(260_000L) // Full sweep at 580s, disabled status learned on the 600s tick.
        runCurrent()
        assertEquals(3, callsStatusFetches)
        assertEquals(listOf(580_000L), waitingTimes)
        ringTimes.clear()
        advanceTimeBy(279_000L) // Still before the 880s sweep.
        runCurrent()
        assertEquals(3, callsStatusFetches)
        assertTrue(ringTimes.isEmpty())
        watcher.stop()
    }

    @Test
    fun `background wait refreshes callsStatus when cache expires during a rings request and backs off on failed refresh`() = runTest {
        var failCallsStatus = false
        var callsStatusFetches = 0
        var ringDelayMs = 0L
        val ringTimes = mutableListOf<Long>()
        val watcher = DirectHostPushWatcher(
            dashboard = DashboardRequest { _, path, _, _, _ ->
                when (path) {
                    DirectHostPushWatcher.WAITING_PATH -> json("""{"waiting":[],"replies":[],"now":${testScheduler.currentTime / 1000.0 + 100.0}}""")
                    DirectHostPushWatcher.RINGS_PATH -> {
                        if (ringDelayMs > 0L) delay(ringDelayMs)
                        ringTimes += testScheduler.currentTime
                        json("""{"rings":[],"now":${testScheduler.currentTime / 1000.0 + 100.0}}""")
                    }
                    else -> json("""{"cards":[],"work":[]}""")
                }
            },
            activeProfile = { "default" }, isSignedIn = { true }, memory = DirectPollMemory(), onAlert = {},
            pollIntervalMs = { DirectHostPushWatcher.BACKGROUND_CONNECTED_POLL_INTERVAL_MS },
            ringsPollIntervalMs = { DirectHostPushWatcher.DEFAULT_POLL_INTERVAL_MS },
            clock = { testScheduler.currentTime },
            elapsedClock = { testScheduler.currentTime },
            callsStatus = {
                callsStatusFetches += 1
                if (failCallsStatus) null else HermesCallsStatus(paired = false, settings = HermesCallSettings(enabled = true))
            },
        )

        // Start in background at t=0, then wake at t=279.5s so cacheRemainingMs (20.5s) > ringsInterval (20s).
        watcher.start(backgroundScope)
        runCurrent()
        assertEquals(1, callsStatusFetches)

        advanceTimeBy(279_500L)
        runCurrent()
        watcher.wake()
        runCurrent()
        assertEquals(1, callsStatusFetches)

        // Next rings tick runs at t=299.5s and takes 600ms, so cache expires at t=300.0s during the request.
        ringTimes.clear()
        ringDelayMs = 600L
        advanceTimeBy(22_000L)
        runCurrent()
        assertEquals(1, callsStatusFetches)
        assertEquals(listOf(300_100L), ringTimes)

        ringDelayMs = 0L
        advanceTimeBy(20_000L)
        assertEquals(2, callsStatusFetches)
        assertEquals(listOf(300_100L, 320_100L), ringTimes)

        failCallsStatus = true
        advanceTimeBy(320_000L)
        assertEquals(3, callsStatusFetches)
        ringTimes.clear()
        advanceTimeBy(237_000L) // Just before the 879.5s sweep.
        runCurrent()
        assertEquals(3, callsStatusFetches)
        assertTrue(ringTimes.isEmpty())
        watcher.stop()
    }

    @Test
    fun `staggered expiries refresh only due profiles and leave full sweeps on schedule`() = runTest {
        val requests = mutableListOf<Pair<Long, String>>()
        val sweeps = mutableListOf<Long>()
        val rings = mutableListOf<String>()
        val watcher = DirectHostPushWatcher(
            dashboard = DashboardRequest { _, path, profile, _, _ ->
                if (path == DirectHostPushWatcher.WAITING_PATH && profile == "default") sweeps += testScheduler.currentTime
                if (path == DirectHostPushWatcher.RINGS_PATH) rings += profile
                json("""{"waiting":[],"rings":[],"now":100}""")
            },
            activeProfile = { "default" }, isSignedIn = { true }, memory = DirectPollMemory(), onAlert = {},
            ringProfiles = { listOf("default", "Atlas", "Gone") },
            pollIntervalMs = { 300_000L }, ringsPollIntervalMs = { 20_000L },
            clock = { testScheduler.currentTime }, elapsedClock = { testScheduler.currentTime },
            callsStatus = { profile ->
                requests += testScheduler.currentTime to profile
                if (profile == "Gone") throw DashboardHttpException(404, "Not found")
                HermesCallsStatus(paired = false, settings = HermesCallSettings(enabled = true))
            },
        )
        watcher.updateCallsEnabled("default", true)
        watcher.updateCallsEnabled("Gone", true)
        advanceTimeBy(45_000L)
        watcher.updateCallsEnabled("Atlas", true)
        advanceTimeBy(200_000L)
        watcher.start(backgroundScope)
        advanceTimeBy(300_000L)
        assertEquals(listOf(245_000L), sweeps)
        assertEquals(listOf(305_000L to "default", 305_000L to "Gone", 345_000L to "Atlas"), requests)
        assertEquals(3, rings.count { it == "Gone" })
        assertEquals(15, rings.count { it == "Atlas" })
        runCurrent()
        assertEquals(listOf(245_000L, 545_000L), sweeps)
        watcher.stop()
    }

    @Test
    fun `sign-out or dashboard switch during refresh prevents stale rings`() = runTest {
        for (signOut in listOf(true, false)) {
            var signedIn = true
            var currentProfile = "default"
            val rings = mutableListOf<String>()
            lateinit var watcher: DirectHostPushWatcher
            watcher = DirectHostPushWatcher(
                dashboard = DashboardRequest { _, path, profile, _, _ ->
                    if (path == DirectHostPushWatcher.RINGS_PATH) rings += profile
                    json("""{"waiting":[],"rings":[],"now":100}""")
                },
                activeProfile = { currentProfile }, isSignedIn = { signedIn }, memory = DirectPollMemory(), onAlert = {},
                pollIntervalMs = { 300_000L }, ringsPollIntervalMs = { 20_000L },
                clock = { testScheduler.currentTime }, elapsedClock = { testScheduler.currentTime },
                callsStatus = {
                    if (signOut) signedIn = false else if (it == "default") {
                        currentProfile = "Atlas"
                        watcher.clearReplyCursors()
                    }
                    HermesCallsStatus(paired = false, settings = HermesCallSettings(enabled = true))
                },
            )
            watcher.updateCallsEnabled("default", true)
            advanceTimeBy(290_000L)
            watcher.start(backgroundScope)
            advanceTimeBy(21_000L)
            assertEquals(if (signOut) listOf("default") else listOf("default", "Atlas"), rings)
            watcher.stop()
        }
    }

    @Test
    fun `status expiring during a full sweep refreshes on the next tick despite another profile changing`() = runTest {
        val rings = mutableListOf<Pair<Long, String>>()
        val refreshes = mutableListOf<String>()
        lateinit var watcher: DirectHostPushWatcher
        watcher = DirectHostPushWatcher(
            dashboard = DashboardRequest { _, path, profile, _, _ ->
                if (path == DirectHostPushWatcher.RINGS_PATH) {
                    rings += testScheduler.currentTime to profile
                    if (rings.size == 1) delay(2_000L)
                }
                json("""{"waiting":[],"rings":[],"now":100}""")
            },
            activeProfile = { "default" }, isSignedIn = { true }, memory = DirectPollMemory(), onAlert = {},
            pollIntervalMs = { 300_000L }, ringsPollIntervalMs = { 20_000L }, clock = { testScheduler.currentTime },
            callsStatus = {
                refreshes += it
                watcher.updateCallsEnabled("Atlas", false)
                HermesCallsStatus(paired = false, settings = HermesCallSettings(enabled = true))
            },
        )
        watcher.updateCallsEnabled("default", true)
        advanceTimeBy(299_000L)
        watcher.start(backgroundScope)
        advanceTimeBy(43_000L)
        assertEquals(listOf("default"), refreshes)
        assertEquals(listOf(299_000L, 321_000L, 341_000L), rings.map { it.first })
        watcher.stop()
    }

    @Test
    fun `unsupported calls status from a previous dashboard cannot suppress the new one`() = runTest {
        val release = CompletableDeferred<Unit>()
        var attempts = 0
        val watcher = DirectHostPushWatcher(
            dashboard = DashboardRequest { _, _, _, _, _ -> JsonObject(emptyMap()) },
            activeProfile = { "default" }, isSignedIn = { true }, memory = DirectPollMemory(), onAlert = {},
            clock = { testScheduler.currentTime },
            callsStatus = {
                if (++attempts == 1) {
                    release.await()
                    throw DashboardHttpException(404, "Not found")
                }
                HermesCallsStatus(paired = false, settings = HermesCallSettings(enabled = true))
            },
        )
        val old = async { watcher.ringsGateAllows("default") }
        runCurrent()
        watcher.clearReplyCursors()
        release.complete(Unit)
        assertFalse(old.await())
        assertTrue(watcher.ringsGateAllows("default"))
        assertEquals(2, attempts)
    }

    @Test
    fun `late rings 404 cannot suppress the same profile on a new dashboard`() = runTest {
        var attempts = 0
        val release = CompletableDeferred<Unit>()
        val watcher = DirectHostPushWatcher(
            dashboard = DashboardRequest { _, _, _, _, _ ->
                if (++attempts == 1) {
                    release.await()
                    throw DashboardHttpException(404, "Not found")
                }
                json("""{"rings":[],"now":100}""")
            },
            activeProfile = { "default" }, isSignedIn = { true }, memory = DirectPollMemory(), onAlert = {},
            clock = { testScheduler.currentTime },
        )
        val old = async { watcher.pollRingsOnce("default") }
        runCurrent()
        watcher.clearReplyCursors()
        release.complete(Unit)
        old.await()
        watcher.pollRingsOnce("default")
        assertEquals(2, attempts)
    }

    @Test
    fun `slow status refresh leaves other rings and waiting checks free and ends at the sweep deadline`() = runTest {
        val rings = mutableListOf<Long>()
        val waits = mutableListOf<Long>()
        var attempts = 0
        var cancelled = false
        val watcher = DirectHostPushWatcher(
            dashboard = DashboardRequest { _, path, profile, _, _ ->
                if (path == DirectHostPushWatcher.RINGS_PATH && profile == "Atlas") rings += testScheduler.currentTime
                if (path == DirectHostPushWatcher.WAITING_PATH && profile == "default") waits += testScheduler.currentTime
                json("""{"waiting":[],"rings":[],"now":100}""")
            },
            activeProfile = { "default" }, isSignedIn = { true }, memory = DirectPollMemory(), onAlert = {},
            ringProfiles = { listOf("default", "Atlas") },
            pollIntervalMs = { 60_000L }, ringsPollIntervalMs = { 20_000L }, clock = { testScheduler.currentTime },
            callsStatus = {
                if (++attempts == 1) {
                    // Blocking HTTP may finish after its coroutine has been cancelled.
                    withContext(NonCancellable) { delay(50_000L) }
                    cancelled = !currentCoroutineContext().isActive
                    throw DashboardHttpException(404, "Late response")
                }
                HermesCallsStatus(paired = false, settings = HermesCallSettings(enabled = true))
            },
        )
        watcher.updateCallsEnabled("default", true)
        advanceTimeBy(290_000L)
        watcher.updateCallsEnabled("Atlas", true)
        watcher.start(backgroundScope)
        advanceTimeBy(21_000L)
        val waiting = async { watcher.pollWaitingOnly("default") }
        runCurrent()
        assertTrue(waiting.isCompleted)
        advanceTimeBy(40_000L)
        assertEquals(listOf(290_000L, 310_000L, 330_000L, 350_000L), rings)
        assertEquals(listOf(290_000L, 311_000L, 350_000L), waits)
        assertEquals(2, attempts)
        advanceTimeBy(11_000L)
        assertTrue(cancelled)
        watcher.stop()
    }

    @Test
    fun `late or superseded status refresh does not duplicate a rings request`() = runTest {
        for ((latency, superseded) in listOf(2_000L to true, 19_900L to false, 25_000L to true)) {
            val start = testScheduler.currentTime
            val rings = mutableListOf<Long>()
            var attempts = 0
            val watcher = DirectHostPushWatcher(
                dashboard = DashboardRequest { _, path, _, _, _ ->
                    if (path == DirectHostPushWatcher.RINGS_PATH) rings += testScheduler.currentTime - start
                    json("""{"waiting":[],"rings":[],"now":100}""")
                },
                activeProfile = { "default" }, isSignedIn = { true }, memory = DirectPollMemory(), onAlert = {},
                pollIntervalMs = { 300_000L }, ringsPollIntervalMs = { 20_000L }, clock = { testScheduler.currentTime },
                callsStatus = {
                    if (++attempts == 1) delay(latency)
                    HermesCallsStatus(paired = false, settings = HermesCallSettings(enabled = true))
                },
            )
            watcher.updateCallsEnabled("default", true)
            advanceTimeBy(290_000L)
            watcher.start(backgroundScope)
            advanceTimeBy(21_000L)
            if (superseded) watcher.pollOnce("default")
            advanceTimeBy(25_000L)
            val expected = if (superseded) listOf(290_000L, 311_000L, 330_000L) else listOf(290_000L, 330_000L)
            assertEquals(expected, rings)
            watcher.stop()
        }
    }

    @Test
    fun `pollOnce refreshes capabilities once and reports all polled profiles and errors`() = runBlocking {
        var capChecks = 0
        var failWaiting = true
        var failCalls = false
        val sweeps = mutableListOf<Triple<List<String>, Boolean, String?>>()
        val watcher = DirectHostPushWatcher(
            dashboard = DashboardRequest { _, path, profile, _, _ ->
                if (failWaiting && profile == "chloe-fitness" && path == DirectHostPushWatcher.WAITING_PATH) throw DashboardHttpException(500, "boom")
                json("""{"waiting":[],"questions":[],"replies":[],"now":100,"cards":[]}""")
            },
            activeProfile = { "default" }, isSignedIn = { true }, memory = DirectPollMemory(), onAlert = {},
            callsAllowed = { true },
            callsStatus = { profile ->
                if (failCalls && profile == "chloe-fitness") throw DashboardHttpException(502, "bad gateway")
                HermesCallsStatus(paired = true, settings = HermesCallSettings(enabled = false))
            },
            ringProfiles = { listOf("default", "chloe-fitness") }, ensureCapabilities = { capChecks++ },
            onSweepStatus = { profiles, _, ok, err -> sweeps += Triple(profiles, ok, err) },
        )
        watcher.pollOnce()
        assertEquals(Triple(listOf("default", "chloe-fitness"), true, "chloe-fitness /api/plugins/conduit_push/waiting: HTTP 500"), sweeps.single())
        failWaiting = false
        failCalls = true
        watcher.resetBackoff()
        watcher.pollOnce()
        assertEquals(2, capChecks)
        assertEquals(Triple(listOf("default", "chloe-fitness"), true, "chloe-fitness /api/plugins/conduit_push/calls: HTTP 502"), sweeps.last())
        failCalls = false
        watcher.pollOnce()
        assertEquals(Triple(listOf("default", "chloe-fitness"), true, null), sweeps.last())
    }
}
