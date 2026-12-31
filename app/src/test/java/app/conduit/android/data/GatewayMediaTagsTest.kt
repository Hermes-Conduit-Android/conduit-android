package app.conduit.android.data

import app.conduit.android.data.GatewayMediaTags.Segment.Media
import app.conduit.android.data.GatewayMediaTags.Segment.Text
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The grammar cases are iOS `MarkdownLargeDocumentTests+MediaPreview.swift`. */
class GatewayMediaTagsTest {
    private fun sole(line: String) = GatewayMediaTags.soleMediaPath(line)
    private fun card(path: String) = "![](<MEDIA:$path>)"

    @Test
    fun aTagAloneOnItsLineNamesAnyFile() {
        for ((line, path) in mapOf(
            "MEDIA: /tmp/out/result.png" to "/tmp/out/result.png",
            "MEDIA:/tmp/a.JPEG?v=2" to "/tmp/a.JPEG?v=2",
            "MEDIA: /tmp/My Private/Q3 report.pdf  " to "/tmp/My Private/Q3 report.pdf",
            "MEDIA: /tmp/archive.tar.gz" to "/tmp/archive.tar.gz",
            "MEDIA: /tmp/no-extension" to "/tmp/no-extension",
            "MEDIA:/srv/data/map data.weird" to "/srv/data/map data.weird",
            "MEDIA:~/Downloads/notes.log" to "~/Downloads/notes.log",
            "MEDIA:C:\\Users\\Me\\My Docs\\a.pdf" to "C:\\Users\\Me\\My Docs\\a.pdf",
            "**MEDIA:/tmp/report.pdf**" to "/tmp/report.pdf",
            "MEDIA:\"/tmp/My Report.pdf\"" to "/tmp/My Report.pdf",
            "MEDIA:`/tmp/My Report.pdf`" to "/tmp/My Report.pdf",
            "MEDIA:/tmp/data.csv." to "/tmp/data.csv",
        )) assertEquals(line, path, sole(line))
    }

    @Test
    fun proseAndBarePathsAreNotTags() {
        for (line in listOf(
            "MEDIA: see /tmp/clip.mp4 later", "/tmp/clip.mp4", "MEDIA: /",
            "`MEDIA:/tmp/example.png`", "MEDIA: /tmp/out is where results go",
        )) assertNull(line, sole(line))
    }

    @Test
    fun aLineSplitsIntoTagsAndTheTextAroundThem() {
        for ((line, expected) in mapOf(
            "Here you go: MEDIA:/tmp/a b.png and MEDIA:/tmp/c.mp3 done" to
                listOf(Text("Here you go:"), Media("/tmp/a b.png"), Text("and"), Media("/tmp/c.mp3"), Text("done")),
            "MEDIA:/a.pngMEDIA:/b.png" to listOf(Media("/a.png"), Media("/b.png")),
            "- MEDIA:/tmp/x.pdf" to listOf(Media("/tmp/x.pdf")),
            "![Shot](MEDIA:/tmp/My Shot.png \"Title\")" to listOf(Media("/tmp/My Shot.png", "Shot")),
            "Here: [the report](MEDIA:/tmp/r.pdf \"Q3\") for you" to
                listOf(Text("Here:"), Media("/tmp/r.pdf", "the report"), Text("for you")),
            "[a](MEDIA:/r.pdf \"see MEDIA:/x.png\") done" to listOf(Media("/r.pdf", "a"), Text("done")),
            "[[audio_as_voice]]" to emptyList(),
            "[[as_document]] Here it is" to listOf(Text("Here it is")),
            "No tags here" to null,
            "> MEDIA:/tmp/quoted.png" to null,
            "Write `MEDIA:/path/file.png` to send a file" to null,
        )) assertEquals(line, expected, GatewayMediaTags.segments(line))
    }

    @Test
    fun everyFileFormBecomesACard() {
        for (name in listOf("a.apk", "a.pdf", "a.zip", "a.docx", "a.csv", "a.mp3", "a.svg", "a.weird")) {
            assertEquals(card("/tmp/$name"), GatewayMediaTags.asMarkdown("MEDIA:/tmp/$name"))
        }
        for ((line, expected) in mapOf(
            "The file MEDIA:/a.pdf is ready" to "The file\n${card("/a.pdf")}\nis ready",
            "MEDIA:/a.pdf, MEDIA:/b.zip" to "${card("/a.pdf")}\n${card("/b.zip")}",
            "MEDIA:'/my files/a.pdf'" to card("/my files/a.pdf"),
            "MEDIA:</tmp/a.pdf>" to card("/tmp/a.pdf"),
            "MEDIA:~/a.pdf" to card("~/a.pdf"),
            "MEDIA:C:/a.pdf" to card("C:/a.pdf"),
            // The dashboard reads pictures only by a path from the root.
            "MEDIA:~/a.png" to card("~/a.png"),
            // The label is dropped: the card shows the file's own name.
            "[bill.pdf](MEDIA:/x.apk)" to card("/x.apk"),
            "- MEDIA:/a.pdf" to card("/a.pdf"),
        )) assertEquals(line, expected, GatewayMediaTags.asMarkdown(line))
    }

    @Test
    fun picturesKeepTheFormsOnlyAndroidReads() {
        for ((line, expected) in mapOf(
            "MEDIA:https://example.com/a.png" to "![a.png](<https://example.com/a.png>)",
            "MEDIA:</tmp/a.png>" to "![a.png](</tmp/a.png>)",
            "MEDIA:/tmp/a.png?v=2#x" to "![a.png?v=2#x](</tmp/a.png?v=2#x>)",
            "![Shot](MEDIA:/tmp/a b.png)" to "![Shot](</tmp/a b.png>)",
        )) assertEquals(line, expected, GatewayMediaTags.asMarkdown(line))
    }

    @Test
    fun aFileNamedAfterAnotherKeepsItsWholePath() {
        val backup = "MEDIA:/tmp/report.pdf_backup.zip"
        for (line in listOf(backup, "- $backup", "**$backup**", "_${backup}_")) {
            assertEquals(line, card("/tmp/report.pdf_backup.zip"), GatewayMediaTags.asMarkdown(line))
        }
        assertEquals("${card("/a.pdf")}\n,/b.pdf", GatewayMediaTags.asMarkdown("MEDIA:/a.pdf,/b.pdf"))
        for (name in listOf("report.pdf_page1.png", "clip.mp4_thumb.jpg")) {
            assertEquals("![$name](</tmp/$name>)", GatewayMediaTags.asMarkdown("MEDIA:/tmp/$name"))
        }
        assertEquals("![a.png](</a.png>)\n![b.png](</b.png>)", GatewayMediaTags.asMarkdown("MEDIA:/a.pngMEDIA:/b.png"))
    }

    @Test
    fun aListItemLeavesNoLoneNumberAndKeepsItsIndent() {
        assertEquals("${card("/a.pdf")}\n${card("/b.pdf")}", GatewayMediaTags.asMarkdown("1. MEDIA:/a.pdf\n2) MEDIA:/b.pdf"))
        assertEquals("    - Informe:\n${card("/a.pdf")}", GatewayMediaTags.asMarkdown("    - Informe: MEDIA:/a.pdf"))
    }

    @Test
    fun examplesTablesAndLinksStayAsWritten() {
        for (text in listOf(
            "```\nMEDIA:/a.pdf\nMEDIA:/a.png\n```",
            "Write `MEDIA:/a.pdf` to send it",
            "Write ``MEDIA:/a.pdf`` or `` `MEDIA:/a.pdf` `` to send it",
            "> MEDIA:/a.pdf",
            "| File | Size |\n| --- | --- |\n| MEDIA:/a.pdf | 3 |\n| MEDIA:/b.png | 4 |",
            "MEDIA:https://example.com/a.pdf",
            "MEDIA: Coverage in WSJ/FT today",
        )) assertEquals(text, GatewayMediaTags.asMarkdown(text))
        val afterTable = "a | b\n--|--\nx | y\n\nMEDIA:/a.pdf"
        assertEquals(afterTable.replace("MEDIA:/a.pdf", card("/a.pdf")), GatewayMediaTags.asMarkdown(afterTable))
    }

    @Test
    fun namingFilesGivesNoPathOrAddress() {
        for ((line, name) in mapOf(
            "MEDIA:/tmp/a#1.pdf" to "a#1.pdf",
            "MEDIA:</tmp/report.pdf>" to "report.pdf",
            "MEDIA:https://example.com/x/image.png?sig=secret#top" to "image.png",
        )) assertEquals(line, "(a file in the chat: $name)", GatewayMediaTags.namingFiles(line))
        for (line in listOf("> MEDIA:/a.pdf", "MEDIA: Coverage in WSJ/FT today")) assertEquals(line, GatewayMediaTags.namingFiles(line))
        assertEquals("MEDIA:</tmp/report.pdf>", GatewayMediaTags.removingTags("MEDIA:</tmp/report.pdf>"))
    }

    @Test
    fun withoutFilesOnlyAPictureOrVideoAloneOnItsLineChanges() {
        val kept = "MEDIA:/a.pdf\nsee MEDIA:/a.png here\n![x](MEDIA:/a.pdf)\n[[as_document]]"
        assertEquals(kept, GatewayMediaTags.asMarkdown(kept, files = false))
        assertEquals("![a.png](</a.png>)\n![b.mp4](</b.mp4>)", GatewayMediaTags.asMarkdown("MEDIA:/a.png\nMEDIA:/b.mp4", files = false))
    }

    @Test
    fun aFileOnAStreamingRepliesLastLineWaitsForItsWholePath() {
        fun streaming(text: String) = GatewayMediaTags.asMarkdown(text, complete = false)
        for (line in listOf("MEDIA:/a/rep", "Here: MEDIA:/a/x.tar", "[x](MEDIA:/a.pdf)")) assertEquals(line, streaming(line))
        assertEquals("${card("/a/x.tar.gz")}\n", streaming("MEDIA:/a/x.tar.gz\n"))
        assertEquals("${card("/a.pdf")}\nMEDIA:/b", streaming("MEDIA:/a.pdf\nMEDIA:/b"))
        assertEquals("![a.png](</a.png>)", streaming("MEDIA:/a.png"))
        assertEquals(card("/a/rep"), GatewayMediaTags.asMarkdown("MEDIA:/a/rep"))
    }

    @Test(timeout = 5_000)
    fun aHugeLineIsNotParsed() {
        for (filler in listOf("a", "a ", "a.", "MEDIA:/")) {
            val line = ("MEDIA:/" + filler.repeat(20_000)).take(20_000)
            assertNull(GatewayMediaTags.segments(line))
            assertEquals(line, GatewayMediaTags.asMarkdown(line))
            // At the limit it is parsed, and ends. Not tried with a path of 2,000 words: the JVM's
            // engine recurses once per word and overflows there, but the phone's (ICU) doesn't recurse.
            if (filler != "a ") GatewayMediaTags.asMarkdown(line.take(4096))
        }
    }
}
