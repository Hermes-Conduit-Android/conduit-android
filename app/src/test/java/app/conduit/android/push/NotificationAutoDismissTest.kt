package app.conduit.android.push

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.os.Bundle
import app.conduit.android.calls.IncomingCalls
import app.conduit.android.proto.HermesCallRequest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * End-to-end Robolectric coverage verifying selective notification auto-dismissal
 * across simulated process death, beside-pane waiting behavior, room/workstream
 * scoping, and legacy pre-upgrade notification hydration.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class NotificationAutoDismissTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val manager: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private fun newNotifier(): PushNotifier = PushNotifier(context, InMemoryPushStore(), MemorySeenStore())
    private fun activeIds(): Set<Int> = manager.activeNotifications.map { it.id }.toSet()

    private fun PushNotifier.postAlert(
        type: String,
        collapseId: String,
        profile: String? = "default",
        sessionId: String? = null,
        roomId: String? = null,
        workRef: String? = null,
        waitId: String? = null,
        waitKind: String? = null,
        command: String? = null,
    ): Int {
        postDirectNotification(
            DirectAlert(
                id = "id:$collapseId",
                type = type,
                profile = profile,
                sessionId = sessionId,
                durableSessionId = sessionId,
                roomId = roomId,
                workRef = workRef,
                body = collapseId,
                command = command,
                collapseId = collapseId,
                waitId = waitId,
                waitKind = waitKind,
            ),
        )
        val threadId = roomId?.let { "room:$it" } ?: sessionId
        return NotificationTracker.notificationIdFor(type, collapseId, threadId, roomId)
    }

    @After
    fun tearDown() {
        VisibleChat.clear()
        VisibleChat.clearOverlay()
        VisibleChat.clearBeside()
        VisibleChat.clearRoom()
    }

    @Test
    fun selectiveAutoDismissAcrossSimulatedProcessDeath() {
        val poster = newNotifier()

        val chatAReply = poster.postAlert("response.ready", "reply-a", sessionId = "chat-a")
        val chatAApproval = poster.postAlert("approval.needed", "apr-a", sessionId = "chat-a", waitId = "req-a", waitKind = NotificationTracker.WAIT_KIND_APPROVAL, command = "deploy")
        IncomingCalls(context).postMissed(
            IncomingCalls.Ring(
                call = HermesCallRequest("call-a1234", HermesCallRequest.Kind.Done, "Done", listOf("live-a")),
                botName = "Hermes",
                sessionId = "chat-a",
                profile = "default",
                dashboardId = null,
                line = "Missed call",
                sentAtMillis = 1_700_000_000_000L,
            ),
        )
        val chatBReply = poster.postAlert("response.ready", "reply-b", sessionId = "chat-b")
        val wsDone = poster.postAlert("background_task.finished", "ws-done-3", profile = "mira", sessionId = "ws-3", workRef = "W3")
        val wsWait = poster.postAlert("input.needed", "ws-wait-3", profile = "mira", sessionId = "ws-3", workRef = "W3", waitId = "w3-wait", waitKind = NotificationTracker.WAIT_KIND_WORKSTREAM)
        val wsApproval = poster.postAlert("approval.needed", "ws-apr-3", profile = "mira", sessionId = "ws-3", workRef = "W3", waitId = "req-w3", waitKind = NotificationTracker.WAIT_KIND_APPROVAL, command = "npm test")
        val asked = poster.postAlert("input.needed", "asked-q9", profile = "mira", sessionId = "ws-3", waitId = "q-9", waitKind = NotificationTracker.WAIT_KIND_ASKED)
        val roomReply = poster.postAlert("response.ready", "room-reply-7", profile = "atlas", sessionId = "room-sess", roomId = "room-7")
        val roomApproval = poster.postAlert("approval.needed", "room-apr-7", profile = "atlas", roomId = "room-7", waitId = "rreq-1", waitKind = NotificationTracker.WAIT_KIND_APPROVAL, command = "ls")
        val roomInvite = poster.postAlert("room.invite", "room-inv-8", profile = null, roomId = "room-8")
        val pulse = poster.postAlert("pulse.noticed", "pulse-42")
        poster.postPulseQuietRetry()

        assertEquals(13, activeIds().size)

        // Fresh PushNotifier with empty in-memory tracker simulates process death.
        val restarted = newNotifier()

        // Chat A open clears Chat A reply + missed call (matched via ring.sessionId even with non-empty call.sessionIds), keeps Chat A approval & everything else.
        restarted.clearForChat("default", listOf("chat-a"))
        assertFalse(chatAReply in activeIds())
        assertTrue(chatAApproval in activeIds())
        assertEquals(11, activeIds().size)

        restarted.clearApproval(profile = "default", sessionIds = listOf("chat-a"), requestId = "req-a")
        assertFalse(chatAApproval in activeIds())
        assertTrue(wsApproval in activeIds() && roomApproval in activeIds())

        // Expanding W3 clears completion only; continuing W3 clears workstream wait only; approving clears approval; answering clears question.
        restarted.clearForChat("mira", listOf("ws-3"), workRef = "W3")
        assertFalse(wsDone in activeIds())
        assertTrue(wsWait in activeIds() && wsApproval in activeIds() && asked in activeIds())

        restarted.clearForWorkstream("mira", "W3", listOf("ws-3"), includeWorkWait = true)
        assertFalse(wsWait in activeIds())
        assertTrue(wsApproval in activeIds() && asked in activeIds())

        restarted.clearApproval(profile = "mira", workRef = "W3", requestId = "req-w3")
        assertFalse(wsApproval in activeIds())
        restarted.clearQuestion("mira", "q-9")
        assertFalse(asked in activeIds())

        // Group room open, approval, invite, and Pulse.
        restarted.clearForRoom("room-7")
        assertFalse(roomReply in activeIds())
        assertTrue(roomApproval in activeIds() && roomInvite in activeIds())
        restarted.clearApproval(roomId = "room-7", requestId = "rreq-1")
        assertFalse(roomApproval in activeIds())
        restarted.clearForRoom("room-8", invitesOnly = true)
        assertFalse(roomInvite in activeIds())

        restarted.clearForPulse()
        assertFalse(pulse in activeIds())
        assertFalse(NotificationActions.pulseQuietRetryId in activeIds())
        assertEquals(setOf(chatBReply), activeIds())
    }

    @Test
    fun passiveChecksRequestScopeAndLegacyWaitingProtection() {
        val notifier = newNotifier()
        val clarify = notifier.postAlert("input.needed", "cl-1", sessionId = "s-1", waitId = "same-req", waitKind = NotificationTracker.WAIT_KIND_CLARIFY)
        val otherClarify = notifier.postAlert("input.needed", "cl-2", sessionId = "s-2", waitId = "same-req", waitKind = NotificationTracker.WAIT_KIND_CLARIFY)
        val asked = notifier.postAlert("input.needed", "ask-1", sessionId = "s-1", waitId = "ask-1", waitKind = NotificationTracker.WAIT_KIND_ASKED)
        val wsWait = notifier.postAlert("input.needed", "ws-1", sessionId = "s-1", workRef = "W1", waitId = "ws-1", waitKind = NotificationTracker.WAIT_KIND_WORKSTREAM)

        // Matching requestId in s-1 must not clear colliding requestId in s-2.
        notifier.clearClarify("default", listOf("s-1"), requestId = "same-req")
        assertFalse(clarify in activeIds())
        assertTrue(otherClarify in activeIds() && asked in activeIds() && wsWait in activeIds())

        // Passive resume check on s-2 clears s-2 clarify, never asked/workstream waits on s-1.
        notifier.clearClarify("default", listOf("s-1", "s-2"), requestId = null)
        assertFalse(otherClarify in activeIds())
        assertTrue(asked in activeIds() && wsWait in activeIds())

        // Pre-upgrade legacy waiting extras hydrate as TYPE_LEGACY_WAITING and are not cleared by clearApproval.
        val legacyBundle = Bundle().apply {
            putBoolean("app.conduit.android.push.track_waiting", true)
            putString("app.conduit.android.push.track_profile", "default")
            putStringArrayList("app.conduit.android.push.track_session_ids", arrayListOf("s-legacy"))
        }
        val legacyEntry = PushNotifier.entryFromExtras(999, legacyBundle)!!
        assertEquals(NotificationTracker.TYPE_LEGACY_WAITING, legacyEntry.type)
        assertTrue(legacyEntry.isWaiting)
        notifier.tracker.record(legacyEntry)
        assertTrue(notifier.tracker.takeApprovals(profile = "default", sessionIds = listOf("s-legacy")).isEmpty())
    }

    @Test
    fun approvalNotSentTracksRoomAndChatAndRelaySessionKey() {
        val notifier = newNotifier()
        val copy = NotificationActions.NotSent("Not approved", "Tap to answer it in the chat.")
        notifier.postApprovalNotSent(copy, tap = null, sessionId = "run-9", roomId = "room-9")
        val roomNotSentId = NotificationActions.notSentId("run-9")
        assertTrue(roomNotSentId in activeIds())
        newNotifier().clearApproval(roomId = "room-9")
        assertFalse(roomNotSentId in activeIds())

        val relayNotifier = PushNotifier(context, InMemoryPushStore().apply { keysProvisioned = false }, MemorySeenStore())
        val payload = buildJsonObject {
            put("aps", buildJsonObject { put("alert", buildJsonObject { put("title", "Atlas"); put("body", "Done") }) })
            put("conduit", buildJsonObject { put("type", "response.ready"); put("profile", "atlas"); put("session_key", "durable-key-77") })
        }
        relayNotifier.handle(payload, collapseId = "relay-77")
        val relayId = NotificationTracker.notificationIdFor("response.ready", "relay-77", null, null)
        assertTrue(relayId in activeIds())
        relayNotifier.clearForChat("atlas", listOf("durable-key-77"))
        assertFalse(relayId in activeIds())
    }

    @Test
    fun visibleChatBesideNeverSuppressesWaitingAlerts() {
        val ownerA = Any()
        val ownerB = Any()
        VisibleChat.show(live = "bot-live", stored = "bot-stored", profile = "mira", dashboardId = "dash-a", owner = ownerA)
        VisibleChat.showBeside(live = "ws-live", stored = "ws-stored", profile = "mira", workRef = "W5", dashboardId = "dash-a", owner = ownerA)
        VisibleChat.showRoom("room-9", dashboardId = "dash-a")

        assertTrue(VisibleChat.matches("bot-stored", null, "MIRA", dashboardId = "dash-a", isWaiting = true))
        assertFalse(VisibleChat.matches("bot-stored", null, "MIRA", dashboardId = "dash-b", isWaiting = false))
        assertTrue(VisibleChat.matches("ws-live", null, "mira", dashboardId = "dash-a", isWaiting = false))
        assertTrue(VisibleChat.matches(null, null, "mira", workRef = "w5", dashboardId = "dash-a", isWaiting = false))
        // Beside pane cannot render approval/clarify cards, so waiting pushes must NOT be suppressed.
        assertFalse(VisibleChat.matches("ws-live", null, "mira", dashboardId = "dash-a", isWaiting = true))
        assertFalse(VisibleChat.matches(null, null, "mira", workRef = "w5", dashboardId = "dash-a", isWaiting = true))
        // Room pushes never fall through to chat/beside suppression.
        assertTrue(VisibleChat.matches(null, null, null, roomId = "room-9", dashboardId = "dash-a", isWaiting = true))
        assertFalse(VisibleChat.matches("bot-stored", null, "mira", roomId = "other-room", dashboardId = "dash-a"))

        // Stale navigation exit animation (ownerA) must not wipe ownerB.
        VisibleChat.show(live = "next-live", stored = "next-stored", profile = "mira", dashboardId = "dash-a", owner = ownerB)
        VisibleChat.clear(owner = ownerA)
        assertTrue(VisibleChat.matches("next-stored", null, "mira", dashboardId = "dash-a"))
        VisibleChat.clear(owner = ownerB)
        assertFalse(VisibleChat.matches("next-stored", null, "mira", dashboardId = "dash-a"))
    }

    @Test
    fun visibleChatOverlaySuppressesOnlyItsChatAndRestoresUnderlyingChat() {
        val mainOwner = Any()
        val assistantOwner = Any()
        VisibleChat.show(live = "main-live", stored = "main-stored", profile = "mira", dashboardId = "dash-a", owner = mainOwner)
        VisibleChat.showOverlay(live = "assistant-live", stored = "assistant-stored", profile = "work", dashboardId = "dash-a", owner = assistantOwner)

        assertTrue(VisibleChat.matches("assistant-stored", null, "WORK", dashboardId = "dash-a", isWaiting = false))
        assertFalse(VisibleChat.matches("assistant-stored", null, "work", dashboardId = "dash-a", isWaiting = true))
        assertFalse(VisibleChat.matches("assistant-stored", null, "work", dashboardId = "dash-b"))
        // The overlay covers the chat behind it, and never suppresses unrelated chats.
        assertFalse(VisibleChat.matches("main-stored", null, "mira", dashboardId = "dash-a"))
        assertFalse(VisibleChat.matches("main-stored", null, "mira", dashboardId = "dash-a", isWaiting = true))
        assertFalse(VisibleChat.matches("other-chat", null, "work", dashboardId = "dash-a"))

        // A stale clear from another owner must not drop the overlay; clearing it restores the base chat.
        VisibleChat.clearOverlay(owner = mainOwner)
        assertTrue(VisibleChat.matches("assistant-stored", null, "work", dashboardId = "dash-a"))
        VisibleChat.clearOverlay(owner = assistantOwner)
        assertTrue(VisibleChat.matches("main-stored", null, "mira", dashboardId = "dash-a"))
        assertFalse(VisibleChat.matches("assistant-stored", null, "work", dashboardId = "dash-a"))
    }

    @Test
    fun visibleChatOverlayDropsReplyAlertsForItsChatButNotBackgroundChats() {
        VisibleChat.showOverlay(
            live = "assistant-live",
            stored = "assistant-stored",
            profile = "work",
            owner = Any(),
        )
        val notifier = newNotifier()
        val suppressed = notifier.postAlert("response.ready", "assistant-reply", profile = "work", sessionId = "assistant-stored")
        val waiting = notifier.postAlert("approval.needed", "assistant-wait", profile = "work", sessionId = "assistant-stored")
        val background = notifier.postAlert("response.ready", "background-reply", profile = "work", sessionId = "background-chat")

        assertFalse(suppressed in activeIds())
        assertTrue(waiting in activeIds())
        assertTrue(background in activeIds())
    }

    @Test
    fun multiDashboardIsolationAndWaitingEdgeCases() {
        var activeDash = "dash-a"
        fun notifierForActive() = PushNotifier(context, InMemoryPushStore(), MemorySeenStore(), dashboardIdProvider = { activeDash })

        val dashA = notifierForActive()
        val pulseA = dashA.postAlert("pulse.noticed", "pulse-a")
        val wsA = dashA.postAlert("background_task.finished", "ws-a", profile = "default", sessionId = "s-w1", workRef = "W1")
        val askA = dashA.postAlert("input.needed", "ask-a", profile = "default", waitId = "P1", waitKind = NotificationTracker.WAIT_KIND_ASKED)
        val roomA = dashA.postAlert("response.ready", "room-a", profile = "default", roomId = "room-1")

        // Switch to Dashboard B: clearing same Pulse/W1/P1/room-1 must NOT touch Dashboard A's notifications.
        activeDash = "dash-b"
        val dashB = notifierForActive()
        dashB.clearForPulse()
        dashB.clearForWorkstream("default", "W1", listOf("s-w1"), includeWorkWait = true)
        dashB.clearQuestion("default", "P1")
        dashB.clearForRoom("room-1", includeWaiting = true)
        assertTrue(setOf(pulseA, wsA, askA, roomA).all { it in activeIds() })

        // Direct /waiting row without decision.request_id still dismisses when answered with real requestId.
        val waitingResp = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"waiting":[
                {"id":"w-synth-1","kind":"approval","session_ids":["s-wait"],"command":"ls"},
                {"id":"w-synth-2","kind":"question","session_ids":["s-wait"],"text":"Proceed?"}
            ]}""",
        ) as kotlinx.serialization.json.JsonObject
        val parsed = DirectHostPushWatcher.parseWaitingAlerts(waitingResp, "default")
        parsed.forEach(dashB::postDirectNotification)
        val aprId = NotificationTracker.notificationIdFor("approval.needed", parsed[0].collapseId, "s-wait", null)
        val clId = NotificationTracker.notificationIdFor("input.needed", parsed[1].collapseId, "s-wait", null)
        assertTrue(aprId in activeIds() && clId in activeIds())

        dashB.clearApproval(profile = "default", sessionIds = listOf("s-wait"), requestId = "srq-real-1")
        dashB.clearClarify(profile = "default", sessionIds = listOf("s-wait"), requestId = "cl-real-2")
        assertFalse(aprId in activeIds())
        assertFalse(clId in activeIds())

        // Passive resume with excludeWorkstreams preserves host-only workstream approval carrying sessionIds + workRef;
        // workstream action with includeWorkWait preserves WAIT_KIND_CLARIFY on the same workstream.
        val wsApr = dashB.postAlert("approval.needed", "ws-apr-host", profile = "mira", sessionId = "s-ws9", workRef = "W9", command = "go")
        val wsClarify = dashB.postAlert("input.needed", "ws-cl-9", profile = "mira", sessionId = "s-ws9", workRef = "W9", waitId = "cl-w9", waitKind = NotificationTracker.WAIT_KIND_CLARIFY)
        dashB.clearApproval(profile = "mira", sessionIds = listOf("s-ws9"), excludeWorkstreams = true)
        dashB.clearForWorkstream("mira", "W9", listOf("s-ws9"), includeWorkWait = true)
        assertTrue(wsApr in activeIds() && wsClarify in activeIds())

        // Relay input.needed with question_id is tagged WAIT_KIND_ASKED and survives passive clarify resume.
        val relay = PushNotifier(context, InMemoryPushStore().apply { keysProvisioned = false }, MemorySeenStore(), dashboardIdProvider = { "dash-b" })
        val askPayload = buildJsonObject {
            put("aps", buildJsonObject { put("alert", buildJsonObject { put("title", "Mira"); put("body", "Question?") }) })
            put("conduit", buildJsonObject { put("type", "input.needed"); put("profile", "mira"); put("session_id", "s-ask"); put("question_id", "Q42") })
        }
        relay.handle(askPayload, collapseId = "relay-q42")
        val relayQId = NotificationTracker.notificationIdFor("input.needed", "relay-q42", null, null)
        assertTrue(relayQId in activeIds())
        relay.clearClarify("mira", listOf("s-ask"), requestId = null)
        assertTrue(relayQId in activeIds())
        relay.clearQuestion("mira", "Q42")
        assertFalse(relayQId in activeIds())
    }

    @Test
    fun clearForWorkstreamCancelsTaggedOutboxNotifications() {
        val notifier = PushNotifier(context, InMemoryPushStore(), MemorySeenStore(), dashboardIdProvider = { "dash-w" })
        val entry = app.conduit.android.ui.HeldSends.Held(
            id = "outbox-ws-1",
            text = "retry me",
            mode = app.conduit.android.ui.HeldSendMode.Send,
            profile = "mira",
            dashboard = "https://a.example",
            dashboardId = "dash-w",
        )
        assertTrue(notifier.postOutboxFailure("ws-session-1", entry, "refused"))
        val expectedTag = PushNotifier.outboxFailureTag(entry.id)
        assertTrue(manager.activeNotifications.any { it.id == PushNotifier.OUTBOX_FAILURE_NOTIFICATION_ID && it.tag == expectedTag })

        // Fresh PushNotifier simulates process death; clearForWorkstream must preserve tags and cancel the outbox alert.
        val restarted = PushNotifier(context, InMemoryPushStore(), MemorySeenStore(), dashboardIdProvider = { "dash-w" })
        restarted.clearForWorkstream("mira", "W1", sessionIds = listOf("ws-session-1"), includeWorkWait = true)
        assertFalse(manager.activeNotifications.any { it.id == PushNotifier.OUTBOX_FAILURE_NOTIFICATION_ID && it.tag == expectedTag })
    }
}
