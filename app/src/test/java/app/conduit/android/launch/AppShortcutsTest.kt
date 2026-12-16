package app.conduit.android.launch

import android.app.Application
import android.content.Context
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import app.conduit.android.data.tr
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AppShortcutsTest {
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
    fun publishesOnlyNewChatAndTalk() {
        AppShortcuts.publish(context)
        val byId = published().associateBy { it.id }
        assertEquals(setOf("new_chat", "talk"), byId.keys)
        assertEquals(tr("New Chat"), byId.getValue("new_chat").shortLabel.toString())
        assertEquals(tr("Talk"), byId.getValue("talk").shortLabel.toString())
        assertLink(byId.getValue("new_chat"), WidgetLaunchAction.NewChat, null)
        assertLink(byId.getValue("talk"), WidgetLaunchAction.Talk, null)
    }
}
