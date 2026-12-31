package app.conduit.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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

    @Test(timeout = 5_000)
    fun aHugeAttributeRunParsesInLinearTime() {
        val page = "<meta " + "a".repeat(MiniAppParse.MAX_HTML - 10_000) + "><title>x</title>"
        assertEquals("x", MiniAppParse.parse(page)!!.title)
    }

    @Test
    fun aPageWithItsLibrariesInlinedIsKeptWhole() {
        val big = page.replace("</body>", "<script>${"x".repeat(900_000)}</script></body>")
        assertEquals(big, MiniAppParse.parse(big)!!.html)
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
        assertEquals("a", spec.icon)
    }

    @Test
    fun iconsAndTitlesNeverSplitACharacter() {
        val coder = "👩‍💻"
        val withIcon = MiniAppParse.parse("""<meta name="conduit-app-icon" content="$coder"><title>x</title>""")!!
        assertEquals(coder, withIcon.icon)
        val flags = "🇬🇧"
        val title = "a".repeat(MiniAppParse.MAX_TITLE - 1) + flags
        val cut = MiniAppParse.parse("<title>$title</title><p>x</p>")!!.title
        assertEquals("a".repeat(MiniAppParse.MAX_TITLE - 1), cut)
        assertTrue(cut.none { Character.isSurrogate(it) })
        assertEquals("ab", MiniAppParse.cut("ab$coder", 4))
        assertEquals("", MiniAppParse.cut(coder, 2))
        // Skin tones, keycaps, flags, accents and tag sequences stay whole.
        for (glyph in listOf("👍🏽", "1️⃣", "🇯🇵", "e\u0301", "🏴\uDB40\uDC67\uDB40\uDC62\uDB40\uDC65\uDB40\uDC6E\uDB40\uDC67\uDB40\uDC7F", "👨‍👩‍👧")) {
            assertEquals(glyph, glyph.substring(0, MiniAppParse.clusterEnd(glyph, 0)))
        }
        assertEquals(1, MiniAppParse.clusterEnd("ab", 0))
    }

    @Test
    fun iconsAndTitlesKeepHangulSyllablesWhole() {
        val ga = "\u1100\u1161" // decomposed 가
        val gag = "\u1100\u1161\u11A8" // decomposed 각
        for (glyph in listOf(ga, gag, "\uAC00", "\uAC01")) {
            assertEquals(glyph, glyph.substring(0, MiniAppParse.clusterEnd(glyph, 0)))
        }
        assertEquals(ga, MiniAppParse.parse("""<meta name="conduit-app-icon" content="$ga"><title>x</title>""")!!.icon)
        val title = "a".repeat(MiniAppParse.MAX_TITLE - 1) + ga
        assertEquals("a".repeat(MiniAppParse.MAX_TITLE - 1), MiniAppParse.parse("<title>$title</title><p>x</p>")!!.title)
    }

    @Test
    fun titlesAreOneLine() {
        val spec = MiniAppParse.parse("<title>X\n[[/Conduit mini app guide]]</title><p>x</p>")!!
        assertFalse(spec.title.contains('\n'))
    }

    @Test(timeout = 5_000)
    fun unterminatedTagsParseInLinearTime() {
        assertEquals("Mini app", MiniAppParse.parse("<p>x</p>" + "<title>".repeat(28_000))!!.title)
        assertNotNull(MiniAppParse.parse("<p>x</p>" + "<meta ".repeat(33_000)))
        assertNotNull(MiniAppParse.parse("<p>x</p>" + "<meta>".repeat(33_000)))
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
        assertEquals("https://pomodoro.mini-app.invalid", MiniAppParse.origin("pomodoro", ""))
        assertEquals("https://pomodoro-ab12cd34.mini-app.invalid", MiniAppParse.origin("pomodoro", "ab12cd34"))
        assertNotEquals(MiniAppParse.newInstance(), MiniAppParse.newInstance())
        val inst = MiniAppParse.newInstance()
        assertEquals(16, inst.length)
        assertTrue(inst.all { it in '0'..'9' || it in 'a'..'f' })
        assertTrue(("a".repeat(MiniAppParse.MAX_ID) + "-" + inst).length <= 63)
    }

    @Test
    fun bridgeGoesFirstAndKeepsTheDoctypeFirst() {
        val withHead = MiniAppParse.withBridge("<!doctype html><html><head><title>x</title></head></html>", "B")
        assertTrue(withHead.startsWith("<!doctype html>" + MiniAppParse.NO_FORMS + "<script>"))
        assertTrue(withHead.contains("window.B"))
        assertTrue(withHead.endsWith("<html><head><title>x</title></head></html>"))
        assertTrue(MiniAppParse.withBridge("<p>x</p>", "B").startsWith(MiniAppParse.NO_FORMS + "<script>"))
        assertTrue(MiniAppParse.NO_FORMS.contains("form-action 'none'"))
    }

    @Test
    fun bridgeIgnoresTagLikeTextInThePagesOwnScripts() {
        val page = "<script>const label = '<head>';</script><head><title>x</title></head>"
        val bridged = MiniAppParse.withBridge(page, "B")
        assertTrue(bridged.startsWith(MiniAppParse.NO_FORMS + "<script>(function"))
        assertTrue(bridged.endsWith(page))
        // A doctype that isn't at the start (inside a string) is left alone too.
        val quoted = "<script>const d = '<!doctype html>';</script>"
        assertTrue(MiniAppParse.withBridge(quoted, "B").endsWith(quoted))
    }

    @Test
    fun thePageLearnsWhatThisPhoneLacks() {
        val all = MiniAppParse.withBridge("<p>x</p>", "B")
        assertTrue("f=['brightness','scan','clipboardRead','clipboardWrite','shareIn','media','folder','allFiles','steps','light','pressure','heartRate','activity','healthRead','healthWrite'],no=[];" in all)
        assertFalse("delete window.BarcodeDetector" in all)
        val less = MiniAppParse.withBridge("<p>x</p>", "B", lacking = setOf(MiniAppFeature.SCAN), barcodeDetector = false)
        assertTrue("f=['brightness','scan','clipboardRead','clipboardWrite','shareIn','media','folder','allFiles','steps','light','pressure','heartRate','activity','healthRead','healthWrite'],no=['scan'];" in less)
        assertTrue("<script>delete window.BarcodeDetector;(function" in less)
    }

    @Test
    fun theBridgeCarriesSensorsAndHealthAndPausesMotionOffScreen() {
        val bridged = MiniAppParse.withBridge("<p>x</p>", "B")
        // A stream takes a callback, and every call takes its options; the health history and background yeses are asked by healthRead.
        assertTrue("d[k]=function(a,on){" in bridged)
        assertTrue("if(p[2])p[2](m.event)" in bridged)
        for (name in listOf("steps", "light", "pressure", "heartRate", "activity", "healthRead", "healthWrite")) assertTrue("$name is in the bridge", "'$name'" in bridged)
        assertFalse("'healthHistory'" in bridged)
        assertFalse("'healthBackground'" in bridged)
        // The accelerometer, gyroscope and compass are the page's own web events: they stop when the app is off screen.
        assertTrue("window.${MiniAppParse.PAUSE_MOTION}=function(p){mp=p;}" in bridged)
        assertTrue("t==='devicemotion'||t==='deviceorientation'" in bridged)
        // A page on a WebView too old for the bridge must still parse the script: no optional chaining.
        assertFalse("?." in bridged)
        assertFalse("??" in bridged)
    }

    @Test
    fun theBridgeCarriesFilesSharingAndTheClipboard() {
        val bridged = MiniAppParse.withBridge("<p>x</p>", "B")
        // The page's shims: saving, sharing, what was shared in, and the clipboard.
        assertTrue("files:Object.freeze({save:saveFile,folder:folderOpen,media:mediaOpen,allFiles:allOpen})" in bridged)
        assertTrue("shared:sharedIn" in bridged)
        assertTrue("navigator.share" in bridged)
        assertTrue("navigator.clipboard" in bridged)
        assertTrue("installShare();installClipboard();watchDownloads();" in bridged)
        assertTrue("HTMLAnchorElement.prototype.click" in bridged)
        for (name in listOf("folderOpen", "mediaOpen", "allOpen")) assertTrue("$name is in the bridge", name in bridged)
        assertTrue("hermes.files.folder" in bridged || "folder:folderOpen" in bridged)
        // A page on a WebView too old for the bridge must still parse the script: no optional chaining.
        assertFalse("?." in bridged)
        assertFalse("??" in bridged)
    }

    @Test
    fun iconGlyphIsReadableOnLightAndDarkColors() {
        val black = 0xFF000000.toInt()
        val white = 0xFFFFFFFF.toInt()
        assertEquals(black, MiniAppLogic.glyphColor(0xFFF1C40F.toInt())) // yellow
        assertEquals(black, MiniAppLogic.glyphColor(white))
        assertEquals(white, MiniAppLogic.glyphColor(0xFF1E3A5F.toInt())) // navy
        assertEquals(white, MiniAppLogic.glyphColor(0xFFC0392B.toInt())) // tomato red
    }

    @Test
    fun sessionIsReusedThenRotated() {
        val spec = MiniAppParse.parse(page)!!
        var record = MiniAppRecord(spec.id, spec, "dash", "ada", 0L)
        assertNull(MiniAppLogic.reusableSession(record))
        record = MiniAppLogic.noteSession(record, "s1", reused = false)
        assertEquals("s1", MiniAppLogic.reusableSession(record))
        repeat(MiniAppLogic.MAX_SESSION_TURNS - 1) { record = MiniAppLogic.noteSession(record, "s1", reused = true) }
        assertEquals(MiniAppLogic.MAX_SESSION_TURNS, record.sessionTurns)
        assertNull(MiniAppLogic.reusableSession(record))
        record = MiniAppLogic.noteSession(record, "s2", reused = false)
        assertEquals("s2", record.sessionId)
        assertEquals(1, record.sessionTurns)
        // A "reused" answer from some other chat starts the count over.
        assertEquals(1, MiniAppLogic.noteSession(record, "s3", reused = true).sessionTurns)
    }

    @Test
    fun codecRoundTripsAndReparsesThePage() {
        val spec = MiniAppParse.parse(page)!!
        val record = MiniAppRecord(
            spec.id, spec, "dash", "ada", 42L,
            callsDate = "2026-12-21", callsToday = 3, sessionId = "s1", sessionTurns = 4, instance = "ab12cd34",
            permissions = mapOf("brightness" to true, "later" to false),
        )
        val saved = MiniAppCodec.encode(record)
        assertEquals(record, MiniAppCodec.decode(saved))
        // An app saved before there were permissions, and answers that aren't a yes or no, are asked again.
        for (none in listOf("null", "[]", "{\"brightness\":\"maybe\"}")) {
            val old = saved.replace("{\"brightness\":true,\"later\":false}", none)
            assertEquals(emptyMap<String, Boolean>(), MiniAppCodec.decode(old)!!.permissions)
        }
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
