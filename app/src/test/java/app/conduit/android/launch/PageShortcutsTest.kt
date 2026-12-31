package app.conduit.android.launch

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutManager
import app.conduit.android.MainActivity
import app.conduit.android.data.MiniAppParse
import app.conduit.android.data.MiniAppStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A Live Page's home-screen icon: its name, its link, and how it is pinned and renamed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PageShortcutsTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val dashboard = "5e3e8b6c-2a1f-4a36-9c0a-8a52f1b1d5c2"
    private val link = PageLink.create("habit-1a2b3c", dashboard, "ada")!!
    private val manager get() = context.getSystemService(ShortcutManager::class.java)

    @Before fun reset() {
        shadowOf(manager).setIsRequestPinShortcutSupported(true)
    }

    /** The framework list, as the launcher sees it; updates keep the entry here with or without its flags. */
    private fun pinned() = manager.pinnedShortcuts

    @Test fun `a pinned icon is named after the page and opens its link in Conduit`() {
        assertTrue(PageShortcuts.pin(context, link, "Habit tracker"))
        val shortcut = pinned().single()
        assertEquals("live-page:$dashboard:ada:habit-1a2b3c", shortcut.id)
        assertEquals("Habit tracker", shortcut.shortLabel.toString())
        assertEquals("Habit tracker", shortcut.longLabel.toString())
        val intent = shortcut.intent
        assertEquals(Intent.ACTION_VIEW, intent?.action)
        assertEquals(MainActivity::class.java.name, intent?.component?.className)
        assertEquals(link.url, intent?.dataString)
        assertEquals(link, PageLink.parse(intent?.dataString))
        // The shortcut carries the drawn icon before the launcher stores it.
        assertNotNull(PageShortcuts.shortcut(context, link, "Habit tracker").icon)
    }

    @Test fun `the same page on two profiles pins two icons`() {
        assertTrue(PageShortcuts.pin(context, link, "Habit tracker"))
        assertTrue(PageShortcuts.pin(context, PageLink.create("habit-1a2b3c", dashboard, "chloe")!!, "Habit tracker"))
        assertEquals(
            listOf("live-page:$dashboard:ada:habit-1a2b3c", "live-page:$dashboard:chloe:habit-1a2b3c").toSet(),
            pinned().map { it.id }.toSet(),
        )
    }

    @Test fun `a renamed page redraws the icon already on the home screen`() {
        assertTrue(PageShortcuts.pin(context, link, "Habit tracker"))
        PageShortcuts.refresh(context, link, "Habits")
        val shortcut = pinned().single()
        assertEquals("Habits", shortcut.shortLabel.toString())
        assertEquals("Habits", shortcut.longLabel.toString())
        assertEquals("live-page:$dashboard:ada:habit-1a2b3c", shortcut.id)
    }

    @Test fun `refreshing a page that was never pinned adds no icon`() {
        PageShortcuts.refresh(context, link, "Habit tracker")
        assertTrue(pinned().isEmpty())
    }

    @Test fun `a launcher that can't add icons says so and pins nothing`() {
        shadowOf(manager).setIsRequestPinShortcutSupported(false)
        assertFalse(PageShortcuts.pin(context, link, "Habit tracker"))
        assertTrue(pinned().isEmpty())
    }

    @Test fun `a long page title is shortened on the icon and kept for the long press`() {
        val title = "A very long title ".repeat(20).trim()
        assertTrue(PageShortcuts.pin(context, link, title))
        val shortcut = pinned().single()
        assertEquals(title.take(LauncherShortcuts.SHORT_LABEL_MAX), shortcut.shortLabel.toString())
        assertEquals(title.take(LauncherShortcuts.LONG_LABEL_MAX), shortcut.longLabel.toString())
    }

    @Test fun `a page with no title is named by its id`() {
        assertTrue(PageShortcuts.pin(context, link, "   "))
        assertEquals("habit-1a2b3c", pinned().single().shortLabel.toString())
    }

    @Test fun `the icon is drawn on the accent colour at the standard size`() {
        val icon = LauncherShortcuts.icon(0xFF123456.toInt(), "H")
        assertEquals(LauncherShortcuts.ICON_PX, icon.width)
        assertEquals(LauncherShortcuts.ICON_PX, icon.height)
        assertEquals(0xFF123456.toInt(), icon.getPixel(0, 0))
    }

    @Test fun `a mini app's shortcut still works through the shared helpers`() {
        val spec = MiniAppParse.parse("""<meta name="conduit-app-id" content="timer"><title>Timer</title><p>hi</p>""")!!
        val record = MiniAppStore.createOrUpdate(context, spec, "dash", "ada")!!
        val shortcut = MiniAppActivity.shortcut(context, record)
        assertEquals("mini-app:timer", shortcut.id)
        assertEquals("Timer", shortcut.shortLabel.toString())
        assertEquals(MiniAppActivity::class.java.name, shortcut.intent.component?.className)
        assertTrue(MiniAppActivity.pin(context, record))
        assertEquals("mini-app:timer", pinned().single().id)
    }
}
