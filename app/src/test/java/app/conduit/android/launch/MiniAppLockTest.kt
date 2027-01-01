package app.conduit.android.launch

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Looper
import app.conduit.android.ConduitApp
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

/** Locking the screen: the app's own yes, then the device admin switch. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MiniAppLockTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val context: Context get() = app
    private val spec = MiniAppParse.parse("""<meta name="conduit-app-id" content="timer"><title>Timer</title><p>hi</p>""")!!
    private val dir get() = File(context.filesDir, "mini-apps")
    private val replies = mutableListOf<JSONObject>()
    private val saved get() = MiniAppStore.get(context, "timer")!!
    private val question get() = (ShadowDialog.getLatestDialog() as AlertDialog?)?.takeIf { it.isShowing }
    private val admin get() = ComponentName(context, MiniAppDeviceAdmin::class.java)
    private val policy get() = context.getSystemService(DevicePolicyManager::class.java)

    @Before
    fun reset() {
        dir.deleteRecursively()
        replies.clear()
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
    fun lockingAsksItsYesThenTheDeviceAdminSwitchThenLocks() {
        val activity = runningApp()
        activity.page("""{"id":"1","device":"lock"}""")
        waitUntil { question != null }
        assertEquals("Allow “Timer” to do this?", shadowOf(question).title)
        assertEquals("Lock the screen for you", shadowOf(question).message)
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("Turn on Conduit as a device admin in Settings, then try again.", replies.single().getString("text"))
        assertEquals(mapOf("lock" to true), saved.permissions)
        val ask = shadowOf(activity).nextStartedActivity
        assertEquals(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN, ask.action)
        assertEquals(admin, ask.getParcelableExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, ComponentName::class.java))
        assertTrue(!ask.getStringExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION).isNullOrBlank())

        shadowOf(policy).setActiveAdmin(admin)
        activity.page("""{"id":"2","device":"lock"}""")
        waitUntil { replies.size == 2 }
        assertTrue(replies.last().getBoolean("ok"))
        assertTrue(replies.last().getBoolean("value"))
    }

    @Test
    fun denyingLeavesTheAppWorkingAndOpensNothing() {
        val activity = runningApp()
        activity.page("""{"id":"1","device":"lock"}""")
        waitUntil { question != null }
        answer(AlertDialog.BUTTON_NEGATIVE)
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("This app isn't allowed to do that. You can allow it in Settings > Mini apps.", replies.single().getString("text"))
        assertEquals(mapOf("lock" to false), saved.permissions)
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test
    fun aTakenBackSwitchWrongOriginIframeAndRemovedAppGetNoLock() {
        val activity = runningApp()
        allow(MiniAppFeature.LOCK)
        activity.page("""{"id":"1","device":"lock"}""", top = false)
        activity.page("""{"id":"2","device":"lock"}""", from = "https://example.com")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
        assertTrue(replies.isEmpty())

        MiniAppStore.setPermission(context, "timer", saved.instance, MiniAppFeature.LOCK, false)
        activity.page("""{"id":"3","device":"lock"}""")
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("This app isn't allowed to do that. You can allow it in Settings > Mini apps.", replies.single().getString("text"))

        val old = saved
        assertTrue(MiniAppActivity.remove(context, old))
        activity.page("""{"id":"4","device":"lock"}""", app = old)
        waitUntil { replies.size == 2 }
        assertEquals("This app was removed", replies.last().getString("text"))
    }

    @Test
    fun withoutTheAdminConduitLocksNothing() {
        assertFalse(MiniAppLock.active(context))
        assertFalse(MiniAppLock.lock(context))
        shadowOf(policy).setActiveAdmin(admin)
        assertTrue(MiniAppLock.active(context))
        assertTrue(MiniAppLock.lock(context))
    }

    @Test
    fun theReceiverIsConduitsDeviceAdminOnlyForForceLock() {
        val info = app.packageManager.getReceiverInfo(admin, PackageManager.GET_META_DATA)
        assertTrue("the system may send DEVICE_ADMIN_ENABLED to it", info.exported)
        assertEquals("android.permission.BIND_DEVICE_ADMIN", info.permission)
        assertTrue("it declares the device admin policy", info.metaData?.containsKey("android.app.device_admin") == true)
        val receivers = app.packageManager.queryBroadcastReceivers(
            Intent("android.app.action.DEVICE_ADMIN_ENABLED").setPackage(app.packageName), PackageManager.GET_META_DATA,
        )
        assertEquals(1, receivers.size)
        assertEquals(MiniAppDeviceAdmin::class.java.name, receivers.single().activityInfo.name)
    }
}
