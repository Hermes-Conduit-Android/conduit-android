package app.conduit.android.push

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Robolectric coverage for eager notification-channel creation (the #141
 * follow-up): [PushNotifier.ensureChannels] is what `ConduitApp.onCreate`
 * calls at startup so the approvals and replies channels exist in Android
 * Settings before the first push posts.
 *
 * `@Config(sdk = [35])` because the SDK 36 android-all needs JDK 21 and CI
 * runs JDK 17 (channel creation/importance are identical at both levels),
 * and a plain `Application` rather than ConduitApp: `ConduitApp.onCreate`
 * itself is intentionally not exercised here (it wires encrypted stores,
 * Firebase tokens, connectivity and the connection) — see
 * IncomingCallsChannelsTest for the full rationale. The ensure functions
 * ConduitApp.onCreate calls are covered directly.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PushNotifierChannelsTest {

    private val context: Context
        get() = RuntimeEnvironment.getApplication()

    private val manager: NotificationManager
        get() = context.getSystemService(NotificationManager::class.java)

    private fun notifier() = PushNotifier(context, InMemoryPushStore(), MemorySeenStore())

    @Test
    fun ensureChannelsCreatesApprovalsRepliesPassiveAndLiveConnectionChannels() {
        assertNull(manager.getNotificationChannel("approvals"))
        assertNull(manager.getNotificationChannel("replies"))
        assertNull(manager.getNotificationChannel("passive"))
        assertNull(manager.getNotificationChannel(PushNotifier.CHANNEL_TURN_PROGRESS))
        assertNull(manager.getNotificationChannel(DirectNotificationService.CHANNEL_LIVE_CONNECTION))

        notifier().ensureChannels()
        DirectNotificationService.ensureChannel(context)

        val approvals = manager.getNotificationChannel("approvals")
        assertNotNull("approvals channel", approvals)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, approvals!!.importance)

        val replies = manager.getNotificationChannel("replies")
        assertNotNull("replies channel", replies)
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, replies!!.importance)

        val passive = manager.getNotificationChannel("passive")
        assertNotNull("passive channel", passive)
        assertEquals(NotificationManager.IMPORTANCE_LOW, passive!!.importance)

        val turnProgress = manager.getNotificationChannel(PushNotifier.CHANNEL_TURN_PROGRESS)
        assertNotNull("turn_progress channel", turnProgress)
        assertEquals(NotificationManager.IMPORTANCE_LOW, turnProgress!!.importance)
        assertFalse("turn_progress must not show badge", turnProgress.canShowBadge())

        val live = manager.getNotificationChannel(DirectNotificationService.CHANNEL_LIVE_CONNECTION)
        assertNotNull("live_connection channel", live)
        assertEquals(NotificationManager.IMPORTANCE_MIN, live!!.importance)
    }

    @Test
    fun ensureChannelsIsIdempotent() {
        val notifier = notifier()
        notifier.ensureChannels()
        val approvalsImportance = manager.getNotificationChannel("approvals")!!.importance
        val repliesImportance = manager.getNotificationChannel("replies")!!.importance
        val channelCount = shadowOf(manager).notificationChannels.size

        // A second call creates nothing new and changes no importance.
        notifier.ensureChannels()

        assertEquals(approvalsImportance, manager.getNotificationChannel("approvals")!!.importance)
        assertEquals(repliesImportance, manager.getNotificationChannel("replies")!!.importance)
        assertEquals(channelCount, shadowOf(manager).notificationChannels.size)
    }

    @Test
    fun ensureChannelsPreservesPreExistingChannelSettings() {
        // Channels the person already has (possibly retuned in Settings) are
        // left untouched: Android locks a channel's importance at creation.
        manager.createNotificationChannel(
            NotificationChannel("approvals", "Approvals and questions", NotificationManager.IMPORTANCE_LOW),
        )
        manager.createNotificationChannel(
            NotificationChannel("replies", "Replies", NotificationManager.IMPORTANCE_HIGH),
        )

        notifier().ensureChannels()

        assertEquals(
            NotificationManager.IMPORTANCE_LOW,
            manager.getNotificationChannel("approvals")!!.importance,
        )
        assertEquals(
            NotificationManager.IMPORTANCE_HIGH,
            manager.getNotificationChannel("replies")!!.importance,
        )
    }

    @Test
    fun liveTurnNotificationRedactsTitleAndProfileWhenGeneric() {
        val store = InMemoryPushStore().apply { notificationDetail = NotificationDetail.Generic }
        var ensureCalls = 0
        val liveNotifier = AndroidLiveTurnNotifier(context, store, { ensureCalls++; notifier().ensureChannels() })
        val attrs = TurnProgressAttributes(
            chatTitle = "Secret Project",
            startedAtMs = 1_700_000_000_000L,
            linkSessionId = "s-1",
            sessionIds = setOf("s-1", "live-1"),
            profile = "work",
            profileName = "WorkBot",
            dashboardId = "dash-1",
        )
        val state = TurnProgressState(phase = TurnPhase.TOOL, tool = ToolCategory.TERMINAL, tools = 2, contextPercent = 35)
        val notif = liveNotifier.buildNotification(46_010, "key-1", attrs, state)

        assertEquals("Running a command", notif.extras.getString(Notification.EXTRA_TITLE))
        assertEquals("Hermes", notif.extras.getString(Notification.EXTRA_SUB_TEXT))
        assertEquals("2 tools · Context 35%", notif.extras.getString(Notification.EXTRA_TEXT))
        assertEquals(Notification.VISIBILITY_PRIVATE, notif.visibility)
        assertNotNull(notif.publicVersion)
        assertEquals("Hermes", notif.publicVersion.extras.getString(Notification.EXTRA_SUB_TEXT))
        assertNull(notif.publicVersion.extras.getString(AndroidLiveTurnNotifier.EXTRA_TURN_STATE))
        assertTrue((notif.flags and Notification.FLAG_ONGOING_EVENT) != 0)
        assertTrue(notif.extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER))
        assertEquals(35, notif.extras.getInt(Notification.EXTRA_PROGRESS))
        assertFalse(notif.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))

        // Generic mode must never write plaintext chat title or profile name into Notification.extras.
        val rawExtrasJson = notif.extras.getString(AndroidLiveTurnNotifier.EXTRA_TURN_STATE).orEmpty()
        assertFalse("chat title leaked into extras", rawExtrasJson.contains("Secret Project"))
        assertFalse("profile name leaked into extras", rawExtrasJson.contains("WorkBot"))

        val parsed = AndroidLiveTurnNotifier.parseExtras(notif.extras)
        assertNotNull(parsed)
        assertEquals("key-1", parsed!!.first)
        assertEquals(attrs.copy(chatTitle = "Hermes", profileName = null), parsed.second)
        assertEquals(state, parsed.third)
        // Must stay isolated from PushNotifier's NotificationTracker (never counted in badge or swept as a push alert).
        assertNull(PushNotifier.entryFromExtras(46_010, notif.extras))

        // ensureChannels runs once across multiple post() calls.
        liveNotifier.post(46_010, "key-1", attrs, state)
        liveNotifier.post(46_010, "key-1", attrs, state.copy(tools = 3))
        assertEquals(1, ensureCalls)
    }

    @Test
    fun liveTurnNotificationShowsChatNamesActionsPublicRedactionAndFinishedFlags() {
        val store = InMemoryPushStore().apply { notificationDetail = NotificationDetail.ChatNames }
        val liveNotifier = AndroidLiveTurnNotifier(context, store, notifier()::ensureChannels)
        val attrs = TurnProgressAttributes(
            chatTitle = "Release prep",
            startedAtMs = 1_700_000_000_000L,
            linkSessionId = "s-2",
            sessionIds = setOf("s-2"),
            profile = "work",
            profileName = "Atlas",
            dashboardId = "dash-1",
        )
        val approvalNotif = liveNotifier.buildNotification(
            46_011,
            "key-2",
            attrs,
            TurnProgressState(phase = TurnPhase.APPROVAL),
        )
        assertEquals("Atlas · Release prep", approvalNotif.extras.getString(Notification.EXTRA_SUB_TEXT))
        assertEquals("Waiting for your approval", approvalNotif.extras.getString(Notification.EXTRA_TITLE))
        assertEquals(Notification.VISIBILITY_PRIVATE, approvalNotif.visibility)
        assertNotNull(approvalNotif.publicVersion)
        assertEquals("Hermes", approvalNotif.publicVersion.extras.getString(Notification.EXTRA_SUB_TEXT))
        assertNull(approvalNotif.publicVersion.extras.getString(AndroidLiveTurnNotifier.EXTRA_TURN_STATE))
        assertEquals(attrs, AndroidLiveTurnNotifier.parseExtras(approvalNotif.extras)?.second)
        assertEquals(1, approvalNotif.actions?.size)
        assertEquals("Review", approvalNotif.actions[0].title.toString())

        val doneNotif = liveNotifier.buildNotification(
            46_011,
            "key-2",
            attrs,
            TurnProgressState(phase = TurnPhase.DONE, endedAtMs = 1_700_000_010_000L),
        )
        assertEquals("Finished", doneNotif.extras.getString(Notification.EXTRA_TITLE))
        assertFalse((doneNotif.flags and Notification.FLAG_ONGOING_EVENT) != 0)
        assertTrue((doneNotif.flags and Notification.FLAG_AUTO_CANCEL) != 0)
        assertFalse(doneNotif.extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER))
    }
}
