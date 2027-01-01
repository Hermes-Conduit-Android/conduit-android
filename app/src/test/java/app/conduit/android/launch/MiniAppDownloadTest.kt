package app.conduit.android.launch

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import android.os.Looper
import app.conduit.android.ConduitApp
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

/** Downloads through Android's DownloadManager: one per-app permission, a cap on running ones, and cleanup when it is taken back. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MiniAppDownloadTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val context: Context get() = app
    private val spec = MiniAppParse.parse("""<meta name="conduit-app-id" content="timer"><title>Timer</title><p>hi</p>""")!!
    private val dir get() = File(context.filesDir, "mini-apps")
    private val replies = mutableListOf<JSONObject>()
    private val saved get() = MiniAppStore.get(context, "timer")!!
    private val question get() = (ShadowDialog.getLatestDialog() as AlertDialog?)?.takeIf { it.isShowing }

    private val started = mutableListOf<Pair<String, String>>()
    private val running = mutableSetOf<Long>()
    private val cancelled = mutableListOf<List<Long>>()
    private var nextId = 100L
    private var starts = true

    private val realStart = MiniAppDownloads.start
    private val realActive = MiniAppDownloads.active
    private val realCancel = MiniAppDownloads.cancel

    @Before
    fun reset() {
        dir.deleteRecursively()
        started.clear(); running.clear(); cancelled.clear(); nextId = 100L; starts = true
        MiniAppDownloads.start = { _, url, name ->
            if (starts) {
                started += url to name
                val id = ++nextId
                running += id
                id
            } else {
                null
            }
        }
        MiniAppDownloads.active = { _, ids -> ids.filter { it in running } }
        MiniAppDownloads.cancel = { _, ids -> cancelled += ids; ids.forEach { running.remove(it) } }
    }

    @After
    fun restore() {
        MiniAppDownloads.start = realStart
        MiniAppDownloads.active = realActive
        MiniAppDownloads.cancel = realCancel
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

    private fun MiniAppActivity.page(record: MiniAppRecord, message: String, from: String? = null) =
        receive(record, message, Uri.parse(from ?: MiniAppParse.origin(record.id, record.instance)), true) { replies += it }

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

    @Test
    fun downloadAsksFirstThenStartsAndIsRemembered() {
        val activity = runningApp()
        activity.page("""{"id":"1","device":"download","options":{"url":"https://example.com/files/report.pdf?v=2","name":"report.pdf"}}""")
        waitUntil { question != null }
        assertEquals("Download files", shadowOf(question).message)
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { replies.size == 1 }
        assertTrue(replies.single().getBoolean("ok"))
        assertEquals(101L, replies.single().getLong("value"))
        assertEquals(listOf("https://example.com/files/report.pdf?v=2" to "report.pdf"), started)
        assertEquals(listOf(101L), saved.downloads)
        assertEquals(mapOf("download" to true), saved.permissions)
    }

    @Test
    fun theNameComesFromTheLinkOrIsCleanedUp() {
        val activity = runningApp()
        allow(MiniAppFeature.DOWNLOAD)
        activity.page("""{"id":"1","device":"download","options":{"url":"https://example.com/files/Cool%20Thing.zip"}}""")
        waitUntil { replies.size == 1 }
        assertEquals(listOf("https://example.com/files/Cool%20Thing.zip" to "Cool Thing.zip"), started)
        activity.page("""{"id":"2","device":"download","options":{"url":"https://example.com/a.bin","name":"../../etc/passwd"}}""")
        waitUntil { replies.size == 2 }
        val name = started.last().second
        assertFalse("/" in name)
        assertFalse(name.startsWith('.'))
        assertTrue(name.isNotEmpty())
        assertEquals("download", MiniAppDownloads.fileName("", Uri.parse("https://example.com/")))
    }

    @Test
    fun badLinksAreRefusedBeforeTheManagerStarts() {
        val activity = runningApp()
        allow(MiniAppFeature.DOWNLOAD)
        val bad = listOf(
            """{"id":"1","device":"download","options":{"url":"ftp://example.com/a.zip"}}""",
            """{"id":"2","device":"download","options":{"url":"javascript:alert(1)"}}""",
            """{"id":"3","device":"download","options":{"url":"blob:https://timer-abc.mini-app.invalid/123"}}""",
            """{"id":"4","device":"download","options":{}}""",
            """{"id":"5","device":"download","options":{"url":"https://example.com/${"a".repeat(MiniAppLimits.MAX_URL)}"}}""",
        )
        bad.forEachIndexed { index, message ->
            activity.page(message)
            waitUntil { replies.size == index + 1 }
            refused(replies.last(), "Only web links (http and https) can be downloaded")
        }
        assertTrue(started.isEmpty())
        assertTrue(saved.downloads.isEmpty())
    }

    @Test
    fun denyLeavesThePageWorkingAndIsRemembered() {
        val activity = runningApp()
        activity.page("""{"id":"1","device":"download","options":{"url":"https://example.com/a.zip"}}""")
        waitUntil { question != null }
        answer(AlertDialog.BUTTON_NEGATIVE)
        waitUntil { replies.size == 1 }
        refused(replies.single(), "This app isn't allowed to do that. You can allow it in Settings > Mini apps.")
        assertEquals(mapOf("download" to false), saved.permissions)
        assertFalse(activity.isFinishing)
        assertTrue(started.isEmpty())
        // Not asked again for this app.
        activity.page("""{"id":"2","device":"download","options":{"url":"https://example.com/b.zip"}}""")
        waitUntil { replies.size == 2 }
        refused(replies.last(), "This app isn't allowed to do that. You can allow it in Settings > Mini apps.")
        assertNull(question)
        assertTrue(started.isEmpty())
    }

    @Test
    fun otherOriginsIframesAndRemovedAppsNeverDownload() {
        val activity = runningApp()
        allow(MiniAppFeature.DOWNLOAD)
        activity.page("""{"id":"1","device":"download","options":{"url":"https://example.com/a.zip"}}""", top = false)
        activity.page("""{"id":"2","device":"download","options":{"url":"https://example.com/a.zip"}}""", from = "https://example.com/")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(replies.isEmpty())
        assertTrue(started.isEmpty())
        val old = saved
        assertTrue(MiniAppActivity.remove(context, saved))
        activity.page(old, """{"id":"3","device":"download","options":{"url":"https://example.com/a.zip"}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "This app was removed")
        assertTrue(started.isEmpty())
    }

    @Test
    fun takingThePermissionBackCancelsRunningDownloads() {
        val activity = runningApp()
        allow(MiniAppFeature.DOWNLOAD)
        activity.page("""{"id":"1","device":"download","options":{"url":"https://example.com/a.zip"}}""")
        waitUntil { replies.size == 1 }
        val id = replies.single().getLong("value")
        assertTrue(id in running)
        assertTrue(MiniAppStore.setPermission(context, "timer", saved.instance, MiniAppFeature.DOWNLOAD, false))
        assertEquals(listOf(listOf(id)), cancelled)
        assertFalse(id in running)
        assertTrue(saved.downloads.isEmpty())
        // And a new call is refused.
        activity.page("""{"id":"2","device":"download","options":{"url":"https://example.com/b.zip"}}""")
        waitUntil { replies.size == 2 }
        refused(replies.last(), "This app isn't allowed to do that. You can allow it in Settings > Mini apps.")
        assertEquals(1, started.size)
    }

    @Test
    fun removingTheAppCancelsItsDownloads() {
        val activity = runningApp()
        allow(MiniAppFeature.DOWNLOAD)
        activity.page("""{"id":"1","device":"download","options":{"url":"https://example.com/a.zip"}}""")
        waitUntil { replies.size == 1 }
        val id = replies.single().getLong("value")
        assertTrue(MiniAppActivity.remove(context, saved))
        assertEquals(listOf(listOf(id)), cancelled)
        assertFalse(id in running)
    }

    @Test
    fun theCapCountsOnlyDownloadsStillGoing() {
        val activity = runningApp()
        allow(MiniAppFeature.DOWNLOAD)
        val ids = (1..MiniAppLimits.MAX_DOWNLOADS).map { n ->
            activity.page("""{"id":"$n","device":"download","options":{"url":"https://example.com/$n.zip"}}""")
            waitUntil { replies.size == n }
            replies.last().getLong("value")
        }
        assertEquals(MiniAppLimits.MAX_DOWNLOADS, saved.downloads.size)
        activity.page("""{"id":"11","device":"download","options":{"url":"https://example.com/11.zip"}}""")
        waitUntil { replies.size == MiniAppLimits.MAX_DOWNLOADS + 1 }
        refused(replies.last(), "This app is already downloading ${MiniAppLimits.MAX_DOWNLOADS} files. Wait for one to finish.")
        // One finishes: the next call starts, and the finished one drops off the record.
        running.remove(ids.first())
        activity.page("""{"id":"12","device":"download","options":{"url":"https://example.com/12.zip"}}""")
        waitUntil { replies.size == MiniAppLimits.MAX_DOWNLOADS + 2 }
        assertTrue(replies.last().getBoolean("ok"))
        assertEquals(MiniAppLimits.MAX_DOWNLOADS, saved.downloads.size)
        assertFalse(ids.first() in saved.downloads)
        assertTrue(replies.last().getLong("value") in saved.downloads)
    }

    @Test
    fun aManagerThatWontStartIsReportedAndNothingIsKept() {
        val activity = runningApp()
        allow(MiniAppFeature.DOWNLOAD)
        starts = false
        activity.page("""{"id":"1","device":"download","options":{"url":"https://example.com/a.zip"}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "Couldn't start the download. Try again.")
        assertTrue(saved.downloads.isEmpty())
        assertTrue(cancelled.isEmpty())
    }
}
