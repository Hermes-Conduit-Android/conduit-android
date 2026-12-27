package app.conduit.android.assistant

import org.junit.Assert.*
import org.junit.Test

class AssistContextExtractorTest {
    @Test fun `extracts visible text lines and deduplicates them`() {
        val root = AssistNode(children = listOf(
            AssistNode(text = "  Hello   "), AssistNode(text = "Hello"), AssistNode(contentDescription = "Open"),
            AssistNode(visible = false, text = "Hidden subtree", children = listOf(AssistNode(text = "Hidden child"))),
            AssistNode(text = "Hello\nWorld\n\nWorld"),
        ))
        val context = AssistContextExtractor.extract(root, "Maps")
        assertEquals("Maps", context.appLabel); assertEquals("Hello\nOpen\nWorld", context.text)
        assertFalse(context.truncated); assertNull(context.url)
        assertEquals("Bad App", AssistContextExtractor.extract(AssistNode(text = "x"), "Bad\nApp").appLabel)
    }

    @Test fun `allows only http and https urls`() {
        assertEquals("https://example.com/a?b=1", AssistContextExtractor.sanitizeUrl(" https://example.com/a?b=1 "))
        assertEquals("http://example.com", AssistContextExtractor.sanitizeUrl("http://example.com"))
        val long = "https://example.com/?q=" + "a".repeat(2_000)
        assertEquals(long, AssistContextExtractor.sanitizeUrl(long))
        listOf("javascript:alert(1)", "content://com.example/secret", "file:///sdcard/secret.txt", "data:text/html,hi", "example.com", "https://", "https://example.com/\nnext", "https://example.com/" + "a".repeat(8_000))
            .forEach { assertNull(it, AssistContextExtractor.sanitizeUrl(it)) }

        val fromTree = AssistContextExtractor.extract(AssistNode(webUrl = "content://private", children = listOf(AssistNode(webUrl = "https://example.com/page", text = "Page"))), "Browser")
        assertEquals("https://example.com/page", fromTree.url)
        val fallback = AssistContextExtractor.extract(AssistNode(webUrl = "javascript:void(0)", text = "Title"), "Browser", extraUrl = "https://fallback.example/docs")
        assertEquals("https://fallback.example/docs", fallback.url)
    }

    @Test fun `caps extracted text at 100000 characters and records truncation`() {
        val longLine = "a".repeat(60_000)
        val context = AssistContextExtractor.extract(AssistNode(children = listOf(AssistNode(text = longLine), AssistNode(text = "b".repeat(60_000)))), "Notes")
        assertEquals(100_000, context.text.length); assertTrue(context.truncated)
        assertEquals(longLine, context.text.substring(0, 60_000)); assertTrue(context.text.substring(60_001).all { it == 'b' })
    }

    @Test fun `counts an emoji as one character and never cuts it in half`() {
        val fits = "😀".repeat(60_000)
        assertEquals(fits, AssistContextExtractor.extract(AssistNode(text = fits), "Notes").text)
        assertEquals("a" + "😀".repeat(99_999), AssistContextExtractor.extract(AssistNode(text = "a" + "😀".repeat(100_000)), "Notes").text)
    }

    @Test fun `scrubs password fields, pin fields, otp hints and hidden nodes`() {
        listOf(0x1 or 0x80, 0x1 or 0x90, 0x1 or 0xe0, 0x2 or 0x10).forEach { assertTrue("inputType=0x${it.toString(16)}", AssistContextExtractor.isSensitiveInputType(it)) }
        listOf(0x1 or 0x10, 0x1, 0x2).forEach { assertFalse(AssistContextExtractor.isSensitiveInputType(it)) }
        listOf("password", "PASSWORD", "newPassword", "creditCardNumber", "creditCardSecurityCode", "creditCardExpirationDate", "2faAppOTP", "smsOTPCode", "emailOTPCode")
            .forEach { assertTrue(it, AssistContextExtractor.isSensitiveAutofillHints(arrayOf(it))) }
        assertFalse(AssistContextExtractor.isSensitiveAutofillHints(arrayOf("username", "email")))

        val root = AssistNode(children = listOf(
            AssistNode(text = "Visible headline"),
            AssistNode(text = "hunter2", sensitive = true, children = listOf(AssistNode(text = "sensitive child"))),
            AssistNode(visible = false, text = "Secret hidden view"),
            AssistNode(text = "Normal field"),
        ))
        val context = AssistContextExtractor.extract(root, "Login")
        assertEquals("Visible headline\nNormal field", context.text)
        listOf("hunter2", "Secret hidden view", "sensitive child").forEach { assertFalse(context.text.contains(it)) }
    }

    @Test fun `builds prompt header with app and optional url`() {
        val screen = AssistantScreenContext("Browser", "https://example.com", "Line one\nLine two", false)
        assertEquals("[Screen context — App: Browser | URL: https://example.com]\nLine one\nLine two\n\nSummarize this", ScreenContextPromptBuilder.build(screen, "Summarize this"))
        assertEquals("[Screen context — App: Browser]\nHello\n\nWhat is this?", ScreenContextPromptBuilder.build(screen.copy(url = null, text = "Hello"), "What is this?"))
        assertEquals("[Screen context — App: Browser | URL: https://example.com]\n\nSummarize this", ScreenContextPromptBuilder.build(screen.copy(text = ""), "Summarize this"))
        assertEquals("[Screen context — App: Browser]\nHello", ScreenContextPromptBuilder.build(screen.copy(url = null, text = "Hello"), ""))
    }
}
