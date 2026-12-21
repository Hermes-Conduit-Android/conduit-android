package app.conduit.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MiniAppTest {
    private val page = """
        <!doctype html>
        <html><head>
        <meta charset="utf-8">
        <meta name="conduit-app-id" content="Pomodoro">
        <meta content="🍅" name="conduit-app-icon">
        <meta name='theme-color' content='#c0392b'>
        <title>Tomato &amp; timer</title>
        </head><body><button onclick="hermes.ask('hi')">Go</button></body></html>
    """.trimIndent()

    @Test
    fun readsTitleIdIconAndColorFromThePage() {
        val spec = MiniAppParse.parse(page)!!
        assertEquals("pomodoro", spec.id)
        assertEquals("Tomato & timer", spec.title)
        assertEquals("🍅", spec.icon)
        assertEquals(0xFFC0392B.toInt(), spec.color)
        assertEquals(page, spec.html)
    }

    @Test
    fun aPageWithoutAnIdGetsOneFromItsContent() {
        val bare = "<p>Hello</p>"
        val first = MiniAppParse.parse(bare)!!
        assertEquals(first.id, MiniAppParse.parse(bare)!!.id)
        assertNotEquals(first.id, MiniAppParse.parse("<p>Hello!</p>")!!.id)
        assertTrue(MiniAppParse.isSafeId(first.id))
        assertEquals("Mini app", first.title)
        assertNull(first.icon)
        assertNull(first.color)
    }

    @Test
    fun anUnsafeIdFallsBackToTheContentId() {
        val spec = MiniAppParse.parse("""<meta name="conduit-app-id" content="../x"><p>x</p>""")!!
        assertTrue(spec.id.startsWith("app-"))
    }

    @Test
    fun rejectsTextThatIsNotAPage() {
        assertNull(MiniAppParse.parse(""))
        assertNull(MiniAppParse.parse("just words"))
        assertNull(MiniAppParse.parse("<p>" + "x".repeat(MiniAppParse.MAX_HTML) + "</p>"))
    }

    @Test
    fun limitsTitleAndIcon() {
        val spec = MiniAppParse.parse(
            "<title>${"t".repeat(100)}</title><meta name=\"conduit-app-icon\" content=\"abcdefgh\">",
        )!!
        assertEquals(MiniAppParse.MAX_TITLE, spec.title.length)
        assertEquals("abcd", spec.icon)
    }

    @Test
    fun scopedIdsAreStableSafeAndPerDashboard() {
        val a = MiniAppParse.scopedId("timer", "dash-a")
        assertEquals(a, MiniAppParse.scopedId("timer", "dash-a"))
        assertNotEquals(a, MiniAppParse.scopedId("timer", "dash-b"))
        assertTrue(MiniAppParse.isSafeId(a))
    }

    @Test
    fun idsAreHostnameLabels() {
        assertTrue(MiniAppParse.isSafeId("pomodoro-2"))
        assertFalse(MiniAppParse.isSafeId("Pomodoro"))
        assertFalse(MiniAppParse.isSafeId("a_b"))
        assertFalse(MiniAppParse.isSafeId("-a"))
        assertFalse(MiniAppParse.isSafeId("a".repeat(MiniAppParse.MAX_ID + 1)))
        assertEquals("https://pomodoro.mini-app.invalid", MiniAppParse.origin("pomodoro"))
    }

    @Test
    fun bridgeGoesFirstInHeadAndKeepsTheDoctypeFirst() {
        val withHead = MiniAppParse.withBridge("<!doctype html><html><head><title>x</title></head></html>", "B")
        assertTrue(withHead.startsWith("<!doctype html><html><head><script>"))
        assertTrue(withHead.contains("window.B"))
        val doctypeOnly = MiniAppParse.withBridge("<!DOCTYPE html><p>x</p>", "B")
        assertTrue(doctypeOnly.startsWith("<!DOCTYPE html><script>"))
        assertTrue(MiniAppParse.withBridge("<p>x</p>", "B").startsWith("<script>"))
        // <header> is not <head>.
        assertTrue(MiniAppParse.withBridge("<header>x</header>", "B").startsWith("<script>"))
    }

    @Test
    fun codecRoundTripsAndReparsesThePage() {
        val spec = MiniAppParse.parse(page)!!
        val record = MiniAppRecord(spec.id, spec, "dash", "ada", 42L, callsDate = "2026-12-21", callsToday = 3)
        assertEquals(record, MiniAppCodec.decode(MiniAppCodec.encode(record)))
        assertNull(MiniAppCodec.decode("""{"id":"x","html":"no tags"}"""))
        assertNull(MiniAppCodec.decode("not json"))
    }

    @Test
    fun dailyCapCountsTodayOnly() {
        val spec = MiniAppParse.parse(page)!!
        var record = MiniAppRecord(spec.id, spec, "dash", "ada", 0L)
        repeat(MiniAppLogic.DAILY_CALL_CAP) {
            assertTrue(MiniAppLogic.canCall(record, "2026-12-21"))
            record = MiniAppLogic.recordCall(record, "2026-12-21")
        }
        assertFalse(MiniAppLogic.canCall(record, "2026-12-21"))
        assertTrue(MiniAppLogic.canCall(record, "2026-12-22"))
    }
}
