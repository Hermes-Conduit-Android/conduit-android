package app.conduit.android.push

import app.conduit.android.proto.Approval
import app.conduit.android.proto.ClarifyActivity
import app.conduit.android.proto.ClarifyChoice
import app.conduit.android.proto.ClarifyQuestion
import app.conduit.android.proto.StreamEvent
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationParityTest {

    @Test
    fun `NotificationTracker clears non-waiting chat notifications, canonicalizes badge keys, reconciles active IDs, and collapses rooms`() {
        val tracker = NotificationTracker()
        val replyId = NotificationTracker.notificationIdFor("response.ready", "rep-1", "s-1", null)
        val approvalId = NotificationTracker.notificationIdFor("approval.needed", "apr-1", "s-1", null)
        val roomBot1 = NotificationTracker.notificationIdFor("response.ready", "c-1", "t-1", "room-9")
        val roomBot2 = NotificationTracker.notificationIdFor("response.ready", "c-2", "t-2", "room-9")

        assertEquals(roomBot1, roomBot2)
        val roomApproval = NotificationTracker.notificationIdFor("approval.needed", "apr-r", "t-r", "room-9")
        assertNotEquals(roomBot1, roomApproval)

        // Different session ID orderings for the same chat must produce the same badgeKey (no double counting).
        tracker.record(replyId, "response.ready", "default", listOf("live-1", "stored-1"), null)
        tracker.record(approvalId, "approval.needed", "default", listOf("stored-1", "live-1"), null)
        tracker.record(roomBot1, "response.ready", "atlas", listOf("s-room"), "room-9")

        assertEquals(2, tracker.badgeCount(NotificationBadgeMode.Chats))
        assertEquals(1, tracker.badgeCount(NotificationBadgeMode.NeedsYou))
        assertEquals(0, tracker.badgeCount(NotificationBadgeMode.Off))

        // Opening chat clears its reply notification but keeps the pending approval active.
        val cleared = tracker.takeClearableForChat("default", listOf("stored-1"))
        assertEquals(listOf(replyId), cleared)
        assertEquals(1, tracker.badgeCount(NotificationBadgeMode.NeedsYou))

        // Reconciling against system activeNotifications prunes swiped/tapped notifications.
        tracker.reconcile(setOf(roomBot1))
        assertEquals(0, tracker.badgeCount(NotificationBadgeMode.NeedsYou))
        assertEquals(1, tracker.badgeCount(NotificationBadgeMode.Chats))
    }

    @Test
    fun `a waiting notification outlives settled ones when the tracker is full`() {
        val tracker = NotificationTracker()
        val approvalId = 1
        tracker.record(approvalId, "approval.needed", "default", listOf("s-approval"), null)
        for (i in 1..127) {
            tracker.record(1000 + i, "response.ready", "default", listOf("s-$i"), null)
        }
        // One more settled entry exceeds MAX_TRACKED; a settled entry must be evicted.
        tracker.record(2000, "response.ready", "default", listOf("s-new"), null)

        // Opening the approval's chat must not clear it, and it must still count as waiting.
        assertEquals(emptyList<Int>(), tracker.takeClearableForChat("default", listOf("s-approval")))
        assertEquals(1, tracker.badgeCount(NotificationBadgeMode.NeedsYou))
        // The oldest settled entry (1001) was evicted, while a newer settled one is still cleared.
        assertEquals(emptyList<Int>(), tracker.takeClearableForChat("default", listOf("s-1")))
        assertEquals(listOf(1002), tracker.takeClearableForChat("default", listOf("s-2")))
        assertEquals(1, tracker.badgeCount(NotificationBadgeMode.NeedsYou))
    }

    @Test
    fun `the map stays bounded when every entry is waiting`() {
        val tracker = NotificationTracker()
        for (i in 1..200) {
            tracker.record(i, "approval.needed", "default", listOf("s-wait-$i"), null)
        }

        // Bounded at MAX_TRACKED: oldest waiting entries evicted, newest ones kept.
        assertEquals(128, tracker.badgeCount(NotificationBadgeMode.NeedsYou))
        tracker.reconcile(setOf(1, 200))
        assertEquals(1, tracker.badgeCount(NotificationBadgeMode.NeedsYou))
    }

    @Test
    fun `NotificationPreferences filters every event category and serializes call_requested`() {
        val prefs = NotificationPreferences(
            approvalNeeded = true,
            inputNeeded = false,
            responseReady = true,
            turnFailed = false,
            backgroundTaskFinished = true,
            roomInvite = false,
            pulse = false,
            feedReport = true,
            phoneChanges = false,
            calls = false,
        )
        assertTrue(prefs.allows("approval.needed"))
        assertFalse(prefs.allows("input.needed"))
        assertTrue(prefs.allows("response.ready"))
        assertFalse(prefs.allows("turn.failed"))
        assertTrue(prefs.allows("background_task.finished"))
        assertFalse(prefs.allows("room.invite"))
        assertFalse(prefs.allows("pulse.noticed"))
        assertFalse(prefs.allows("pulse.brief"))
        assertTrue(prefs.allows("feed.report"))
        assertFalse(prefs.allows("phone.changes"))
        assertFalse(prefs.allows("phone.add_event"))
        assertFalse(prefs.allows("call.requested"))
        assertFalse(prefs.copy(enabled = false).allows("approval.needed"))

        // Relay expects "call_requested"; round-trip and legacy "calls" fallback both work.
        val wire = prefs.toJson()
        assertEquals(false, (wire["call_requested"] as? JsonPrimitive)?.booleanOrNull)
        assertFalse(NotificationPreferences.fromJson(wire).calls)
        val legacy = buildJsonObject { put("calls", false) }
        assertFalse(NotificationPreferences.fromJson(legacy).calls)
    }

    @Test
    fun `DirectWebSocketBridge dedupes with DirectHostPushWatcher, skips VisibleChat sweep, and preserves raw command`() = runBlocking {
        val memory = DirectPollMemory()
        val alerts = mutableListOf<DirectAlert>()
        val sweptProfiles = mutableListOf<String>()
        val bridge = DirectWebSocketBridge(
            events = MutableSharedFlow(),
            activeProfile = { "default" },
            resolveProfile = { "atlas" },
            readProfileName = { "Atlas" },
            isEnabled = { true },
            memory = memory,
            onAlert = { alerts += it },
            onTriggerSweep = { sweptProfiles += it },
        )

        bridge.handleEvent(
            StreamEvent.ApprovalRequest(
                sessionId = "s-1",
                approval = Approval(sessionId = "s-1", requestId = "req-1", command = "rm -rf build\n", description = "Clean build dir"),
            ),
        )
        bridge.handleEvent(
            StreamEvent.ClarifyRequest(
                sessionId = "s-2",
                activity = ClarifyActivity(
                    requestId = "cl-1",
                    questions = listOf(ClarifyQuestion(id = "q0", text = "Deploy now?", choices = listOf(ClarifyChoice("Yes", "Yes"), ClarifyChoice("No", "No")))),
                ),
            ),
        )
        bridge.handleEvent(StreamEvent.Error(sessionId = "s-3", message = "Provider timeout"))

        // VisibleChat matches s-visible -> must NOT trigger a sweep.
        VisibleChat.show(live = "s-visible", stored = "s-visible", profile = "atlas")
        try {
            bridge.handleEvent(StreamEvent.MessageComplete(sessionId = "s-visible", messageId = "m-0", content = "Seen"))
            assertTrue(sweptProfiles.isEmpty())
            bridge.handleEvent(StreamEvent.MessageComplete(sessionId = "s-4", messageId = "m-1", content = "Done"))
            assertEquals(listOf("atlas"), sweptProfiles)
        } finally {
            VisibleChat.clear()
        }

        assertEquals(3, alerts.size)
        assertEquals("approval.needed", alerts[0].type)
        assertEquals("rm -rf build\n", alerts[0].command)
        assertTrue(alerts[0].allowsPushAnswers)
        assertEquals("input.needed", alerts[1].type)
        assertEquals("turn.failed", alerts[2].type)

        // Subsequent DirectHostPushWatcher /waiting poll for the SAME req-1 & cl-1 must NOT double-notify!
        val watcher = DirectHostPushWatcher(
            dashboard = DashboardRequest { _, path, _, _, _ ->
                if (path == DirectHostPushWatcher.WAITING_PATH) {
                    Json.parseToJsonElement(
                        """{"waiting":[{"id":"req-1","kind":"approval","command":"rm -rf build\n"},{"id":"cl-1","kind":"question","text":"Deploy now?"}]}""",
                    ).jsonObject
                } else {
                    JsonObject(emptyMap())
                }
            },
            activeProfile = { "atlas" },
            isSignedIn = { true },
            memory = memory,
            onAlert = { alerts += it },
        )
        assertEquals(0, watcher.pollOnce("atlas"))
        assertEquals(3, alerts.size)
    }

    @Test
    fun `UnifiedPushProtocol preserves outer collapse_id and supports nested JSON object payloads`() {
        val nested = """{"collapse_id":"chat:abc","push_type":"alert","payload":{"conduit":{"type":"response.ready"}}}"""
        val ev1 = UnifiedPushProtocol.parseEvent(
            action = UnifiedPushProtocol.ACTION_MESSAGE,
            token = "tok",
            endpoint = null,
            messageBytes = nested.toByteArray(Charsets.UTF_8),
            messageText = null,
            id = null,
        ) as UnifiedPushProtocol.Event.Message
        assertEquals("chat:abc", ev1.collapseId)
        assertTrue(ev1.payload.containsKey("conduit"))

        val legacyStringified = """{"collapse_id":"chat:def","payload":"{\"conduit\":{\"type\":\"approval.needed\"}}"}"""
        val ev2 = UnifiedPushProtocol.parseEvent(
            action = UnifiedPushProtocol.ACTION_MESSAGE,
            token = "tok",
            endpoint = null,
            messageBytes = null,
            messageText = legacyStringified,
            id = null,
        ) as UnifiedPushProtocol.Event.Message
        assertEquals("chat:def", ev2.collapseId)
        assertTrue(ev2.payload.containsKey("conduit"))
    }

    @Test
    fun `ApprovalActionReceiver matchesDashboard fails closed and scopes direct replay keys by dashboard`() {
        assertTrue(ApprovalActionReceiver.matchesDashboard("dash-a", "dash-a"))
        assertFalse(ApprovalActionReceiver.matchesDashboard("dash-a", "dash-b"))
        assertFalse(ApprovalActionReceiver.matchesDashboard(null, "dash-a"))
        assertFalse(ApprovalActionReceiver.matchesDashboard("dash-a", null))
        assertFalse(ApprovalActionReceiver.matchesDashboard("", "dash-a"))
        assertNotEquals(
            ApprovalActionReceiver.directReplayKey("dash-a", "wait:default:1"),
            ApprovalActionReceiver.directReplayKey("dash-b", "wait:default:1"),
        )
    }

    @Test
    fun `NotificationActions body avoids duplicating identical command and routingTap routes surface types safely`() {
        assertEquals("pytest", NotificationActions.body("pytest", "pytest"))
        assertEquals("Run tests\n\npytest", NotificationActions.body("Run tests", "pytest"))

        val feedTap = NotificationActions.routingTap(buildJsonObject { put("type", "feed.report") })!!
        assertEquals(NotificationActions.SURFACE_SESSION_ID, feedTap.sessionId)
        assertEquals("feed.report", feedTap.type)

        val roomOnlyTap = NotificationActions.routingTap(
            buildJsonObject {
                put("type", "approval.needed")
                put("room", "room-42")
            },
        )!!
        assertEquals(NotificationActions.SURFACE_SESSION_ID, roomOnlyTap.sessionId)
    }

    @Test
    fun `NotificationCopy renders feed reports and phone change titles cleanly`() {
        val feedContent = buildJsonObject {
            put("title_label", "feed.report")
            put("body", "Build #42 failed")
            put("feed", buildJsonObject { put("name", "CI Alerts"); put("severity", "critical") })
        }
        val feedPreview = NotificationCopy.preview(feedContent)
        assertEquals("CI Alerts", feedPreview.title)
        assertEquals("Build #42 failed", feedPreview.body)

        val phoneContent = buildJsonObject {
            put("title_label", "phone.add_reminder")
            put("body", "Buy milk")
        }
        val phonePreview = NotificationCopy.preview(phoneContent)
        assertEquals("Hermes wants to add a reminder", phonePreview.title)
        assertEquals("Buy milk", phonePreview.body)
    }

    @Test
    fun `NotificationActions directApprovalCategory gates Approve on previews and command length`() {
        assertEquals(NotificationActions.approvalCategory, NotificationActions.directApprovalCategory("ls -la", showsPreviews = true))
        assertEquals(NotificationActions.rejectOnlyCategory, NotificationActions.directApprovalCategory("ls -la", showsPreviews = false))
        assertEquals(NotificationActions.rejectOnlyCategory, NotificationActions.directApprovalCategory(null, showsPreviews = true))
        assertEquals(
            NotificationActions.rejectOnlyCategory,
            NotificationActions.directApprovalCategory("x".repeat(NotificationActions.maxCommandCharacters + 1), showsPreviews = true),
        )
    }

    @Test
    fun `ChatOnScreenSync serializes clear and show so stale hold_s=0 cannot overtake newer hold`() = runBlocking {
        val sentHolds = mutableListOf<Int>()
        val dashboard = DashboardRequest { _, _, _, _, body ->
            val hold = (body?.get("hold_s") as? JsonPrimitive)?.intOrNull ?: -1
            delay(15)
            sentHolds += hold
            JsonObject(emptyMap())
        }
        val sync = ChatOnScreenSync(dashboard = dashboard, isSignedIn = { true }, scope = this)
        sync.show("default", listOf("s-1"))
        sync.clear()
        sync.show("default", listOf("s-2"))
        delay(80)
        sync.resetForDashboardChange()
        // The stale clear (0) was superseded by generation bump before it could send; final hold is 90.
        assertTrue(sentHolds.isNotEmpty())
        assertEquals(90, sentHolds.last())
    }

    @Test
    fun `ChatOnScreenSync overlay temporarily replaces base hold and restores it on clear`() = runBlocking {
        data class Sent(val profile: String, val ids: List<String>, val hold: Int)
        val sent = mutableListOf<Sent>()
        val dashboard = DashboardRequest { _, _, profile, _, body ->
            val hold = (body?.get("hold_s") as? JsonPrimitive)?.intOrNull ?: -1
            val ids = (body?.get("session_ids") as? JsonArray)
                .orEmpty()
                .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            sent += Sent(profile, ids, hold)
            JsonObject(emptyMap())
        }
        val sync = ChatOnScreenSync(dashboard = dashboard, isSignedIn = { true }, scope = this)
        sync.show("main", listOf("a-1"))
        delay(30)
        assertEquals(Sent("main", listOf("a-1"), 90), sent.last())

        val owner = Any()
        sync.showOverlay(owner, "work", listOf("b-1"))
        delay(30)
        assertEquals(
            listOf(Sent("main", listOf("a-1"), 0), Sent("work", listOf("b-1"), 90)),
            sent.takeLast(2),
        )

        sync.clearOverlay(Any())
        delay(30)
        assertEquals(Sent("work", listOf("b-1"), 90), sent.last())

        sync.clearOverlay(owner)
        delay(30)
        assertEquals(
            listOf(Sent("work", listOf("b-1"), 0), Sent("main", listOf("a-1"), 90)),
            sent.takeLast(2),
        )

        sync.clear()
        delay(30)
        assertEquals(Sent("main", listOf("a-1"), 0), sent.last())
        sync.resetForDashboardChange()
    }
}
