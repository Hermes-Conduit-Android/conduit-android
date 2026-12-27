package app.conduit.android.ui.theme

import app.conduit.android.ui.theme.V2Tab.ARTIFACTS
import app.conduit.android.ui.theme.V2Tab.BOTS
import app.conduit.android.ui.theme.V2Tab.CHATS
import app.conduit.android.ui.theme.V2Tab.INBOX
import app.conduit.android.ui.theme.V2Tab.PAGES
import app.conduit.android.ui.theme.V2Tab.PLACES
import app.conduit.android.ui.theme.V2Tab.PULSE
import app.conduit.android.ui.theme.V2Tab.SETTINGS
import app.conduit.android.ui.theme.V2Tab.TASKS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Settings > Appearance > Tabs: the saved order's rules (iOS `V2TabLayout`). */
class TabLayoutTest {
    @Test fun placesFitsOnlyWhenThereIsRoom() {
        val four = V2TabLayout.parse("chats,bots,tasks,settings")
        assertEquals(listOf("chats", "bots", "tasks", "places", "settings"), four.shown.map { it.token })
        assertEquals(CHATS, four.first())
        val five = V2TabLayout.parse("settings,inbox,tasks,bots,chats")
        assertEquals(listOf(SETTINGS, INBOX, TASKS, BOTS, CHATS), five.shown)
        assertEquals(SETTINGS, five.first())
        assertTrue(five.hidden.any { it.token == "places" })
        // Without an Inbox, Settings opened first, and it still does.
        assertEquals(SETTINGS, V2TabLayout.parse("inbox,settings,chats,-bots,-tasks,-pulse,-artifacts").first(setOf(INBOX)))
    }

    private val inboxThird = (1..4).fold(V2TabLayout.standard.withShown(PLACES, false).withShown(INBOX, true)) { layout, _ ->
        layout.moved(INBOX, -1)
    }

    @Test fun `an untouched bar opens on Bots with Places before Settings`() {
        val layout = V2TabLayout.parse(null)
        assertEquals(listOf(BOTS, CHATS, TASKS, PLACES, SETTINGS), layout.shown)
        assertEquals(V2Tab.allTabs, layout.order)
        assertEquals(BOTS, layout.first())
        assertTrue(layout.isStandard)
        assertTrue(PAGES in layout.hidden)
        val hidden = layout.withShown(PLACES, false)
        assertEquals(hidden, V2TabLayout.parse(hidden.stored))
        assertEquals(SETTINGS, V2TabLayout.parse("-bots,-tasks,settings,chats").first())
    }

    @Test fun `Inbox third is stored and read back`() {
        assertEquals(listOf(BOTS, CHATS, INBOX, TASKS, SETTINGS), inboxThird.shown)
        assertEquals("bots,chats,inbox,tasks,-places,-pulse,-artifacts,-pages,settings", inboxThird.stored)
        assertEquals(inboxThird, V2TabLayout.parse(inboxThird.stored))
        assertFalse(inboxThird.isStandard)
    }

    @Test fun `a damaged saved value is forgiven`() {
        assertEquals(V2TabLayout.standard, V2TabLayout.parse(""))
        assertEquals(V2TabLayout.standard, V2TabLayout.parse(",,-,nonsense,-unknown"))
        val odd = V2TabLayout.parse(" tasks ,tasks,-chats,-settings,studio,-bots")
        assertEquals(listOf(TASKS, CHATS, PLACES, SETTINGS), odd.shown)
        assertEquals(TASKS, odd.first())
        assertEquals(V2Tab.entries.size, odd.order.size)
    }

    @Test fun `no more than five are shown, and Chats and Settings stay`() {
        val all = V2TabLayout.parse("bots,chats,tasks,pulse,artifacts,inbox,settings")
        assertEquals(listOf(BOTS, CHATS, TASKS, PULSE, SETTINGS), all.shown)

        assertFalse(all.canSwitch(INBOX))
        assertEquals(all, all.withShown(INBOX, true))
        assertFalse(all.canSwitch(CHATS))
        assertEquals(all, all.withShown(SETTINGS, false))
        assertTrue(all.canSwitch(BOTS))
        assertTrue(all.withShown(BOTS, false).canSwitch(INBOX))
    }

    @Test fun `a tab this dashboard lacks is passed over and can't be turned on`() {
        val layout = V2TabLayout.parse("inbox,chats,settings,-bots,-tasks,-pulse,-artifacts")
        assertEquals(INBOX, layout.first())
        assertEquals(CHATS, layout.first(without = setOf(INBOX)))
        assertEquals(listOf(CHATS, PLACES, SETTINGS), layout.bar(SETTINGS, without = setOf(INBOX)))

        assertFalse(V2TabLayout.standard.canSwitch(INBOX, without = setOf(INBOX)))
        // Already on, it can still come off.
        assertTrue(layout.canSwitch(INBOX, without = setOf(INBOX)))
    }

    @Test fun `a hidden tab that is showing stands in the bar in its place`() {
        val layout = V2TabLayout.standard.withShown(PLACES, false).withShown(BOTS, false)
        assertEquals(listOf(CHATS, TASKS, SETTINGS), layout.bar(CHATS))
        assertEquals(listOf(BOTS, CHATS, TASKS, SETTINGS), layout.bar(BOTS))
        assertEquals(listOf(CHATS, TASKS, ARTIFACTS, SETTINGS), layout.bar(ARTIFACTS))
    }

    @Test fun `moving past either end changes nothing`() {
        assertEquals(V2TabLayout.standard, V2TabLayout.standard.moved(BOTS, -1))
        assertEquals(V2TabLayout.standard, V2TabLayout.standard.moved(SETTINGS, 1))
    }
}
