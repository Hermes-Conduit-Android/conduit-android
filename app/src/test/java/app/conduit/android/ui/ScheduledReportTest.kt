package app.conduit.android.ui

import app.conduit.android.data.*
import app.conduit.android.proto.Parse
import app.conduit.android.proto.Role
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

    /** The first lines iOS `testAReportTheBotActsOnReadsAsTheTurnsTrigger` reads, and those it refuses. */
    @Test fun aReportTheBotActsOnIsRecognised() {
        fun parse(text: String) = scheduledReport("internal_notification", text)
        val wrapper = "scheduled job, not the user. Review it, act on anything that needs action, and summarize for the chat."
        assertEquals(
            ScheduledReport("Proposals", "id: 1\nchoices: 2", acted = true),
            parse("[Cronjob \"Proposals\" output — $wrapper]\r\n\r\nid: 1\r\nchoices: 2"),
        )
        for (name in listOf("Feed \"Rex\" at noon", "Daily \"output\" check")) {
            assertEquals(name, parse("[Cronjob \"$name\" output — $wrapper]\n\nDone")?.name)
        }
        val quoting = "[Cronjob \"Deploys\" output — Check \"git status\" output, summarize [briefly].]\n\nclean"
        assertEquals(ScheduledReport("Deploys", "clean", acted = true), parse(quoting))
        assertEquals(ScheduledReport("Plain", "ok", acted = true), parse("[Cronjob \"Plain\" output]\nok"))
        assertEquals(ScheduledReport("Plain", "", acted = true), parse("[Cronjob \"Plain\" output]"))
        for (line in listOf(
            "[Cronjob \"\" output — $wrapper]\n\nx",
            "[Cronjob \"x\" outputs]\nx",
            "[Cronjob \"x\" output — scheduled job,\nnot the user.]\n\nx",
            "[Cronjob \"x\" output — $wrapper] Review it.\n\nx",
            "[Cronjob \"x\" output] ok",
        )) assertNull(line, parse(line))
        assertEquals(false, parse(note)?.acted)
    }

    @Test fun aReportTheBotActsOnStaysAboveItsReplyWhateverTheSetting() {
        val turn = "[Cronjob \"Stock check\" output — scheduled job.]\r\n\r\nTwo items low."
        val rows = Parse.transcript(buildJsonArray {
            for (kind in listOf("internal_notification", "cron_job", null)) {
                addJsonObject {
                    put("role", "user")
                    put("content", turn)
                    kind?.let { put("display_kind", it) }
                }
                addJsonObject { put("role", "assistant"); put("content", "Shall I reorder?") }
            }
        })
        assertEquals(6, rows.size)
        for ((row, reply) in rows.chunked(2)) {
            assertEquals("internal_notification", row.displayKind)
            assertEquals(true, scheduledReport(row.displayKind, row.text)?.acted)
            assertEquals("Shall I reorder?", reply.text)
        }
        assertEquals(rows, ChatCronReports.visibleMessages(rows, false))
        // Words after the wrapper are a person quoting it, as on iOS.
        val quoted = Parse.transcript(buildJsonArray { addJsonObject { put("role", "user"); put("content", "[Cronjob \"x\" output] what is this?") } })
        assertEquals(Role.User, quoted.single().role)
    }

    @Test fun deliveredPicturesAreDrawnOnlyInTheOpenReport() {
        val files = "- @image:`/demo/week plan.png`\nMEDIA:/demo/b.jpg\n@file:/demo/a.pdf\n@image:~/c.png\nMEDIA:/demo/clip.mp4\nSee @image:/demo/d.png now"
        val report = scheduledReport("internal_notification", note.substringBefore('\r') + "\n" + files)!!
        assertEquals(
            "![week plan.png](</demo/week plan.png>)\n![b.jpg](</demo/b.jpg>)\n`a.pdf`\n`c.png`\n`clip.mp4`\nSee @image:/demo/d.png now",
            report.shown,
        )
        assertEquals("week plan.png\nb.jpg\na.pdf\nc.png\nclip.mp4\nSee @image:/demo/d.png now", report.preview)
        assertEquals("`a.png?x=1`\n`b.png#c.png`", scheduledReport("internal_notification", note.substringBefore('\r') + "\n@image:/demo/a.png?x=1\n@image:/demo/b.png#c.png")?.shown)
        val example = "```\n@image:/demo/a.png\n```"
        assertEquals(example, scheduledReport("internal_notification", note.substringBefore('\r') + "\n" + example)?.shown)
    }

    @Test fun theFoldedPreviewNamesPicturesWhereverTheirTagIs() {
        val lines = "MEDIA:/demo/week plan.png\nSunny: MEDIA:/demo/a.png\n![Rain](MEDIA:/demo/b.png)\nMEDIA:/demo/c.png MEDIA:C:\\demo\\d.png"
        val report = scheduledReport("internal_notification", note.substringBefore('\r') + "\n" + lines)!!
        assertEquals("week plan.png\nSunny: a.png\nRain\nc.png d.png", report.preview)
        assertEquals(lines, report.shown)
    }
}
