package app.conduit.android.ui

import app.conduit.android.data.*
import app.conduit.android.proto.Parse
import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ScheduledReportTest {
    private val note = "[Cron job \"Daily\" report: shown in the chat, no reply asked for]\r\n\r\n# Plan\n- Walk"

    @Test fun onlyCompletedReports() {
        assertEquals(ScheduledReport("Daily", "# Plan\n- Walk"), scheduledReport("internal_notification", note))
        assertEquals("The \"big\" one", scheduledReport("internal_notification", note.replace("Daily", "The \"big\" one"))?.name)
        assertNull(scheduledReport("cron_job", note))
        assertNull(scheduledReport(null, note))
        assertNull(scheduledReport("internal_notification", "Failed"))
        assertNull(scheduledReport("internal_notification", note.substringBefore('\r')))
    }

    @Test fun consecutiveReportsStaySeparateAndVisible() {
        val rows = Parse.transcript(buildJsonArray {
            for (id in 1..2) addJsonObject {
                put("role", "user")
                put("id", id)
                put("display_kind", "internal_notification")
                put("content", note.replace("Daily", "Job $id"))
            }
        })
        assertEquals(listOf("Job 1", "Job 2"), rows.map { scheduledReport(it.displayKind, it.text)?.name })
        assertEquals(rows, ChatCronReports.visibleMessages(rows, true))
        assertEquals(rows, ChatCronReports.visibleMessages(rows, false))
        assertEquals(false, ChatDeviceSettingsValues.read().openReportsInFull)
        assertEquals(true, ChatDeviceSettingsValues.read(openReportsInFull = true).openReportsInFull)
    }

    @Test fun foldedPreviewKeepsTheFullMarkdownForExpansion() {
        val report = scheduledReport("internal_notification", note + "\n1\n2\n3\n4\n5")!!
        assertEquals("Plan\nWalk\n1\n2\n3\n4", report.preview)
        assertEquals("# Plan\n- Walk\n1\n2\n3\n4\n5", report.body)
    }

    @Test fun fileReferencesShowNamesWithoutMakingHostPathsReadableOrQuotable() {
        val files = "@file:\"/demo/week one.pdf\"\n- @image:`/demo/plot.png`\nMEDIA:/demo/voice.wav"
        val report = scheduledReport("internal_notification", note.substringBefore('\r') + "\n" + files)!!
        assertEquals("`week one.pdf`\n`plot.png`\n`voice.wav`", report.body)
        for (surface in listOf(report.preview, report.quote)) {
            assertEquals(false, surface.contains("/demo/"))
        }
        val example = "```text\n@file:example.pdf\n```"
        assertEquals(example, scheduledReport("internal_notification", note.substringBefore('\r') + "\n" + example)?.body)
    }

    @Test fun textThatIsNotOneFileReferenceStaysAsWritten() {
        for (line in listOf(
            "MEDIA: Coverage in WSJ/FT today",
            "MEDIA: WSJ/FT",
            "@file:/demo/a.pdf @file:/demo/b.pdf",
            "@file:`/demo/a.pdf` @file:`/demo/b.pdf`",
        )) assertEquals(line, scheduledReport("internal_notification", note.substringBefore('\r') + "\n" + line)?.body)
        val files = "```x```\n@file:`/demo/report #3?.pdf`"
        assertEquals("```x```\n`report #3?.pdf`", scheduledReport("internal_notification", note.substringBefore('\r') + "\n" + files)?.body)
    }
}
