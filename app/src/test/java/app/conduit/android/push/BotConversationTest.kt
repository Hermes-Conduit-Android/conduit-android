package app.conduit.android.push

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import app.conduit.android.launch.AppShortcuts
import app.conduit.android.launch.ChatIndex
import app.conduit.android.launch.ChatIndexContext
import com.google.crypto.tink.subtle.ChaCha20Poly1305
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Bot Chat replies as Android conversations (#411): which alerts join a bot's conversation, and which stay out of it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class BotConversationTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val manager: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private val store = InMemoryPushStore().apply { notificationDetail = NotificationDetail.Previews }
    private var appLock = false

    private val notifier = PushNotifier(
        context, store, MemorySeenStore(),
        dashboardIdProvider = { DASHBOARD },
        canonicalBotChatIdsProvider = { setOf("$it-bot-chat") },
        publishBotConversation = { dashboardId, profile, name ->
            val signedIn = ChatIndexContext(dashboardId ?: DASHBOARD, "Home", "default").takeUnless { appLock }
            ChatIndex.botEntry(signedIn, profile, name, "$profile-bot-chat")?.let { AppShortcuts.publishBotConversation(context, it, photo = null) }
        },
    )

    private fun post(
        type: String,
        body: String,
        profile: String = "default",
        session: String = "$profile-bot-chat",
        place: String? = null,
        level: String? = null,
        workRef: String? = null,
        roomId: String? = null,
    ) = notifier.postDirectNotification(
        DirectAlert(
            id = body, type = type, profile = profile, sessionId = session, body = body, collapseId = body,
            place = place, level = level, workRef = workRef, roomId = roomId, dashboardId = DASHBOARD,
        ),
    )

    private fun shown(): List<Notification> = manager.activeNotifications.map { it.notification }
    private fun conversations(): Map<String, List<String>> =
        shown().filter { it.shortcutId != null }.associate { it.shortcutId to texts(it) }

    private fun texts(notification: Notification): List<String> =
        NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)!!.messages.map { it.text.toString() }

    private fun conversationId(profile: String) = ChatIndex.botShortcutId(DASHBOARD, profile)

    @Test
    fun `each bot's replies are one conversation and its other alerts stay out of it`() {
        post("response.ready", "First answer")
        post("response.ready", "Backups are fine", place = "Backup check")
        post("background_task.finished", "Task done", workRef = "W1")
        post("turn.failed", "Second answer failed")
        post("approval.needed", "Restart nginx?")
        post("response.ready", "Quiet note", level = "passive")
        post("response.ready", "A named chat", session = "tax-prep")
        post("response.ready", "In a room", roomId = "room-1")
        post("response.ready", "Hello from Mira", profile = "mira")

        assertEquals(
            mapOf(
                conversationId("default") to listOf("First answer", "Second answer failed"),
                conversationId("mira") to listOf("Hello from Mira"),
            ),
            conversations().mapValues { (_, texts) -> texts.map { it.substringAfter(" · ") } },
        )
        for (notification in shown().filter { it.shortcutId != null }) {
            assertEquals("replies", notification.channelId)
            assertEquals(notification.shortcutId, notification.locusId?.id)
        }

        // Opening the Bot Chat still clears what came from the bot, conversation or not, and keeps the approval.
        notifier.clearForChat("default", listOf("default-bot-chat"))
        assertEquals(setOf(conversationId("mira")), conversations().keys)
        assertEquals(1, shown().count { it.channelId == "approvals" })
        assertEquals(0, shown().count { "Backup check" in it.extras.toString() || "Task done" in it.extras.toString() })
    }

    @Test
    fun `a bot's conversation and its other alerts count as one chat on the badge`() {
        post("response.ready", "Answer")
        post("background_task.finished", "Task done", workRef = "W1")
        assertEquals(2, shown().size)
        assertEquals(1, notifier.tracker.badgeCount(NotificationBadgeMode.Chats))
    }

    @Test
    fun `Generic and App Lock end the conversation and leave none of its words`() {
        post("response.ready", "SECRET one")
        store.notificationDetail = NotificationDetail.Generic
        post("response.ready", "SECRET two")
        assertNull(shown().single().shortcutId)
        assertEquals(0, texts(shown().single()).count { "SECRET" in it })

        manager.cancelAll()
        store.notificationDetail = NotificationDetail.Previews
        post("response.ready", "SECRET three")
        store.notificationDetail = NotificationDetail.Generic
        post("background_task.finished", "Task done", workRef = "W1")
        assertNull(shown().single().shortcutId)

        manager.cancelAll()
        store.notificationDetail = NotificationDetail.Previews
        post("response.ready", "Before the lock")
        appLock = true
        post("response.ready", "After the lock")
        assertNull(shown().single().shortcutId)
    }

    @Test
    @Config(sdk = [28])
    fun `before Android 11 a bot keeps its one grouped notification`() {
        post("response.ready", "Answer")
        post("background_task.finished", "Task done", workRef = "W1")
        assertNull(shown().single().shortcutId)
    }

    @Test
    fun `a relay push is a conversation only when it verifies`() {
        val record = NotificationE2E.newRecord("inst-1", "gw-1", DASHBOARD, "default")
        val content = buildJsonObject {
            put("body", "Sealed answer")
            put("session_id", "default-bot-chat")
            put("session_title", "Bot Chat")
            put("profile", "default")
        }
        // A pairing without keys: the words arrive in plain text, from whoever could reach the relay.
        notifier.handle(
            buildJsonObject {
                putJsonObject("aps") { putJsonObject("alert") { put("title", "Hermes"); put("body", "Plain answer") } }
                put("conduit", JsonObject(content + buildJsonObject { put("type", "response.ready") }))
            },
            "plain",
        )
        assertEquals(1, shown().size)
        assertEquals(emptyMap<String, List<String>>(), conversations())

        store.saveKey(record)
        notifier.handle(sealed(record, content), "sealed")
        assertEquals(mapOf(conversationId("default") to listOf("Sealed answer")), conversations())
    }

    /** A push as the notifier's `e2e.py` seals it (z=0). */
    private fun sealed(record: NotificationE2E.KeyRecord, content: JsonObject): JsonObject {
        val iat = System.currentTimeMillis() / 1000
        val aad = NotificationE2E.pushAad(record.kid, record.installationId, record.gatewayId, "m-1", "response.ready", iat, TOKEN, 0, "")
        val box = ChaCha20Poly1305(NotificationE2E.keys(record.secret).push).encrypt(content.toString().toByteArray(), aad)
        return buildJsonObject {
            putJsonObject("conduit") { put("type", "response.ready") }
            putJsonObject("conduit_e2e") {
                put("v", 1)
                put("kid", record.kid)
                put("msg", "m-1")
                put("iat", iat)
                put("tok", TOKEN)
                put("z", 0)
                put("req", "")
                put("n", NotificationE2E.base64Url(box.copyOfRange(0, 12)))
                put("ct", NotificationE2E.base64Url(box.copyOfRange(12, box.size)))
            }
        }
    }

    private companion object {
        const val DASHBOARD = "3f2b8c1e-4d5a-4b6c-8d7e-9f0a1b2c3d4e"
        const val TOKEN = "0123456789abcdef"
    }
}
