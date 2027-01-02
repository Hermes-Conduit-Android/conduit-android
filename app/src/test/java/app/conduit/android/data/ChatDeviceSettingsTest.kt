package app.conduit.android.data

import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Settings › Chat's device-only settings (see ChatDeviceSettings.kt). */
class ChatDeviceSettingsTest {

    // --- defaults (iOS keeps these on the device, off or at the default) ---

    @Test
    fun `nothing saved reads as the defaults`() {
        val values = ChatDeviceSettingsValues.read()
        assertEquals(ChatTextSize.Default, values.textSize)
        assertEquals(ChatFontStyle.System, values.fontStyle)
        assertFalse(values.returnKeySends)
        assertTrue(values.autocorrect)
        assertFalse(values.collapseLongReplies)
        assertEquals(ChatLongReplies.DEFAULT_LINES, values.longReplyLines)
        assertEquals(AttachmentSizeLimit.DEFAULT_MEGABYTES, values.attachmentLimitMegabytes)
        assertEquals(ChatStepSummary.Summary, values.stepSummary)
        assertTrue(values.cronReports)
        assertTrue(values.haptics)
    }

    // --- text size ---

    @Test
    fun `each text size keeps its scale`() {
        assertEquals(0.85f, ChatTextSize.Smallest.scale, 0f)
        assertEquals(0.925f, ChatTextSize.Smaller.scale, 0f)
        assertEquals(1.0f, ChatTextSize.Default.scale, 0f)
        assertEquals(1.125f, ChatTextSize.Larger.scale, 0f)
        assertEquals(1.25f, ChatTextSize.Largest.scale, 0f)
    }

    @Test
    fun `current saved text size names read back as themselves`() {
        assertEquals(ChatTextSize.Smallest, ChatTextSize.fromStored("Smallest"))
        assertEquals(ChatTextSize.Smaller, ChatTextSize.fromStored("Smaller"))
        assertEquals(ChatTextSize.Default, ChatTextSize.fromStored("Default"))
        assertEquals(ChatTextSize.Larger, ChatTextSize.fromStored("Larger"))
        assertEquals(ChatTextSize.Largest, ChatTextSize.fromStored("Largest"))
    }

    @Test
    fun `legacy saved text sizes map to the nearest new step`() {
        assertEquals(ChatTextSize.Smaller, ChatTextSize.fromStored("Small"))
        assertEquals(ChatTextSize.Larger, ChatTextSize.fromStored("Large"))
        assertEquals(ChatTextSize.Largest, ChatTextSize.fromStored("ExtraLarge"))
    }

    @Test
    fun `an unknown saved text size falls back to the default`() {
        assertEquals(ChatTextSize.Default, ChatTextSize.fromStored(null))
        assertEquals(ChatTextSize.Default, ChatTextSize.fromStored("Huge"))
        assertEquals(ChatTextSize.Default, ChatTextSize.fromStored(""))
    }

    // --- font style ---

    @Test
    fun `an unknown saved font style falls back to the system font`() {
        assertEquals(ChatFontStyle.Serif, ChatFontStyle.fromStored("Serif"))
        assertEquals(ChatFontStyle.Monospace, ChatFontStyle.fromStored("Monospace"))
        assertEquals(ChatFontStyle.Rounded, ChatFontStyle.fromStored("Rounded"))
        assertEquals(ChatFontStyle.System, ChatFontStyle.fromStored(null))
        assertEquals(ChatFontStyle.System, ChatFontStyle.fromStored("Comic"))
    }

    // --- step summaries ---

    @Test
    fun `an unknown saved step summary falls back to summary`() {
        assertEquals(ChatStepSummary.Detailed, ChatStepSummary.fromStored("Detailed"))
        assertEquals(ChatStepSummary.Hidden, ChatStepSummary.fromStored("Hidden"))
        assertEquals(ChatStepSummary.Summary, ChatStepSummary.fromStored(null))
        assertEquals(ChatStepSummary.Summary, ChatStepSummary.fromStored("Expanded"))
    }

    // --- long replies ---

    @Test
    fun `long reply thresholds are the three choices and clamp at each end`() {
        assertEquals(listOf(15, 30, 60), ChatLongReplies.THRESHOLDS)
        assertEquals(15, ChatLongReplies.clampedLines(1))
        assertEquals(15, ChatLongReplies.clampedLines(15))
        assertEquals(30, ChatLongReplies.clampedLines(30))
        assertEquals(60, ChatLongReplies.clampedLines(60))
        assertEquals(60, ChatLongReplies.clampedLines(500))
    }

    @Test
    fun `a missing or nonsense saved threshold is the default`() {
        assertEquals(30, ChatLongReplies.fromStored(null))
        assertEquals(30, ChatLongReplies.fromStored(0))
        assertEquals(30, ChatLongReplies.fromStored(-4))
        assertEquals(15, ChatLongReplies.fromStored(15))
        assertEquals(60, ChatLongReplies.fromStored(999))
    }

    @Test
    fun `a reply over the threshold collapses only when the setting is on`() {
        val long = (1..31).joinToString("\n") { "line $it" }
        assertTrue(ChatLongReplies.shouldCollapse(long, enabled = true, limitLines = 30))
        assertFalse(ChatLongReplies.shouldCollapse(long, enabled = false, limitLines = 30))
        assertFalse(ChatLongReplies.shouldCollapse("short\nreply", enabled = true, limitLines = 30))
    }

    @Test
    fun `a reply exactly at the threshold stays open`() {
        val atLimit = (1..30).joinToString("\n") { "line $it" }
        assertEquals(30, ChatLongReplies.lineCount(atLimit))
        assertFalse(ChatLongReplies.shouldCollapse(atLimit, enabled = true, limitLines = 30))
    }

    @Test
    fun `the collapsed reply is its first lines only`() {
        val text = (1..40).joinToString("\n") { "line $it" }
        val shown = ChatLongReplies.firstLines(text, 15)
        assertEquals(15, ChatLongReplies.lineCount(shown))
        assertTrue(shown.startsWith("line 1\n"))
        assertTrue(shown.endsWith("\nline 15"))
    }

    @Test
    fun `a collapsed reply with CRLF line endings cuts on a line break`() {
        val text = (1..40).joinToString("\r\n") { "line $it" }
        val shown = ChatLongReplies.firstLines(text, 15)
        assertEquals(15, ChatLongReplies.lineCount(shown))
        assertFalse(shown.contains('\r'))
        assertEquals(15, shown.lines().size)
        assertEquals("line 1", shown.lines().first())
        assertEquals("line 15", shown.lines().last())
    }

    @Test
    fun `line counting treats a trailing newline as the end of the last line`() {
        assertEquals(0, ChatLongReplies.lineCount(""))
        assertEquals(1, ChatLongReplies.lineCount("one line"))
        assertEquals(2, ChatLongReplies.lineCount("one\ntwo"))
        assertEquals(2, ChatLongReplies.lineCount("one\ntwo\n"))
    }

    // --- attachment limit ---

    @Test
    fun `the attachment limit clamps to what the composer accepts`() {
        assertEquals(AttachmentSizeLimit.CHOICES, ChatAttachmentLimitPolicy.CHOICES)
        assertEquals(listOf(8, 16, 32, 64, 100), AttachmentSizeLimit.CHOICES)
        assertEquals(100, ChatAttachmentLimitPolicy.fromStored(null))
        assertEquals(100, ChatAttachmentLimitPolicy.fromStored(0))
        assertEquals("a limit chosen before stays", 16, ChatAttachmentLimitPolicy.fromStored(16))
        assertEquals(8, ChatAttachmentLimitPolicy.fromStored(8))
        assertEquals(32, ChatAttachmentLimitPolicy.fromStored(32))
        assertEquals(100, ChatAttachmentLimitPolicy.fromStored(1_000))
    }

    // --- scheduled-job (cron) reports ---

    private fun row(id: String, kind: String?, role: Role = Role.System) = ChatMessage(
        id = id,
        role = role,
        text = "row $id",
        displayKind = kind,
    )

    @Test
    fun `cron reports show when the setting is on and the default is on`() {
        val cron = row("cron", "cron_job")
        val reply = row("reply", null, role = Role.Assistant)
        val rows = listOf(cron, reply)

        // On: the list is the transcript exactly as it arrived.
        assertSame(rows, ChatCronReports.visibleMessages(rows, showCronReports = true))
        // No stored preference reads as on (see the defaults test above),
        // so a fresh install shows cron reports too.
        assertSame(
            rows,
            ChatCronReports.visibleMessages(rows, ChatDeviceSettingsValues.read().cronReports),
        )
    }

    @Test
    fun `cron reports are hidden when the setting is off`() {
        val cron = row("cron", "cron_job")
        val reply = row("reply", null, role = Role.Assistant)
        val rows = listOf(row("before", null, role = Role.User), cron, reply)

        assertEquals(
            listOf(rows[0], reply),
            ChatCronReports.visibleMessages(rows, showCronReports = false),
        )
        assertTrue(ChatCronReports.isCronReport(cron))
        assertFalse(ChatCronReports.isCronReport(reply))
    }

    // --- collapsed cron header label ---

    @Test
    fun `cron header label is the first non-empty line`() {
        assertEquals(
            "Your previous run's output",
            ChatCronReports.headerLabel("Your previous run's output\n\nBody", "Cron job"),
        )
        assertEquals(
            "First line",
            ChatCronReports.headerLabel("\n\n  \nFirst line\nSecond line", "Cron job"),
        )
        assertEquals("Only line", ChatCronReports.headerLabel("Only line", "Cron job"))
    }

    @Test
    fun `cron header label strips leading markdown hashes`() {
        assertEquals(
            "Your previous run's output",
            ChatCronReports.headerLabel("## Your previous run's output\n\nBody", "Cron job"),
        )
        assertEquals(
            "Heading",
            ChatCronReports.headerLabel("  ### Heading  \nBody", "Cron job"),
        )
        assertEquals(
            "NoSpace",
            ChatCronReports.headerLabel("##NoSpace\nBody", "Cron job"),
        )
        // A hashes-only line is empty as a label, so the next line wins.
        assertEquals(
            "Real first line",
            ChatCronReports.headerLabel("##\nReal first line\nBody", "Cron job"),
        )
    }

    @Test
    fun `cron header label falls back when there is no usable line`() {
        assertEquals("Cron job", ChatCronReports.headerLabel("", "Cron job"))
        assertEquals("Cron job", ChatCronReports.headerLabel("   \n\t\n  ", "Cron job"))
        assertEquals("Cron job", ChatCronReports.headerLabel("## \n###", "Cron job"))
        assertEquals("Fallback", ChatCronReports.headerLabel("", "Fallback"))
    }

    @Test
    fun `cron header label handles CRLF and keeps a long first line whole`() {
        assertEquals(
            "Title",
            ChatCronReports.headerLabel("## Title\r\nBody", "Cron job"),
        )
        // No arbitrary character cap: the composable ellipsizes the
        // returned line to one line at its own width.
        val long = "word ".repeat(50).trim()
        assertEquals(long, ChatCronReports.headerLabel("$long\nBody", "Cron job"))
    }

    @Test
    fun `hiding cron reports leaves every other kind untouched in both states`() {
        val kinds = listOf(
            "internal_notification", "hidden", "model_switch", "personality_switch",
            "auto_continue", "async_delegation_complete", "process_complete",
            "steer", "content_refused", null,
        )
        val rows = kinds.mapIndexed { index, kind -> row("row-$index", kind) } +
            row("plain-user", null, role = Role.User)
        val withCron = rows + row("cron", "cron_job")

        assertEquals(withCron, ChatCronReports.visibleMessages(withCron, showCronReports = true))
        assertEquals(rows, ChatCronReports.visibleMessages(withCron, showCronReports = false))
        assertEquals(
            emptyList<ChatMessage>(),
            ChatCronReports.visibleMessages(listOf(row("cron", "cron_job")), showCronReports = false),
        )
    }

    // --- reading saved preferences ---

    @Test
    fun `saved preferences are decoded together`() {
        val values = ChatDeviceSettingsValues.read(
            textSize = "Largest",
            fontStyle = "Serif",
            returnKeySends = true,
            autocorrect = false,
            collapseLongReplies = true,
            longReplyLines = 15,
            attachmentLimitMegabytes = 8,
            stepSummary = "Hidden",
            cronReports = false,
            haptics = false,
        )
        assertEquals(ChatTextSize.Largest, values.textSize)
        assertEquals(ChatFontStyle.Serif, values.fontStyle)
        assertTrue(values.returnKeySends)
        assertFalse(values.autocorrect)
        assertTrue(values.collapseLongReplies)
        assertEquals(15, values.longReplyLines)
        assertEquals(8, values.attachmentLimitMegabytes)
        assertEquals(ChatStepSummary.Hidden, values.stepSummary)
        assertFalse(values.cronReports)
        assertFalse(values.haptics)
    }

    @Test
    fun `a hidden report a search found is shown`() {
        val rows = listOf(row("cron", "cron_job"), row("other", "cron_job"))
        assertEquals(listOf("cron"), ChatCronReports.visibleMessages(rows, showCronReports = false, found = "cron").map { it.id })
    }
}
