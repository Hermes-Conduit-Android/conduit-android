package app.conduit.android.data

import app.conduit.android.push.DashboardRequest
import app.conduit.android.push.DirectHostPushWatcher
import app.conduit.android.push.DirectPollMemory
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NeedsYouWorkstreamsTest {

    private fun json(raw: String): JsonObject =
        Json.parseToJsonElement(raw) as JsonObject

    @Test
    fun `parses workstream waiting rows with reason labels and revealsCard false`() {
        val response = json(
            """
            {
              "gateway_id": "gw-fallback",
              "gateways": {"device-abc": "gw-own"},
              "waiting": [
                {
                  "id": "w-int",
                  "kind": "workstream",
                  "work": "W3",
                  "reason": "interrupted",
                  "session_ids": ["ws-3"],
                  "title": "Refactor parser",
                  "summary": "Restart stopped the turn",
                  "at": 1700000300.0
                },
                {
                  "id": "w-scr",
                  "kind": "workstream",
                  "work": "W4",
                  "reason": "screen",
                  "session_ids": ["ws-4"],
                  "title": "Sign in to portal",
                  "summary": "2FA code required",
                  "at": 1700000200.0
                },
                {
                  "id": "w-ny",
                  "kind": "workstream",
                  "work": "W5",
                  "reason": "needs_you",
                  "session_ids": ["ws-5"],
                  "title": "Confirm deploy",
                  "at": 1700000100.0
                },
                {
                  "id": "w-future",
                  "kind": "workstream",
                  "work": "W6",
                  "reason": "some_new_plugin_reason",
                  "session_ids": ["ws-6"],
                  "title": "Future reason",
                  "at": 1700000050.0
                },
                {
                  "id": "w-no-ref",
                  "kind": "workstream",
                  "reason": "interrupted",
                  "session_ids": ["ws-bad"],
                  "title": "Missing work ref"
                },
                {
                  "id": "w-no-sessions",
                  "kind": "workstream",
                  "work": "W7",
                  "reason": "screen",
                  "session_ids": []
                }
              ]
            }
            """.trimIndent(),
        )

        val items = NeedsYouItem.parseList(response, profile = "furina", installationId = "DEVICE-ABC")
        assertNotNull(items)
        assertEquals(4, items!!.size)

        val interrupted = items[0]
        assertEquals("w-int", interrupted.waitId)
        assertEquals(NeedsYouKind.WORKSTREAM, interrupted.kind)
        assertEquals("W3", interrupted.work)
        assertEquals(NeedsYouWorkWait.INTERRUPTED, interrupted.workWait)
        assertEquals("Cut off before it finished", interrupted.kindLine)
        assertFalse(interrupted.revealsCard)
        assertEquals("gw-own", interrupted.relayGatewayId)

        val screen = items[1]
        assertEquals(NeedsYouWorkWait.SCREEN, screen.workWait)
        assertEquals("Needs you on its screen", screen.kindLine)
        assertFalse(screen.revealsCard)

        val needsYou = items[2]
        assertEquals(NeedsYouWorkWait.NEEDS_YOU, needsYou.workWait)
        assertEquals("Needs you", needsYou.kindLine)
        assertFalse(needsYou.revealsCard)

        val future = items[3]
        assertNull(future.workWait)
        assertEquals("Needs you", future.kindLine)
        assertFalse(future.revealsCard)
    }

    @Test
    fun `parses open work_propose and timed-out clarify rows from questions array`() {
        val response = json(
            """
            {
              "gateway_id": "gw-main",
              "waiting": [
                {
                  "id": "apr-1",
                  "kind": "approval",
                  "session_ids": ["chat-1"],
                  "title": "Deploy chat",
                  "summary": "Run rm -rf build",
                  "at": 1700000500.0
                }
              ],
              "questions": [
                {
                  "id": "P1",
                  "kind": "proposal",
                  "ref": "W2",
                  "at": 1700000400.0,
                  "text": "Should I push the tag now?",
                  "status": "open",
                  "actions": ["approve", "decline"],
                  "session_ids": ["bot-chat-1", "rt-1"],
                  "chat_title": "Bot Chat"
                },
                {
                  "id": "Q2",
                  "kind": "proposal",
                  "at": 1700000350.0,
                  "text": "Which target branch?",
                  "status": "open",
                  "actions": ["answer"],
                  "choices": ["main", "release"],
                  "recommended": "release",
                  "going_ahead": true,
                  "session_ids": ["bot-chat-2"],
                  "chat_title": "Release Bot"
                },
                {
                  "id": "C3",
                  "kind": "proposal",
                  "at": 1700000320.0,
                  "text": "Timed out clarify asking for freeform words",
                  "status": "open",
                  "actions": ["answer"],
                  "session_ids": ["chat-3"],
                  "chat_title": "Research"
                },
                {
                  "id": "P-closed",
                  "kind": "proposal",
                  "at": 1700000310.0,
                  "text": "Already answered",
                  "status": "approved",
                  "actions": ["approve", "decline"],
                  "session_ids": ["bot-chat-1"]
                },
                {
                  "id": "F-flag",
                  "kind": "flag",
                  "at": 1700000300.0,
                  "text": "Not a proposal",
                  "session_ids": ["bot-chat-1"]
                }
              ]
            }
            """.trimIndent(),
        )

        val items = NeedsYouItem.parseList(response, profile = "default")
        assertNotNull(items)
        assertEquals(4, items!!.size)

        val approval = items[0]
        assertEquals(NeedsYouKind.APPROVAL, approval.kind)
        assertTrue(approval.revealsCard)
        assertEquals("Approval needed", approval.kindLine)
        assertEquals("gw-main", approval.relayGatewayId)

        val propose = items[1]
        assertEquals("asked-P1", propose.waitId)
        assertEquals(NeedsYouKind.QUESTION, propose.kind)
        assertEquals("Bot Chat", propose.title)
        assertEquals("Should I push the tag now?", propose.summary)
        assertEquals(listOf("bot-chat-1", "rt-1"), propose.sessionIds)
        assertNotNull(propose.asked)
        assertEquals("P1", propose.asked!!.id)
        assertFalse(propose.revealsCard)
        assertEquals("Question", propose.kindLine)

        val choiceGoingAhead = items[2]
        assertEquals("asked-Q2", choiceGoingAhead.waitId)
        assertFalse(choiceGoingAhead.revealsCard)
        assertEquals("Going ahead with “release” unless you pick another", choiceGoingAhead.kindLine)

        val timedOutClarify = items[3]
        assertEquals("asked-C3", timedOutClarify.waitId)
        assertTrue(timedOutClarify.asked!!.answersInWords)
        assertFalse(timedOutClarify.revealsCard)
        assertEquals("Research", timedOutClarify.title)
    }

    @Test
    fun `parseList returns null on error payload lacking waiting array`() {
        assertNull(NeedsYouItem.parseList(json("""{"ok": false, "error": "boom"}"""), profile = "default"))
    }

    @Test
    fun `NeedsYouStore suppresses recently answered question during 30s hold`() {
        var nowMs = 1_000_000L
        val store = NeedsYouStore(clockMs = { nowMs })
        val asked = BotWorkCoordination.CoordinationItem.parse(
            json(
                """
                {
                  "id": "P9",
                  "kind": "proposal",
                  "at": 1700000100.0,
                  "text": "Proceed?",
                  "status": "open",
                  "actions": ["approve", "decline"]
                }
                """.trimIndent(),
            ),
        )!!
        val item = NeedsYouItem(
            waitId = "asked-P9",
            profile = "furina",
            kind = NeedsYouKind.QUESTION,
            sessionIds = listOf("s-1"),
            title = "Furina",
            summary = "Proceed?",
            questions = 1,
            since = 1700000100.0,
            asked = asked,
        )

        store.apply(listOf(item), profile = "furina", dashboardId = "dash-1")
        assertEquals(1, store.items.value.size)

        // Optimistically drop answered question.
        store.dropAnsweredQuestion("P9", profile = "furina", dashboardId = "dash-1")
        assertTrue(store.items.value.isEmpty())

        // In-flight read landing 5s later cannot resurrect it.
        nowMs += 5_000L
        store.apply(listOf(item), profile = "furina", dashboardId = "dash-1")
        assertTrue(store.items.value.isEmpty())

        // After the 30s hold expires, a fresh read naming it again shows it.
        nowMs += NeedsYouStore.ANSWERED_HOLD_MS
        store.apply(listOf(item), profile = "furina", dashboardId = "dash-1")
        assertEquals(1, store.items.value.size)

        // Dashboard switch clears items.
        store.reset(dashboardId = "dash-2")
        assertTrue(store.items.value.isEmpty())
    }

    @Test
    fun `NeedsYouStore dropApproval clears the chat's approval and leaves its next one`() {
        var nowMs = 1_000_000L
        val store = NeedsYouStore(clockMs = { nowMs })
        fun wait(id: String, chat: String, kind: NeedsYouKind = NeedsYouKind.APPROVAL, profile: String = "default") =
            NeedsYouItem(waitId = id, profile = profile, kind = kind, sessionIds = listOf(chat, "live-$chat"))
        val approval = wait("w1", "s1")
        val question = wait("w2", "s1", NeedsYouKind.QUESTION)
        val otherChat = wait("w3", "s2")
        val read = listOf(approval, question, otherChat)
        store.apply(read, profile = "default")

        store.dropApproval(listOf("live-s1"), profile = "other")
        assertEquals("another profile's chat stays", 3, store.items.value.size)

        store.dropApproval(listOf("live-s1"), profile = "Default")
        assertEquals(setOf(question, otherChat), store.items.value.toSet())

        // A read that left before the answer can't bring it back; the chat's next approval shows at once.
        nowMs += 5_000L
        val next = wait("w4", "s1")
        store.apply(read + next, profile = "default")
        assertEquals(setOf(question, otherChat, next), store.items.value.toSet())
    }

    @Test
    fun `NeedsYouStore dropApproval keeps a read from before the answer out, on a scoped store too`() {
        var nowMs = 1_000_000L
        val store = NeedsYouStore(clockMs = { nowMs })
        val approval = NeedsYouItem(
            waitId = "w1",
            profile = "default",
            kind = NeedsYouKind.APPROVAL,
            sessionIds = listOf("s1"),
        )
        store.apply(listOf(approval), profile = "default", dashboardId = "dash-b")

        store.dropApproval(listOf("s1"), profile = "default")
        nowMs += 5_000L
        store.apply(listOf(approval), profile = "default", dashboardId = "dash-b")

        assertTrue("a read that left before the answer can't bring it back", store.items.value.isEmpty())
    }

    @Test
    fun `NeedsYouStore dropApproval ignores an answer from another dashboard`() {
        val store = NeedsYouStore(clockMs = { 1_000_000L })
        val approval = NeedsYouItem(
            waitId = "w1",
            profile = "default",
            kind = NeedsYouKind.APPROVAL,
            sessionIds = listOf("s1"),
        )
        store.apply(listOf(approval), profile = "default", dashboardId = "dash-b")

        store.dropApproval(listOf("s1"), profile = "default", dashboardId = "dash-a")
        assertEquals("the answer was for the other dashboard", listOf(approval), store.items.value)

        store.dropApproval(listOf("s1"), profile = "default", dashboardId = "dash-b")
        assertTrue(store.items.value.isEmpty())
    }

    @Test
    fun `NeedsYouStore dropAnsweredQuestion stays consistent across dashboardId scopes`() {
        var nowMs = 2_000_000L
        val store = NeedsYouStore(clockMs = { nowMs })
        val asked = BotWorkCoordination.CoordinationItem.parse(
            json(
                """
                {
                  "id": "Q42",
                  "kind": "proposal",
                  "at": 1700000200.0,
                  "text": "Ship fix?",
                  "status": "open",
                  "actions": ["approve", "decline"]
                }
                """.trimIndent(),
            ),
        )!!
        val item = NeedsYouItem(
            waitId = "asked-Q42",
            profile = "furina",
            kind = NeedsYouKind.QUESTION,
            sessionIds = listOf("s-chat"),
            title = "Furina",
            summary = "Ship fix?",
            questions = 1,
            since = 1700000200.0,
            asked = asked,
        )

        // Startup initializes store with active dashboard scope.
        store.reset(dashboardId = "dash-1")
        assertEquals("dash-1", store.currentDashboardId())

        // Polling calls apply() without explicit dashboardId (e.g. legacy/test callers) — keeps "dash-1".
        store.apply(listOf(item), profile = "furina")
        assertEquals("dash-1", store.currentDashboardId())
        assertEquals(1, store.items.value.size)

        // Stale drop from another dashboard must NOT remove active dashboard's question.
        store.dropAnsweredQuestion("Q42", profile = "furina", dashboardId = "dash-other")
        assertEquals(1, store.items.value.size)

        // Matching dashboard drop (e.g. ChatAskedQuestionBar / BotWorkPanel / BotsScreen) removes it immediately.
        store.dropAnsweredQuestion("Q42", profile = "furina", dashboardId = "dash-1")
        assertTrue(store.items.value.isEmpty())

        // In-flight read for "dash-1" cannot resurrect it during the hold window.
        nowMs += 5_000L
        store.apply(listOf(item), profile = "furina", dashboardId = "dash-1")
        assertTrue(store.items.value.isEmpty())

        // After hold expires and item returns, dropping with omitted/null dashboardId still targets active "dash-1".
        nowMs += NeedsYouStore.ANSWERED_HOLD_MS
        store.apply(listOf(item), profile = "furina", dashboardId = "dash-1")
        assertEquals(1, store.items.value.size)

        store.dropAnsweredQuestion("Q42", profile = "furina", dashboardId = null)
        assertTrue(store.items.value.isEmpty())

        // And hold suppresses immediate re-apply for "dash-1".
        nowMs += 5_000L
        store.apply(listOf(item), profile = "furina", dashboardId = "dash-1")
        assertTrue(store.items.value.isEmpty())
    }

    @Test
    fun `DirectHostPushWatcher routes workstreams poll through workstreamsDashboard and falls back to wait label`() = runBlocking {
        val workstreamsCalls = mutableListOf<Pair<String, String>>()
        val watcher = DirectHostPushWatcher(
            dashboard = DashboardRequest { _, path, profile, _, _ ->
                if (path == DirectHostPushWatcher.WORKSTREAMS_PATH) {
                    throw AssertionError("pollWorkstreams should use workstreamsDashboard when provided")
                }
                json("""{"waiting": []}""")
            },
            activeProfile = { "furina" },
            isSignedIn = { true },
            memory = DirectPollMemory(),
            onAlert = {},
            workstreamsDashboard = DashboardRequest { _, path, profile, _, _ ->
                workstreamsCalls += path to profile
                json("""{"ok": true, "work": []}""")
            },
        )

        watcher.pollWorkstreams("furina")
        assertEquals(listOf(DirectHostPushWatcher.WORKSTREAMS_PATH to "furina"), workstreamsCalls)

        val alerts = DirectHostPushWatcher.parseWaitingAlerts(
            response = json(
                """
                {
                  "waiting": [
                    {
                      "id": "ws-wait-1",
                      "kind": "workstream",
                      "work": "W2",
                      "reason": "interrupted",
                      "session_ids": ["s-ws-2"],
                      "title": "Build",
                      "at": 1700000001.0
                    }
                  ]
                }
                """.trimIndent(),
            ),
            profile = "furina",
        )
        assertEquals(1, alerts.size)
        assertEquals("Cut off before it finished", alerts.single().body)
    }
}
