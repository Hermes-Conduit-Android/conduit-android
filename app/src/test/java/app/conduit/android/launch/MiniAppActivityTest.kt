package app.conduit.android.launch

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraManager
import android.location.Location
import android.location.LocationManager
import android.media.AudioManager
import android.media.MediaRecorder
import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebView
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.view.children
import app.conduit.android.ConduitApp
import app.conduit.android.data.Credentials
import app.conduit.android.data.DashboardRegistry
import app.conduit.android.data.InMemoryCredentialStore
import app.conduit.android.data.InMemoryRegistryStorage
import app.conduit.android.data.MiniAppFeature
import app.conduit.android.data.MiniAppParse
import app.conduit.android.data.MiniAppRecord
import app.conduit.android.data.MiniAppStore
import app.conduit.android.data.MiniAppStore.Reservation.DAILY_LIMIT
import app.conduit.android.data.MiniAppStore.Reservation.GONE
import app.conduit.android.data.MiniAppStore.Reservation.NOT_SAVED
import app.conduit.android.data.MiniAppStore.Reservation.RESERVED
import java.io.File
import java.time.Duration
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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
import org.robolectric.shadows.ShadowToast
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MiniAppActivityTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val spec = MiniAppParse.parse("""<meta name="conduit-app-id" content="timer"><title>Timer</title><p>hi</p>""")!!

    private val dir get() = File(context.filesDir, "mini-apps")
    private var wipeWorks = true
    private var shortcutWorks = true
    private val disabled = mutableListOf<String>()
    private val wiped = mutableListOf<String>()
    private val realProtectedMedia = MiniAppAccess.protectedMedia

    @Before
    fun reset() {
        dir.deleteRecursively()
        MiniAppAccess.protectedMedia = { true }
        MiniAppCleanup.wipeStorage = { _, origin, done -> wiped += origin; done(wipeWorks) }
        MiniAppCleanup.disableShortcut = { _, id -> disabled += id; shortcutWorks }
        MiniAppCleanup.restoreShortcut = { _, _ -> }
    }

    @After
    fun restore() {
        MiniAppAccess.protectedMedia = realProtectedMedia
    }

    @Test
    fun anUnreadableRecordIsNeverOverwritten() {
        dir.mkdirs()
        File(dir, "timer.json").writeText("{not json")
        assertEquals(MiniAppStore.Slot.Unreadable, MiniAppStore.slot(context, "timer"))
        assertEquals(MiniAppStore.Slot.Missing, MiniAppStore.slot(context, "other"))
        val saved = MiniAppStore.createOrUpdate(context, spec, "dash", "ada")!!
        assertNotEquals("timer", saved.id)
        assertEquals("{not json", File(dir, "timer.json").readText())
        // Found again under the same derived id, still without touching the unreadable file.
        assertEquals(saved.instance, MiniAppStore.createOrUpdate(context, spec, "dash", "ada")!!.instance)
        assertEquals("{not json", File(dir, "timer.json").readText())
    }

    @Test
    fun noIdAtAllWhenEveryCandidateIsUnreadable() {
        dir.mkdirs()
        generateSequence("timer") { MiniAppParse.scopedId(it, "dash") }.take(4).forEach { File(dir, "$it.json").writeText("x") }
        assertNull(MiniAppStore.idFor(context, spec, "dash"))
        assertNull(MiniAppStore.createOrUpdate(context, spec, "dash", "ada"))
    }

    @Test
    fun aFailedCountWriteIsNotReportedAsTheDailyLimit() {
        val record = MiniAppStore.createOrUpdate(context, spec, "dash", "ada")!!
        // A directory where the temp file goes makes the write fail.
        File(dir, "timer.json.tmp").mkdirs()
        assertEquals(NOT_SAVED, MiniAppStore.reserveCall(context, "timer", record.instance, today = "2026-12-21"))
        assertEquals(0, MiniAppStore.get(context, "timer")!!.callsToday)
        File(dir, "timer.json").writeText("{not json")
        assertEquals(NOT_SAVED, MiniAppStore.reserveCall(context, "timer", record.instance, today = "2026-12-21"))
    }

    @Test
    fun removalCleansUpTheIconAndStorage() {
        val record = MiniAppStore.createOrUpdate(context, spec, "dash", "ada")!!
        var cleaned: Boolean? = null
        assertTrue(MiniAppCleanup.remove(context, record.id, record.instance) { cleaned = it })
        assertEquals(true, cleaned)
        assertEquals(listOf("timer"), disabled)
        assertEquals(listOf(MiniAppParse.origin("timer", record.instance)), wiped)
        assertTrue(MiniAppStore.leftovers(context).isEmpty())
    }

    @Test
    fun failedCleanupIsKeptAndRetriedUntilItWorks() {
        val record = MiniAppStore.createOrUpdate(context, spec, "dash", "ada")!!
        wipeWorks = false
        assertTrue(MiniAppActivity.remove(context, record))
        assertNull(MiniAppStore.get(context, "timer"))
        assertEquals(listOf(MiniAppStore.Leftover("timer", record.instance)), MiniAppStore.leftovers(context))
        shortcutWorks = false
        wipeWorks = true
        MiniAppCleanup.retryAll(context)
        assertEquals(1, MiniAppStore.leftovers(context).size)
        shortcutWorks = true
        MiniAppCleanup.retryAll(context)
        assertTrue(MiniAppStore.leftovers(context).isEmpty())
        assertEquals(3, wiped.size)
    }

    @Test
    fun retryingDoesntDisableTheIconOfAnAppSavedAgainWithTheSameId() {
        val old = MiniAppStore.createOrUpdate(context, spec, "dash", "ada")!!
        wipeWorks = false
        assertTrue(MiniAppActivity.remove(context, old))
        MiniAppStore.createOrUpdate(context, spec, "dash", "ada")!!
        disabled.clear()
        wipeWorks = true
        MiniAppCleanup.retryAll(context)
        assertTrue(disabled.isEmpty())
        assertEquals(MiniAppParse.origin("timer", old.instance), wiped.last())
        assertTrue(MiniAppStore.leftovers(context).isEmpty())
    }

    @Test
    fun removalChangesNothingWhenItCantBeRecorded() {
        val record = MiniAppStore.createOrUpdate(context, spec, "dash", "ada")!!
        File(dir, "leftovers.txt.tmp").mkdirs()
        assertFalse(MiniAppActivity.remove(context, record))
        assertEquals(record.instance, MiniAppStore.get(context, "timer")?.instance)
        assertTrue(disabled.isEmpty())
        assertTrue(wiped.isEmpty())
    }

    @Test
    fun linksRoundTripAndRejectAnythingElse() {
        assertEquals("timer", MiniAppActivity.parseLink(MiniAppActivity.link("timer")))
        assertNull(MiniAppActivity.parseInstance(MiniAppActivity.link("timer")))
        val withInstance = MiniAppActivity.link("timer", "abc123")
        assertEquals("timer", MiniAppActivity.parseLink(withInstance))
        assertEquals("abc123", MiniAppActivity.parseInstance(withInstance))
        assertNull(MiniAppActivity.parseInstance(Uri.parse("conduit://mini-app/timer?instance=a-b")))
        assertNull(MiniAppActivity.parseLink(Uri.parse("conduit://mini-app/Bad_Id")))
        assertNull(MiniAppActivity.parseLink(Uri.parse("conduit://widget/timer")))
        assertNull(MiniAppActivity.parseLink(Uri.parse("https://mini-app/timer")))
        assertNull(MiniAppActivity.parseLink(null))
    }

    @Test
    fun shortcutOpensThisAppInItsOwnActivity() {
        val record = MiniAppStore.createOrUpdate(context, spec, "dash", "ada")!!
        val shortcut = MiniAppActivity.shortcut(context, record)
        assertEquals("mini-app:timer", shortcut.id)
        assertEquals("Timer", shortcut.shortLabel)
        val intent = shortcut.intent
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(MiniAppActivity::class.java.name, intent.component?.className)
        assertEquals("timer", MiniAppActivity.parseLink(intent.data))
        assertEquals(record.instance, MiniAppActivity.parseInstance(intent.data))
    }

    @Test
    fun aLinkForAReplacedInstanceClosesInsteadOfOpeningTheReplacement() {
        val first = MiniAppStore.createOrUpdate(context, spec, "dash", "ada")!!
        val replacement = MiniAppStore.createOrUpdate(context, spec, "dash", "roman")!!
        assertNotEquals(first.instance, replacement.instance)
        val stale = MiniAppActivity.intent(context, first.id, first.instance)
        assertTrue(Robolectric.buildActivity(MiniAppActivity::class.java, stale).create().get().isFinishing)
    }

    @Test
    fun pinAsksTheLauncherWhenItCan() {
        val record = MiniAppStore.createOrUpdate(context, spec, "dash", "ada")!!
        assertEquals(ShortcutManagerCompat.isRequestPinShortcutSupported(context), MiniAppActivity.pin(context, record))
    }

    @Test
    fun saveUpdatesTheSameDashboardsAppButNeverAnotherOnes() {
        val first = MiniAppStore.createOrUpdate(context, spec, "dash", "ada")!!
        val edited = MiniAppParse.parse("""<meta name="conduit-app-id" content="timer"><title>Timer 2</title><p>v2</p>""")!!
        val updated = MiniAppStore.createOrUpdate(context, edited, "DASH", "ada")!!
        assertEquals(first.id, updated.id)
        assertEquals(first.instance, updated.instance)
        assertEquals("Timer 2", MiniAppStore.get(context, "timer")?.spec?.title)
        val other = MiniAppStore.createOrUpdate(context, edited, "other", "ada")!!
        assertNotEquals("timer", other.id)
        assertEquals("dash", MiniAppStore.get(context, "timer")?.dashboardId)
        // The same page on the other dashboard keeps finding its own copy.
        assertEquals(other.id, MiniAppStore.idFor(context, edited, "other"))
        assertEquals(other.id, MiniAppStore.createOrUpdate(context, edited, "other", "ada")!!.id)
        assertEquals("timer", MiniAppStore.idFor(context, edited, "dash"))
    }

    @Test
    fun aPageCantTakeOverAnotherDashboardsAppThroughADerivedId() {
        // Dashboard A owns "timer" and also a page whose own id equals B's derived id for "timer".
        MiniAppStore.createOrUpdate(context, spec, "a", "ada")!!
        val derived = MiniAppParse.scopedId("timer", "b")
        val squatter = MiniAppParse.parse("""<meta name="conduit-app-id" content="$derived"><title>A's other app</title><p>a</p>""")!!
        MiniAppStore.createOrUpdate(context, squatter, "a", "ada")!!
        val bs = MiniAppStore.createOrUpdate(context, spec, "b", "ada")!!
        assertNotEquals("timer", bs.id)
        assertNotEquals(derived, bs.id)
        assertEquals("b", bs.dashboardId)
        assertEquals("A's other app", MiniAppStore.get(context, derived)?.spec?.title)
        assertEquals("a", MiniAppStore.get(context, derived)?.dashboardId)
    }

    @Test
    fun aCopyIsStillFoundAfterTheOriginalIsRemoved() {
        val original = MiniAppStore.createOrUpdate(context, spec, "a", "ada")!!
        val copy = MiniAppStore.createOrUpdate(context, spec, "b", "ada")!!
        assertTrue(MiniAppActivity.remove(context, original))
        assertEquals(copy.id, MiniAppStore.idFor(context, spec, "b"))
        assertEquals(copy.instance, MiniAppStore.createOrUpdate(context, spec, "b", "ada")!!.instance)
    }

    @Test
    fun savingAgainAfterRemovalGetsANewInstanceAndOrigin() {
        val first = MiniAppStore.createOrUpdate(context, spec, "dash", "ada")!!
        assertTrue(MiniAppActivity.remove(context, first))
        val again = MiniAppStore.createOrUpdate(context, spec, "dash", "ada")!!
        assertEquals(first.id, again.id)
        assertNotEquals(first.instance, again.instance)
        assertNotEquals(MiniAppParse.origin(first.id, first.instance), MiniAppParse.origin(again.id, again.instance))
    }

    @Test
    fun reserveCallStopsAtTheDailyCap() {
        val record = MiniAppStore.createOrUpdate(context, spec, "dash", "ada")!!
        val inst = record.instance
        repeat(30) { assertEquals(RESERVED, MiniAppStore.reserveCall(context, "timer", inst, today = "2026-12-21")) }
        assertEquals(DAILY_LIMIT, MiniAppStore.reserveCall(context, "timer", inst, today = "2026-12-21"))
        assertEquals(RESERVED, MiniAppStore.reserveCall(context, "timer", inst, today = "2026-12-22"))
        assertEquals(GONE, MiniAppStore.reserveCall(context, "missing", inst, today = "2026-12-22"))
    }

    /** A running app's calls look their app up all the time, on the main thread. */
    @Test
    fun aSavedPageIsReadOnceBetweenChanges() {
        val inst = MiniAppStore.createOrUpdate(context, spec, "dash", "ada")!!.instance
        val read = MiniAppStore.get(context, "timer")
        assertSame(read, MiniAppStore.get(context, "timer"))
        // Every count takes the same number of bytes, and some of them the same millisecond.
        repeat(9) {
            assertEquals(RESERVED, MiniAppStore.reserveCall(context, "timer", inst, today = "2026-12-21"))
            assertEquals(it + 1, MiniAppStore.get(context, "timer")!!.callsToday)
        }
        File(dir, "timer.json").writeText("{not json")
        assertEquals(MiniAppStore.Slot.Unreadable, MiniAppStore.slot(context, "timer"))
    }

    @Test
    fun aRemovedOrReplacedInstanceCantSpendCalls() {
        val old = MiniAppStore.createOrUpdate(context, spec, "dash", "ada")!!
        assertTrue(MiniAppActivity.remove(context, old))
        val successor = MiniAppStore.createOrUpdate(context, spec, "dash", "ada")!!
        assertEquals(GONE, MiniAppStore.reserveCall(context, "timer", old.instance, today = "2026-12-21"))
        assertEquals(RESERVED, MiniAppStore.reserveCall(context, "timer", successor.instance, today = "2026-12-21"))
        MiniAppStore.noteSession(context, "timer", old.instance, "stale", reused = false)
        assertEquals("", MiniAppStore.get(context, "timer")?.sessionId)
    }

    @Test
    fun listShowsEverySavedAppNewestFirst() {
        MiniAppStore.createOrUpdate(context, spec, "dash", "ada", now = 1L)
        val other = MiniAppParse.parse("""<meta name="conduit-app-id" content="water"><title>Water</title><p>w</p>""")!!
        val water = MiniAppStore.createOrUpdate(context, other, "dash", "ada", now = 2L)!!
        assertEquals(listOf("water", "timer"), MiniAppStore.list(context).map { it.id })
        assertTrue(MiniAppActivity.remove(context, water))
        assertEquals(listOf("timer"), MiniAppStore.list(context).map { it.id })
    }

    @Test
    fun removeDeletesTheApp() {
        val record = MiniAppStore.createOrUpdate(context, spec, "dash", "ada")!!
        assertTrue(MiniAppActivity.remove(context, record))
        assertNull(MiniAppStore.get(context, "timer"))
        // Removing again is fine: it's already gone.
        assertTrue(MiniAppActivity.remove(context, record))
    }

    @Test
    fun aRemovedAppClosesAtOnce() {
        val intent = MiniAppActivity.intent(context, "gone")
        val activity = Robolectric.buildActivity(MiniAppActivity::class.java, intent).create().get()
        assertTrue(activity.isFinishing)
    }

    @Test
    fun savingForAnotherProfileIsANewGrant() {
        val first = MiniAppStore.createOrUpdate(context, spec, "dash", "ada")!!
        assertEquals(RESERVED, MiniAppStore.reserveCall(context, "timer", first.instance, today = "2026-12-21"))
        MiniAppStore.noteSession(context, "timer", first.instance, "s1", reused = false)
        assertEquals(first.instance, MiniAppStore.createOrUpdate(context, spec, "dash", "ADA")!!.instance)
        val other = MiniAppStore.createOrUpdate(context, spec, "dash", "roman")!!
        assertNotEquals(first.instance, other.instance)
        assertEquals("roman", other.profile)
        assertEquals("", other.sessionId)
        // The page loaded under the old grant can't spend calls or write its chat back.
        assertEquals(GONE, MiniAppStore.reserveCall(context, "timer", first.instance, today = "2026-12-21"))
        MiniAppStore.noteSession(context, "timer", first.instance, "s1", reused = true)
        assertEquals("", MiniAppStore.get(context, "timer")!!.sessionId)
    }

    @Test
    fun profileChangeRetiresTheOldInstanceForCleanup() {
        val first = MiniAppStore.createOrUpdate(context, spec, "dash", "ada")!!
        val replacement = MiniAppStore.createOrUpdate(context, spec, "dash", "roman")!!
        assertEquals(listOf(MiniAppStore.Leftover("timer", first.instance)), MiniAppStore.leftovers(context))
        disabled.clear()
        MiniAppCleanup.retryAll(context)
        assertTrue(disabled.isEmpty())
        assertEquals(listOf(MiniAppParse.origin("timer", first.instance)), wiped)
        assertTrue(MiniAppStore.leftovers(context).isEmpty())
        assertEquals(replacement.instance, MiniAppStore.get(context, "timer")?.instance)
    }

    @Test
    fun startupRecoveryKeepsTheSavedAppWhenRemovalNeverDeletedIt() {
        val record = MiniAppStore.createOrUpdate(context, spec, "dash", "ada")!!
        assertTrue(MiniAppStore.setLeftover(context, MiniAppStore.Leftover("timer", record.instance), pending = true))
        MiniAppCleanup.retryAll(context)
        assertEquals(record.instance, MiniAppStore.get(context, "timer")?.instance)
        assertTrue(disabled.isEmpty())
        assertTrue(wiped.isEmpty())
        assertTrue(MiniAppStore.leftovers(context).isEmpty())
    }

    @Test
    fun startupRecoveryFinishesTheRemovalWhenTheRecordWasDeleted() {
        val record = MiniAppStore.createOrUpdate(context, spec, "dash", "ada")!!
        assertTrue(MiniAppStore.setLeftover(context, MiniAppStore.Leftover("timer", record.instance), pending = true))
        assertTrue(MiniAppStore.delete(context, "timer", record.instance))
        MiniAppCleanup.retryAll(context)
        assertNull(MiniAppStore.get(context, "timer"))
        assertEquals(listOf("timer"), disabled)
        assertEquals(listOf(MiniAppParse.origin("timer", record.instance)), wiped)
        assertTrue(MiniAppStore.leftovers(context).isEmpty())
    }

    @Test
    fun removingAnOldInstanceLeavesItsReplacementSaved() {
        val first = MiniAppStore.createOrUpdate(context, spec, "dash", "ada")!!
        val replacement = MiniAppStore.createOrUpdate(context, spec, "dash", "roman")!!
        disabled.clear()
        wiped.clear()
        assertTrue(MiniAppActivity.remove(context, first))
        assertEquals(replacement.instance, MiniAppStore.get(context, "timer")?.instance)
        assertTrue(disabled.isEmpty())
        assertEquals(listOf(MiniAppParse.origin("timer", first.instance)), wiped)
        assertTrue(MiniAppStore.leftovers(context).isEmpty())
    }

    @Test
    fun cleanupFailsWhenIndexedDbCantBeEnumerated() {
        assertTrue(MiniAppCleanup.WIPE_SCRIPT.contains("indexedDB.databases?indexedDB.databases()"))
        assertTrue(MiniAppCleanup.WIPE_SCRIPT.contains("Promise.reject()"))
    }

    @Test
    fun anUnreadableRecordKeepsItsDataAndCleanupObligation() {
        val record = MiniAppStore.createOrUpdate(context, spec, "dash", "ada")!!
        assertTrue(MiniAppStore.setLeftover(context, MiniAppStore.Leftover("timer", record.instance), pending = true))
        File(dir, "timer.json").writeText("{not json")
        MiniAppCleanup.retryAll(context)
        assertTrue(disabled.isEmpty())
        assertTrue(wiped.isEmpty())
        assertEquals(listOf(MiniAppStore.Leftover("timer", record.instance)), MiniAppStore.leftovers(context))
    }

    @Test
    fun clearLeftoverIfSavedLeavesItWhenTheRecordIsGoneOrReplaced() {
        val record = MiniAppStore.createOrUpdate(context, spec, "dash", "ada")!!
        val leftover = MiniAppStore.Leftover("timer", record.instance)
        assertTrue(MiniAppStore.setLeftover(context, leftover, pending = true))
        assertTrue(MiniAppStore.clearLeftoverIfSaved(context, leftover))
        assertTrue(MiniAppStore.leftovers(context).isEmpty())
        assertTrue(MiniAppStore.setLeftover(context, leftover, pending = true))
        assertTrue(MiniAppStore.delete(context, "timer", record.instance))
        assertFalse(MiniAppStore.clearLeftoverIfSaved(context, leftover))
        assertEquals(listOf(leftover), MiniAppStore.leftovers(context))
    }

    @Test
    fun aSuccessorSavedWhileTheIconIsDisabledKeepsItsIcon() {
        val old = MiniAppStore.createOrUpdate(context, spec, "dash", "ada")!!
        assertTrue(MiniAppStore.setLeftover(context, MiniAppStore.Leftover("timer", old.instance), pending = true))
        assertTrue(MiniAppStore.delete(context, "timer", old.instance))
        var successor: MiniAppRecord? = null
        val restored = mutableListOf<String>()
        MiniAppCleanup.disableShortcut = { _, id ->
            disabled += id
            successor = MiniAppStore.createOrUpdate(context, spec, "dash", "ada")
            true
        }
        MiniAppCleanup.restoreShortcut = { _, record -> restored += record.instance }
        MiniAppCleanup.retryAll(context)
        assertEquals(listOf(successor!!.instance), restored)
        assertEquals(successor!!.instance, MiniAppStore.get(context, "timer")?.instance)
        assertTrue(MiniAppStore.leftovers(context).isEmpty())
    }

    @Test
    fun markServedReportsWhenTheMarkerCantBeSaved() {
        assertTrue(MiniAppStore.markServed(context))
        assertTrue(MiniAppStore.servedBefore(context))
        dir.deleteRecursively()
        File(dir, "served-in-browser").mkdirs()
        assertFalse(MiniAppStore.markServed(context))
    }

    @Test
    fun aRunningAppStaysOpenWhileItsFileCantBeRead() {
        val activity = runningApp()
        File(dir, "timer.json").writeText("{not json")
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "checkStillCurrent")
        assertFalse(activity.isFinishing)
        File(dir, "timer.json").delete()
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "checkStillCurrent")
        assertTrue(activity.isFinishing)
    }

    @Test
    fun tappingTheIconOfARunningAppDoesntReloadItWhileItsFileCantBeRead() {
        val activity = runningApp()
        File(dir, "timer.json").writeText("{not json")
        val again = ReflectionHelpers.ClassParameter.from(Intent::class.java, MiniAppActivity.intent(context, "timer"))
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onNewIntent", again)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(activity.isDestroyed)
        // Behind App Lock it doesn't stay on screen.
        (activity.application as ConduitApp).appLock.lockIfNeeded(Credentials("https://dash.example", null, requireBiometric = true))
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onNewIntent", again)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(activity.isDestroyed)
    }

    @Test
    fun openingAnAppThatCantBeReadDoesntSayItWasRemoved() {
        dir.mkdirs()
        File(dir, "timer.json").writeText("{not json")
        fun open(id: String) = Robolectric.buildActivity(MiniAppActivity::class.java, MiniAppActivity.intent(context, id)).create().get()
        assertTrue(open("timer").isFinishing)
        assertEquals("Conduit can't read this app right now. Try again.", ShadowToast.getTextOfLatestToast())
        assertTrue(open("other").isFinishing)
        assertEquals("This app was removed", ShadowToast.getTextOfLatestToast())
    }

    private val picked = mutableListOf<List<Uri>?>()

    /** Opens the page's file input as WebView does; the page answers [own] when asked whether it was its own. */
    private fun openInput(activity: MiniAppActivity, capture: Boolean = false, own: String = "true") {
        val view = webView(activity.window.decorView)!!
        val params = object : WebChromeClient.FileChooserParams() {
            override fun getMode() = MODE_OPEN
            override fun getAcceptTypes() = arrayOf("image/*")
            override fun isCaptureEnabled() = capture
            override fun getTitle() = null
            override fun getFilenameHint() = null
            override fun createIntent() = Intent()
        }
        assertTrue(shadowOf(view).webChromeClient.onShowFileChooser(view, { picked += it?.toList() }, params))
        shadowOf(view).lastEvaluatedJavascriptCallback.onReceiveValue(own)
    }

    private fun webView(view: View): WebView? =
        view as? WebView ?: (view as? ViewGroup)?.children?.firstNotNullOfOrNull(::webView)

    private fun runningApp(): MiniAppActivity {
        MiniAppStore.createOrUpdate(context, spec, "dash", "ada")!!
        val controller = Robolectric.buildActivity(MiniAppActivity::class.java, MiniAppActivity.intent(context, "timer"))
        // Conduit without onCreate: an opening app only looks up its dashboard's sign-in.
        val conduit = ConduitApp()
        ReflectionHelpers.setField(conduit, "credentialStore", InMemoryCredentialStore())
        ReflectionHelpers.setField(conduit, "dashboardRegistry", DashboardRegistry(InMemoryRegistryStorage()))
        ReflectionHelpers.callInstanceMethod<Unit>(
            ContextWrapper::class.java, conduit, "attachBaseContext", ReflectionHelpers.ClassParameter.from(Context::class.java, context),
        )
        ReflectionHelpers.setField(Activity::class.java, controller.get(), "mApplication", conduit)
        return controller.create().start().resume().get()
    }

    @Test
    fun thePhotoPickerAlwaysAnswersThePage() {
        val activity = runningApp()
        openInput(activity)
        // A second input while the picker is open is answered at once, and the first keeps waiting.
        openInput(activity)
        assertEquals(listOf<List<Uri>?>(null), picked)
        val request = shadowOf(activity).nextStartedActivityForResult
        shadowOf(activity).receiveResult(request.intent, Activity.RESULT_CANCELED, null)
        assertEquals(listOf<List<Uri>?>(null, null), picked)

        openInput(activity)
        val photo = Uri.parse("content://media/picker/1")
        shadowOf(activity).receiveResult(shadowOf(activity).nextStartedActivityForResult.intent, Activity.RESULT_OK, Intent().setData(photo))
        assertEquals(listOf(photo), picked.last())
    }

    @Test
    fun anIframesFileInputOpensNothing() {
        val activity = runningApp()
        for (answer in listOf("false", "null")) openInput(activity, own = answer)
        assertEquals(listOf<List<Uri>?>(null, null), picked)
        assertNull(shadowOf(activity).nextStartedActivityForResult)
    }

    @Test
    fun theCameraAsksForItsPermissionFirst() {
        val activity = runningApp()
        openInput(activity, capture = true)
        assertEquals("android.content.pm.action.REQUEST_PERMISSIONS", shadowOf(activity).nextStartedActivityForResult.intent.action)
        activity.onRequestPermissionsResult(2, arrayOf(Manifest.permission.CAMERA), intArrayOf(PackageManager.PERMISSION_DENIED))
        assertEquals(listOf<List<Uri>?>(null), picked)

        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.CAMERA)
        openInput(activity, capture = true)
        val camera = shadowOf(activity).nextStartedActivityForResult.intent
        assertEquals(MediaStore.ACTION_IMAGE_CAPTURE, camera.action)
        // The camera app said yes but wrote nothing.
        shadowOf(activity).receiveResult(camera, Activity.RESULT_OK, null)
        assertEquals(listOf<List<Uri>?>(null, null), picked)

        openInput(activity, capture = true)
        ReflectionHelpers.getField<File>(activity, "cameraShot").writeText("photo")
        shadowOf(activity).receiveResult(shadowOf(activity).nextStartedActivityForResult.intent, Activity.RESULT_OK, null)
        assertEquals(1, picked.last()?.size)
    }

    private val replies = mutableListOf<JSONObject>()
    private val saved get() = MiniAppStore.get(context, "timer")!!
    private val question get() = (org.robolectric.shadows.ShadowDialog.getLatestDialog() as AlertDialog?)?.takeIf { it.isShowing }

    private fun MiniAppActivity.page(message: String, app: MiniAppRecord = saved, from: String? = null, top: Boolean = true) =
        receive(app, message, Uri.parse(from ?: MiniAppParse.origin(app.id, app.instance)), top) { replies += it }

    private fun MiniAppActivity.brightness() = window.attributes.screenBrightness

    /** Runs the main looper until [done]. */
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

    private fun allowBrightness() = assertTrue(MiniAppStore.setPermission(context, "timer", saved.instance, MiniAppFeature.BRIGHTNESS, true))

    @Test
    fun aPhoneFeatureIsAskedForOnceAndEndsWhenThePageStopsIt() {
        val activity = runningApp()
        activity.page("""{"id":"1","device":"brightness","options":{"level":0.5}}""")
        waitUntil { question != null }
        assertEquals("Allow “Timer” to do this?", shadowOf(question).title)
        assertEquals("Change the screen brightness", shadowOf(question).message)
        // A tap meant for the page can't allow it, nor one meant for an alert() the page put on top.
        val allow = question!!.getButton(AlertDialog.BUTTON_POSITIVE)
        questionInFront(true)
        assertFalse(allow.isEnabled)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        assertTrue(allow.isEnabled)
        questionInFront(false)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5))
        assertFalse(allow.isEnabled)
        assertEquals(BRIGHTNESS_OVERRIDE_NONE, activity.brightness())
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { replies.size == 1 }
        assertEquals("""{"id":"1","ok":true,"stops":true}""", replies.single().toString())
        assertEquals(0.5f, activity.brightness())

        activity.page("""{"id":"2","device":"brightness"}""")
        waitUntil { replies.size == 2 }
        assertNull(question)
        assertEquals(1f, activity.brightness())
        // The first call was replaced, so its stop has nothing left to end.
        activity.page("""{"stop":"1"}""")
        assertEquals(1f, activity.brightness())
        activity.page("""{"stop":"2"}""")
        assertEquals(BRIGHTNESS_OVERRIDE_NONE, activity.brightness())
    }

    @Test
    fun aPageCantMakeTheScreenLookOff() {
        val activity = runningApp()
        allowBrightness()
        for ((level, shown) in listOf("0" to 0.05f, "-3" to 0.05f, "\"NaN\"" to 0.05f, "7" to 1f, "\"dim\"" to 1f)) {
            replies.clear()
            activity.page("""{"id":"1","device":"brightness","options":{"level":$level}}""")
            waitUntil { replies.size == 1 }
            assertEquals(level, shown, activity.brightness())
        }
    }

    @Test
    fun aRefusalIsRememberedUntilItIsChangedInSettings() {
        val activity = runningApp()
        activity.page("""{"id":"1","device":"brightness"}""")
        answer(AlertDialog.BUTTON_NEGATIVE)
        waitUntil { replies.size == 1 }
        activity.page("""{"id":"2","device":"brightness"}""")
        waitUntil { replies.size == 2 }
        assertNull(question)
        for (reply in replies) {
            assertFalse(reply.getBoolean("ok"))
            assertEquals("This app isn't allowed to do that. You can allow it in Settings > Mini apps.", reply.getString("text"))
        }
        assertEquals(mapOf("brightness" to false), saved.permissions)
        assertEquals(BRIGHTNESS_OVERRIDE_NONE, activity.brightness())
        allowBrightness()
        activity.page("""{"id":"3","device":"brightness"}""")
        waitUntil { replies.size == 3 }
        assertEquals(1f, activity.brightness())
    }

    @Test
    fun takingAPermissionBackEndsWhatItStarted() {
        val activity = runningApp()
        allowBrightness()
        activity.page("""{"id":"1","device":"brightness"}""")
        waitUntil { activity.brightness() == 1f }
        MiniAppStore.setPermission(context, "timer", saved.instance, MiniAppFeature.BRIGHTNESS, false)
        waitUntil { activity.brightness() == BRIGHTNESS_OVERRIDE_NONE }
    }

    @Test
    fun twoQuickTapsAreOneAnswer() {
        val activity = runningApp()
        activity.page("""{"id":"1","device":"brightness"}""")
        waitUntil { question != null }
        val dialog = question!!
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).run { performClick(); performClick() }
        waitUntil { replies.isNotEmpty() }
        assertEquals(1, replies.size)
        assertEquals(mapOf("brightness" to false), saved.permissions)
    }

    @Test
    fun closingTheAppEndsItsQuestionAndWhatItStarted() {
        val activity = runningApp()
        activity.page("""{"id":"1","device":"brightness"}""")
        waitUntil { question != null }
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onDestroy")
        assertNull(question)
        assertEquals(emptyMap<String, Boolean>(), saved.permissions)
        // A message that was already on its way.
        activity.page("""{"id":"2","device":"brightness"}""")
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(question)

        val second = runningApp()
        allowBrightness()
        second.page("""{"id":"3","device":"brightness"}""")
        waitUntil { second.brightness() == 1f }
        ReflectionHelpers.callInstanceMethod<Unit>(second, "onDestroy")
        assertEquals(BRIGHTNESS_OVERRIDE_NONE, second.brightness())
        assertEquals(listOf("3"), replies.map { it.getString("id") })
    }

    @Test
    fun aPageThatLoadsAgainStartsWithNothing() {
        val activity = runningApp()
        val client = shadowOf(webView(activity.window.decorView)!!).webViewClient
        activity.page("""{"id":"1","device":"brightness"}""")
        waitUntil { question != null }
        client.onPageStarted(webView(activity.window.decorView)!!, MiniAppParse.origin("timer", saved.instance) + "/", null)
        assertNull(question)
        assertEquals(emptyMap<String, Boolean>(), saved.permissions)
        allowBrightness()
        activity.page("""{"id":"1","device":"brightness"}""")
        waitUntil { activity.brightness() == 1f }
        client.onPageStarted(webView(activity.window.decorView)!!, MiniAppParse.origin("timer", saved.instance) + "/", null)
        assertEquals(BRIGHTNESS_OVERRIDE_NONE, activity.brightness())
    }

    @Test
    fun iframesAndOtherPagesCantUseThePhone() {
        val activity = runningApp()
        allowBrightness()
        val call = """{"id":"1","device":"brightness"}"""
        activity.page(call, top = false)
        for (from in listOf("https://example.com", "https://timer.mini-app.invalid", "null", "")) activity.page(call, from = from)
        activity.page("""{"id":"1","device":"camera"}""")
        // Asked last and answered first, if any of those had gone through.
        activity.page("""{"id":"mine","device":"brightness"}""")
        waitUntil { replies.isNotEmpty() }
        assertEquals(listOf("mine"), replies.map { it.getString("id") })
    }

    @Test
    fun aRemovedReplacedOrLockedAppCantUseThePhone() {
        val activity = runningApp()
        val old = saved
        allowBrightness()
        val lock = Credentials(baseUrl = "https://dash.example", mode = null, requireBiometric = true)
        (activity.application as ConduitApp).credentialStore.save(lock)
        activity.page("""{"id":"1","device":"brightness"}""")
        waitUntil { replies.size == 1 }
        assertEquals("Open Conduit and unlock it, then try again", replies.last().getString("text"))

        // Asking another profile is a new instance: it has to ask for everything again.
        val successor = MiniAppStore.createOrUpdate(context, spec, "dash", "roman")!!
        assertEquals(emptyMap<String, Boolean>(), successor.permissions)
        assertFalse(MiniAppStore.setPermission(context, "timer", old.instance, MiniAppFeature.BRIGHTNESS, true))
        activity.page("""{"id":"2","device":"brightness"}""", app = old)
        waitUntil { replies.size == 2 }
        assertTrue(MiniAppActivity.remove(context, successor))
        activity.page("""{"id":"3","device":"brightness"}""", app = old)
        waitUntil { replies.size == 3 }
        assertEquals(listOf("This app was removed", "This app was removed"), replies.drop(1).map { it.getString("text") })
        assertEquals(BRIGHTNESS_OVERRIDE_NONE, activity.brightness())
    }

    private val granted = mutableListOf<List<String>>()

    /** The page's getUserMedia, as WebView passes it on. */
    private fun MiniAppActivity.capture(vararg wanted: String, from: String = MiniAppParse.origin("timer", saved.instance) + "/") {
        val view = webView(window.decorView)!!
        shadowOf(view).webChromeClient.onPermissionRequest(object : PermissionRequest() {
            override fun getOrigin() = Uri.parse(from)
            override fun getResources() = arrayOf(*wanted)
            override fun grant(resources: Array<String>) { granted += resources.toList() }
            override fun deny() { granted += emptyList<String>() }
        })
    }

    private fun allow(vararg features: MiniAppFeature) =
        features.forEach { assertTrue(MiniAppStore.setPermission(context, "timer", saved.instance, it, true)) }

    private fun grantAndroid(vararg permissions: String) = shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(*permissions)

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

    private val loads get() = { view: WebView -> shadowOf(view).lastLoadDataWithBaseURL }

    /** Whether the page is loaded again once the app has been left for long enough. */
    private fun MiniAppActivity.reloadsWhenLeft(whileAway: () -> Unit = {}): Boolean {
        val view = webView(window.decorView)!!
        val before = loads(view)
        ReflectionHelpers.callInstanceMethod<Unit>(this, "onStop")
        whileAway()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5))
        return loads(view) !== before
    }

    /** Something on the phone records sound. */
    private fun record() {
        val audio = shadowOf(context.getSystemService(AudioManager::class.java))
        audio.setActiveRecordingConfigurations(listOf(audio.createActiveRecordingConfiguration(0, MediaRecorder.AudioSource.MIC, "")), false)
    }

    private val MiniAppActivity.cameraWatcher: CameraManager.AvailabilityCallback
        get() = ReflectionHelpers.getField(ReflectionHelpers.getField(ReflectionHelpers.getField(this, "device"), "capture"), "watcher")

    @Test
    fun theLiveCameraNeedsTheUsersYesAndAndroids() {
        val activity = runningApp()
        activity.capture(VIDEO)
        waitUntil { question != null }
        assertEquals("Use the camera\n\nThe app can send what it gets to the internet.", shadowOf(question).message)
        answer(AlertDialog.BUTTON_POSITIVE)
        activity.answerAndroid(Manifest.permission.CAMERA)
        waitUntil { granted.size == 1 }
        assertEquals(emptyList<String>(), granted.single())
        assertEquals("Conduit needs camera access for this. You can allow it in Settings.", ShadowToast.getTextOfLatestToast())
        // Android's no isn't the user's no for this app: with Android's yes it works, without a second question.
        assertEquals(mapOf("camera" to true), saved.permissions)
        activity.capture(VIDEO)
        activity.answerAndroid(Manifest.permission.CAMERA, grant = Manifest.permission.CAMERA)
        waitUntil { granted.size == 2 }
        activity.capture(VIDEO)
        waitUntil { granted.size == 3 }
        assertEquals(listOf(listOf(VIDEO), listOf(VIDEO)), granted.drop(1))
        assertNull(question)
    }

    @Test
    fun cameraAndMicrophoneAreSeparateQuestions() {
        val activity = runningApp()
        grantAndroid(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        activity.capture(VIDEO, AUDIO)
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { question != null && shadowOf(question).message.startsWith("Use the microphone") }
        answer(AlertDialog.BUTTON_NEGATIVE)
        waitUntil { granted.size == 1 }
        // One no refuses the call, and the camera alone still works.
        activity.capture(VIDEO)
        waitUntil { granted.size == 2 }
        assertEquals(listOf(emptyList(), listOf(VIDEO)), granted)
        assertEquals(mapOf("camera" to true, "microphone" to false), saved.permissions)
        assertEquals("This app isn't allowed to do that. You can allow it in Settings > Mini apps.", ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun otherPagesAndIframesGetNoCamera() {
        val activity = runningApp()
        allow(MiniAppFeature.CAMERA)
        grantAndroid(Manifest.permission.CAMERA)
        for (from in listOf("https://example.com/", "https://timer.mini-app.invalid/", "null", "")) activity.capture(VIDEO, from = from)
        activity.capture(PermissionRequest.RESOURCE_MIDI_SYSEX)
        activity.capture(VIDEO, PermissionRequest.RESOURCE_MIDI_SYSEX)
        assertEquals(List(6) { emptyList<String>() }, granted)
        assertNull(question)
        // Nor through the bridge, which has no function for it.
        activity.page("""{"id":"1","device":"camera"}""")
        activity.capture(VIDEO)
        waitUntil { granted.size == 7 }
        assertEquals(listOf(VIDEO), granted.last())
        assertTrue(replies.isEmpty())
    }

    @Test
    fun protectedMediaIsAskedForByItselfAndARefusalLeavesThePageWorking() {
        val activity = runningApp()
        val drm = PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID
        // Another origin gets nothing, and this app's own page is asked.
        activity.capture(drm, from = "https://example.com/")
        assertEquals(listOf(emptyList<String>()), granted)
        activity.capture(drm)
        waitUntil { question != null }
        assertEquals("Play protected media (DRM)", shadowOf(question).message)
        answer(AlertDialog.BUTTON_NEGATIVE)
        waitUntil { granted.size == 2 }
        assertEquals(emptyList<String>(), granted.last())
        assertEquals(mapOf("protectedMedia" to false), saved.permissions)
        assertFalse(activity.isFinishing)
        // A no is remembered: no second question.
        activity.capture(drm)
        waitUntil { granted.size == 3 }
        assertEquals(emptyList<String>(), granted.last())
        assertNull(question)
        // Allowed in Settings, the page's own request goes through, and a yes is kept too.
        allow(MiniAppFeature.PROTECTED_MEDIA)
        activity.capture(drm)
        waitUntil { granted.size == 4 }
        assertEquals(listOf(drm), granted.last())
        // Taken back: the next request is refused without a question.
        MiniAppStore.setPermission(context, "timer", saved.instance, MiniAppFeature.PROTECTED_MEDIA, false)
        activity.capture(drm)
        waitUntil { granted.size == 5 }
        assertEquals(emptyList<String>(), granted.last())
    }

    @Test
    fun aProtectedMediaYesIsKeptForThatAppAndNoOther() {
        val activity = runningApp()
        val drm = PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID
        activity.capture(drm)
        waitUntil { question != null }
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { granted.size == 1 }
        assertEquals(listOf(drm), granted.single())
        assertEquals(mapOf("protectedMedia" to true), saved.permissions)
        // The app's own page gets it again without asking; another origin still gets nothing.
        activity.capture(drm)
        waitUntil { granted.size == 2 }
        assertEquals(listOf(drm), granted.last())
        assertNull(question)
        activity.capture(drm, from = "https://timer.mini-app.invalid/")
        waitUntil { granted.size == 3 }
        assertEquals(emptyList<String>(), granted.last())
        // Removing the app ends it.
        val old = saved
        assertTrue(MiniAppActivity.remove(context, old))
        activity.capture(drm, from = MiniAppParse.origin("timer", old.instance) + "/")
        waitUntil { granted.size == 4 }
        assertEquals(emptyList<String>(), granted.last())
        assertEquals("This app was removed", ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun aPhoneWithoutADrmModuleSaysItCantPlayProtectedMedia() {
        MiniAppAccess.protectedMedia = { false }
        val activity = runningApp()
        assertTrue(MiniAppFeature.PROTECTED_MEDIA in MiniAppDevice.lacking(activity))
        activity.capture(PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID)
        waitUntil { granted.size == 1 }
        assertEquals(emptyList<String>(), granted.single())
        assertNull(question)
        assertEquals("This phone can't play protected media", ShadowToast.getTextOfLatestToast())
        MiniAppAccess.protectedMedia = { true }
        assertFalse(MiniAppFeature.PROTECTED_MEDIA in MiniAppDevice.lacking(activity))
    }

    @Test
    fun nothingStartsWhileTheAppIsLeftLockedOrRemoved() {
        val activity = runningApp()
        allow(MiniAppFeature.MICROPHONE, MiniAppFeature.BRIGHTNESS)
        grantAndroid(Manifest.permission.RECORD_AUDIO)
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onStop")
        activity.capture(AUDIO)
        activity.page("""{"id":"1","device":"brightness"}""")
        waitUntil { granted.size == 1 && replies.size == 1 }
        assertEquals("Open the app, then try again", replies.single().getString("text"))
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onStart")
        val conduit = activity.application as ConduitApp
        conduit.credentialStore.save(Credentials(baseUrl = "https://dash.example", mode = null, requireBiometric = true))
        activity.capture(AUDIO)
        waitUntil { granted.size == 2 }
        assertEquals("Open Conduit and unlock it, then try again", ShadowToast.getTextOfLatestToast())
        conduit.credentialStore.save(Credentials(baseUrl = "https://dash.example", mode = null))
        activity.capture(AUDIO)
        waitUntil { granted.size == 3 }
        val own = MiniAppParse.origin("timer", saved.instance) + "/"
        assertTrue(MiniAppActivity.remove(context, saved))
        activity.capture(AUDIO, from = own)
        waitUntil { granted.size == 4 }
        assertEquals(listOf(emptyList(), emptyList(), listOf(AUDIO), emptyList()), granted)
    }

    @Test
    fun aCameraLeftOnLoadsThePageAgain() {
        val activity = runningApp()
        allow(MiniAppFeature.CAMERA)
        grantAndroid(Manifest.permission.CAMERA)
        assertFalse(activity.reloadsWhenLeft())
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onStart")
        activity.capture(VIDEO)
        waitUntil { granted.size == 1 }
        val watcher = activity.cameraWatcher
        watcher.onCameraUnavailable("0")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5))
        // The page lets go of it in time. The camera app that opens next isn't the page's, nor is what it records.
        record()
        assertFalse(activity.reloadsWhenLeft { watcher.onCameraAvailable("0"); watcher.onCameraUnavailable("0") })
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onStart")
        watcher.onCameraAvailable("0")
        watcher.onCameraUnavailable("0")
        assertTrue(activity.reloadsWhenLeft())
    }

    @Test
    fun aCameraThatOnlyJustOpensIsNoticedToo() {
        val activity = runningApp()
        allow(MiniAppFeature.CAMERA)
        grantAndroid(Manifest.permission.CAMERA)
        activity.capture(VIDEO)
        waitUntil { granted.size == 1 }
        // It opens after the first look.
        assertTrue(activity.reloadsWhenLeft { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2_500)); activity.cameraWatcher.onCameraUnavailable("0") })
    }

    @Test
    fun comingBackGivesAPageItsWholeTimeAgain() {
        val activity = runningApp()
        allow(MiniAppFeature.CAMERA)
        grantAndroid(Manifest.permission.CAMERA)
        activity.capture(VIDEO)
        waitUntil { granted.size == 1 }
        activity.cameraWatcher.onCameraUnavailable("0")
        val view = webView(activity.window.decorView)!!
        val before = loads(view)
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onStop")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_500))
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onStart")
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onStop")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_500))
        assertTrue(loads(view) === before)
    }

    @Test
    fun theScannersCameraIsntThePages() {
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_CAMERA_ANY, true)
        val activity = runningApp()
        allow(MiniAppFeature.CAMERA, MiniAppFeature.SCAN)
        grantAndroid(Manifest.permission.CAMERA)
        activity.capture(VIDEO)
        waitUntil { granted.size == 1 }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5))
        activity.page("""{"id":"1","device":"scan"}""")
        shadowOf(Looper.getMainLooper()).idle()
        val scanner = shadowOf(activity).nextStartedActivityForResult.intent
        activity.cameraWatcher.onCameraUnavailable("0")
        // The page gets none of its own meanwhile, since nobody could tell the two apart.
        activity.capture(VIDEO)
        waitUntil { granted.size == 2 }
        assertEquals(emptyList<String>(), granted.last())
        assertFalse(activity.reloadsWhenLeft())
        // Taken back while the scanner is open: no code.
        MiniAppStore.setPermission(context, "timer", saved.instance, MiniAppFeature.SCAN, false)
        shadowOf(activity).receiveResult(scanner, Activity.RESULT_OK, Intent().putExtra(MiniAppScanActivity.EXTRA_CODE, "3017620422003"))
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
    }

    @Test
    fun aMicrophoneLeftOnOrTakenBackLoadsThePageAgain() {
        val activity = runningApp()
        allow(MiniAppFeature.MICROPHONE)
        grantAndroid(Manifest.permission.RECORD_AUDIO)
        activity.capture(AUDIO)
        waitUntil { granted.size == 1 }
        assertFalse(activity.reloadsWhenLeft())
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onStart")
        record()
        // Beside Settings on a split screen the app isn't left.
        val view = webView(activity.window.decorView)!!
        val before = loads(view)
        MiniAppStore.setPermission(context, "timer", saved.instance, MiniAppFeature.MICROPHONE, false)
        waitUntil { loads(view) !== before }
        shadowOf(view).webViewClient.onPageStarted(view, MiniAppParse.origin("timer", saved.instance) + "/", null)
        // The page that is there now was given nothing: what still records is somebody else.
        assertFalse(activity.reloadsWhenLeft())
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onStart")
        allow(MiniAppFeature.MICROPHONE)
        activity.capture(AUDIO)
        waitUntil { granted.size == 2 }
        assertTrue(activity.reloadsWhenLeft())
    }

    private val locations get() = shadowOf(context.getSystemService(LocationManager::class.java))

    private fun moveTo(latitude: Double, longitude: Double) {
        locations.simulateLocation(
            Location(LocationManager.FUSED_PROVIDER).apply {
                this.latitude = latitude; this.longitude = longitude; accuracy = 12f; altitude = 30.5; speed = 1.5f; time = 1_700_000_000_000
                elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
            },
        )
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun runningWithLocation(vararg features: MiniAppFeature): MiniAppActivity {
        val activity = runningApp()
        allow(*features)
        grantAndroid(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        locations.setProviderEnabled(LocationManager.FUSED_PROVIDER, true)
        return activity
    }

    @Test
    fun approximateAndPreciseLocationAreSeparateChoices() {
        val activity = runningWithLocation(MiniAppFeature.LOCATION)
        activity.page("""{"id":"1","device":"location"}""")
        waitUntil { replies.size == 1 }
        moveTo(51.507351, -0.127758)
        assertEquals(
            """{"latitude":51.51,"longitude":-0.13,"accuracy":1000,"altitude":null,"altitudeAccuracy":null,"heading":null,"speed":null}""",
            replies.last().getJSONObject("event").getJSONObject("coords").toString(),
        )
        activity.page("""{"stop":"1"}""")
        assertTrue(locations.getLocationUpdateListeners(LocationManager.FUSED_PROVIDER).isEmpty())
        // The approximate one's yes isn't a yes for the precise one.
        replies.clear()
        activity.page("""{"id":"2","device":"preciseLocation"}""")
        waitUntil { question != null }
        assertTrue(shadowOf(question).message.startsWith("See your precise location"))
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { replies.size == 1 }
        moveTo(51.507351, -0.127758)
        val coords = replies.last().getJSONObject("event").getJSONObject("coords")
        assertEquals(51.507351, coords.getDouble("latitude"), 0.0)
        assertEquals(12.0, coords.getDouble("accuracy"), 0.0)
        assertEquals(30.5, coords.getDouble("altitude"), 0.0)
    }

    @Test
    fun aYesForThePreciseLocationCoversTheApproximateOne() {
        val activity = runningWithLocation(MiniAppFeature.PRECISE_LOCATION)
        activity.page("""{"id":"1","device":"location"}""")
        waitUntil { replies.size == 1 }
        assertNull(question)
        moveTo(51.507351, -0.127758)
        assertEquals(51.51, replies.last().getJSONObject("event").getJSONObject("coords").getDouble("latitude"), 0.0)
        // A switch that is off stays off.
        MiniAppStore.setPermission(context, "timer", saved.instance, MiniAppFeature.LOCATION, false)
        waitUntil { replies.last().has("text") }
        assertTrue(locations.getLocationUpdateListeners(LocationManager.FUSED_PROVIDER).isEmpty())
    }

    @Test
    fun androidsApproximateLocationIsEnough() {
        val activity = runningApp()
        allow(MiniAppFeature.PRECISE_LOCATION)
        locations.setProviderEnabled(LocationManager.FUSED_PROVIDER, true)
        activity.page("""{"id":"1","device":"preciseLocation"}""")
        activity.answerAndroid(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        waitUntil { replies.size == 1 }
        assertEquals("Conduit needs location access for this. You can allow it in Settings.", replies.single().getString("text"))
        activity.page("""{"id":"2","device":"preciseLocation"}""")
        activity.answerAndroid(
            Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION,
            grant = Manifest.permission.ACCESS_COARSE_LOCATION,
        )
        waitUntil { replies.size == 2 }
        assertTrue(replies.last().getBoolean("ok"))
    }

    @Test
    fun locationPausesWhileTheAppIsLeftAndEndsWhenTakenBack() {
        val activity = runningWithLocation(MiniAppFeature.PRECISE_LOCATION)
        activity.page("""{"id":"1","device":"preciseLocation"}""")
        waitUntil { replies.size == 1 }
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onStop")
        // A change to the app that isn't about the location ends nothing.
        allow(MiniAppFeature.BRIGHTNESS)
        shadowOf(Looper.getMainLooper()).idle()
        moveTo(1.0, 1.0)
        assertEquals(1, replies.size)
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onStart")
        moveTo(2.0, 2.0)
        assertEquals(2.0, replies.last().getJSONObject("event").getJSONObject("coords").getDouble("latitude"), 0.0)
        MiniAppStore.setPermission(context, "timer", saved.instance, MiniAppFeature.PRECISE_LOCATION, false)
        waitUntil { replies.last().has("text") }
        assertEquals("""{"id":"1","ok":false,"text":"This app isn't allowed to do that. You can allow it in Settings > Mini apps.","code":1}""", replies.last().toString())
        assertTrue(locations.getLocationUpdateListeners(LocationManager.FUSED_PROVIDER).isEmpty())
    }

    @Test
    fun aPageCanWatchTheLocationMoreThanOnceButNotEndlessly() {
        val activity = runningWithLocation(MiniAppFeature.PRECISE_LOCATION)
        for (id in 1..12) activity.page("""{"id":"$id","device":"preciseLocation"}""")
        waitUntil { replies.size == 12 }
        assertEquals((9..12).map { """{"id":"$it","ok":false,"text":"Too many at once. Try again later.","code":2}""" }, replies.drop(8).map { "$it" })
        assertEquals(8, locations.getLocationUpdateListeners(LocationManager.FUSED_PROVIDER).size)
        replies.clear()
        moveTo(1.0, 1.0)
        assertEquals((1..8).map { "$it" }, replies.map { it.getString("id") }.sortedBy { it.toInt() })
    }

    @Test
    fun aPhoneWithItsLocationOffSaysSo() {
        val activity = runningWithLocation(MiniAppFeature.LOCATION)
        listOf(LocationManager.FUSED_PROVIDER, LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            .forEach { locations.setProviderEnabled(it, false) }
        activity.page("""{"id":"1","device":"location"}""")
        waitUntil { replies.size == 2 }
        assertEquals("""{"id":"1","event":{"code":2,"message":"Location is turned off on this phone."}}""", replies.last().toString())
        // Turned on meanwhile, it goes on when the user comes back.
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onStop")
        locations.setProviderEnabled(LocationManager.FUSED_PROVIDER, true)
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onStart")
        moveTo(51.507351, -0.127758)
        assertEquals(51.51, replies.last().getJSONObject("event").getJSONObject("coords").getDouble("latitude"), 0.0)
    }

    @Test
    fun theScannerGivesThePageOnlyTheCode() {
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_CAMERA_ANY, true)
        val activity = runningApp()
        allow(MiniAppFeature.SCAN)
        activity.page("""{"id":"1","device":"scan"}""")
        activity.page("""{"id":"2","device":"scan"}""")
        // The second tap opens no second scanner.
        waitUntil { replies.size == 1 }
        val scanner = shadowOf(activity).nextStartedActivityForResult.intent
        assertEquals(MiniAppScanActivity::class.java.name, scanner.component?.className)
        assertNull(shadowOf(activity).nextStartedActivityForResult)
        shadowOf(activity).receiveResult(scanner, Activity.RESULT_OK, Intent().putExtra(MiniAppScanActivity.EXTRA_CODE, "3017620422003"))
        waitUntil { replies.size == 2 }
        activity.page("""{"id":"3","device":"scan"}""")
        waitUntil { shadowOf(activity).nextStartedActivityForResult != null }
        shadowOf(activity).receiveResult(scanner, Activity.RESULT_CANCELED, null)
        waitUntil { replies.size == 3 }
        assertEquals(
            listOf("""{"id":"2","ok":true,"value":null}""", """{"id":"1","ok":true,"value":"3017620422003"}""", """{"id":"3","ok":true,"value":null}"""),
            replies.map { it.toString() },
        )
    }

    @Test
    fun aPhoneWithoutACameraSaysSo() {
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_CAMERA_ANY, false)
        // This phone also has no DRM module for protected media.
        MiniAppAccess.protectedMedia = { false }
        val activity = runningApp()
        // This phone also has no flash, microphone, speech service or screen lock, so those go too.
        assertTrue("no=['scan','torch','listen','confirm','protectedMedia']" in loads(webView(activity.window.decorView)!!).data)
        activity.page("""{"id":"1","device":"scan"}""")
        waitUntil { replies.size == 1 }
        assertEquals("This phone has no camera", replies.single().getString("text"))
        assertNull(question)
    }

    private companion object {
        const val VIDEO = PermissionRequest.RESOURCE_VIDEO_CAPTURE
        const val AUDIO = PermissionRequest.RESOURCE_AUDIO_CAPTURE
    }
}
