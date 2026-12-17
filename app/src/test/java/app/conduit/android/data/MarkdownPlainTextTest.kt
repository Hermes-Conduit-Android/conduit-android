package app.conduit.android.data

import app.conduit.android.voice.SpokenText
import org.junit.Assert.assertEquals
import org.junit.Test

class MarkdownPlainTextTest {

    @Test
    fun `forCopy strips emphasis and inline code`() {
        assertEquals(
            "bold italic strike code",
            MarkdownPlainText.forCopy("**bold** *italic* ~~strike~~ `code`"),
        )
        assertEquals(
            "bold italic and nested code",
            MarkdownPlainText.forCopy("***bold italic*** and **nested `code`**"),
        )
    }

    @Test
    fun `forCopy strips headings, blockquotes, and list markers`() {
        val md = """
            # Title
            ## Subtitle
            > quoted line
            - first item
            * second item
            + third item
        """.trimIndent()
        assertEquals(
            "Title\nSubtitle\nquoted line\nfirst item\nsecond item\nthird item",
            MarkdownPlainText.forCopy(md),
        )
    }

    @Test
    fun `forCopy preserves link URLs as label (url) without corrupting URL syntax`() {
        assertEquals(
            "See the docs (https://example.com/a__b*c) now",
            MarkdownPlainText.forCopy("See [**the docs**](https://example.com/a__b*c \"Title\") now"),
        )
        assertEquals(
            "Kotlin (https://en.wikipedia.org/wiki/Kotlin_(programming_language))",
            MarkdownPlainText.forCopy("[Kotlin](https://en.wikipedia.org/wiki/Kotlin_(programming_language))"),
        )
        assertEquals(
            "Ref (https://example.com/Foo_(bar)/baz)",
            MarkdownPlainText.forCopy("[Ref](https://example.com/Foo_(bar)/baz)"),
        )
        assertEquals("https://example.com", MarkdownPlainText.forCopy("[](https://example.com)"))
        assertEquals("label only", MarkdownPlainText.forCopy("[label only]()"))
    }

    @Test
    fun `forCopy keeps fenced code contents and drops fence lines`() {
        val md = "before\n```kotlin\nval x = 1\nval y = 2\n```\nafter"
        assertEquals("before\nval x = 1\nval y = 2\nafter", MarkdownPlainText.forCopy(md))
    }

    @Test
    fun `forCopy handles combined fenced code and links`() {
        val md = """
            Check [the spec](https://example.com/spec):
            ```sh
            echo hello
            ```
        """.trimIndent()
        assertEquals(
            "Check the spec (https://example.com/spec):\necho hello",
            MarkdownPlainText.forCopy(md),
        )
    }

    @Test
    fun `forCopy leaves plain text and empty strings clean`() {
        assertEquals("plain text", MarkdownPlainText.forCopy("plain text"))
        assertEquals("", MarkdownPlainText.forCopy(""))
        assertEquals("", MarkdownPlainText.forCopy("   \n\n  "))
    }

    @Test
    fun `forSpeech and SpokenText plainMarkdown still drop link URLs`() {
        val md = "See [the docs](https://example.com/a_b) and **bold** text"
        assertEquals("See the docs and bold text", MarkdownPlainText.forSpeech(md))
        assertEquals("See the docs and bold text", SpokenText.plainMarkdown(md))
        assertEquals("See the docs and bold text", SpokenText.forDevice(md))
    }
}
