package app.conduit.android.launch

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.core.content.FileProvider
import app.conduit.android.ConduitApp
import app.conduit.android.data.AttachmentStaging
import app.conduit.android.data.DashboardRegistry
import app.conduit.android.data.InMemoryCredentialStore
import app.conduit.android.data.InMemoryRegistryStorage
import app.conduit.android.data.MiniAppFeature
import app.conduit.android.data.MiniAppLimits
import app.conduit.android.data.MiniAppParse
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

/** Sharing a file the page made through Conduit's FileProvider and Android's share sheet. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MiniAppShareTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val context: Context get() = app
    private val spec = MiniAppParse.parse("""<meta name="conduit-app-id" content="timer"><title>Timer</title><p>hi</p>""")!!
    private val dir get() = File(context.filesDir, "mini-apps")
    private val replies = mutableListOf<JSONObject>()
    private val saved get() = MiniAppStore.get(context, "timer")!!
    private val question get() = (ShadowDialog.getLatestDialog() as AlertDialog?)?.takeIf { it.isShowing }

    @Before
    fun reset() {
        dir.deleteRecursively()
        File(context.cacheDir, "attachments").deleteRecursively()
        // FileProvider remembers its folders for the process, but each Robolectric test has its own cache folder.
        val roots = FileProvider::class.java.getDeclaredField("sCache").apply { isAccessible = true }
        (roots.get(null) as MutableMap<*, *>).clear()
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

    private fun MiniAppActivity.page(message: String, from: String? = null, top: Boolean = true) =
        receive(saved, message, Uri.parse(from ?: MiniAppParse.origin(saved.id, saved.instance)), top) { replies += it }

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

    private fun refused(reply: JSONObject, text: String) {
        assertFalse(reply.toString(), reply.getBoolean("ok"))
        assertEquals(text, reply.getString("text"))
    }

    /** The ACTION_SEND inside the chooser [activity] opened last. */
    @Suppress("DEPRECATION")
    private fun MiniAppActivity.sent(): Intent? {
        val chooser = shadowOf(this).nextStartedActivity ?: return null
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        return chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
    }

    @Suppress("DEPRECATION")
    private fun Intent.stream(): Uri = getParcelableExtra<Uri>(Intent.EXTRA_STREAM)!!

    @Test
    fun shareAsksFirstThenOpensTheShareSheetForThatFile() {
        val activity = runningApp()
        activity.page("""{"id":"1","device":"share","options":{"name":"log.csv","type":"text/csv","text":"a,b\n1,2\n"}}""")
        waitUntil { question != null }
        assertEquals("Share files with other apps", shadowOf(question).message)
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { replies.size == 1 }
        assertTrue(replies.single().getBoolean("ok"))
        assertTrue(replies.single().getBoolean("value"))
        assertEquals(mapOf("share" to true), saved.permissions)
        val send = activity.sent()!!
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals("text/csv", send.type)
        assertTrue((send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)
        val uri = send.stream()
        assertEquals("content", uri.scheme)
        assertTrue(uri.lastPathSegment!!.endsWith("log.csv"))
        // The file Conduit's FileProvider hands out holds exactly the page's text.
        val staged = File(AttachmentStaging.directory(context), uri.lastPathSegment!!)
        assertTrue(staged.exists())
        assertEquals("a,b\n1,2\n", staged.readText())
    }

    @Test
    fun theTypeComesFromTheNameOrIsGiven() {
        val activity = runningApp()
        allow(MiniAppFeature.SHARE)
        activity.page("""{"id":"1","device":"share","options":{"name":"notes.json","text":"{}"}}""")
        waitUntil { replies.size == 1 }
        assertEquals("application/json", activity.sent()!!.type)
        activity.page("""{"id":"2","device":"share","options":{"name":"notes","text":"hello"}}""")
        waitUntil { replies.size == 2 }
        assertEquals("text/plain", activity.sent()!!.type)
        activity.page("""{"id":"3","device":"share","options":{"name":"a.txt","type":"TEXT/CSV","text":"1"}}""")
        waitUntil { replies.size == 3 }
        assertEquals("text/csv", activity.sent()!!.type)
    }

    @Test
    fun nothingBadTypesAndOversizeTextAreRefused() {
        val activity = runningApp()
        allow(MiniAppFeature.SHARE)
        activity.page("""{"id":"1","device":"share","options":{"name":"a.txt","text":""}}""")
        waitUntil { replies.size == 1 }
        refused(replies.last(), "There's nothing to share")
        activity.page("""{"id":"2","device":"share","options":{"name":"a.txt","text":"${"a".repeat(MiniAppLimits.MAX_SHARE_CHARS + 1)}"}}""")
        waitUntil { replies.size == 2 }
        refused(replies.last(), "That's too big to share. Share at most ${MiniAppLimits.MAX_SHARE_CHARS} characters.")
        activity.page("""{"id":"3","device":"share","options":{"name":"a.txt","type":"not a mime","text":"hi"}}""")
        waitUntil { replies.size == 3 }
        refused(replies.last(), "The file type must look like text/plain")
        assertTrue(shadowOf(activity).nextStartedActivity == null)
        assertFalse(File(AttachmentStaging.directory(context), "x").exists())
    }

    @Test
    fun denyLeavesThePageWorkingAndIsRemembered() {
        val activity = runningApp()
        activity.page("""{"id":"1","device":"share","options":{"name":"a.txt","text":"hi"}}""")
        waitUntil { question != null }
        answer(AlertDialog.BUTTON_NEGATIVE)
        waitUntil { replies.size == 1 }
        refused(replies.single(), "This app isn't allowed to do that. You can allow it in Settings > Mini apps.")
        assertEquals(mapOf("share" to false), saved.permissions)
        assertFalse(activity.isFinishing)
        assertNull(shadowOf(activity).nextStartedActivity)
        activity.page("""{"id":"2","device":"share","options":{"name":"a.txt","text":"hi"}}""")
        waitUntil { replies.size == 2 }
        refused(replies.last(), "This app isn't allowed to do that. You can allow it in Settings > Mini apps.")
        assertNull(question)
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test
    fun otherOriginsIframesAndRemovedAppsNeverShare() {
        val activity = runningApp()
        allow(MiniAppFeature.SHARE)
        activity.page("""{"id":"1","device":"share","options":{"name":"a.txt","text":"hi"}}""", top = false)
        activity.page("""{"id":"2","device":"share","options":{"name":"a.txt","text":"hi"}}""", from = "https://example.com/")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(replies.isEmpty())
        assertNull(shadowOf(activity).nextStartedActivity)
        val old = saved
        assertTrue(MiniAppActivity.remove(context, old))
        activity.receive(old, """{"id":"3","device":"share","options":{"name":"a.txt","text":"hi"}}""", Uri.parse(MiniAppParse.origin(old.id, old.instance)), true) { replies += it }
        waitUntil { replies.size == 1 }
        refused(replies.single(), "This app was removed")
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test
    fun theSharedNameIsOneSafeFile() {
        val activity = runningApp()
        allow(MiniAppFeature.SHARE)
        activity.page("""{"id":"1","device":"share","options":{"name":"../../evil name.csv","text":"hi"}}""")
        waitUntil { replies.size == 1 }
        val segment = activity.sent()!!.stream().lastPathSegment!!
        assertFalse("/" in segment)
        assertFalse(segment.startsWith('.'))
        assertTrue(segment.endsWith("evil name.csv"))
    }
}
