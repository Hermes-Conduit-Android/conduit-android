package app.conduit.android.messages

import android.app.Application
import android.app.KeyguardManager
import android.app.Notification
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.UserHandle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import app.conduit.android.assistant.AssistantMessagesUi
import app.conduit.android.assistant.AssistantMode
import app.conduit.android.assistant.AssistantReadyStage
import app.conduit.android.assistant.AssistantStageState
import app.conduit.android.assistant.parseScreenContextBubble
import app.conduit.android.data.AppStrings
import app.conduit.android.data.ChatState
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role
import app.conduit.android.ui.ConduitTypography
import app.conduit.android.ui.LiquidOrbFramePolicy
import app.conduit.android.ui.ObserveMessageReplyDrafts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h640dp")
class MessageManifestAndUiTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val app get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        AppStrings.resolver = null
        LiquidOrbFramePolicy.isHeldStillForTests = true
    }

    @After
    fun tearDown() {
        AppStrings.resolver = null
        LiquidOrbFramePolicy.isHeldStillForTests = false
    }

    @Test
    fun `manifest registers permission-gated listener non-exported receiver and no SMS permissions`() {
        val pm = app.packageManager
        val listener = pm.getServiceInfo(
            ComponentName(app.packageName, ConduitNotificationListenerService::class.java.name),
            PackageManager.GET_META_DATA,
        )
        assertTrue(listener.exported)
        assertEquals("android.permission.BIND_NOTIFICATION_LISTENER_SERVICE", listener.permission)
        val services = pm.queryIntentServices(
            Intent(NotificationListenerService.SERVICE_INTERFACE).setPackage(app.packageName),
            PackageManager.ResolveInfoFlags.of(0),
        )
        assertTrue(services.any { it.serviceInfo?.name == ConduitNotificationListenerService::class.java.name })
        val receiver = pm.getReceiverInfo(
            ComponentName(app.packageName, MessageReplyActionReceiver::class.java.name),
            PackageManager.GET_META_DATA,
        )
        assertFalse(receiver.exported)
        val composeActivity = pm.getActivityInfo(
            ComponentName(app.packageName, MessageComposeActivity::class.java.name),
            PackageManager.GET_META_DATA,
        )
        assertFalse(composeActivity.exported)

        val perms = pm.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty().toSet()
        assertFalse("android.permission.READ_SMS" in perms)
        assertFalse("android.permission.RECEIVE_SMS" in perms)
        assertFalse("android.permission.SEND_SMS" in perms)

        // Keyguard lock alone (with AppLock unlocked) must report device locked.
        val km = app.getSystemService(KeyguardManager::class.java)
        val shadowKm = Shadows.shadowOf(km)
        shadowKm.setKeyguardLocked(false)
        assertFalse(isDeviceLocked(app, appLockLocked = false))
        shadowKm.setKeyguardLocked(true)
        assertTrue(isDeviceLocked(app, appLockLocked = false))
        shadowKm.setKeyguardLocked(false)
    }

    @Test
    fun `message prefs persist choices and parse trusted senders`() {
        val prefs = MessagePrefs(app)
        assertEquals(MessageHandlingMode.Off, prefs.handlingMode)
        assertFalse(prefs.autoReplyEnabled)
        assertTrue(prefs.includeAppointmentNotifications)
        assertTrue(prefs.offerInAssistant)
        assertFalse(prefs.autoAttachOnIntent)

        prefs.handlingMode = MessageHandlingMode.BotChat
        prefs.targetProfile = "muse"
        prefs.autoReplyEnabled = true
        prefs.autoAttachOnIntent = true
        prefs.autoReplyTrustedSenders = MessagePrefs.parseTrustedSenders("Mom, Alex\nDr. Smith")

        val reloaded = MessagePrefs(app)
        assertEquals(MessageHandlingMode.BotChat, reloaded.handlingMode)
        assertEquals("muse", reloaded.targetProfile)
        assertTrue(reloaded.autoReplyEnabled)
        assertTrue(reloaded.autoAttachOnIntent)
        assertEquals(setOf("Mom", "Alex", "Dr. Smith"), reloaded.autoReplyTrustedSenders)
    }

    @Test
    fun `assistant overlay shows messages chip inline reply card and parses bubble badge`() {
        var attached by mutableStateOf(false)
        var sentPayload: Pair<String, String>? = null
        var dismissedId: String? = null
        val draft = MessageReplyDraft(
            id = "draft_1",
            notificationKey = "k1",
            appLabel = "Messages",
            target = "Dr. Smith",
            replyText = "C",
        )

        composeRule.setContent {
            MaterialTheme(typography = ConduitTypography) {
                AssistantReadyStage(
                    AssistantStageState(
                        mode = AssistantMode.Keyboard,
                        headerTitle = "Muse",
                        chatState = ChatState(),
                        reduceMotion = true,
                        messagesUi = AssistantMessagesUi(
                            canAttach = true,
                            count = 2,
                            attached = attached,
                            onToggle = { attached = !attached },
                            draft = draft,
                            onSendDraft = { id, text -> sentPayload = id to text },
                            onDismissDraft = { dismissedId = it },
                        ),
                    ),
                )
            }
        }

        composeRule.onNodeWithText("Messages (2)").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("Messages (2)").assertIsSelected()
        composeRule.onNodeWithText("Reply to Dr. Smith").assertIsDisplayed()
        composeRule.onNodeWithText("Send reply").assertIsDisplayed().performClick()
        assertEquals("draft_1" to "C", sentPayload)
        composeRule.onNodeWithText("Dismiss").assertIsDisplayed().performClick()
        assertEquals("draft_1", dismissedId)

        val parsed = parseScreenContextBubble("[Phone messages — 2 recent]\n- id: msg_1 | Message\n\nReply to Mom")
        assertEquals(2, parsed.messageContextCount)
        assertEquals("Reply to Mom", parsed.body)
    }

    @Test
    fun `observer ignores historical turns and fires once when a live turn settles`() {
        val bridge = MessageBridge(CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
        val historyMsg = ChatMessage(
            id = "srv-1",
            role = Role.Assistant,
            text = "Done.\n```text_reply\nto: Alex\nphone: +15551234567\nmessage: Old reply\n```",
        )
        var messages by mutableStateOf(listOf(historyMsg))
        var busy by mutableStateOf(false)
        var streaming by mutableStateOf(false)

        composeRule.setContent {
            ObserveMessageReplyDrafts(messages = messages, busy = busy, streaming = streaming, bridge = bridge, key = "chat-1")
        }
        composeRule.waitForIdle()
        // Opening a chat with a historical text_reply must NOT re-queue a draft.
        assertTrue(bridge.drafts.value.isEmpty())

        // New live turn starts busy, then settles.
        busy = true
        composeRule.waitForIdle()
        val liveMsg = ChatMessage(
            id = "live-2",
            role = Role.Assistant,
            text = "Drafted.\n```text_reply\nto: Taylor\nphone: +15550001111\nmessage: Goodnight!\n```",
        )
        messages = listOf(historyMsg, liveMsg)
        busy = false
        composeRule.waitForIdle()
        assertEquals(1, bridge.drafts.value.size)
        assertEquals("Goodnight!", bridge.drafts.value[0].replyText)

        // Server ID reconciliation of the same message must NOT create a duplicate draft.
        bridge.dismissDraft(bridge.drafts.value[0].id)
        messages = listOf(historyMsg, liveMsg.copy(id = "srv-2"))
        composeRule.waitForIdle()
        assertTrue(bridge.drafts.value.isEmpty())

        // A new turn producing the exact same reply text MUST create a fresh draft.
        busy = true
        composeRule.waitForIdle()
        messages = listOf(historyMsg, liveMsg.copy(id = "srv-2"), liveMsg.copy(id = "live-3"))
        busy = false
        composeRule.waitForIdle()
        assertEquals(1, bridge.drafts.value.size)
        assertEquals("Goodnight!", bridge.drafts.value[0].replyText)
    }

    @Test
    fun `extractNotification skips self-sent MessagingStyle replies and non-freeform inputs`() {
        val me = Person.Builder().setName("Me").setKey("self").build()
        val mom = Person.Builder().setName("Mom").setKey("mom").build()
        val pi = PendingIntent.getBroadcast(app, 1, Intent("test.reply"), PendingIntent.FLAG_IMMUTABLE)
        val freeFormAction = NotificationCompat.Action.Builder(0, "Reply", pi)
            .addRemoteInput(RemoteInput.Builder("reply").setAllowFreeFormInput(true).build())
            .build()
        val choiceOnlyAction = NotificationCompat.Action.Builder(0, "Like", pi)
            .addRemoteInput(RemoteInput.Builder("choice").setAllowFreeFormInput(false).build())
            .build()

        @Suppress("DEPRECATION")
        fun sbn(notification: Notification) = StatusBarNotification(
            "com.google.android.apps.messaging",
            "com.google.android.apps.messaging",
            1,
            null,
            1000,
            1000,
            0,
            notification,
            UserHandle.getUserHandleForUid(1000),
            2_000L,
        )

        val selfEchoNullPerson = NotificationCompat.Builder(app, "ch")
            .setSmallIcon(android.R.drawable.sym_action_chat)
            .setContentTitle("Mom")
            .setStyle(
                NotificationCompat.MessagingStyle(me)
                    .addMessage("Dinner?", 1_000L, mom)
                    .addMessage("On my way!", 1_500L, null as Person?),
            )
            .addAction(freeFormAction)
            .build()
        assertNull(ConduitNotificationListenerService.extractNotification(app, sbn(selfEchoNullPerson)))

        val selfEchoSameUser = NotificationCompat.Builder(app, "ch")
            .setSmallIcon(android.R.drawable.sym_action_chat)
            .setContentTitle("Mom")
            .setStyle(
                NotificationCompat.MessagingStyle(me)
                    .addMessage("On my way!", 1_500L, me),
            )
            .addAction(freeFormAction)
            .build()
        assertNull(ConduitNotificationListenerService.extractNotification(app, sbn(selfEchoSameUser)))

        val remoteIncoming = NotificationCompat.Builder(app, "ch")
            .setSmallIcon(android.R.drawable.sym_action_chat)
            .setContentTitle("Mom")
            .setStyle(NotificationCompat.MessagingStyle(me).addMessage("Are you free?", 1_750L, mom))
            .addAction(choiceOnlyAction)
            .build()
        val extracted = ConduitNotificationListenerService.extractNotification(app, sbn(remoteIncoming))
        assertNotNull(extracted)
        assertEquals("Mom", extracted!!.first.sender)
        assertEquals("Are you free?", extracted.first.text)
        assertEquals(1_750L, extracted.first.timestampMs)
        assertFalse(extracted.first.hasRemoteInput)

        val smsIntent = smsComposerIntent("+1 (555) 123-4567", "Hi")
        assertEquals("smsto:+15551234567", smsIntent.dataString)
    }
}
