package app.conduit.android.ui.render

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.LinkAnnotation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReportBodyTest {
    private fun blocks(body: String) = (ReportBody.of(body) as ReportBody.Blocks).blocks

    private val palette = InlineMarkdownPalette.create(Color.Black, Color.Blue, Color.Red, isDark = false, usesAccentSurface = false)
        .copy(webLinksOnly = true)

    private fun links(text: String) = InlineMarkdownParser.parse(text, palette).let { parsed ->
        parsed.getStringAnnotations(0, parsed.length).map { it.item } +
            parsed.getLinkAnnotations(0, parsed.length).map { (it.item as LinkAnnotation.Url).url }
    }

    @Test fun picturesBecomeLinksWhereverTheyAre() {
        val picture = "![Graph](https://example.com/graph.png)"
        val link = MarkdownBlock.Paragraph("[Graph](https://example.com/graph.png)")
        assertEquals(listOf(link), blocks(picture))
        assertEquals(listOf(link), (blocks("> $picture").single() as MarkdownBlock.BlockQuote).blocks)
        assertEquals(listOf(link), (blocks("<details><summary>More</summary>\n\n$picture\n\n</details>").single() as MarkdownBlock.Details).blocks)
        assertEquals(listOf(MarkdownBlock.Paragraph("[Image](file:///etc/hosts)")), blocks("![](file:///etc/hosts)"))
    }

    @Test fun onlyWebLinksCanBeTapped() {
        val text = "[a](https://example.com) [b](conduit://session/x) <conduit://bot/y> [c](file:///z) [d](mailto:a@example.com) " +
            "<a href=\"intent://q\">e</a> <https://example.com/f>"
        assertEquals(setOf("https://example.com", "https://example.com/f"), links(text).toSet())
    }

    @Test fun aBodyTooHeavyToLayOutStaysText() {
        val table = "| a | b |\n|---|---|\n| 1 | 2 |"
        assertTrue(blocks(table).single() is MarkdownBlock.Table)
        listOf(
            "x".repeat(64_000),
            "line\n".repeat(12_000),
            "- item\n".repeat(1_900),
            "|" + "a|".repeat(200) + "\n|" + "-|".repeat(200) + "\n|" + "1|".repeat(200),
        ).forEach { assertEquals(ReportBody.Plain(it), ReportBody.of(it)) }
    }

    @Test fun aTableThatCannotBeDrawnWholeStaysText() {
        listOf(
            // A short separator: every row would be padded to the header's sixteen thousand columns.
            "|" + "a|".repeat(16_000) + "\n|-|\n" + "|x|\n".repeat(1_900),
            "| a |\n|---|\n| " + "y".repeat(8_001) + " |",
            "> | " + "h".repeat(8_001) + " |\n> |---|\n> | 1 |",
        ).forEach { assertEquals(ReportBody.Plain(it), ReportBody.of(it)) }
    }

    @Test fun aLongBodyThatShowsAPageAtATimeIsDrawn() {
        val code = "line\n".repeat(5_000)
        assertEquals(listOf(MarkdownBlock.CodeBlock("text", code.trimEnd())), blocks("```text\n$code```"))
        assertEquals(5_000, (blocks("| a |\n|---|\n" + "| 1 |\n".repeat(5_000)).single() as MarkdownBlock.Table).rows.size)
        assertEquals(2, blocks("Top" + "\n".repeat(3_000) + "End").size)
    }

    @Test fun whatManyLongBlocksShowFirstStillAddsUp() {
        listOf(
            ("| a |\n|---|\n" + "| 1 |\n".repeat(100) + "\n").repeat(15),
            ("```\n" + "1\n".repeat(800) + "```\n").repeat(39),
            "```\n1\n```\n".repeat(1_500),
        ).forEach { assertEquals(ReportBody.Plain(it), ReportBody.of(it)) }
    }

    @Test fun aLongCellIsDrawnWhole() {
        val cell = "y".repeat(8_000)
        assertEquals(listOf(listOf(cell)), (blocks("| a |\n|---|\n| $cell |").single() as MarkdownBlock.Table).rows)
    }

    @Test fun oddTextNeverThrows() {
        listOf("", "\u0000", "```\nunclosed", "| a |\n|", "[](", "> ".repeat(400), "👩‍👩‍👧 الملف 备份 \uD800", "<details>").forEach { ReportBody.of(it) }
    }
}
