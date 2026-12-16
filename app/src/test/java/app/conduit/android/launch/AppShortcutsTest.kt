package app.conduit.android.launch

import android.app.Application
import android.content.Context
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AppShortcutsTest {
    private val dash = "3f2b8c1e-4d5a-4b6c-8d7e-9f0a1b2c3d4e"
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    @After
    fun clearShortcuts() {
        runCatching { ShortcutManagerCompat.removeAllDynamicShortcuts(context) }
    }

    private fun published(): List<ShortcutInfoCompat> = ShortcutManagerCompat.getDynamicShortcuts(context)

    private fun assertLink(shortcut: ShortcutInfoCompat, action: WidgetLaunchAction, workspace: WidgetWorkspaceId?) {
        val link = shortcut.intent.dataString?.let(WidgetLaunchLink::parse)
        assertNotNull(link)
        assertEquals(action, link!!.action)
        assertEquals(workspace, link.workspace)
        assertNull(shortcut.intent.extras)
    }

    @Test
    fun baseShortcutsArePreserved() {
        AppShortcuts.publish(context)
        val byId = published().associateBy { it.id }
        assertEquals(setOf("new_chat", "talk"), byId.keys)
        assertEquals(tr("New Chat"), byId.getValue("new_chat").shortLabel.toString())
        assertEquals(tr("Talk"), byId.getValue("talk").shortLabel.toString())
        assertLink(byId.getValue("new_chat"), WidgetLaunchAction.NewChat, null)
        assertLink(byId.getValue("talk"), WidgetLaunchAction.Talk, null)
    }

    @Test
    fun perProfileVoiceShortcutsCarryWorkspaceLinksAndLabels() {
        AppShortcuts.publish(
            context,
            profiles = listOf("default", "work", "my bot"),
            dashboardId = dash,
            displayLabel = { if (it == "default") "Hermes" else it },
        )
        val byId = published().associateBy { it.id }
        assertEquals(5, byId.size)
        assertTrue("new_chat" in byId && "talk" in byId)

        val main = byId.getValue("talk_default")
        assertEquals(trf("Talk with %s", "Hermes"), main.shortLabel.toString())
        assertLink(main, WidgetLaunchAction.Talk, WidgetWorkspaceId(dash, "default"))

        val work = byId.getValue("talk_work")
        assertEquals(trf("Talk with %s", "work"), work.shortLabel.toString())
        assertLink(work, WidgetLaunchAction.Talk, WidgetWorkspaceId(dash, "work"))

        val bot = byId.values.single { it.id.startsWith("talk_my_bot") }
        assertFalse(' ' in bot.id)
        assertEquals(trf("Talk with %s", "my bot"), bot.shortLabel.toString())
        assertLink(bot, WidgetLaunchAction.Talk, WidgetWorkspaceId(dash, "my bot"))
    }

    @Test
    fun staleProfileShortcutsAreReplacedOnDashboardChangeAndSignOut() {
        AppShortcuts.publish(context, listOf("default", "atlas"), dash)
        assertTrue(published().any { it.id == "talk_atlas" })

        val otherDash = "4f2b8c1e-4d5a-4b6c-8d7e-9f0a1b2c3d4e"
        AppShortcuts.publish(context, listOf("default", "muse"), otherDash)
        val changed = published()
        assertFalse(changed.any { it.id == "talk_atlas" })
        assertLink(changed.single { it.id == "talk_muse" }, WidgetLaunchAction.Talk, WidgetWorkspaceId(otherDash, "muse"))

        AppShortcuts.publish(context)
        assertEquals(setOf("new_chat", "talk"), published().map { it.id }.toSet())
    }

    @Test
    fun shortcutCountIsBoundedSafely() {
        val many = (1..30).map { "profile$it" }
        AppShortcuts.publish(context, many, dash, maxCount = 4)
        val ids = published().map { it.id }
        assertEquals(4, ids.size)
        assertTrue(ids.containsAll(listOf("new_chat", "talk")))
        assertEquals(2, ids.count { it.startsWith("talk_profile") })

        val max = ShortcutManagerCompat.getMaxShortcutCountPerActivity(context)
        AppShortcuts.publish(context, many, dash)
        val bounded = published().size
        val cap = (max.takeIf { it > 0 } ?: 10).coerceAtLeast(2)
        assertTrue("expected <= $cap shortcuts, got $bounded", bounded <= cap.coerceAtMost(10))
        assertTrue(bounded <= 2 + 8)
    }

    @Test
    fun shortcutIdsAreStableAndSanitized() {
        val id = AppShortcuts.profileShortcutId("my bot")
        assertEquals(id, AppShortcuts.profileShortcutId("my bot"))
        assertTrue(id.startsWith("talk_my_bot_"))
        assertFalse(' ' in id)
        assertEquals("talk_default", AppShortcuts.profileShortcutId("default"))
        assertTrue(AppShortcuts.profileShortcutId("  ").startsWith("talk_profile_"))
    }

    @Test
    fun nonUuidDashboardIdPublishesOnlyBaseShortcuts() {
        AppShortcuts.publish(context, listOf("default", "work"), dashboardId = "not-a-uuid")
        assertEquals(setOf("new_chat", "talk"), published().map { it.id }.toSet())
        assertNull(WidgetLaunchLink.create(WidgetLaunchAction.Talk, WidgetWorkspaceId("not-a-uuid", "work")))
    }
}
