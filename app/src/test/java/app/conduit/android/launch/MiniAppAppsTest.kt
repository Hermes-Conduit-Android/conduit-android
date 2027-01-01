package app.conduit.android.launch

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ResolveInfo
import android.net.Uri
import android.os.Looper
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

/** Listing the phone's apps and asking Android to uninstall one. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MiniAppAppsTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val context: Context get() = app
    private val spec = MiniAppParse.parse("""<meta name="conduit-app-id" content="timer"><title>Timer</title><p>hi</p>""")!!
    private val dir get() = File(context.filesDir, "mini-apps")
    private val replies = mutableListOf<JSONObject>()
    private val saved get() = MiniAppStore.get(context, "timer")!!
    private val question get() = (ShadowDialog.getLatestDialog() as AlertDialog?)?.takeIf { it.isShowing }
    private val notes = "com.example.notes"
    private val maps = "com.example.maps"

    @Before
    fun reset() {
        dir.deleteRecursively()
        replies.clear()
        install(notes, "Notes", launchable = false)
        install(maps, "Maps", launchable = true)
    }

    private fun install(packageName: String, label: String, launchable: Boolean) {
        val manager = shadowOf(context.packageManager)
        val info = ApplicationInfo().apply {
            this.packageName = packageName
            nonLocalizedLabel = label
        }
        manager.installPackage(PackageInfo().apply {
            this.packageName = packageName
            applicationInfo = info
        })
        if (!launchable) return
        val resolved = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                this.packageName = packageName
                name = "$packageName.Main"
            }
        }
        manager.addResolveInfoForIntent(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), resolved)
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

    private fun listOf(reply: JSONObject): Map<String, JSONObject> {
        val list = reply.getJSONArray("value")
        return (0 until list.length()).associate { list.getJSONObject(it).getString("package") to list.getJSONObject(it) }
    }

    // ---- installed apps

    @Test
    fun theAppListAsksItsOwnYesThenGivesLabelPackageAndLaunchable() {
        val activity = runningApp()
        activity.page("""{"id":"1","device":"apps"}""")
        waitUntil { question != null }
        assertEquals("Allow “Timer” to do this?", shadowOf(question).title)
        assertEquals("See the apps on this phone\n\nThe app can send what it gets to the internet.", shadowOf(question).message)
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { replies.size == 1 }
        assertTrue(replies.single().getBoolean("ok"))
        assertEquals(mapOf("apps" to true), saved.permissions)
        val apps = listOf(replies.single())
        assertEquals("Maps", apps[maps]!!.getString("label"))
        assertEquals("Notes", apps[notes]!!.getString("label"))
        assertTrue(apps[maps]!!.getBoolean("launchable"))
        assertFalse(apps[notes]!!.getBoolean("launchable"))
        // Launchable apps come first.
        val order = replies.single().getJSONArray("value").let { list -> (0 until list.length()).map { list.getJSONObject(it).getString("package") } }
        assertTrue(order.indexOf(maps) < order.indexOf(notes))
    }

    @Test
    fun refusingTheAppListLeavesTheAppWorking() {
        val activity = runningApp()
        activity.page("""{"id":"1","device":"apps"}""")
        waitUntil { question != null }
        answer(AlertDialog.BUTTON_NEGATIVE)
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("This app isn't allowed to do that. You can allow it in Settings > Mini apps.", replies.single().getString("text"))
        assertFalse(replies.single().has("value"))
        assertEquals(mapOf("apps" to false), saved.permissions)

        // Another feature the app was allowed still works.
        allow(MiniAppFeature.UNINSTALL)
        activity.page("""{"id":"2","device":"uninstall","options":{"package":"$notes"}}""")
        waitUntil { shadowOf(activity).nextStartedActivityForResult != null }
    }

    @Test
    fun iframesOtherPagesRemovedAppsAndLockedDashboardsGetNoAppList() {
        val activity = runningApp()
        allow(MiniAppFeature.APPS)
        activity.page("""{"id":"1","device":"apps"}""", top = false)
        activity.page("""{"id":"2","device":"apps"}""", from = "https://example.com")
        assertTrue(replies.isEmpty())

        val old = saved
        assertTrue(MiniAppActivity.remove(context, old))
        activity.page("""{"id":"3","device":"apps"}""", app = old)
        waitUntil { replies.size == 1 }
        assertEquals("This app was removed", replies.single().getString("text"))

        // A taken-back switch refuses it again, on the copy saved since.
        val again = runningApp()
        allow(MiniAppFeature.APPS)
        assertTrue(MiniAppStore.setPermission(context, "timer", saved.instance, MiniAppFeature.APPS, false))
        again.page("""{"id":"4","device":"apps"}""")
        waitUntil { replies.size == 2 }
        assertEquals("This app isn't allowed to do that. You can allow it in Settings > Mini apps.", replies.last().getString("text"))
    }

    @Test
    fun aLockedAppCannotListAppsOrUninstall() {
        val activity = runningApp()
        allow(MiniAppFeature.APPS, MiniAppFeature.UNINSTALL)
        val lock = Credentials(baseUrl = "https://dash.example", mode = null, requireBiometric = true)
        (activity.application as ConduitApp).credentialStore.save(lock)
        activity.page("""{"id":"1","device":"apps"}""")
        waitUntil { replies.size == 1 }
        activity.page("""{"id":"2","device":"uninstall","options":{"package":"$notes"}}""")
        waitUntil { replies.size == 2 }
        assertEquals(
            listOf("Open Conduit and unlock it, then try again", "Open Conduit and unlock it, then try again"),
            replies.map { it.getString("text") },
        )
        assertNull(shadowOf(activity).nextStartedActivityForResult)
    }

    // ---- uninstalling

    @Test
    fun uninstallAsksItsOwnYesThenAndroidsQuestionAndSaysWhenTheAppIsGone() {
        val activity = runningApp()
        activity.page("""{"id":"1","device":"uninstall","options":{"package":"$notes"}}""")
        waitUntil { question != null }
        assertEquals("Ask to uninstall other apps", shadowOf(question).message)
        answer(AlertDialog.BUTTON_POSITIVE)
        var asked: Intent? = null
        waitUntil { asked = shadowOf(activity).nextStartedActivityForResult?.intent; asked != null }
        assertEquals(Intent.ACTION_DELETE, asked!!.action)
        assertEquals("package:$notes", asked!!.data.toString())
        assertEquals(mapOf("uninstall" to true), saved.permissions)

        // The user said no in Android's dialog: the app is still installed.
        shadowOf(activity).receiveResult(asked!!, Activity.RESULT_CANCELED, null)
        waitUntil { replies.size == 1 }
        assertEquals("""{"id":"1","ok":true,"value":false}""", replies.single().toString())

        activity.page("""{"id":"2","device":"uninstall","options":{"package":"$notes"}}""")
        var again: Intent? = null
        waitUntil { again = shadowOf(activity).nextStartedActivityForResult?.intent; again != null }
        shadowOf(context.packageManager).removePackage(notes)
        shadowOf(activity).receiveResult(again!!, Activity.RESULT_CANCELED, null)
        waitUntil { replies.size == 2 }
        assertEquals("""{"id":"2","ok":true,"value":true}""", replies.last().toString())
    }

    @Test
    fun uninstallRefusesConduitItselfAppsThatAreNotInstalledAndBadNames() {
        val activity = runningApp()
        allow(MiniAppFeature.UNINSTALL)
        for ((options, why) in listOf(
            """{"package":"${context.packageName}"}""" to "An app can't uninstall Conduit",
            """{"package":"com.example.absent"}""" to "That app isn't installed",
            """{"package":"../../etc"}""" to "Name an app to uninstall",
            """{}""" to "Name an app to uninstall",
        )) {
            val before = replies.size
            activity.page("""{"id":"x${before}","device":"uninstall","options":$options}""")
            waitUntil { replies.size == before + 1 }
            assertFalse(replies.last().getBoolean("ok"))
            assertEquals(why, replies.last().getString("text"))
        }
        assertNull(shadowOf(activity).nextStartedActivityForResult)
    }

    @Test
    fun uninstallIsRefusedWhenTakenBackAndFromAnIframe() {
        val activity = runningApp()
        allow(MiniAppFeature.UNINSTALL)
        activity.page("""{"id":"1","device":"uninstall","options":{"package":"$notes"}}""", top = false)
        activity.page("""{"id":"2","device":"uninstall","options":{"package":"$notes"}}""", from = "https://example.com")
        assertTrue(replies.isEmpty())
        assertNull(shadowOf(activity).nextStartedActivityForResult)

        assertTrue(MiniAppStore.setPermission(context, "timer", saved.instance, MiniAppFeature.UNINSTALL, false))
        activity.page("""{"id":"3","device":"uninstall","options":{"package":"$notes"}}""")
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("This app isn't allowed to do that. You can allow it in Settings > Mini apps.", replies.single().getString("text"))
        assertNull(shadowOf(activity).nextStartedActivityForResult)
    }
}
