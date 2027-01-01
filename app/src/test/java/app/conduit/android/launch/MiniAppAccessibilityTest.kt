package app.conduit.android.launch

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.Looper
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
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
import org.junit.After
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

/** Reading the screen and tapping, through Conduit's accessibility service. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MiniAppAccessibilityTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val context: Context get() = app
    private val spec = MiniAppParse.parse("""<meta name="conduit-app-id" content="timer"><title>Timer</title><p>hi</p>""")!!
    private val dir get() = File(context.filesDir, "mini-apps")
    private val replies = mutableListOf<JSONObject>()
    private val saved get() = MiniAppStore.get(context, "timer")!!
    private val question get() = (ShadowDialog.getLatestDialog() as AlertDialog?)?.takeIf { it.isShowing }

    private var accessibilityOn = false
    private val taps = mutableListOf<Pair<Float, Float>>()
    private var tapAnswer = true
    private var screenReply: JSONObject? = null

    private val defaultAccessibility = MiniAppAccess.accessibility
    private val defaultScreen = MiniAppAccessibilityService.screen
    private val defaultTap = MiniAppAccessibilityService.tap

    @Before
    fun reset() {
        dir.deleteRecursively()
        replies.clear()
        taps.clear()
        tapAnswer = true
        screenReply = null
        accessibilityOn = false
        MiniAppAccess.accessibility = { accessibilityOn }
        MiniAppAccessibilityService.screen = { screenReply }
        MiniAppAccessibilityService.tap = { x, y, done ->
            taps += x to y
            done(tapAnswer)
        }
    }

    @After
    fun restore() {
        MiniAppAccess.accessibility = defaultAccessibility
        MiniAppAccessibilityService.screen = defaultScreen
        MiniAppAccessibilityService.tap = defaultTap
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

    // ---- reading the screen

    @Test
    fun readingTheScreenAsksItsYesThenNeedsAndroidsSwitchThenGivesWhatIsShowing() {
        val activity = runningApp()
        activity.page("""{"id":"1","device":"readScreen"}""")
        waitUntil { question != null }
        assertEquals("Allow “Timer” to do this?", shadowOf(question).title)
        assertEquals("Read what other apps show on the screen\n\nThe app can send what it gets to the internet.", shadowOf(question).message)
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("Turn on Conduit's accessibility service in Settings, then try again.", replies.single().getString("text"))
        assertEquals(mapOf("readScreen" to true), saved.permissions)
        val settings = shadowOf(activity).nextStartedActivity
        assertEquals(Settings.ACTION_ACCESSIBILITY_SETTINGS, settings.action)

        accessibilityOn = true
        val screen = JSONObject()
            .put("app", "com.example.notes")
            .put("nodes", org.json.JSONArray().put(JSONObject().put("text", "Buy milk").put("desc", "").put("bounds", org.json.JSONArray().put(1).put(2).put(30).put(40))))
        screenReply = screen
        activity.page("""{"id":"2","device":"readScreen"}""")
        waitUntil { replies.size == 2 }
        assertTrue(replies.last().getBoolean("ok"))
        assertEquals(screen.toString(), replies.last().getJSONObject("value").toString())
    }

    @Test
    fun aTakenBackScreenSwitchOrOtherOriginOrIframeReadsNothing() {
        val activity = runningApp()
        allow(MiniAppFeature.READ_SCREEN)
        accessibilityOn = true
        screenReply = JSONObject().put("app", "com.example.notes").put("nodes", org.json.JSONArray())
        activity.page("""{"id":"1","device":"readScreen"}""", top = false)
        activity.page("""{"id":"2","device":"readScreen"}""", from = "https://example.com")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
        assertTrue(replies.isEmpty())

        activity.page("""{"id":"3","device":"readScreen"}""")
        waitUntil { replies.size == 1 }
        assertTrue(replies.single().getBoolean("ok"))

        MiniAppStore.setPermission(context, "timer", saved.instance, MiniAppFeature.READ_SCREEN, false)
        activity.page("""{"id":"4","device":"readScreen"}""")
        waitUntil { replies.size == 2 }
        assertFalse(replies.last().getBoolean("ok"))
        assertEquals("This app isn't allowed to do that. You can allow it in Settings > Mini apps.", replies.last().getString("text"))
    }

    @Test
    fun aRemovedAppAndALockedDashboardReadNothing() {
        val activity = runningApp()
        allow(MiniAppFeature.READ_SCREEN)
        accessibilityOn = true
        val lock = Credentials(baseUrl = "https://dash.example", mode = null, requireBiometric = true)
        (activity.application as ConduitApp).credentialStore.save(lock)
        activity.page("""{"id":"1","device":"readScreen"}""")
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("Open Conduit and unlock it, then try again", replies.single().getString("text"))

        val old = saved
        assertTrue(MiniAppActivity.remove(context, old))
        activity.page("""{"id":"2","device":"readScreen"}""", app = old)
        waitUntil { replies.size == 2 }
        assertEquals("This app was removed", replies.last().getString("text"))
    }

    @Test
    fun aRefusalWithoutTheAccessibilityServiceLeavesTheAppWorking() {
        val activity = runningApp()
        allow(MiniAppFeature.READ_SCREEN)
        // The switch is off: the call says how to turn it on and leaves the rest alone.
        screenReply = JSONObject().put("app", "com.example.notes")
        activity.page("""{"id":"1","device":"readScreen"}""")
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertFalse(replies.single().has("value"))

        // Another feature the app was allowed still works.
        allow(MiniAppFeature.TAP)
        accessibilityOn = true
        activity.page("""{"id":"2","device":"tap","options":{"x":5,"y":6}}""")
        waitUntil { replies.size == 2 }
        assertTrue(replies.last().getBoolean("ok"))
    }

    // ---- tapping

    @Test
    fun tappingSendsOneTapWhereThePageAskedAndGivesWhetherAndroidDidIt() {
        val activity = runningApp()
        allow(MiniAppFeature.TAP)
        accessibilityOn = true
        activity.page("""{"id":"1","device":"tap","options":{"x":12,"y":34.5}}""")
        waitUntil { replies.size == 1 }
        assertTrue(replies.single().getBoolean("ok"))
        assertTrue(replies.single().getBoolean("value"))
        assertEquals(listOf(12f to 34.5f), taps)

        tapAnswer = false
        activity.page("""{"id":"2","device":"tap","options":{"x":1,"y":2}}""")
        waitUntil { replies.size == 2 }
        assertTrue(replies.last().getBoolean("ok"))
        assertFalse(replies.last().getBoolean("value"))
    }

    @Test
    fun aTapWithoutAPointOrOnANegativeOneIsRefusedBeforeAnythingHappens() {
        val activity = runningApp()
        allow(MiniAppFeature.TAP)
        accessibilityOn = true
        for ((i, options) in listOf("{}", """{"x":-1,"y":5}""", """{"x":"left","y":2}""").withIndex()) {
            activity.page("""{"id":"$i","device":"tap","options":$options}""")
            waitUntil { replies.size == i + 1 }
            assertFalse(replies.last().getBoolean("ok"))
            assertEquals("Give where to tap: x and y in screen pixels", replies.last().getString("text"))
        }
        assertTrue("nothing is tapped without a point", taps.isEmpty())
    }

    @Test
    fun tappingNeedsTheAppsOwnYesThenAndroidsAccessibilitySwitch() {
        val activity = runningApp()
        activity.page("""{"id":"1","device":"tap","options":{"x":1,"y":2}}""")
        waitUntil { question != null }
        assertEquals("Allow “Timer” to do this?", shadowOf(question).title)
        assertEquals("Tap other apps' screens for you", shadowOf(question).message)
        answer(AlertDialog.BUTTON_NEGATIVE)
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("This app isn't allowed to do that. You can allow it in Settings > Mini apps.", replies.single().getString("text"))
        assertTrue(taps.isEmpty())

        allow(MiniAppFeature.TAP)
        activity.page("""{"id":"2","device":"tap","options":{"x":1,"y":2}}""")
        waitUntil { replies.size == 2 }
        assertFalse(replies.last().getBoolean("ok"))
        assertEquals("Turn on Conduit's accessibility service in Settings, then try again.", replies.last().getString("text"))
        assertEquals(Settings.ACTION_ACCESSIBILITY_SETTINGS, shadowOf(activity).nextStartedActivity.action)
        assertTrue(taps.isEmpty())
    }

    // ---- the service itself

    private fun serviceNode(text: String = "", desc: String? = null, clickable: Boolean = false, editable: Boolean = false, bounds: Rect? = null): AccessibilityNodeInfo {
        val node = AccessibilityNodeInfo.obtain()
        if (text.isNotEmpty()) node.text = text
        desc?.let { node.contentDescription = it }
        node.isClickable = clickable
        node.isEditable = editable
        bounds?.let { node.setBoundsInScreen(it) }
        return node
    }

    private fun serviceWith(root: AccessibilityNodeInfo): MiniAppAccessibilityService {
        val service = Robolectric.buildService(MiniAppAccessibilityService::class.java).create().get()
        shadowOf(service).setRootInActiveWindow(root)
        return service
    }

    @Test
    fun theServiceGivesTheTextOfItsNodesInReadingOrder() {
        val root = serviceNode()
        root.packageName = "com.example.notes"
        val first = serviceNode(text = "Groceries", bounds = Rect(0, 0, 200, 60))
        val second = serviceNode(text = "Buy milk", clickable = true, bounds = Rect(0, 60, 200, 120))
        val third = serviceNode(desc = "Back", bounds = Rect(0, 120, 48, 168))
        val blank = serviceNode()
        shadowOf(root).addChild(first)
        shadowOf(first).addChild(second)
        shadowOf(root).addChild(blank)
        shadowOf(root).addChild(third)

        val service = serviceWith(root)
        val screen = ReflectionHelpers.callInstanceMethod<JSONObject>(service, "readScreen")!!
        assertEquals("com.example.notes", screen.getString("app"))
        val nodes = screen.getJSONArray("nodes")
        assertEquals(3, nodes.length())
        assertEquals("Groceries", nodes.getJSONObject(0).getString("text"))
        assertEquals("Buy milk", nodes.getJSONObject(1).getString("text"))
        assertTrue(nodes.getJSONObject(1).getBoolean("clickable"))
        assertEquals("[0,60,200,120]", nodes.getJSONObject(1).getJSONArray("bounds").toString())
        assertEquals("Back", nodes.getJSONObject(2).getString("desc"))
        assertFalse(nodes.getJSONObject(2).optBoolean("clickable"))
    }

    @Test
    fun theServiceCapsTheNodesAndCutsLongText() {
        val root = serviceNode()
        root.packageName = "com.example.notes"
        for (i in 0 until 250) shadowOf(root).addChild(serviceNode(text = "row $i", bounds = Rect(0, i, 10, i + 1)))
        val long = serviceNode(text = "x".repeat(500), bounds = Rect(0, 0, 10, 10))
        val second = serviceNode()
        shadowOf(second).addChild(long)
        val service = serviceWith(second)
        val once = ReflectionHelpers.callInstanceMethod<JSONObject>(service, "readScreen")!!
        assertEquals(1, once.getJSONArray("nodes").length())
        assertEquals(200, once.getJSONArray("nodes").getJSONObject(0).getString("text").length)

        val capped = serviceWith(root)
        val screen = ReflectionHelpers.callInstanceMethod<JSONObject>(capped, "readScreen")!!
        assertEquals(200, screen.getJSONArray("nodes").length())
    }

    @Test
    fun theServiceTapsWhereItIsToldAndSaysWhenAndroidWont() {
        val root = serviceNode()
        val service = serviceWith(root)
        shadowOf(service).setCanDispatchGestures(true)
        val told = mutableListOf<Boolean>()
        ReflectionHelpers.callInstanceMethod<Unit>(
            service, "tapAt",
            ReflectionHelpers.ClassParameter.from(Float::class.java, 15f),
            ReflectionHelpers.ClassParameter.from(Float::class.java, 25f),
            ReflectionHelpers.ClassParameter.from(Function1::class.java, { ok: Boolean -> told += ok }),
        )
        val dispatched = shadowOf(service).gesturesDispatched
        assertEquals(1, dispatched.size)
        val stroke = dispatched.single().description().getStroke(0)
        val bounds = RectF()
        stroke.path.computeBounds(bounds, true)
        assertEquals(15f, bounds.left, 0.01f)
        assertEquals(25f, bounds.top, 0.01f)
        assertTrue("a short tap, not a long press", stroke.duration in 1..300)

        shadowOf(service).setCanDispatchGestures(false)
        ReflectionHelpers.callInstanceMethod<Unit>(
            service, "tapAt",
            ReflectionHelpers.ClassParameter.from(Float::class.java, 1f),
            ReflectionHelpers.ClassParameter.from(Float::class.java, 1f),
            ReflectionHelpers.ClassParameter.from(Function1::class.java, { ok: Boolean -> told += ok }),
        )
        assertEquals(listOf(false), told)
    }

    @Test
    fun theAccessibilityServiceIsConduitsOwnAndNotExported() {
        val info = app.packageManager.getServiceInfo(ComponentName(app, MiniAppAccessibilityService::class.java), 0)
        assertFalse("MiniAppAccessibilityService must not be exported", info.exported)
        assertEquals("android.permission.BIND_ACCESSIBILITY_SERVICE", info.permission)
        val services = app.packageManager.queryIntentServices(
            Intent("android.accessibilityservice.AccessibilityService").setPackage(app.packageName), PackageManager.GET_META_DATA,
        )
        assertEquals(1, services.size)
        assertEquals(MiniAppAccessibilityService::class.java.name, services.single().serviceInfo.name)
    }

    @Test
    fun theDefaultCheckLooksForConduitsOwnAccessibilityService() {
        val manager = context.getSystemService(AccessibilityManager::class.java)
        // The SDK stubs hide this constructor; the platform has it at run time.
        val ctor = AccessibilityServiceInfo::class.java.getConstructor(ResolveInfo::class.java, Context::class.java)
        fun info(packageName: String, name: String) = ctor.newInstance(
            ResolveInfo().apply {
                serviceInfo = ServiceInfo().apply {
                    this.packageName = packageName
                    this.name = name
                }
            },
            context,
        ) as AccessibilityServiceInfo
        val ours = info(context.packageName, MiniAppAccessibilityService::class.java.name)
        val someoneElses = info("com.example.other", "com.example.other.Service")
        MiniAppAccess.accessibility = defaultAccessibility
        shadowOf(manager).setEnabledAccessibilityServiceList(listOf(someoneElses))
        assertFalse(MiniAppAccess.accessibility(context))
        shadowOf(manager).setEnabledAccessibilityServiceList(listOf(someoneElses, ours))
        assertTrue(MiniAppAccess.accessibility(context))
    }
}
