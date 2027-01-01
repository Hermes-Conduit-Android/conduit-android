package app.conduit.android.launch

import android.app.Activity
import android.app.AlertDialog
import android.app.AppOpsManager
import android.app.Application
import android.app.usage.UsageStats
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.net.Uri
import android.os.Looper
import android.provider.Settings
import app.conduit.android.ConduitApp
import app.conduit.android.data.Credentials
import app.conduit.android.data.DashboardRegistry
import app.conduit.android.data.InMemoryCredentialStore
import app.conduit.android.data.InMemoryRegistryStorage
import app.conduit.android.data.MiniAppFeature
import app.conduit.android.data.MiniAppParse
import app.conduit.android.data.MiniAppRecord
import app.conduit.android.data.MiniAppStore
import java.io.File
import java.time.Duration
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers

/** Reading how much other apps were used, once allowed and with Android's Usage access switch on. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MiniAppUsageTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val context: Context get() = app
    private val spec = MiniAppParse.parse("""<meta name="conduit-app-id" content="timer"><title>Timer</title><p>hi</p>""")!!
    private val dir get() = File(context.filesDir, "mini-apps")
    private val replies = mutableListOf<JSONObject>()
    private val saved get() = MiniAppStore.get(context, "timer")!!
    private val question get() = (ShadowDialog.getLatestDialog() as AlertDialog?)?.takeIf { it.isShowing }
    private val manager get() = context.getSystemService(UsageStatsManager::class.java)

    @Before
    fun reset() {
        dir.deleteRecursively()
        replies.clear()
        usageAllowed(false)
        install("com.example.notes", "Notes")
        install("com.example.maps", "Maps")
    }

    private fun install(packageName: String, label: String) {
        val info = ApplicationInfo().apply {
            this.packageName = packageName
            nonLocalizedLabel = label
        }
        shadowOf(context.packageManager).installPackage(PackageInfo().apply {
            this.packageName = packageName
            applicationInfo = info
        })
    }

    private fun usageAllowed(allowed: Boolean) {
        shadowOf(context.getSystemService(AppOpsManager::class.java)).setMode(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            android.os.Process.myUid(),
            context.packageName,
            if (allowed) AppOpsManager.MODE_ALLOWED else AppOpsManager.MODE_IGNORED,
        )
    }

    private fun used(packageName: String, ms: Long, lastUsed: Long) {
        val now = System.currentTimeMillis()
        // The no-argument constructor is hidden from the SDK stubs but there at run time.
        val stats = UsageStats::class.java.getDeclaredConstructor().newInstance()
        ReflectionHelpers.setField(stats, "mPackageName", packageName)
        ReflectionHelpers.setField(stats, "mBeginTimeStamp", now - 3_600_000)
        ReflectionHelpers.setField(stats, "mEndTimeStamp", now)
        ReflectionHelpers.setField(stats, "mTotalTimeInForeground", ms)
        ReflectionHelpers.setField(stats, "mLastTimeUsed", lastUsed)
        shadowOf(manager).addUsageStats(UsageStatsManager.INTERVAL_DAILY, stats)
    }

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

    private fun allow(vararg features: MiniAppFeature) =
        features.forEach { assertTrue(MiniAppStore.setPermission(context, "timer", saved.instance, it, true)) }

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

    private fun answer(button: Int) {
        waitUntil { question != null }
        val focus = ReflectionHelpers.ClassParameter.from(Boolean::class.java, true)
        val observer = question!!.getButton(AlertDialog.BUTTON_POSITIVE).viewTreeObserver
        ReflectionHelpers.callInstanceMethod<Unit>(observer, "dispatchOnWindowFocusChange", focus)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        question!!.getButton(button).performClick()
    }

    @Test
    fun usageAsksItsOwnYesThenNeedsAndroidsUsageAccessAndGivesTheAppsUsed() {
        val activity = runningApp()
        activity.page("""{"id":"1","device":"usage"}""")
        waitUntil { question != null }
        assertEquals("Allow “Timer” to do this?", shadowOf(question).title)
        assertEquals("See how much other apps were used\n\nThe app can send what it gets to the internet.", shadowOf(question).message)
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("Allow Conduit to see how apps are used in Settings, then try again.", replies.single().getString("text"))
        assertEquals(Settings.ACTION_USAGE_ACCESS_SETTINGS, shadowOf(activity).nextStartedActivity?.action)
        assertEquals(mapOf("usage" to true), saved.permissions)

        val now = System.currentTimeMillis()
        used("com.example.notes", 120_000, now - 60_000)
        used("com.example.maps", 1_800_000, now - 5_000)
        used(context.packageName, 999_000, now)
        usageAllowed(true)
        activity.page("""{"id":"2","device":"usage","options":{"hours":6}}""")
        waitUntil { replies.size == 2 }
        assertTrue(replies.last().toString(), replies.last().getBoolean("ok"))
        val list = replies.last().getJSONArray("value")
        assertEquals(2, list.length())
        assertEquals("Maps", list.getJSONObject(0).getString("app"))
        assertEquals("com.example.maps", list.getJSONObject(0).getString("package"))
        assertEquals(1_800_000, list.getJSONObject(0).getLong("ms"))
        assertEquals(now - 5_000, list.getJSONObject(0).getLong("lastUsed"))
        assertEquals("Notes", list.getJSONObject(1).getString("app"))
        assertEquals(120_000, list.getJSONObject(1).getLong("ms"))
    }

    @Test
    fun refusingUsageLeavesTheAppWorking() {
        val activity = runningApp()
        activity.page("""{"id":"1","device":"usage"}""")
        waitUntil { question != null }
        answer(AlertDialog.BUTTON_NEGATIVE)
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("This app isn't allowed to do that. You can allow it in Settings > Mini apps.", replies.single().getString("text"))
        assertEquals(mapOf("usage" to false), saved.permissions)

        // A usage the app was allowed still works.
        allow(MiniAppFeature.USAGE)
        usageAllowed(true)
        activity.page("""{"id":"2","device":"usage"}""")
        waitUntil { replies.size == 2 }
        assertTrue(replies.last().getBoolean("ok"))
        assertEquals(0, replies.last().getJSONArray("value").length())
    }

    @Test
    fun usageRefusesBadHoursAndATakenBackSwitchFromAnIframeOrAnotherOrigin() {
        val activity = runningApp()
        allow(MiniAppFeature.USAGE)
        usageAllowed(true)
        activity.page("""{"id":"1","device":"usage","options":{"hours":0}}""")
        waitUntil { replies.size == 1 }
        assertEquals("Ask for 1 to 24 hours", replies.single().getString("text"))
        activity.page("""{"id":"2","device":"usage","options":{"hours":25}}""")
        waitUntil { replies.size == 2 }
        assertEquals("Ask for 1 to 24 hours", replies.single().getString("text"))

        activity.page("""{"id":"3","device":"usage"}""", top = false)
        activity.page("""{"id":"4","device":"usage"}""", from = "https://example.com")
        assertTrue(replies.size == 2)

        assertTrue(MiniAppStore.setPermission(context, "timer", saved.instance, MiniAppFeature.USAGE, false))
        activity.page("""{"id":"5","device":"usage"}""")
        waitUntil { replies.size == 3 }
        assertFalse(replies.last().getBoolean("ok"))
        assertEquals("This app isn't allowed to do that. You can allow it in Settings > Mini apps.", replies.last().getString("text"))
    }

    @Test
    fun aRemovedAppAndALockedDashboardCannotReadUsage() {
        val activity = runningApp()
        allow(MiniAppFeature.USAGE)
        usageAllowed(true)
        val lock = Credentials(baseUrl = "https://dash.example", mode = null, requireBiometric = true)
        (activity.application as ConduitApp).credentialStore.save(lock)
        activity.page("""{"id":"1","device":"usage"}""")
        waitUntil { replies.size == 1 }
        assertEquals("Open Conduit and unlock it, then try again", replies.single().getString("text"))
        assertNull(shadowOf(activity).nextStartedActivity)

        val old = saved
        assertTrue(MiniAppActivity.remove(context, old))
        activity.page("""{"id":"2","device":"usage"}""", app = old)
        waitUntil { replies.size == 2 }
        assertEquals("This app was removed", replies.last().getString("text"))
    }
}
