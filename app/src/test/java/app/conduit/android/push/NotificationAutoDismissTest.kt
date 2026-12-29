package app.conduit.android.push

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.os.Bundle
import androidx.core.app.NotificationCompat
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
        dashboardId: String? = null,
        title: String? = null,
        body: String = collapseId,
        isBotChat: Boolean = false,
        sessionIds: List<String> = emptyList(),
        profileName: String? = null,
        place: String? = null,
        headline: String? = null,
    ): Int {
        postDirectNotification(
            DirectAlert(
                id = "id:$collapseId",
                type = type,
                profile = profile,
                profileName = profileName,
                sessionId = sessionId,
                durableSessionId = sessionId,
                sessionIds = sessionIds,
                roomId = roomId,
                workRef = workRef,
                sessionTitle = title,
                title = title,
                body = body,
                command = command,
                collapseId = collapseId,
                waitId = waitId,
                waitKind = waitKind,
                isBotChat = isBotChat,
                place = place,
                headline = headline,
            ),
        )
        val threadId = roomId?.let { "room:$it" } ?: sessionId
        val convKey = if (type in NotificationTracker.CONVERSATION_GROUP_TYPES) {
            NotificationTracker.conversationKeyFor(
                profile = profile,
                roomId = roomId,
                sessionIds = listOfNotNull(sessionId) + sessionIds,
                isBotConversation = roomId == null && (isBotChat || workRef != null || type == "background_task.finished" || sessionId == null),
            )
        } else null
        return NotificationTracker.notificationIdFor(type, collapseId, threadId, roomId, convKey, dashboardId)
    }

    private fun messagingStyleFor(id: Int? = null): NotificationCompat.MessagingStyle {
        val sbn = if (id == null) manager.activeNotifications.single() else manager.activeNotifications.first { it.id == id }
        return NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(sbn.notification)!!
    }

    @After
    fun tearDown() {
        VisibleChat.clear()
        VisibleChat.clearOverlay()
        VisibleChat.clearBeside()
        VisibleChat.clearRoom()
        VisibleChat.clearAway()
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
        val relayId = NotificationTracker.notificationIdFor(
            "response.ready", "relay-77", null, null,
            conversationKey = NotificationTracker.conversationKeyFor("atlas", null, listOf("durable-key-77"), false),
        )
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
    fun theBubblesChatStaysQuietOnlyWhileItTellsThePersonItself() {
        var tells = true
        val owner = Any()
        VisibleChat.show(live = "main-live", stored = "main-chat", profile = "work", owner = Any())
        VisibleChat.keepAway(owner, { "work" }, { null }) { if (tells) listOf("bubble-chat") else emptyList() }
        val notifier = newNotifier()
        fun alert(type: String, id: String, chat: String, room: String? = null): Boolean {
            manager.cancelAll() // One chat's alerts share a notification.
            val posted = notifier.postAlert(type, id, profile = "work", sessionId = chat, roomId = room)
            return posted in activeIds()
        }

        assertFalse(alert("response.ready", "bubble-reply", "bubble-chat"))
        assertFalse(alert("turn.failed", "bubble-failed", "bubble-chat"))
        assertTrue("Only the panel can answer it", alert("approval.needed", "bubble-approval", "bubble-chat"))
        assertTrue(alert("response.ready", "other-reply", "other-chat"))
        assertTrue(alert("response.ready", "room-reply", "bubble-chat", room = "room-1"))
        assertFalse("The chat screen still counts as on screen", alert("response.ready", "main-reply", "main-chat"))
        assertFalse("It isn't on screen for anything else", VisibleChat.matches("bubble-chat", null, "work"))

        tells = false
        assertTrue(alert("response.ready", "silent-reply", "bubble-chat"))
        tells = true
        VisibleChat.clearAway(owner = Any())
        assertFalse(alert("response.ready", "still-kept", "bubble-chat"))
        VisibleChat.clearAway(owner)
        assertTrue(alert("response.ready", "closed-reply", "bubble-chat"))
    }

    @Test
    fun multiDashboardIsolationAndWaitingEdgeCases() {
        var activeDash = "dash-a"
        fun notifierForActive() = PushNotifier(context, InMemoryPushStore(), MemorySeenStore(), dashboardIdProvider = { activeDash })

        val dashA = notifierForActive()
        val pulseA = dashA.postAlert("pulse.noticed", "pulse-a", dashboardId = "dash-a")
        val wsA = dashA.postAlert("background_task.finished", "ws-a", profile = "default", sessionId = "s-w1", workRef = "W1", dashboardId = "dash-a")
        val askA = dashA.postAlert("input.needed", "ask-a", profile = "default", waitId = "P1", waitKind = NotificationTracker.WAIT_KIND_ASKED, dashboardId = "dash-a")
        val roomA = dashA.postAlert("response.ready", "room-a", profile = "default", roomId = "room-1", dashboardId = "dash-a")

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

    @Test
    fun foregroundSuppressesMainBotWorkerAndTaskAlertsForActiveDashboard() {
        var inForeground = true
        var phoneSyncWoken = 0
        val store = InMemoryPushStore().apply { keysProvisioned = false }
        val notifier = PushNotifier(
            context, store, MemorySeenStore(),
            dashboardIdProvider = { "dash-a" },
            onPhoneChangesPush = { phoneSyncWoken += 1 },
            isAppInForeground = { inForeground },
        )

        notifier.postAlert("response.ready", "fg-main", sessionId = "bot-main")
        notifier.postAlert("response.ready", "fg-worker", profile = "mira", sessionId = "worker-1", workRef = "W1")
        notifier.postAlert("background_task.finished", "fg-task", sessionId = "worker-2", workRef = "W2")
        notifier.postAlert("turn.failed", "fg-fail", profile = "mira", sessionId = "worker-3", workRef = "W3")
        notifier.postAlert("phone.changes", "fg-phone")
        assertTrue(activeIds().isEmpty())
        assertEquals(1, phoneSyncWoken)

        fun relayPayload(type: String, dash: String, sid: String) = buildJsonObject {
            put("aps", buildJsonObject { put("alert", buildJsonObject { put("title", "Hermes"); put("body", "Done") }) })
            put("conduit", buildJsonObject { put("type", type); put("dashboard_id", dash); put("session_id", sid) })
        }
        notifier.handle(relayPayload("background_task.finished", "dash-a", "s-task"), collapseId = "fg-relay-a")
        assertTrue(activeIds().isEmpty())

        // Real incoming call fallback (Ring like a phone call off) still delivers in foreground.
        app.conduit.android.data.HermesCallPrefs(context).ringsLikeCall = false
        val callFallback = notifier.postAlert("call.requested", "fg-call", sessionId = "s-call", dashboardId = "dash-a")
        assertTrue(callFallback in activeIds())

        notifier.handle(relayPayload("response.ready", "dash-b", "s-other"), collapseId = "fg-relay-b")
        val otherDashId = NotificationTracker.notificationIdFor(
            "response.ready", "fg-relay-b", null, null,
            conversationKey = NotificationTracker.conversationKeyFor(null, null, listOf("s-other"), false),
            dashboardId = "dash-b",
        )
        assertEquals(setOf(callFallback, otherDashId), activeIds())

        assertTrue(notifier.sendLocalTestNotification())
        assertEquals(3, activeIds().size)

        inForeground = false
        val bgTask = notifier.postAlert("background_task.finished", "bg-task", sessionId = "worker-4", workRef = "W4", dashboardId = "dash-a")
        assertTrue(bgTask in activeIds())
    }

    @Test
    fun groupsMainBotAndWorkstreamsIntoSingleMessagingNotification() {
        val store = InMemoryPushStore().apply { notificationDetail = NotificationDetail.Previews }
        fun notifier(dash: String? = "dash-1") = PushNotifier(
            context, store, MemorySeenStore(),
            dashboardIdProvider = { dash },
            canonicalBotChatIdsProvider = { if (it == "default") setOf("hermes-bot-main") else emptySet() },
            isWorkstreamSessionProvider = { _, ids -> "worker-session-2" in ids },
            profileNameProvider = { if (it == "default") "Hermes" else it.replaceFirstChar(Char::uppercase) },
        )

        val first = notifier()
        first.postAlert("response.ready", "c-main-1", sessionId = "hermes-bot-main", body = "Starting the audit now.", isBotChat = true, dashboardId = "dash-1")
        first.postAlert("background_task.finished", "c-work-1", sessionId = "worker-session-1", workRef = "W1", title = "Log audit", body = "Found 2 errors in nginx.conf", dashboardId = "dash-1")
        val restarted = notifier()
        restarted.postAlert("response.ready", "c-work-2", sessionId = "worker-session-2", title = "Deploy worker", body = "Deploy finished cleanly.", dashboardId = "dash-1")

        assertEquals(1, manager.activeNotifications.size)
        val style = messagingStyleFor()
        assertFalse(style.isGroupConversation)
        assertEquals(
            listOf("Starting the audit now.", "Task finished · Log audit · Found 2 errors in nginx.conf", "Deploy worker · Deploy finished cleanly."),
            style.messages.map { it.text.toString() },
        )
        assertEquals("Hermes", style.messages[0].person?.name.toString())

        restarted.postAlert("approval.needed", "c-apr-w1", sessionId = "worker-session-1", workRef = "W1", body = "Restart nginx?", command = "systemctl reload nginx", waitId = "req-w1", waitKind = NotificationTracker.WAIT_KIND_APPROVAL, dashboardId = "dash-1")
        assertEquals(2, manager.activeNotifications.size)
        assertEquals(1, restarted.tracker.badgeCount(NotificationBadgeMode.Chats))
        assertEquals(1, restarted.tracker.badgeCount(NotificationBadgeMode.NeedsYou))

        // Opening main Bot Chat clears the grouped bot+workstream notification (including legacy dashboard-less entries) while keeping the approval.
        notifier().clearForChat("default", listOf("hermes-bot-main"))
        assertEquals(1, manager.activeNotifications.size)

        // Legacy push with null dashboard_id still clears when opening or removing the main Bot Chat (even with includeWaiting=true).
        notifier(dash = null).postAlert("background_task.finished", "c-legacy-ws", sessionId = "ws-legacy", workRef = "W9", body = "Done")
        assertEquals(2, manager.activeNotifications.size)
        notifier(dash = "dash-1").clearForChat("default", listOf("hermes-bot-main"), includeWaiting = true)
        assertEquals(1, manager.activeNotifications.size)

        // Merging > 128 distinct workstreams keeps the most recent refs/sessions so expanding W129 still clears the group.
        for (i in 1..130) {
            first.postAlert("background_task.finished", "c-many-$i", sessionId = "ws-s-$i", workRef = "W$i", body = "Done $i", dashboardId = "dash-1")
        }
        assertEquals(2, manager.activeNotifications.size)
        notifier().clearForChat("default", listOf("ws-s-129"), workRef = "W129")
        assertEquals(1, manager.activeNotifications.size)

        // Reply PendingIntents are scoped by session URI so updating a grouped notification cannot retarget an in-flight reply.
        first.postAlert("response.ready", "c-rep-a", sessionId = "hermes-bot-main", body = "Main", isBotChat = true, dashboardId = "dash-1")
        val mainReplyPending = manager.activeNotifications.first { it.id != NotificationTracker.notificationIdFor("approval.needed", "c-apr-w1", "worker-session-1", null) }
            .notification.actions.first().actionIntent
        first.postAlert("response.ready", "c-rep-b", sessionId = "worker-session-2", body = "Worker", dashboardId = "dash-1")
        val workerReplyPending = manager.activeNotifications.first { it.id != NotificationTracker.notificationIdFor("approval.needed", "c-apr-w1", "worker-session-1", null) }
            .notification.actions.first().actionIntent
        assertTrue(mainReplyPending != workerReplyPending)
    }

    @Test
    fun aConversationKeepsEveryMessageAndroidDoesAndClearsFromAnyOfTheirChats() = assertConversationKeeps(6..30)

    @Test
    @Config(sdk = [28])
    fun aConversationKeepsEightMessagesBeforeAndroid12() = assertConversationKeeps(23..30)

    private fun assertConversationKeeps(shown: IntRange) {
        val previews = InMemoryPushStore().apply { notificationDetail = NotificationDetail.Previews }
        fun post(i: Int) = PushNotifier(context, previews, MemorySeenStore()).postAlert(
            "background_task.finished", "c-$i", workRef = "W$i", body = "Done $i",
            sessionIds = (1..4).map { "s-$i-$it" },
        )
        for (i in 1..30) post(i)
        assertEquals(shown.map { "Done $it" }, messagingStyleFor().messages.map { it.text.toString() })

        // The oldest message still shown.
        newNotifier().clearForChat("default", listOf("s-${shown.first}-1"))
        assertEquals(emptySet<Int>(), activeIds())
    }

    @Test
    fun botChatMessagesNameWhereTheyCameFrom() {
        val store = InMemoryPushStore().apply { notificationDetail = NotificationDetail.Previews }
        val notifier = PushNotifier(
            context, store, MemorySeenStore(),
            dashboardIdProvider = { "dash-1" },
            canonicalBotChatIdsProvider = { setOf("hermes-bot") },
        )
        fun post(type: String, id: String, body: String, place: String? = null, headline: String? = null) =
            notifier.postAlert(type, id, sessionId = "hermes-bot", body = body, isBotChat = true, place = place, headline = headline, dashboardId = "dash-1")

        post("response.ready", "c-1", "All good.", place = "Backup check")
        post("turn.failed", "c-2", "Timed out.", place = "Morning digest")
        post("response.ready", "c-3", "Hello.")
        post("response.ready", "c-4", "Ready to review.", place = "Website", headline = "Draft done")
        assertEquals(
            listOf("Backup check · All good.", "Turn failed · Morning digest · Timed out.", "Hello.", "Website · Draft done · Ready to review."),
            messagingStyleFor().messages.map { it.text.toString() },
        )

        store.notificationDetail = NotificationDetail.Generic
        post("response.ready", "c-5", "SECRET", place = "Backup check")
        assertFalse(messagingStyleFor().messages.any { "Backup check" in it.text.toString() })
    }

    @Test
    fun separatesDifferentBotsAndRegularChatsWhileStackingSameConversation() {
        val store = InMemoryPushStore().apply { notificationDetail = NotificationDetail.Previews }
        val notifier = PushNotifier(
            context, store, MemorySeenStore(),
            dashboardIdProvider = { "dash-1" },
            canonicalBotChatIdsProvider = { if (it == "default") setOf("hermes-bot") else setOf("mira-bot") },
            profileNameProvider = { if (it == "default") "Hermes" else it.replaceFirstChar(Char::uppercase) },
        )

        val taxId = notifier.postAlert("response.ready", "c-tax-1", sessionId = "sess-tax", title = "Tax prep", body = "First draft ready.", dashboardId = "dash-1")
        notifier.postAlert("response.ready", "c-tax-2", sessionId = "live-tax-9", sessionIds = listOf("live-tax-9", "sess-tax"), title = "Tax prep", body = "Added deductions summary.", dashboardId = "dash-1")
        notifier.postAlert("response.ready", "c-h", sessionId = "hermes-bot", body = "Hermes ping", isBotChat = true, dashboardId = "dash-1")
        notifier.postAlert("background_task.finished", "c-m", profile = "mira", sessionId = "mira-w1", workRef = "W1", body = "Mira task done", dashboardId = "dash-1")
        val roomId = notifier.postAlert("response.ready", "c-rm-1", profile = "atlas", profileName = "Atlas", roomId = "room-design", title = "Design Team", body = "Mocks look good.", dashboardId = "dash-1")
        notifier.postAlert("response.ready", "c-rm-2", profile = "mira", profileName = "Mira", roomId = "room-design", title = "Design Team", body = "Ship it!", dashboardId = "dash-1")

        assertEquals(4, manager.activeNotifications.size)
        val taxStyle = messagingStyleFor(taxId)
        assertEquals("Tax prep", taxStyle.conversationTitle.toString())
        assertEquals(listOf("First draft ready.", "Added deductions summary."), taxStyle.messages.map { it.text.toString() })

        val roomStyle = messagingStyleFor(roomId)
        assertTrue(roomStyle.isGroupConversation)
        assertEquals(listOf("Atlas", "Mira"), roomStyle.messages.map { it.person?.name.toString() })
        assertEquals(listOf("Mocks look good.", "Ship it!"), roomStyle.messages.map { it.text.toString() })
    }

    @Test
    fun groupedMessagingStyleRespectsGenericLockScreenPrivacy() {
        val store = InMemoryPushStore().apply { notificationDetail = NotificationDetail.Previews }
        val notifier = PushNotifier(
            context, store, MemorySeenStore(),
            dashboardIdProvider = { "dash-1" },
            canonicalBotChatIdsProvider = { setOf("hermes-bot") },
        )

        // Downgrading Previews -> ChatNames -> Generic must never carry forward more-detailed prior messages.
        notifier.postAlert("response.ready", "c-p1", sessionId = "hermes-bot", body = "TOP SECRET PAYLOAD", isBotChat = true, dashboardId = "dash-1")
        store.notificationDetail = NotificationDetail.ChatNames
        notifier.postAlert("background_task.finished", "c-p1b", sessionId = "ws-secret", workRef = "W1", title = "Secret Workstream Title", body = "MID SECRET", dashboardId = "dash-1")
        assertFalse(messagingStyleFor().messages.joinToString("\n") { it.text.toString() }.contains("TOP SECRET"))
        store.notificationDetail = NotificationDetail.Generic
        notifier.postAlert("background_task.finished", "c-p2", sessionId = "ws-secret", workRef = "W1", title = "Secret Workstream Title", body = "ANOTHER SECRET", dashboardId = "dash-1")
        notifier.postAlert("response.ready", "c-p3", sessionId = "hermes-bot", body = "THIRD SECRET", isBotChat = true, dashboardId = "dash-1")

        assertEquals(1, manager.activeNotifications.size)
        val style = messagingStyleFor()
        assertEquals(2, style.messages.size)
        val combined = style.messages.joinToString("\n") { it.text.toString() }
        assertFalse(combined.contains("TOP SECRET"))
        assertFalse(combined.contains("Secret Workstream Title"))
        assertFalse(combined.contains("ANOTHER SECRET"))
        assertFalse(combined.contains("THIRD SECRET"))
    }
}
