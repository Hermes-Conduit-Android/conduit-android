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
        val record = MiniAppStore.createOrUpdate(context, spec, "dash", "ada")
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
        val record = MiniAppStore.createOrUpdate(context, spec, "dash", "ada")
        assertEquals(ShortcutManagerCompat.isRequestPinShortcutSupported(context), MiniAppActivity.pin(context, record))
    }

    @Test
    fun saveUpdatesTheSameDashboardsAppButNeverAnotherOnes() {
        val first = MiniAppStore.createOrUpdate(context, spec, "dash", "ada")
        val edited = MiniAppParse.parse("""<meta name="conduit-app-id" content="timer"><title>Timer 2</title><p>v2</p>""")!!
        val updated = MiniAppStore.createOrUpdate(context, edited, "DASH", "ada")
        assertEquals(first.id, updated.id)
        assertEquals("Timer 2", MiniAppStore.get(context, "timer")?.spec?.title)
        val other = MiniAppStore.createOrUpdate(context, edited, "other", "ada")
        assertNotEquals("timer", other.id)
        assertEquals("dash", MiniAppStore.get(context, "timer")?.dashboardId)
        // The same page on the other dashboard keeps finding its own copy.
        assertEquals(other.id, MiniAppStore.idFor(context, edited, "other"))
        assertEquals(other.id, MiniAppStore.createOrUpdate(context, edited, "other", "ada").id)
        assertEquals("timer", MiniAppStore.idFor(context, edited, "dash"))
    }

    @Test
    fun reserveCallStopsAtTheDailyCap() {
        MiniAppStore.createOrUpdate(context, spec, "dash", "ada")
        repeat(30) { assertTrue(MiniAppStore.reserveCall(context, "timer", today = "2026-12-21")) }
        assertFalse(MiniAppStore.reserveCall(context, "timer", today = "2026-12-21"))
        assertTrue(MiniAppStore.reserveCall(context, "timer", today = "2026-12-22"))
        assertFalse(MiniAppStore.reserveCall(context, "missing", today = "2026-12-22"))
    }

    @Test
    fun listShowsEverySavedAppNewestFirst() {
        MiniAppStore.createOrUpdate(context, spec, "dash", "ada", now = 1L)
        val other = MiniAppParse.parse("""<meta name="conduit-app-id" content="water"><title>Water</title><p>w</p>""")!!
        MiniAppStore.createOrUpdate(context, other, "dash", "ada", now = 2L)
        assertEquals(listOf("water", "timer"), MiniAppStore.list(context).map { it.id })
        MiniAppActivity.remove(context, "water")
        assertEquals(listOf("timer"), MiniAppStore.list(context).map { it.id })
    }

    @Test
    fun removeDeletesTheApp() {
        MiniAppStore.createOrUpdate(context, spec, "dash", "ada")
        MiniAppActivity.remove(context, "timer")
        assertNull(MiniAppStore.get(context, "timer"))
    }

    @Test
    fun aRemovedAppClosesAtOnce() {
        val intent = MiniAppActivity.intent(context, "gone")
        val activity = Robolectric.buildActivity(MiniAppActivity::class.java, intent).create().get()
        assertTrue(activity.isFinishing)
    }
}
