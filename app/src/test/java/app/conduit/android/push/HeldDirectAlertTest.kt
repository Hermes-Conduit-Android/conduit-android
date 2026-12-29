package app.conduit.android.push

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import app.conduit.android.proto.Approval
import app.conduit.android.proto.StreamEvent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Direct Connection alerts while the app is in use (#597): one counts as seen only when its own chat is on
 * screen. On another screen it waits for the app to be left, and shows then once, unless the chat was
 * opened, answered, muted or switched off meanwhile. The made-up host below lists a reply and a wait.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class HeldDirectAlertTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val manager get() = context.getSystemService(NotificationManager::class.java)

    // What a restart keeps: the saved cursors and claims, and the shade.
    private val store = InMemoryPushStore()
    private val cursors = mutableMapOf("wait:default" to 1000.0)

    private var inUse = false
    private val replies = mutableListOf<String>()
    private var waiting = ""
    private var muted = ""
    private var muteLookupDown = false
    private var duringMuteLookup: suspend () -> Unit = {}
    private val events = MutableSharedFlow<StreamEvent>(extraBufferCapacity = 8)

    private lateinit var notifier: PushNotifier
    private lateinit var watcher: DirectHostPushWatcher
    private lateinit var bridge: DirectWebSocketBridge

    private fun json(raw: String): JsonObject = Json.parseToJsonElement(raw).jsonObject

    /** The app starts afresh, as after the process was killed. */
    private fun TestScope.restart() {
        store.notificationDetail = NotificationDetail.ChatNames
        val memory = DirectPollMemory(store)
        notifier = PushNotifier(
            context, store, MemorySeenStore(), sharedPollMemory = memory,
            isAppInForeground = { inUse }, onChatOpened = { watcher.chatOpened(it) },
        )
        watcher = DirectHostPushWatcher(
            dashboard = DashboardRequest { _, path, _, query, _ ->
                when (path) {
                    DirectHostPushWatcher.WAITING_PATH -> {
                        val after = query.first { it.first == "after" }.second.toDouble()
                        val fresh = replies.filter { json(it)["at"].toString().toDouble() > after }
                        json("""{"waiting":[$waiting],"replies":[${fresh.joinToString()}],"now":1500.0}""")
                    }
                    DirectHostPushWatcher.MUTED_CHATS_PATH -> {
                        duringMuteLookup()
                        check(!muteLookupDown) { "host unreachable" }
                        json("""{"chats":[$muted]}""")
                    }
                    else -> JsonObject(emptyMap())
                }
            },
            activeProfile = { "default" },
            isSignedIn = { true },
            memory = memory,
            onAlert = notifier::postDirectNotification,
            isHeld = notifier::holdsForForeground,
            pollIntervalMs = { 20_000L },
            clock = { 1_700_000_000_000L + testScheduler.currentTime },
            elapsedClock = { testScheduler.currentTime },
            readReplyCursor = { cursors[it] },
            writeReplyCursor = { key, value -> cursors[key] = value },
        )
        bridge = DirectWebSocketBridge(
            events, activeProfile = { "default" }, isEnabled = { true }, memory = memory,
            onAlert = notifier::postDirectNotification, isHeld = notifier::holdsForForeground, onTriggerSweep = {},
        )
    }

    private fun reply(id: String, at: Double, chat: String = "chat-a") {
        replies += """{"id":"$id","kind":"reply","session_id":"$chat","session_ids":["$chat"],"stored_session_id":"$chat","at":$at,"session_title":"Chat $chat","body":"Done."}"""
    }

    private fun titles() = manager.activeNotifications.map { sbn ->
        val extras = sbn.notification.extras
        (extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE) ?: extras.getCharSequence(Notification.EXTRA_TITLE)).toString()
    }

    private val approval =
        """{"id":"req-1","kind":"approval","title":"Run it","summary":"ls","session_ids":["chat-a"],"decision":{"request_id":"req-1"}}"""

    private fun shown() = manager.activeNotifications.size

    private suspend fun sweep() {
        watcher.pollOnce()
    }

    private fun scene(body: suspend TestScope.() -> Unit) = runTest {
        shadowOf(context).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        manager.cancelAll()
        restart()
        body()
    }

    @After
    fun tearDown() {
        VisibleChat.clear()
        manager.cancelAll()
    }

    @Test fun `opened before the check, on another screen, it shows once the app is left`() = scene {
        reply("r1", 1010.0)
        inUse = true
        sweep()
        assertEquals(0, shown())
        assertEquals("the cursor stays behind it", 1000.0, cursors["wait:default"]!!, 0.0)
        inUse = false
        sweep()
        assertEquals(1, shown())
        sweep()
        assertEquals(1, shown())
    }

    @Test fun `another screen open when it arrives, it shows once the app is left`() = scene {
        inUse = true
        sweep()
        reply("r1", 1010.0)
        sweep()
        assertEquals(0, shown())
        inUse = false
        sweep()
        assertEquals(1, shown())
    }

    @Test fun `its chat on screen, nothing shows now or after`() = scene {
        VisibleChat.show(live = "chat-a", stored = "chat-a", profile = "default")
        inUse = true
        reply("r1", 1010.0)
        sweep()
        assertEquals(1010.0, cursors["wait:default"]!!, 0.0)
        VisibleChat.clear()
        inUse = false
        sweep()
        assertEquals(0, shown())
    }

    @Test fun `read before leaving, it does not show, even for a short visit`() = runTest {
        shadowOf(context).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        manager.cancelAll()
        restart()
        reply("r1", 1010.0)
        reply("r2", 1011.0, chat = "chat-b")
        inUse = true
        watcher.start(backgroundScope)
        runCurrent()
        assertEquals(0, shown())
        // Opened and left again between two checks: opening the chat settles its alert at once.
        VisibleChat.show(live = "chat-a", stored = "chat-a", profile = "default")
        notifier.clearForChat("default", listOf("chat-a"))
        runCurrent()
        VisibleChat.clear()
        inUse = false
        advanceTimeBy(20_000L)
        runCurrent()
        assertEquals("only the other chat's alert is left", 1, shown())
        assertTrue(titles().single().contains("chat-b"))
    }

    @Test fun `a mute lookup that fails when it is let go keeps it held for the next check`() = scene {
        reply("r1", 1010.0)
        inUse = true
        sweep()
        muted = """{"session_id":"chat-a"}"""
        muteLookupDown = true
        inUse = false
        sweep()
        assertEquals("not shown on an unknown mute", 0, shown())
        assertEquals("the cursor stays behind it", 1000.0, cursors["wait:default"]!!, 0.0)
        muteLookupDown = false
        sweep()
        assertEquals("muted, as the next lookup says", 0, shown())
        assertEquals(1010.0, cursors["wait:default"]!!, 0.0)
    }

    @Test fun `the app used again during the mute lookup holds it again, unclaimed`() = scene {
        reply("r1", 1010.0)
        inUse = true
        sweep()
        inUse = false
        duringMuteLookup = { inUse = true }
        sweep()
        assertEquals(0, shown())
        duringMuteLookup = {}
        inUse = false
        sweep()
        assertEquals("still to show after the app is left", 1, shown())
    }

    @Test fun `a dashboard switch during the mute lookup drops the old reply`() = scene {
        reply("r1", 1010.0)
        inUse = true
        sweep()
        inUse = false
        duringMuteLookup = { watcher.clearReplyCursors() }
        sweep()
        assertEquals(0, shown())
        duringMuteLookup = {}
        sweep()
        assertEquals("it was neither shown nor claimed", 1, shown())
    }

    @Test fun `its chat opened during the mute lookup settles it, a new reply there still shows`() = scene {
        reply("r1", 1010.0)
        inUse = true
        sweep()
        inUse = false
        duringMuteLookup = { notifier.clearForChat("default", listOf("chat-a")) }
        sweep()
        assertEquals(0, shown())
        duringMuteLookup = {}
        sweep()
        assertEquals("the visit settled it", 0, shown())
        reply("r2", 1020.0)
        sweep()
        assertEquals(1, shown())
    }

    @Test fun `a room opened and left settles its held approval`() = scene {
        waiting = """{"id":"req-2","kind":"approval","room":"room-1","summary":"ls","session_ids":[],"decision":{"request_id":"req-2"}}"""
        inUse = true
        sweep()
        assertEquals(0, shown())
        VisibleChat.showRoom("room-1")
        notifier.clearForRoom("room-1")
        VisibleChat.clearRoom()
        inUse = false
        sweep()
        assertEquals(0, shown())
    }

    @Test fun `holding the same replies again at capacity keeps them all until their chat opens`() = scene {
        inUse = true
        repeat(64) { reply("r$it", 1010.0 + it) }
        sweep()
        sweep()
        watcher.chatOpened(OpenedChat("default", listOf("chat-a")))
        inUse = false
        sweep()
        assertEquals(0, shown())
    }

    @Test fun `opening the chat named only in the decision settles its approval`() {
        val alert = DirectAlert(
            id = "req", type = "approval.needed", profile = "default", sessionId = null,
            decision = json("""{"session_key":"chat-a"}"""),
        )
        assertFalse(VisibleChat.settles(OpenedChat("default", listOf("chat-b"), includeWaiting = true), alert))
        assertTrue(VisibleChat.settles(OpenedChat("default", listOf("chat-a"), includeWaiting = true), alert))
    }

    @Test fun `an invite answered from its list settles the invite, not a reply in that room`() {
        val answered = OpenedChat(profile = null, roomId = "room-1", invitesOnly = true)
        fun alert(type: String) = DirectAlert(id = type, type = type, profile = "default", sessionId = null, roomId = "room-1")
        assertTrue(VisibleChat.settles(answered, alert("room.invite")))
        assertFalse(VisibleChat.settles(answered, alert("response.ready")))
        assertTrue(VisibleChat.settles(OpenedChat(profile = null, roomId = "room-1"), alert("response.ready")))
    }

    @Test fun `a held approval waits for the chat that can answer it, not the overlay or a work row`() = scene {
        waiting = approval
        inUse = true
        sweep()
        VisibleChat.showOverlay("chat-a", "chat-a", "default")
        notifier.clearForChat("default", listOf("chat-a"))
        VisibleChat.clearOverlay()
        notifier.clearForChat("default", listOf("chat-a"))
        inUse = false
        sweep()
        assertEquals("still to answer", 1, shown())

        manager.cancelAll()
        waiting = approval.replace("req-1", "req-3")
        inUse = true
        sweep()
        VisibleChat.show(live = "chat-a", stored = "chat-a", profile = "default")
        notifier.clearForChat("default", listOf("chat-a"))
        VisibleChat.clear()
        inUse = false
        sweep()
        assertEquals("its chat was opened", 0, shown())
    }

    @Test fun `leaving and returning twice shows it once, and so does a restart`() = scene {
        reply("r1", 1010.0)
        inUse = true
        sweep()
        inUse = false
        sweep()
        assertEquals(1, shown())
        repeat(2) {
            inUse = true
            sweep()
            inUse = false
            sweep()
        }
        restart()
        sweep()
        assertEquals(1, shown())
    }

    @Test fun `a restart while it is held still shows it once, after the app is left`() = scene {
        reply("r1", 1010.0)
        inUse = true
        sweep()
        restart()
        sweep()
        assertEquals(0, shown())
        inUse = false
        sweep()
        assertEquals(1, shown())
        restart()
        sweep()
        assertEquals(1, shown())
    }

    @Test fun `switched off before the app is left, it does not show`() = scene {
        reply("r1", 1010.0)
        inUse = true
        sweep()
        store.notificationPreferences = store.notificationPreferences.copy(responseReady = false)
        inUse = false
        sweep()
        assertEquals(0, shown())
        store.notificationPreferences = store.notificationPreferences.copy(responseReady = true)
        sweep()
        assertEquals("it was dealt with, not kept", 0, shown())
    }

    @Test fun `muted before the app is left, it does not show`() = scene {
        reply("r1", 1010.0)
        inUse = true
        sweep()
        muted = """{"session_id":"chat-a"}"""
        inUse = false
        sweep()
        assertEquals(0, shown())
        muted = ""
        sweep()
        assertEquals(0, shown())
    }

    @Test fun `a wait answered before the app is left does not show, one still waiting shows once`() = scene {
        waiting = approval
        inUse = true
        sweep()
        assertEquals(0, shown())
        waiting = ""
        inUse = false
        sweep()
        assertEquals(0, shown())
        waiting = approval
        inUse = true
        sweep()
        inUse = false
        sweep()
        sweep()
        assertEquals(1, shown())
    }

    @Test fun `an approval the app hears live while another screen is open shows once, after it is left`() = scene {
        inUse = true
        bridge.handleEvent(StreamEvent.ApprovalRequest("chat-a", Approval(sessionId = "chat-a", requestId = "req-1", command = "ls", description = "ls")))
        assertEquals(0, shown())
        waiting = approval
        sweep()
        assertEquals(0, shown())
        inUse = false
        sweep()
        sweep()
        assertEquals(1, shown())
    }

    @Test fun `a call and an alert for the chat on screen are never held`() = scene {
        inUse = true
        VisibleChat.show(live = "chat-a", stored = "chat-a", profile = "default")
        fun alert(type: String, chat: String) = DirectAlert(id = "$type:$chat", type = type, profile = "default", sessionId = chat, sessionIds = listOf(chat))
        assertFalse(notifier.holdsForForeground(alert("response.ready", "chat-a")))
        assertTrue(notifier.holdsForForeground(alert("response.ready", "chat-b")))
        assertFalse("a call rings", notifier.holdsForForeground(alert("call.requested", "chat-b")))
        assertFalse("a phone change syncs at once", notifier.holdsForForeground(alert("phone.changes", "chat-b")))
        inUse = false
        assertFalse(notifier.holdsForForeground(alert("response.ready", "chat-b")))
    }
}
