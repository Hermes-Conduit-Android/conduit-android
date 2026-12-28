package app.conduit.android.data

import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The `::preview{file="…"}` page: the host file's limits and the sandbox it
 * draws in, ported from iOS `HTMLPreviewPage` (`HTMLPreviewBlock.swift:638`).
 */
class HtmlPreviewDocumentTest {

    private val theme = HtmlPreviewDocument.HtmlPreviewTheme(
        light = false,
        foreground = "rgba(245,245,247,1.000)",
        mutedForeground = "rgba(142,142,147,1.000)",
        accent = "rgba(224,170,71,1.000)",
        border = "rgba(72,72,74,1.000)",
        card = "rgba(28,28,30,1.000)",
    )

    private fun dataUrl(html: String): String =
        "data:text/html;base64," + Base64.getEncoder().encodeToString(html.toByteArray(Charsets.UTF_8))

    // --- which paths are pages ---

    @Test
    fun `only an html path is drawn, as iOS isHTML`() {
        assertTrue(HtmlPreviewDocument.isHtml("/home/me/x.html"))
        assertTrue(HtmlPreviewDocument.isHtml("chart.HTM"))
        assertTrue(HtmlPreviewDocument.isHtml("page.xhtml"))
        assertFalse(HtmlPreviewDocument.isHtml("notes.txt"))
        assertFalse(HtmlPreviewDocument.isHtml("index.html.bak"))
    }

    @Test
    fun `a file's name is its last path part`() {
        assertEquals("x.html", HtmlPreviewDocument.fileName("/home/me/x.html"))
        assertEquals("x.html", HtmlPreviewDocument.fileName("a\\b\\x.html"))
        assertEquals("x.html", HtmlPreviewDocument.fileName("x.html"))
    }

    // --- the document itself ---

    @Test
    fun `a UTF-8 base64 data URL decodes to its page`() {
        assertEquals("<h1>Hi</h1>", HtmlPreviewDocument.decodedDocument(dataUrl("<h1>Hi</h1>")))
    }

    @Test
    fun `blank or invalid pages fall back to the file card`() {
        assertNull(HtmlPreviewDocument.decodedDocument(dataUrl("   \n\t ")))
        assertNull(HtmlPreviewDocument.decodedDocument("data:text/html;base64,%%%"))
        assertNull(HtmlPreviewDocument.decodedDocument("not a data url"))
    }

    @Test
    fun `bytes that are not UTF-8 fall back instead of drawing garbage`() {
        val bytes = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00, 0x41)
        val url = "data:text/html;base64," + Base64.getEncoder().encodeToString(bytes)
        assertNull(HtmlPreviewDocument.decodedDocument(url))
    }

    @Test
    fun `too large a declared file is refused before decoding`() {
        // HTMLPreviewBlock.swift:692: the document's encoded length is capped
        // at ((maximumDocumentBytes + 2) / 3) * 4.
        val encodedLimit = ((HtmlPreviewDocument.maxDocumentBytes + 2) / 3) * 4
        val oversized = "data:text/html;base64," + "A".repeat(encodedLimit + 1)
        assertNull(HtmlPreviewDocument.decodedDocument(oversized))
        assertFalse(HtmlPreviewDocument.isBoundedBase64DataUrl("nope"))
        assertTrue(HtmlPreviewDocument.isBoundedBase64DataUrl(dataUrl("<p>x</p>")))
    }

    // --- the framed page's sandbox ---

    @Test
    fun `the policy is first after the doctype, before the file's own script`() {
        val page = HtmlPreviewDocument.framed(
            "<!DOCTYPE html><html><head><title>x</title></head><body><script>fetch('https://evil')</script></body></html>",
            theme,
        )
        val policy = page.indexOf("Content-Security-Policy")
        val doctype = page.indexOf("<!DOCTYPE html>")
        assertTrue(policy > doctype)
        assertTrue(policy < page.indexOf("viewport"))
        assertTrue(policy < page.indexOf("fetch('https://evil')"))
        assertTrue(page.contains(HtmlPreviewDocument.contentSecurityPolicy))
    }

    @Test
    fun `a page with no doctype still gets the policy first`() {
        val page = HtmlPreviewDocument.framed("<html><body><p>x</p></body></html>", theme)
        assertTrue(page.startsWith("""<meta http-equiv="Content-Security-Policy""""))
    }

    @Test
    fun `the theme goes in the head and the bridge before the body's end`() {
        val page = HtmlPreviewDocument.framed("<html><head></head><body><p>x</p></body></html>", theme)
        assertTrue(page.contains("--foreground:rgba(245,245,247,1.000)"))
        assertTrue(page.indexOf("<style>") > page.indexOf("<head>"))
        assertTrue(page.indexOf("window.hermes") > page.indexOf("<p>x</p>"))
    }

    @Test
    fun `window hermes send answers exactly as iOS does, always undelivered`() {
        val page = HtmlPreviewDocument.framed("<html><body></body></html>", theme)
        // iOS HTMLPreviewBlock.swift:748: maxLength 500 and a resolved promise
        // {ok:false,error:'undelivered'}; nothing reaches the app.
        assertTrue(
            page.contains(
                "window.hermes={maxLength:500,send:function(){return Promise.resolve({ok:false,error:'undelivered'})}}",
            ),
        )
        assertTrue(page.contains("window.ConduitBridge.reportHeight(h)"))
        assertFalse(page.contains("sendMessage"))
        assertFalse(page.contains("postMessage({prompt"))
    }

    @Test
    fun `the bridge measures the body's children and reports only a changed height`() {
        val page = HtmlPreviewDocument.framed("<html><body><div>x</div></body></html>", theme)
        assertTrue(page.contains("ResizeObserver"))
        assertTrue(page.contains("Math.abs(h-last)>1"))
        assertNotNull(
            Regex("""window\.ConduitBridge\.reportHeight\(h\)""").find(page),
        )
        // The app's only JavaScript interface is the height report.
        assertTrue(page.contains("ConduitBridge"))
    }

    @Test
    fun `a published page can save before its own scripts run, and a preview can't at all`() {
        val html = "<html><head><script>own()</script></head><body></body></html>"
        val page = HtmlPreviewDocument.framed(html, theme, storage = true)
        assertTrue(page.indexOf("Content-Security-Policy") < page.indexOf("window.hermes.storage="))
        assertTrue(page.indexOf("window.hermes.storage=") < page.indexOf("own()"))
        // Defined once: the scripts at the body's end would replace the one that saves.
        assertEquals(1, Regex.fromLiteral("window.hermes={").findAll(page).count())
        assertTrue("hermes.storage" !in HtmlPreviewDocument.framed(html, theme))
        val commented = HtmlPreviewDocument.framed("<!-- <head> -->$html", theme, storage = true)
        assertTrue(commented.indexOf("window.hermes.storage=") < commented.indexOf("<!--"))
    }

    @Test
    fun `only published pages get the click gated file promise before their own scripts`() {
        val html = "<script>own()</script>"
        val page = HtmlPreviewDocument.framed(html, theme, storage = true, fileToken = "birch")
        assertTrue(page.indexOf("window.hermes.openFile=function(path)") in 0 until page.indexOf("own()"))
        assertTrue("conduit-file://open/birch/" in page)
        assertTrue("e.isTrusted" in page && "phase(click)" in page)
        assertTrue("return new Promise" in page.substringAfter("window.hermes.openFile="))
        assertTrue("new Error('not_allowed')" in page && "new Error('busy')" in page)
        assertTrue("function(){resolve()}" in page)
        assertTrue("encodeURIComponent(String(path))" in page && "window.__conduitPage=" in page)
        assertTrue("frame-src 'none'" in page)
        assertFalse("openFile" in HtmlPreviewDocument.framed(html, theme))
    }

    @Test
    fun `inline heights are clamped to the message`() {
        assertEquals(60f, HtmlPreviewDocument.clampedInlineHeight(4f))
        assertEquals(280f, HtmlPreviewDocument.clampedInlineHeight(279.2f))
        assertEquals(900f, HtmlPreviewDocument.clampedInlineHeight(4000f))
        assertEquals(640f, HtmlPreviewDocument.inlineLayoutHeight(120f))
        assertEquals(900f, HtmlPreviewDocument.inlineLayoutHeight(900f))
    }
}
