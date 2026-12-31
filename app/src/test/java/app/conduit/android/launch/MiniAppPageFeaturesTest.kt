package app.conduit.android.launch

import android.Manifest
import android.app.Activity
import android.app.AlarmManager
import android.app.AlertDialog
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.job.JobScheduler
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Looper
import android.provider.Settings
import app.conduit.android.ConduitApp
import app.conduit.android.data.Credentials
import app.conduit.android.data.DashboardRegistry
import app.conduit.android.data.InMemoryCredentialStore
import app.conduit.android.data.InMemoryRegistryStorage
import app.conduit.android.data.MiniAppFeature
import app.conduit.android.data.MiniAppLimits
import app.conduit.android.data.MiniAppParse
import app.conduit.android.data.MiniAppRecord
import app.conduit.android.data.MiniAppStore
import java.io.File
import java.time.Duration
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowActivity
import org.robolectric.shadows.ShadowAlarmManager
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MiniAppPageFeaturesTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val context: Context get() = app
    private val spec = MiniAppParse.parse("""<meta name="conduit-app-id" content="timer"><title>Timer</title><p>hi</p>""")!!
    private val dir get() = File(context.filesDir, "mini-apps")
    private val replies = mutableListOf<JSONObject>()
    private val saved get() = MiniAppStore.get(context, "timer")!!
    private val question get() = (ShadowDialog.getLatestDialog() as AlertDialog?)?.takeIf { it.isShowing }
    private val notifications get() = shadowOf(context.getSystemService(NotificationManager::class.java)).allNotifications
    private val alarms get() = shadowOf(context.getSystemService(AlarmManager::class.java)).scheduledAlarms
    private val jobs get() = shadowOf(context.getSystemService(JobScheduler::class.java))

    @Before
    fun reset() {
        dir.deleteRecursively()
        MiniAppAccess.exactAlarms = { true }
        MiniAppAccess.fullScreen = { true }
        MiniAppForeground.clear()
        MiniAppNotify.listed = { _, _ -> null }
        val noop: () -> Unit = {}
        MiniAppRefresh.present = { _, _, done -> done()
            noop
        }
        MiniAppCleanup.wipeStorage = { _, _, done -> done(true) }
        MiniAppCleanup.disableShortcut = { _, _ -> true }
        MiniAppCleanup.restoreShortcut = { _, _ -> }
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        context.getSystemService(NotificationManager::class.java).cancelAll()
    }

    // ---- helpers, as in MiniAppActivityTest

    private fun runningApp(): MiniAppActivity {
        MiniAppStore.createOrUpdate(context, spec, "dash", "ada")!!
        val controller = Robolectric.buildActivity(MiniAppActivity::class.java, MiniAppActivity.intent(context, "timer"))
        val conduit = ConduitApp()
        ReflectionHelpers.setField(conduit, "credentialStore", InMemoryCredentialStore())
        ReflectionHelpers.setField(conduit, "dashboardRegistry", DashboardRegistry(InMemoryRegistryStorage()))
        ReflectionHelpers.callInstanceMethod<Unit>(
            ContextWrapper::class.java, conduit, "attachBaseContext", ReflectionHelpers.ClassParameter.from(Context::class.java, context),
        )
        ReflectionHelpers.setField(Activity::class.java, controller.get(), "mApplication", conduit)
        return controller.create().start().resume().get()
    }

    private fun saveApp() = MiniAppStore.createOrUpdate(context, spec, "dash", "ada")!!

    private fun allow(vararg features: MiniAppFeature) =
        features.forEach { assertTrue(MiniAppStore.setPermission(context, "timer", saved.instance, it, true)) }

    private fun grantAndroid(vararg permissions: String) = shadowOf(app).grantPermissions(*permissions)

    private fun MiniAppActivity.page(message: String, app: MiniAppRecord = saved, from: String? = null, top: Boolean = true) =
        receive(app, message, Uri.parse(from ?: MiniAppParse.origin(app.id, app.instance)), top) { replies += it }

    private fun waitUntil(done: () -> Boolean) {
        repeat(500) {
            shadowOf(Looper.getMainLooper()).idle()
            if (done()) return
            Thread.sleep(10)
        }
        throw AssertionError("nothing happened in 5 s")
    }

    private fun questionInFront(inFront: Boolean) {
        val focus = ReflectionHelpers.ClassParameter.from(Boolean::class.java, inFront)
        val observer = question!!.getButton(AlertDialog.BUTTON_POSITIVE).viewTreeObserver
        ReflectionHelpers.callInstanceMethod<Unit>(observer, "dispatchOnWindowFocusChange", focus)
    }

    private fun answer(button: Int) {
        waitUntil { question != null }
        questionInFront(true)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        question!!.getButton(button).performClick()
    }

    private var answered: ShadowActivity.PermissionsRequest? = null

    /** Answers Android's own question for [asked]. */
    private fun MiniAppActivity.answerAndroid(vararg asked: String, grant: String? = null) {
        waitUntil { shadowOf(this).lastRequestedPermission !== answered }
        answered = shadowOf(this).lastRequestedPermission
        assertEquals(asked.toList(), answered!!.requestedPermissions.toList())
        grant?.let { grantAndroid(it) }
        ReflectionHelpers.setField(Activity::class.java, this, "mHasCurrentPermissionsRequest", false)
        onRequestPermissionsResult(answered!!.requestCode, arrayOf(*asked), asked.map { checkSelfPermission(it) }.toIntArray())
    }

    // ---- notifications

    @Test
    fun aNotificationAsksOnceAndShowsOnTheAppsOwnChannel() {
        val activity = runningApp()
        activity.page("""{"id":"1","device":"notify","options":{"title":"Water","body":"Time to drink"}}""")
        waitUntil { question != null }
        assertEquals("Allow “Timer” to do this?", shadowOf(question).title)
        assertEquals("Show notifications", shadowOf(question).message)
        answer(AlertDialog.BUTTON_POSITIVE)
        activity.answerAndroid(Manifest.permission.POST_NOTIFICATIONS, grant = Manifest.permission.POST_NOTIFICATIONS)
        waitUntil { replies.size == 1 }
        assertTrue(replies.single().getBoolean("ok"))
        assertEquals("default", replies.single().getString("value"))
        assertEquals(mapOf("notify" to true), saved.permissions)

        val posted = notifications.single()
        assertEquals("Water", posted.extras.getString(Notification.EXTRA_TITLE))
        assertEquals("Time to drink", posted.extras.getString(Notification.EXTRA_TEXT))
        assertEquals(MiniAppNotify.channelId(saved.instance), posted.channelId)
        val channel = context.getSystemService(NotificationManager::class.java).getNotificationChannel(posted.channelId)
        assertEquals("Timer", channel.name.toString())
        assertNull(posted.fullScreenIntent)
        val open = shadowOf(posted.contentIntent).savedIntent
        assertEquals("timer", MiniAppActivity.parseLink(open.data))
        assertEquals(saved.instance, MiniAppActivity.parseInstance(open.data))
    }

    @Test
    fun refusingNotificationsIsRememberedAndSettingsCanAllowThem() {
        val activity = runningApp()
        activity.page("""{"id":"1","device":"notify","options":{"body":"Take a break"}}""")
        waitUntil { question != null }
        answer(AlertDialog.BUTTON_NEGATIVE)
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("This app isn't allowed to do that. You can allow it in Settings > Mini apps.", replies.single().getString("text"))
        assertEquals(mapOf("notify" to false), saved.permissions)
        assertTrue(notifications.isEmpty())

        // Asked once: a second call is refused at once, even with its own dialog gone.
        activity.page("""{"id":"2","device":"notify","options":{"body":"Take a break"}}""")
        waitUntil { replies.size == 2 }
        assertNull(question)
        assertFalse(replies.last().getBoolean("ok"))
        assertTrue(notifications.isEmpty())

        // Settings can turn it on, and then it works without asking again.
        assertTrue(MiniAppStore.setPermission(context, "timer", saved.instance, MiniAppFeature.NOTIFY, true))
        grantAndroid(Manifest.permission.POST_NOTIFICATIONS)
        activity.page("""{"id":"3","device":"notify","options":{"body":"Take a break"}}""")
        waitUntil { replies.size == 3 }
        assertNull(question)
        assertTrue(replies.last().getBoolean("ok"))
        assertEquals(1, notifications.size)
        assertEquals("Timer", notifications.single().extras.getString(Notification.EXTRA_TITLE))
    }

    @Test
    fun aDeniedNotificationPermissionIsARefusalNotASilentFailure() {
        val activity = runningApp()
        allow(MiniAppFeature.NOTIFY)
        activity.page("""{"id":"1","device":"notify","options":{"body":"hi"}}""")
        activity.answerAndroid(Manifest.permission.POST_NOTIFICATIONS)
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("Conduit needs notification access for this. You can allow it in Settings.", replies.single().getString("text"))
        assertTrue(notifications.isEmpty())

        grantAndroid(Manifest.permission.POST_NOTIFICATIONS)
        activity.page("""{"id":"2","device":"notify","options":{"body":"hi"}}""")
        waitUntil { replies.size == 2 }
        assertTrue(replies.last().getBoolean("ok"))
        assertTrue(shadowOf(activity).lastRequestedPermission === answered)
    }

    @Test
    fun iframesAndOtherPagesCannotUseNotificationsOrReminders() {
        val activity = runningApp()
        allow(MiniAppFeature.NOTIFY, MiniAppFeature.REMIND)
        grantAndroid(Manifest.permission.POST_NOTIFICATIONS)
        val notify = """{"id":"1","device":"notify","options":{"body":"hi"}}"""
        val remind = """{"id":"2","device":"remind","options":{"in":600,"body":"hi"}}"""
        activity.page(notify, top = false)
        activity.page(remind, top = false)
        for (from in listOf("https://example.com", "https://timer.mini-app.invalid", "null", "")) {
            activity.page(notify, from = from)
            activity.page(remind, from = from)
        }
        activity.page("""{"id":"mine","device":"notify","options":{"body":"hi"}}""")
        waitUntil { replies.isNotEmpty() }
        assertEquals(listOf("mine"), replies.map { it.getString("id") })
        assertEquals(1, notifications.size)
        assertTrue(alarms.isEmpty())
    }

    @Test
    fun aRemovedOrLockedAppCannotNotifyAndEverythingItShowedEnds() {
        val activity = runningApp()
        allow(MiniAppFeature.NOTIFY)
        grantAndroid(Manifest.permission.POST_NOTIFICATIONS)
        val old = saved
        val lock = Credentials(baseUrl = "https://dash.example", mode = null, requireBiometric = true)
        (activity.application as ConduitApp).credentialStore.save(lock)
        activity.page("""{"id":"1","device":"notify","options":{"body":"hi"}}""")
        waitUntil { replies.size == 1 }
        assertEquals("Open Conduit and unlock it, then try again", replies.single().getString("text"))
        assertTrue(notifications.isEmpty())

        (activity.application as ConduitApp).credentialStore.save(lock.copy(requireBiometric = false))
        activity.page("""{"id":"2","device":"notify","options":{"body":"hi"}}""")
        waitUntil { replies.size == 2 }
        assertTrue(replies.last().getBoolean("ok"))
        assertEquals(1, notifications.size)

        assertTrue(MiniAppActivity.remove(context, old))
        assertTrue(notifications.isEmpty())
        assertTrue(context.getSystemService(NotificationManager::class.java).getNotificationChannel(MiniAppNotify.channelId(old.instance)) == null)
        activity.page("""{"id":"3","device":"notify","options":{"body":"hi"}}""", app = old)
        waitUntil { replies.size == 3 }
        assertEquals("This app was removed", replies.last().getString("text"))
        assertTrue(notifications.isEmpty())
    }

    @Test
    fun notificationsAreCappedPerAppAndDismissFreesRoom() {
        saveApp()
        allow(MiniAppFeature.NOTIFY)
        grantAndroid(Manifest.permission.POST_NOTIFICATIONS)
        fun notify(tag: String) = MiniAppActions.run(context, saved, "notify", JSONObject().put("body", "n").put("tag", tag))
        for (i in 0 until MiniAppLimits.MAX_NOTIFICATIONS) assertTrue(notify("t$i").ok)
        val over = notify("extra")
        assertFalse(over.ok)
        assertEquals("This app already has 12 notifications showing. Dismiss some first.", over.text)
        // The same tag replaces its own notification.
        assertTrue(notify("t0").ok)
        assertEquals(MiniAppLimits.MAX_NOTIFICATIONS, notifications.size)
        assertTrue(MiniAppActions.run(context, saved, "dismiss", JSONObject().put("tag", "t0")).ok)
        assertTrue(notify("extra").ok)
        assertEquals(MiniAppLimits.MAX_NOTIFICATIONS, notifications.size)
        assertTrue(MiniAppActions.run(context, saved, "dismiss", JSONObject()).ok)
        assertTrue(notifications.isEmpty())
        assertTrue(saved.notifications.isEmpty())
    }

    @Test
    fun takingTheNotificationPermissionBackRemovesWhatIsShowing() {
        saveApp()
        allow(MiniAppFeature.NOTIFY)
        grantAndroid(Manifest.permission.POST_NOTIFICATIONS)
        assertTrue(MiniAppActions.run(context, saved, "notify", JSONObject().put("body", "hi")).ok)
        assertEquals(1, notifications.size)
        assertTrue(MiniAppStore.setPermission(context, "timer", saved.instance, MiniAppFeature.NOTIFY, false))
        assertTrue(notifications.isEmpty())
        assertTrue(saved.notifications.isEmpty())
    }

    // ---- reminders

    @Test
    fun aReminderIsSetAndGoesOffWithATapThatOpensTheApp() {
        val activity = runningApp()
        allow(MiniAppFeature.REMIND)
        grantAndroid(Manifest.permission.POST_NOTIFICATIONS)
        val before = System.currentTimeMillis()
        activity.page("""{"id":"1","device":"remind","options":{"in":600,"title":"Tea","body":"Take it out"}}""")
        waitUntil { replies.size == 1 }
        assertTrue(replies.single().getBoolean("ok"))
        val id = replies.single().getString("value")
        assertEquals(mapOf("remind" to true), saved.permissions)
        assertEquals(1, saved.reminders.size)
        assertTrue(notifications.isEmpty())

        val alarm = alarms.single()
        assertTrue(alarm.triggerAtTime >= before + 600_000)
        assertTrue(alarm.triggerAtTime <= System.currentTimeMillis() + 601_000)
        val intent = shadowOf(alarm.operation).savedIntent
        assertEquals(MiniAppReminders.ACTION_FIRE, intent.action)
        assertEquals("timer", intent.getStringExtra(MiniAppReminders.EXTRA_ID))
        assertEquals(saved.instance, intent.getStringExtra(MiniAppReminders.EXTRA_INSTANCE))
        assertEquals(id, intent.getStringExtra(MiniAppReminders.EXTRA_REMINDER))

        MiniAppReminderReceiver().onReceive(context, intent)
        val posted = notifications.single()
        assertEquals("Tea", posted.extras.getString(Notification.EXTRA_TITLE))
        assertEquals("Take it out", posted.extras.getString(Notification.EXTRA_TEXT))
        assertNull(posted.fullScreenIntent)
        assertEquals("timer", MiniAppActivity.parseLink(shadowOf(posted.contentIntent).savedIntent.data))
        assertEquals(saved.instance, MiniAppActivity.parseInstance(shadowOf(posted.contentIntent).savedIntent.data))
        assertTrue(saved.reminders.isEmpty())
        // The same alarm delivered twice does nothing the second time.
        MiniAppReminderReceiver().onReceive(context, intent)
        assertEquals(1, notifications.size)
    }

    @Test
    fun aReminderCanBeCancelledAndIsCappedPerApp() {
        saveApp()
        allow(MiniAppFeature.REMIND)
        grantAndroid(Manifest.permission.POST_NOTIFICATIONS)
        fun remind(body: String, id: String? = null) = MiniAppActions.run(
            context, saved, "remind",
            JSONObject().put("in", 600).put("body", body).also { if (id != null) it.put("id", id) },
        )
        for (i in 0 until MiniAppLimits.MAX_REMINDERS) assertTrue(remind("r$i", "r$i").ok)
        val over = remind("one more", "extra")
        assertFalse(over.ok)
        assertEquals("This app already has 10 reminders. Cancel one first.", over.text)
        assertEquals(MiniAppLimits.MAX_REMINDERS, alarms.size)
        // Replacing a reminder it already has still works.
        assertTrue(remind("r0 again", "r0").ok)
        assertEquals(MiniAppLimits.MAX_REMINDERS, alarms.size)

        val unknown = MiniAppActions.run(context, saved, "cancelReminder", JSONObject().put("id", "nope"))
        assertFalse(unknown.ok)
        assertEquals("That reminder isn't set", unknown.text)
        assertTrue(MiniAppActions.run(context, saved, "cancelReminder", JSONObject().put("id", "r0")).ok)
        assertEquals(MiniAppLimits.MAX_REMINDERS - 1, alarms.size)
        assertEquals(MiniAppLimits.MAX_REMINDERS - 1, saved.reminders.size)
    }

    @Test
    fun aReminderTimeMustBeInTheFutureAndNearEnough() {
        saveApp()
        allow(MiniAppFeature.REMIND)
        grantAndroid(Manifest.permission.POST_NOTIFICATIONS)
        val past = MiniAppActions.run(context, saved, "remind", JSONObject().put("at", System.currentTimeMillis() - 1_000).put("body", "x"))
        assertFalse(past.ok)
        assertEquals("That time has passed", past.text)
        val far = MiniAppActions.run(
            context, saved, "remind",
            JSONObject().put("at", System.currentTimeMillis() + MiniAppLimits.MAX_REMINDER_AHEAD_MS + 60_000).put("body", "x"),
        )
        assertFalse(far.ok)
        assertEquals("Reminders can be at most a year ahead", far.text)
        val noTime = MiniAppActions.run(context, saved, "remind", JSONObject().put("body", "x"))
        assertEquals("A reminder needs a time", noTime.text)
        val noText = MiniAppActions.run(context, saved, "remind", JSONObject().put("in", 600))
        assertEquals("Add a title or some text", noText.text)
        assertTrue(alarms.isEmpty())
        assertTrue(saved.reminders.isEmpty())
    }

    @Test
    fun anExactReminderNeedsAndroidsSwitch() {
        saveApp()
        allow(MiniAppFeature.REMIND)
        grantAndroid(Manifest.permission.POST_NOTIFICATIONS)
        val activity = runningApp()
        MiniAppAccess.exactAlarms = { false }
        activity.page("""{"id":"1","device":"remind","options":{"in":600,"exact":true,"body":"x"}}""")
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("Allow Conduit to set alarms and reminders in Settings, then try again.", replies.single().getString("text"))
        assertEquals(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, shadowOf(activity).nextStartedActivity?.action)
        assertTrue(alarms.isEmpty())
        assertTrue(saved.reminders.isEmpty())

        MiniAppAccess.exactAlarms = { true }
        activity.page("""{"id":"2","device":"remind","options":{"in":600,"exact":true,"body":"x"}}""")
        waitUntil { replies.size == 2 }
        assertTrue(replies.last().getBoolean("ok"))
        assertEquals(1, alarms.size)
    }

    @Test
    fun remindersComeBackAfterARestartAndEndWhenThePermissionIsTakenBack() {
        saveApp()
        allow(MiniAppFeature.REMIND)
        grantAndroid(Manifest.permission.POST_NOTIFICATIONS)
        assertTrue(MiniAppActions.run(context, saved, "remind", JSONObject().put("in", 600).put("body", "x").put("id", "tea")).ok)
        assertEquals(1, alarms.size)
        MiniAppReminders.rescheduleAll(context)
        assertEquals(1, alarms.size)
        assertTrue(MiniAppStore.setPermission(context, "timer", saved.instance, MiniAppFeature.REMIND, false))
        assertTrue(alarms.isEmpty())
        assertTrue(saved.reminders.isEmpty())
        // A reminder set before the permission went off is not rescheduled at the next boot.
        MiniAppReminders.rescheduleAll(context)
        assertTrue(alarms.isEmpty())
    }

    @Test
    fun aReminderForAnAppThatIsGoneDoesNothing() {
        val record = saveApp()
        allow(MiniAppFeature.REMIND)
        grantAndroid(Manifest.permission.POST_NOTIFICATIONS)
        assertTrue(MiniAppActions.run(context, record, "remind", JSONObject().put("in", 600).put("body", "x").put("id", "tea")).ok)
        val intent = shadowOf(alarms.single().operation).savedIntent
        assertTrue(MiniAppActivity.remove(context, record))
        assertTrue(alarms.isEmpty())
        MiniAppReminderReceiver().onReceive(context, intent)
        assertTrue(notifications.isEmpty())
    }

    @Test
    fun aFullScreenAlertIsASeparateYes() {
        val activity = runningApp()
        allow(MiniAppFeature.NOTIFY)
        grantAndroid(Manifest.permission.POST_NOTIFICATIONS)
        activity.page("""{"id":"1","device":"notify","options":{"title":"Dinner","body":"Ready","fullScreen":true}}""")
        waitUntil { question != null }
        assertEquals("Allow “Timer” to do this?", shadowOf(question).title)
        assertEquals("Show full-screen alerts", shadowOf(question).message)
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { replies.size == 1 }
        assertTrue(replies.single().getBoolean("ok"))
        assertEquals(mapOf("notify" to true, "fullScreen" to true), saved.permissions)
        assertNotNull(notifications.single().fullScreenIntent)
    }

    @Test
    fun aFullScreenAlertNeedsAndroidsSwitch() {
        val activity = runningApp()
        allow(MiniAppFeature.NOTIFY)
        grantAndroid(Manifest.permission.POST_NOTIFICATIONS)
        MiniAppAccess.fullScreen = { false }
        activity.page("""{"id":"1","device":"notify","options":{"body":"hi","fullScreen":true}}""")
        waitUntil { question != null }
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("Allow Conduit to show full-screen alerts in Settings, then try again.", replies.single().getString("text"))
        assertEquals(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, shadowOf(activity).nextStartedActivity?.action)
        assertTrue(notifications.isEmpty())
    }

    @Test
    fun refusingAFullScreenAlertLeavesTheNotificationAlone() {
        val activity = runningApp()
        allow(MiniAppFeature.NOTIFY)
        grantAndroid(Manifest.permission.POST_NOTIFICATIONS)
        activity.page("""{"id":"1","device":"notify","options":{"body":"hi","fullScreen":true}}""")
        waitUntil { question != null }
        answer(AlertDialog.BUTTON_NEGATIVE)
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("This app isn't allowed to do that. You can allow it in Settings > Mini apps.", replies.single().getString("text"))
        assertTrue(notifications.isEmpty())
        assertEquals(false, saved.permissions["fullScreen"])
    }

    // ---- background refresh

    private fun startService(intent: Intent) {
        Robolectric.buildService(MiniAppForegroundService::class.java, intent).create().startCommand(0, 1)
    }

    @Test
    fun theBackgroundRefreshIsScheduledAndCancelled() {
        saveApp()
        allow(MiniAppFeature.REFRESH)
        val scheduled = MiniAppActions.run(context, saved, "refresh", JSONObject().put("minutes", 30))
        assertTrue(scheduled.ok)
        assertEquals(30, saved.refreshMinutes)
        val job = jobs.getPendingJob(MiniAppRefresh.jobId(saved.instance))
        assertNotNull(job)
        assertTrue(job.isPeriodic)
        assertEquals(30 * 60_000L, job.intervalMillis)
        assertTrue(job.isPersisted)
        assertEquals("timer", job.extras.getString(MiniAppRefresh.EXTRA_ID))
        assertEquals(saved.instance, job.extras.getString(MiniAppRefresh.EXTRA_INSTANCE))

        val tooSoon = MiniAppActions.run(context, saved, "refresh", JSONObject().put("minutes", 5))
        assertFalse(tooSoon.ok)
        assertEquals("Choose between 15 minutes and 24 hours.", tooSoon.text)
        assertEquals(30, saved.refreshMinutes)

        assertTrue(MiniAppActions.run(context, saved, "cancelRefresh", JSONObject()).ok)
        assertNull(jobs.getPendingJob(MiniAppRefresh.jobId(saved.instance)))
        assertEquals(0, saved.refreshMinutes)
    }

    @Test
    fun takingBackOrLosingTheRefreshPermissionCancelsIt() {
        val record = saveApp()
        allow(MiniAppFeature.REFRESH)
        assertTrue(MiniAppActions.run(context, record, "refresh", JSONObject().put("minutes", 60)).ok)
        assertNotNull(jobs.getPendingJob(MiniAppRefresh.jobId(record.instance)))
        assertTrue(MiniAppStore.setPermission(context, "timer", record.instance, MiniAppFeature.REFRESH, false))
        assertNull(jobs.getPendingJob(MiniAppRefresh.jobId(record.instance)))
        assertEquals(0, saved.refreshMinutes)

        allow(MiniAppFeature.REFRESH)
        assertTrue(MiniAppActions.run(context, saved, "refresh", JSONObject().put("minutes", 60)).ok)
        assertNotNull(jobs.getPendingJob(MiniAppRefresh.jobId(record.instance)))
        assertTrue(MiniAppActivity.remove(context, saved))
        assertNull(jobs.getPendingJob(MiniAppRefresh.jobId(record.instance)))
    }

    @Test
    fun aRefreshRunsOnlyForAnAllowedUnlockedApp() {
        val record = saveApp()
        allow(MiniAppFeature.REFRESH)
        assertTrue(MiniAppActions.run(context, record, "refresh", JSONObject().put("minutes", 60)).ok)
        assertEquals("timer", MiniAppRefresh.runnable(context, "timer", record.instance)?.id)
        assertNull(MiniAppRefresh.runnable(context, "timer", "another-instance"))
        assertTrue(MiniAppStore.setPermission(context, "timer", record.instance, MiniAppFeature.REFRESH, false))
        assertNull(MiniAppRefresh.runnable(context, "timer", record.instance))
    }

    @Test
    fun theHiddenRefreshPageMayOnlyNotifyAndRemind() {
        val record = saveApp()
        allow(MiniAppFeature.REFRESH, MiniAppFeature.NOTIFY, MiniAppFeature.REMIND)
        grantAndroid(Manifest.permission.POST_NOTIFICATIONS)
        MiniAppStore.setRefresh(context, "timer", record.instance, 60)
        val origin = MiniAppParse.origin("timer", record.instance)
        val sent = mutableListOf<String>()
        fun send(message: String, from: String = origin, top: Boolean = true) {
            sent.clear()
            MiniAppBackground.receive(context, record, message, Uri.parse(from), top) { sent += it }
        }

        send("""{"id":"1","device":"notify","options":{"title":"Steps","body":"9,000"}}""")
        val reply = JSONObject(sent.single())
        assertTrue(reply.getBoolean("ok"))
        assertEquals(1, notifications.size)
        assertEquals("Steps", notifications.single().extras.getString(Notification.EXTRA_TITLE))

        send("""{"id":"2","device":"remind","options":{"in":600,"title":"Walk","body":"Go"}}""")
        assertTrue(JSONObject(sent.single()).getBoolean("ok"))
        assertEquals(1, alarms.size)

        send("""{"id":"3","device":"dismiss","options":{"tag":"default"}}""")
        assertTrue(JSONObject(sent.single()).getBoolean("ok"))
        assertTrue(notifications.isEmpty())

        // Iframes, other origins, other calls and the agent are all refused here.
        send("""{"id":"4","device":"notify","options":{"body":"hi"}}""", top = false)
        assertTrue(sent.isEmpty())
        send("""{"id":"5","device":"notify","options":{"body":"hi"}}""", from = "https://example.com")
        assertTrue(sent.isEmpty())
        send("""{"id":"6","device":"brightness"}""")
        assertFalse(JSONObject(sent.single()).getBoolean("ok"))
        assertEquals("Open the app, then try again", JSONObject(sent.single()).getString("text"))
        send("""{"id":"7","prompt":"hello"}""")
        assertFalse(JSONObject(sent.single()).getBoolean("ok"))
        assertEquals("Open the app, then try again", JSONObject(sent.single()).getString("text"))

        // A permission that was refused is refused here too.
        send("""{"id":"8","device":"notify","options":{"body":"hi"}}""")
        assertTrue(JSONObject(sent.single()).getBoolean("ok"))
        assertTrue(MiniAppStore.setPermission(context, "timer", saved.instance, MiniAppFeature.NOTIFY, false))
        send("""{"id":"9","device":"notify","options":{"body":"hi"}}""")
        assertFalse(JSONObject(sent.single()).getBoolean("ok"))
        assertEquals("This app isn't allowed to do that. You can allow it in Settings > Mini apps.", JSONObject(sent.single()).getString("text"))
        assertEquals(0, saved.notifications.size)

        // A removed app's hidden page does nothing.
        assertTrue(MiniAppStore.setPermission(context, "timer", saved.instance, MiniAppFeature.NOTIFY, true))
        assertTrue(MiniAppActivity.remove(context, saved))
        send("""{"id":"10","device":"notify","options":{"body":"hi"}}""")
        assertEquals("This app was removed", JSONObject(sent.single()).getString("text"))
    }

    // ---- background task and ongoing notification

    @Test
    fun aReplacementInstanceStartsWithNothingScheduled() {
        val first = saveApp()
        allow(MiniAppFeature.REMIND, MiniAppFeature.REFRESH, MiniAppFeature.NOTIFY)
        grantAndroid(Manifest.permission.POST_NOTIFICATIONS)
        assertTrue(MiniAppActions.run(context, first, "remind", JSONObject().put("in", 600).put("body", "x").put("id", "tea")).ok)
        assertTrue(MiniAppActions.run(context, first, "refresh", JSONObject().put("minutes", 60)).ok)
        assertTrue(MiniAppActions.run(context, first, "notify", JSONObject().put("body", "x")).ok)

        val next = MiniAppStore.createOrUpdate(context, spec, "dash", "roman")!!
        assertNotEquals(first.instance, next.instance)
        assertTrue(next.reminders.isEmpty())
        assertEquals(0, next.refreshMinutes)
        assertTrue(next.notifications.isEmpty())
        assertTrue(next.permissions.isEmpty())
    }

    @Test
    fun theBackgroundTaskKeepsGoingAfterThePageLeavesAndEndsWhenStopped() {
        val record = saveApp()
        allow(MiniAppFeature.BACKGROUND)
        grantAndroid(Manifest.permission.POST_NOTIFICATIONS)
        val activity = runningApp()
        activity.page("""{"id":"1","device":"background"}""")
        waitUntil { replies.size == 1 }
        assertTrue(replies.single().getBoolean("ok"))
        assertTrue(replies.single().getBoolean("stops"))
        assertEquals(mapOf("background" to true), saved.permissions)
        assertEquals(MiniAppFeature.BACKGROUND, MiniAppForeground.showing("timer", record.instance))
        val started = shadowOf(app).nextStartedService
        assertEquals(MiniAppForegroundService::class.java.name, started.component?.className)
        assertEquals("timer", started.getStringExtra(MiniAppForegroundService.EXTRA_ID))
        assertEquals(record.instance, started.getStringExtra(MiniAppForegroundService.EXTRA_INSTANCE))
        startService(started)

        // Leaving the app pauses other features, not this one.
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onStop")
        assertEquals(MiniAppFeature.BACKGROUND, MiniAppForeground.showing("timer", record.instance))
        assertNull(shadowOf(app).nextStoppedService)

        // The page stops it.
        activity.page("""{"stop":"1"}""")
        assertNull(MiniAppForeground.showing("timer", record.instance))
        assertEquals(MiniAppForegroundService::class.java.name, shadowOf(app).nextStoppedService.component?.className)
    }

    @Test
    fun takingBackTheBackgroundPermissionOrRemovingTheAppStopsTheTask() {
        val record = saveApp()
        allow(MiniAppFeature.BACKGROUND, MiniAppFeature.FOREGROUND)
        grantAndroid(Manifest.permission.POST_NOTIFICATIONS)
        assertTrue(MiniAppForeground.show(context, record, MiniAppFeature.BACKGROUND, "Timer", "Running in the background"))
        startService(shadowOf(app).nextStartedService)
        assertTrue(MiniAppStore.setPermission(context, "timer", record.instance, MiniAppFeature.BACKGROUND, false))
        assertNull(MiniAppForeground.showing("timer", record.instance))
        assertEquals(MiniAppForegroundService::class.java.name, shadowOf(app).nextStoppedService.component?.className)

        assertTrue(MiniAppForeground.show(context, record, MiniAppFeature.FOREGROUND, "Timer", "Exporting"))
        startService(shadowOf(app).nextStartedService)
        assertTrue(MiniAppActivity.remove(context, record))
        assertNull(MiniAppForeground.showing("timer", record.instance))
    }

    @Test
    fun theServiceStaysUntilTheLastTaskEnds() {
        val record = saveApp()
        assertTrue(MiniAppForeground.show(context, record, MiniAppFeature.BACKGROUND, "Timer", "Running in the background"))
        startService(shadowOf(app).nextStartedService)
        assertTrue(MiniAppForeground.show(context, record, MiniAppFeature.FOREGROUND, "Timer", "Exporting"))
        startService(shadowOf(app).nextStartedService)
        assertEquals(MiniAppFeature.FOREGROUND, MiniAppForeground.showing("timer", record.instance))

        MiniAppForeground.stop(context, record, MiniAppFeature.BACKGROUND)
        assertEquals(MiniAppFeature.FOREGROUND, MiniAppForeground.showing("timer", record.instance))
        assertNull(shadowOf(app).nextStoppedService)

        MiniAppForeground.stop(context, record, MiniAppFeature.FOREGROUND)
        assertNull(MiniAppForeground.showing("timer", record.instance))
        assertEquals(MiniAppForegroundService::class.java.name, shadowOf(app).nextStoppedService.component?.className)
    }

    @Test
    fun takingBackOneTaskPermissionLeavesTheOtherTaskRunning() {
        val record = saveApp()
        allow(MiniAppFeature.BACKGROUND, MiniAppFeature.FOREGROUND)
        grantAndroid(Manifest.permission.POST_NOTIFICATIONS)
        assertTrue(MiniAppForeground.show(context, record, MiniAppFeature.BACKGROUND, "Timer", "Running in the background"))
        startService(shadowOf(app).nextStartedService)
        assertTrue(MiniAppForeground.show(context, record, MiniAppFeature.FOREGROUND, "Timer", "Exporting"))
        startService(shadowOf(app).nextStartedService)

        assertTrue(MiniAppStore.setPermission(context, "timer", record.instance, MiniAppFeature.BACKGROUND, false))
        assertEquals(MiniAppFeature.FOREGROUND, MiniAppForeground.showing("timer", record.instance))
        assertNull(shadowOf(app).nextStoppedService)

        assertTrue(MiniAppActivity.remove(context, record))
        assertNull(MiniAppForeground.showing("timer", record.instance))
        assertEquals(MiniAppForegroundService::class.java.name, shadowOf(app).nextStoppedService.component?.className)
    }

    @Test
    fun aCancelledRefreshClosesTheHiddenPageAndRefusesLateCalls() {
        val record = saveApp()
        allow(MiniAppFeature.REFRESH, MiniAppFeature.NOTIFY)
        grantAndroid(Manifest.permission.POST_NOTIFICATIONS)
        assertTrue(MiniAppActions.run(context, record, "refresh", JSONObject().put("minutes", 60)).ok)
        var closed = 0
        val service = Robolectric.buildService(MiniAppRefreshJobService::class.java).create().get()
        ReflectionHelpers.setField(service, "closePage", { closed += 1 })
        service.closeHiddenPage()
        assertEquals(1, closed)

        assertTrue(MiniAppActions.run(context, record, "cancelRefresh", JSONObject()).ok)
        val sent = mutableListOf<String>()
        val origin = MiniAppParse.origin("timer", record.instance)
        MiniAppBackground.receive(context, record, """{"id":"1","device":"notify","options":{"body":"late"}}""", Uri.parse(origin), true) { sent += it }
        assertFalse(JSONObject(sent.single()).getBoolean("ok"))
        assertEquals("Open the app, then try again", JSONObject(sent.single()).getString("text"))
        assertTrue(notifications.isEmpty())
    }

    @Test
    fun notificationsTheUserDismissedFreeTheirSlot() {
        saveApp()
        allow(MiniAppFeature.NOTIFY)
        grantAndroid(Manifest.permission.POST_NOTIFICATIONS)
        fun notify(tag: String) = MiniAppActions.run(context, saved, "notify", JSONObject().put("body", "n").put("tag", tag))
        for (i in 0 until MiniAppLimits.MAX_NOTIFICATIONS) assertTrue(notify("t$i").ok)
        // The user swipes one away in the shade: Android no longer lists it.
        MiniAppNotify.listed = { _, _ -> (1 until MiniAppLimits.MAX_NOTIFICATIONS).map { "t$it" }.toSet() }
        assertTrue(notify("t12").ok)
        assertEquals(MiniAppLimits.MAX_NOTIFICATIONS, saved.notifications.size)
        assertFalse("t0" in saved.notifications)
        assertTrue("t12" in saved.notifications)
    }

    @Test
    fun pagesCannotUseTheReminderPrefixToSkipTheCap() {
        saveApp()
        allow(MiniAppFeature.NOTIFY)
        grantAndroid(Manifest.permission.POST_NOTIFICATIONS)
        for (i in 0 until MiniAppLimits.MAX_NOTIFICATIONS) {
            assertTrue(MiniAppActions.run(context, saved, "notify", JSONObject().put("body", "n").put("tag", "t$i")).ok)
        }
        val sneak = MiniAppActions.run(context, saved, "notify", JSONObject().put("body", "n").put("tag", "r-one"))
        assertFalse(sneak.ok)
        assertEquals("That notification name isn't allowed", sneak.text)
        assertEquals(MiniAppLimits.MAX_NOTIFICATIONS, notifications.size)
    }

    @Test
    fun turningOffRemindersRemovesRemindersThatAlreadyWentOff() {
        saveApp()
        allow(MiniAppFeature.REMIND)
        grantAndroid(Manifest.permission.POST_NOTIFICATIONS)
        assertTrue(MiniAppActions.run(context, saved, "remind", JSONObject().put("in", 600).put("title", "Tea").put("body", "x").put("id", "tea")).ok)
        MiniAppReminderReceiver().onReceive(context, shadowOf(alarms.single().operation).savedIntent)
        assertEquals(1, notifications.size)
        assertEquals(listOf("r-tea"), saved.notifications)
        assertTrue(MiniAppStore.setPermission(context, "timer", saved.instance, MiniAppFeature.REMIND, false))
        assertTrue(notifications.isEmpty())
        assertTrue(saved.notifications.isEmpty())
    }

    @Test
    fun remindersWithNamesThatHashAlikeGetTheirOwnAlarm() {
        saveApp()
        allow(MiniAppFeature.REMIND)
        grantAndroid(Manifest.permission.POST_NOTIFICATIONS)
        assertTrue(MiniAppActions.run(context, saved, "remind", JSONObject().put("in", 600).put("body", "x").put("id", "Aa")).ok)
        assertTrue(MiniAppActions.run(context, saved, "remind", JSONObject().put("in", 900).put("body", "y").put("id", "BB")).ok)
        assertEquals(2, alarms.size)
        assertEquals(2, saved.reminders.size)
    }

    @Test
    fun aLateAlarmDoesNotFireAReminderSetAgainForAnotherTime() {
        saveApp()
        allow(MiniAppFeature.REMIND)
        grantAndroid(Manifest.permission.POST_NOTIFICATIONS)
        assertTrue(MiniAppActions.run(context, saved, "remind", JSONObject().put("in", 600).put("body", "x").put("id", "tea")).ok)
        val stale = shadowOf(alarms.single().operation).savedIntent
        val later = System.currentTimeMillis() + 3_600_000
        assertTrue(MiniAppActions.run(context, saved, "remind", JSONObject().put("at", later).put("body", "later").put("id", "tea")).ok)
        assertEquals(1, alarms.size)

        assertFalse(
            MiniAppReminders.fire(context, "timer", saved.instance, "tea", stale.getLongExtra(MiniAppReminders.EXTRA_AT, 0L)),
        )
        assertTrue(notifications.isEmpty())
        assertEquals(1, saved.reminders.size)
        assertEquals(later, saved.reminders.single().at)
    }

    @Test
    fun theOngoingNotificationIsANotificationOfItsOwn() {
        val record = saveApp()
        allow(MiniAppFeature.FOREGROUND)
        grantAndroid(Manifest.permission.POST_NOTIFICATIONS)
        val activity = runningApp()
        activity.page("""{"id":"1","device":"foreground","options":{"title":"Exporting","body":"3 of 10"}}""")
        waitUntil { replies.size == 1 }
        assertTrue(replies.single().getBoolean("stops"))
        assertEquals(MiniAppFeature.FOREGROUND, MiniAppForeground.showing("timer", record.instance))
        val started = shadowOf(app).nextStartedService
        assertEquals("Exporting", started.getStringExtra(MiniAppForegroundService.EXTRA_TITLE))
        assertEquals("3 of 10", started.getStringExtra(MiniAppForegroundService.EXTRA_BODY))

        // The service puts it in the foreground with the app's own notification.
        val service = Robolectric.buildService(
            MiniAppForegroundService::class.java,
            Intent(context, MiniAppForegroundService::class.java)
                .putExtra(MiniAppForegroundService.EXTRA_ID, "timer")
                .putExtra(MiniAppForegroundService.EXTRA_INSTANCE, record.instance)
                .putExtra(MiniAppForegroundService.EXTRA_TITLE, "Exporting")
                .putExtra(MiniAppForegroundService.EXTRA_BODY, "3 of 10"),
        ).create().startCommand(0, 1)
        val shown = shadowOf(service.get()).lastForegroundNotification
        assertEquals("Exporting", shown.extras.getString(Notification.EXTRA_TITLE))
        assertEquals("3 of 10", shown.extras.getString(Notification.EXTRA_TEXT))
        assertTrue((shown.flags and Notification.FLAG_ONGOING_EVENT) != 0)
        assertEquals(MiniAppNotify.channelId(record.instance), shown.channelId)

        // A service asked for a removed app stops itself without showing anything.
        assertTrue(MiniAppActivity.remove(context, record))
        val stale = Robolectric.buildService(
            MiniAppForegroundService::class.java,
            Intent(context, MiniAppForegroundService::class.java)
                .putExtra(MiniAppForegroundService.EXTRA_ID, "timer")
                .putExtra(MiniAppForegroundService.EXTRA_INSTANCE, record.instance),
        ).create().startCommand(0, 1)
        assertTrue(shadowOf(stale.get()).isStoppedBySelf)
    }

    @Test
    fun refusingABackgroundTaskStartsNothing() {
        val activity = runningApp()
        activity.page("""{"id":"1","device":"background"}""")
        waitUntil { question != null }
        assertEquals("Keep running in the background", shadowOf(question).message)
        answer(AlertDialog.BUTTON_NEGATIVE)
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals(mapOf("background" to false), saved.permissions)
        assertNull(MiniAppForeground.showing("timer", saved.instance))
        assertNull(shadowOf(app).nextStartedService)
    }
}
