package app.conduit.android.ui.render

import androidx.compose.ui.text.AnnotatedString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LongTextTest {
    private fun lines(count: Int) = (1..count).joinToString("\n") { "line $it" }

    @Test fun aPageHoldsEightHundredLines() {
        assertEquals(lines(121), LongText.shown(lines(121)))
        assertEquals(lines(800), LongText.shown(lines(800)))
        val long = lines(1_700)
        assertEquals(lines(800), LongText.shown(long))
        assertEquals("Show more (900 lines remaining)", LongText.moreLabel(long, lines(800).length))
        assertEquals(lines(1_600), LongText.shown(long, 1))
        assertEquals(long, LongText.shown(long, 2))
        assertEquals(lines(200), LongText.shown(long, 0, 200))
        assertEquals(lines(1_000), LongText.shown(long, 1, 200))
    }

    @Test fun aPageHoldsThirtyTwoThousandCharacters() {
        assertEquals("x".repeat(32_000), LongText.shown("x".repeat(32_000)))
        val long = "x".repeat(40_000)
        assertEquals(32_000, LongText.shown(long).length)
        assertEquals("Show more (~7 KB remaining)", LongText.moreLabel(long, 32_000))
        assertEquals("Show more (~1 KB remaining)", LongText.moreLabel(long, 39_999))
        assertEquals(long, LongText.shown(long, 1))
    }

    @Test fun anEmojiIsNeverCutInHalf() {
        val emoji = "x" + "😀".repeat(16_000)
        assertEquals(emoji.take(31_999), LongText.shown(emoji))
        assertEquals(emoji, LongText.shown(emoji, 1))
        assertEquals("x" + "😀".repeat(3_999) + "…", LongText.cell(emoji))
    }

    @Test fun aCellHoldsEightThousandCharacters() {
        assertEquals("y".repeat(2_001), LongText.cell("y".repeat(2_001)))
        assertEquals("y".repeat(8_000), LongText.cell("y".repeat(8_000)))
        assertEquals("y".repeat(8_000) + "…", LongText.cell("y".repeat(8_001)))
    }

    @Test fun aWideTableHasFewerRowsInAPage() {
        assertEquals(listOf(100, 100, 100, 50, 40, 40), listOf(0, 1, 10, 20, 25, 400).map(LongText::pageRows))
    }

    @Test fun slicesAreWholeLinesThatMakeUpTheCode() {
        listOf("", "\n", "one", lines(100), lines(101) + "\n", lines(1_000), "\n".repeat(250), "a\n" + "b".repeat(9_000) + "\n\nc", ("z".repeat(150) + "\n").repeat(90))
            .forEach { code ->
                val slices = LongText.slices(AnnotatedString(code)).map { it.text }
                assertEquals(code, slices.joinToString("\n"))
                assertTrue(slices.all { it.count { c -> c == '\n' } < 100 && (it.length <= 4_000 || '\n' !in it) })
            }
        assertEquals(listOf(100, 1), LongText.slices(AnnotatedString(lines(101))).map { it.text.lines().size })
    }

    @Test fun onlyAVeryLongLineLosesItsColours() {
        val code = "val a = 1\n".repeat(150) + "val b = 2;".repeat(401)
        val slices = LongText.slices(CodeHighlighter.highlight(code, "kotlin", isDark = true))
        assertEquals(3, slices.size)
        assertEquals(CodeHighlighter.highlight("val a = 1\n".repeat(50).trimEnd(), "kotlin", isDark = true), slices[1])
        assertTrue(slices[2].spanStyles.isEmpty())
    }
}
