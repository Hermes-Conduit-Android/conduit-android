package app.conduit.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageTextCopyTest {

    @Test
    fun boldMarksAreDropped() {
        assertEquals("bold", roomCopyText("**bold**"))
    }

    @Test
    fun headingMarksAreDropped() {
        assertEquals("Heading", roomCopyText("# Heading"))
    }

    @Test
    fun bulletMarksAreDropped() {
        assertEquals("one", roomCopyText("- one"))
        assertEquals("two", roomCopyText("* two"))
    }

    @Test
    fun quoteMarksAreDropped() {
        assertEquals("quoted", roomCopyText("> quoted"))
    }

    @Test
    fun fencedBlockKeepsCodeAndLosesFenceLines() {
        val markdown = "```kotlin\nval answer = 42\n```"

        assertEquals("val answer = 42", roomCopyText(markdown))
    }

    @Test
    fun linkKeepsItsLabelAndTarget() {
        assertEquals("label (https://example.com)", roomCopyText("[label](https://example.com)"))
    }

    @Test
    fun fencedBlockAndLinkKeepCodeAndUrl() {
        val markdown = "```kotlin\nval answer = 42\n```\n\n[docs](https://example.com/docs)"

        val copied = roomCopyText(markdown)

        assertTrue(copied.contains("val answer = 42"))
        assertTrue(copied.contains("https://example.com/docs"))
    }

    @Test
    fun plainMessageIsUnchangedApartFromTrailingWhitespace() {
        assertEquals("plain message", roomCopyText("plain message   "))
    }

    @Test
    fun emptyMessageStaysEmpty() {
        assertEquals("", roomCopyText(""))
    }
}
