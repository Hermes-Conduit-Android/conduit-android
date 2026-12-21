package app.conduit.android.launch

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.pm.ShortcutManagerCompat
import app.conduit.android.data.MiniAppParse
import app.conduit.android.data.MiniAppStore
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MiniAppActivityTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val spec = MiniAppParse.parse("""<meta name="conduit-app-id" content="timer"><title>Timer</title><p>hi</p>""")!!

    @Before
    fun reset() {
        File(context.filesDir, "mini-apps").deleteRecursively()
    }

    @Test
    fun linksRoundTripAndRejectAnythingElse() {
        assertEquals("timer", MiniAppActivity.parseLink(MiniAppActivity.link("timer")))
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
        assertEquals("conduit://mini-app/timer", intent.dataString)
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
        repeat(30) { assertTrue(MiniAppStore.reserveCall(context, "timer", inst, today = "2026-12-21")) }
        assertFalse(MiniAppStore.reserveCall(context, "timer", inst, today = "2026-12-21"))
        assertTrue(MiniAppStore.reserveCall(context, "timer", inst, today = "2026-12-22"))
        assertFalse(MiniAppStore.reserveCall(context, "missing", inst, today = "2026-12-22"))
    }

    @Test
    fun aRemovedOrReplacedInstanceCantSpendCalls() {
        val old = MiniAppStore.createOrUpdate(context, spec, "dash", "ada")!!
        assertTrue(MiniAppActivity.remove(context, old))
        val successor = MiniAppStore.createOrUpdate(context, spec, "dash", "ada")!!
        assertFalse(MiniAppStore.reserveCall(context, "timer", old.instance, today = "2026-12-21"))
        assertTrue(MiniAppStore.reserveCall(context, "timer", successor.instance, today = "2026-12-21"))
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
}
