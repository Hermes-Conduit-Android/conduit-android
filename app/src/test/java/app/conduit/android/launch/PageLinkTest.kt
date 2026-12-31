package app.conduit.android.launch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The `conduit://page/<id>?dashboard=<id>&profile=<name>` link a Live Page's shortcut opens. */
class PageLinkTest {
    private val dashboard = "5e3e8b6c-2a1f-4a36-9c0a-8a52f1b1d5c2"
    private val link = PageLink.create("habit-1a2b3c", dashboard, "ada")!!

    @Test fun `a link carries the page, its dashboard and its profile`() {
        assertEquals("habit-1a2b3c", link.page)
        assertEquals(dashboard, link.dashboard)
        assertEquals("ada", link.profile)
        assertEquals("conduit://page/habit-1a2b3c?dashboard=$dashboard&profile=ada", link.url)
        val parsed = PageLink.parse(link.url)!!
        assertEquals(link, parsed)
        assertEquals(link.url, parsed.url)
    }

    @Test fun `the same page on another profile or dashboard is another link`() {
        val otherProfile = PageLink.create("habit-1a2b3c", dashboard, "chloe")!!
        val otherDashboard = PageLink.create("habit-1a2b3c", "0d4c5a05-98b8-4a3e-b9d3-0e0a1a6b70f1", "ada")!!
        assertNotEquals(link, otherProfile)
        assertNotEquals(link, otherDashboard)
        assertNotEquals(otherProfile, otherDashboard)
        // Each pinned icon has its own shortcut id too.
        assertEquals(
            listOf(PageShortcuts.id(link), PageShortcuts.id(otherProfile), PageShortcuts.id(otherDashboard)).toSet().size,
            3,
        )
    }

    @Test fun `a profile with spaces and symbols survives the round trip`() {
        val profile = "work stuff & play/100%"
        val made = PageLink.create("habit-1a2b3c", dashboard, profile)!!
        val parsed = PageLink.parse(made.url)!!
        assertEquals(profile, parsed.profile)
        assertEquals(made, parsed)
    }

    @Test fun `a dashboard id is written in lowercase`() {
        val parsed = PageLink.parse("conduit://page/habit-1a2b3c?dashboard=${dashboard.uppercase()}&profile=ada")!!
        assertEquals(dashboard, parsed.dashboard)
        assertEquals(link, parsed)
    }

    @Test fun `anything but exactly a page link is refused`() {
        val base = "conduit://page/habit-1a2b3c?dashboard=$dashboard&profile=ada"
        val bad = listOf(
            null,
            "",
            "https://page/habit-1a2b3c?dashboard=$dashboard&profile=ada",
            "conduit://widget/v1/open",
            "conduit://session/habit-1a2b3c?profile=ada",
            "conduit://mini-app/habit-1a2b3c",
            "conduit://page/",
            "conduit://page/Habit-1a2b3c?dashboard=$dashboard&profile=ada",
            "conduit://page/ab?dashboard=$dashboard&profile=ada",
            "conduit://page/habit-1a2b3c/?dashboard=$dashboard&profile=ada",
            "conduit://page/habit-1a2b3c/extra?dashboard=$dashboard&profile=ada",
            "conduit://page/habit%2D1a2b3c?dashboard=$dashboard&profile=ada",
            "$base#top",
            "conduit://user@page/habit-1a2b3c?dashboard=$dashboard&profile=ada",
            "conduit://page:80/habit-1a2b3c?dashboard=$dashboard&profile=ada",
            "conduit://page/habit-1a2b3c?profile=ada",
            "conduit://page/habit-1a2b3c?dashboard=$dashboard",
            "conduit://page/habit-1a2b3c?dashboard=$dashboard&profile=",
            "conduit://page/habit-1a2b3c?dashboard=not-a-uuid&profile=ada",
            "conduit://page/habit-1a2b3c?dashboard=$dashboard&profile=ada&version=1",
            "conduit://page/habit-1a2b3c?dashboard=$dashboard&profile=ada&edit=true",
            "conduit://page/habit-1a2b3c?dashboard=$dashboard&dashboard=$dashboard&profile=ada",
            "conduit://page/habit-1a2b3c?dashboard=$dashboard&profile=ada&profile=chloe",
            "conduit://page/habit-1a2b3c?dashboard=$dashboard&profile",
            "conduit://page/habit-1a2b3c?dashboard=$dashboard&profile=${"a".repeat(513)}",
        )
        for (uri in bad) {
            assertNull(uri, PageLink.parse(uri))
        }
        // The one good link is not caught in the net.
        assertEquals(link, PageLink.parse(base))
    }

    @Test fun `each tap of the same icon is its own request`() {
        PageLinkBus.set(link)
        val first = PageLinkBus.pending.value!!
        PageLinkBus.set(link)
        val second = PageLinkBus.pending.value!!
        assertNotEquals(first, second)
        assertEquals(link, second.link)
        // Finishing the old request leaves the newer tap waiting.
        PageLinkBus.consume(first)
        assertEquals(second, PageLinkBus.pending.value)
        PageLinkBus.consume(second)
        assertNull(PageLinkBus.pending.value)
    }

    @Test fun `creating a link refuses parts that couldn't be opened`() {
        assertNull(PageLink.create("Habit-1", dashboard, "ada"))
        assertNull(PageLink.create("ab", dashboard, "ada"))
        assertNull(PageLink.create("habit-1a2b3c", "dashboard", "ada"))
        assertNull(PageLink.create("habit-1a2b3c", dashboard, ""))
        assertNull(PageLink.create("habit-1a2b3c", dashboard, "a".repeat(513)))
        assertTrue(PageLink.create("habit-1a2b3c", dashboard, "a".repeat(512)) != null)
    }
}
