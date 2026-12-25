package app.conduit.android.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale

/** Scheduled-job wording and the editor's draft, after iOS CronScheduleTextTests / CronJobDraft. */
class CronTest {

    private val en = Locale.US
    private val toronto = ZoneId.of("America/Toronto")

    /** Newer JDKs put a narrow no-break space before AM/PM; iOS' tests normalise it too. */
    private fun plain(text: String?) = text?.replace(' ', ' ')?.replace(' ', ' ')

    private fun describe(expression: String, locale: Locale = en) = plain(CronScheduleText.describe(expression, locale))

    @Test
    fun `a time of day on common days`() {
        assertEquals("Weekdays at 8:00 AM", describe("0 8 * * 1-5"))
        assertEquals("Daily at 7:30 AM", describe("30 7 * * *"))
        assertEquals("Weekends at 9:00 AM", describe("0 9 * * 0,6"))
        assertEquals("Weekends at 9:00 AM", describe("0 9 * * 6,7"))
        assertEquals("Daily at 9:00 AM", describe("0 9 * * 0-6"))
        assertEquals("Every Monday at 5:45 PM", describe("45 17 * * 1"))
        assertEquals("Every Monday and Thursday at 9:00 AM", describe("0 9 * * 4,1"))
        assertEquals("Every Monday, Wednesday, and Friday at 9:00 AM", describe("0 9 * * 1,3,5"))
        assertEquals("Monthly on day 1 at 8:00 AM", describe("0 8 1 * *"))
    }

    @Test
    fun `repeating schedules`() {
        assertEquals("Every minute", describe("* * * * *"))
        assertEquals("Every minute", describe("*/1 * * * *"))
        assertEquals("Every 15 minutes", describe("*/15 * * * *"))
        assertEquals("Every hour", describe("0 * * * *"))
        assertEquals("Every hour at :15", describe("15 * * * *"))
        assertEquals("Every 2 hours", describe("0 */2 * * *"))
        assertEquals("Every hour", describe("0 */1 * * *"))
    }

    @Test
    fun `patterns it does not cover stay undescribed`() {
        listOf("0 8,20 * * *", "0 8 * 1 *", "*/7 * * * *", "0 8 1-7 * 1", "0 8 * * MON", "0 8 * *", "0 8 * * * 2027", "15 */2 * * *", "61 8 * * *")
            .forEach { assertNull(it, describe(it)) }
    }

    @Test
    fun `times follow the locale`() {
        assertEquals("Weekdays at 08:00", describe("0 8 * * 1-5", Locale.FRANCE))
    }

    @Test
    fun `interval minutes read in words`() {
        assertEquals("Every minute", CronScheduleText.describeInterval(1))
        assertEquals("Every hour", CronScheduleText.describeInterval(60))
        assertEquals("Every day", CronScheduleText.describeInterval(1_440))
        assertEquals("Every 3 days", CronScheduleText.describeInterval(4_320))
        assertEquals("Every 2 hours", CronScheduleText.describeInterval(120))
        assertEquals("Every 45 minutes", CronScheduleText.describeInterval(45))
    }

    @Test
    fun `a job's schedule falls back to Hermes' own wording`() {
        val odd = CronJob(id = "a", schedule = CronSchedule(kind = "cron", expr = "0 8,20 * * *"), scheduleDisplay = "0 8,20 * * *")
        assertEquals("0 8,20 * * *", CronScheduleText.describe(odd, en))
        val plain = CronJob(id = "b", scheduleDisplay = "0 8 * * 1-5")
        assertEquals("Weekdays at 8:00 AM", plain(CronScheduleText.describe(plain, en)))
        assertNull(CronScheduleText.describe(CronJob(id = "c"), en))
    }

    private fun at(text: String) = ZonedDateTime.parse(text).toInstant()

    @Test
    fun `a next run says the day and time rather than in 1 day`() {
        val now = at("2026-10-26T10:00:00-04:00[America/Toronto]") // a Monday
        fun run(date: String) = plain(CronScheduleText.runTimeText(at(date), now, en, toronto))
        assertEquals("in 25 minutes", run("2026-10-26T10:25:00-04:00[America/Toronto]"))
        // Under 90 minutes counts in minutes, as iOS does.
        assertEquals("in 60 minutes", run("2026-10-26T11:00:00-04:00[America/Toronto]"))
        assertEquals("in 2 hours", run("2026-10-26T12:00:00-04:00[America/Toronto]"))
        assertEquals("in 3 hours", run("2026-10-26T12:50:00-04:00[America/Toronto]"))
        assertEquals("tomorrow at 8:00 AM", run("2026-10-27T08:00:00-04:00[America/Toronto]"))
        assertEquals("Thursday 8:00 AM", run("2026-10-29T08:00:00-04:00[America/Toronto]"))
        assertEquals("Nov 9, 8:00 AM", run("2026-11-09T08:00:00-05:00[America/Toronto]"))
        assertEquals("Mar 9, 2027, 8:00 AM", run("2027-03-09T08:00:00-05:00[America/Toronto]"))
        assertEquals("10 minutes ago", run("2026-10-26T09:50:00-04:00[America/Toronto]"))
        assertEquals("3 days ago", run("2026-10-23T10:00:00-04:00[America/Toronto]"))
    }

    @Test
    fun `Hermes timestamps parse`() {
        assertEquals(Instant.parse("2026-12-08T15:00:00Z"), CronScheduleText.parseDate("2026-12-08T15:00:00Z"))
        assertEquals(Instant.parse("2026-12-08T06:00:00Z"), CronScheduleText.parseDate("2026-12-08T15:00:00+09:00"))
        assertEquals(Instant.parse("2026-12-08T20:00:00Z"), CronScheduleText.parseDate("2026-12-08T15:00:00", ZoneId.of("America/Toronto")))
        assertEquals(1_795_700_095L, CronScheduleText.parseDate("1795700095.023")!!.epochSecond)
        assertEquals(Instant.ofEpochSecond(1_795_700_095), CronScheduleText.parseDate("1795700095000"))
        assertNull(CronScheduleText.parseDate("soon"))
    }

    // Jobs

    @Test
    fun `a bare array of jobs is read and sorted by name`() {
        val root = JsonObject(mapOf("_array" to Json.parseToJsonElement(
            """[{"id":"b","name":"Zed","enabled":true,"schedule":{"kind":"interval","minutes":30,"display":"every 30m"}},
                {"id":"a","name":"alpha","enabled":false,"state":"completed"},
                {"name":"no id"}]""",
        )))
        val jobs = CronParse.jobs(root)
        assertEquals(listOf("a", "b"), jobs.map { it.id })
        assertEquals(30, jobs[1].schedule?.minutes)
        assertEquals("Finished", jobs[0].statusLabel)
        assertFalse(jobs[0].isActive)
        assertEquals("Active", jobs[1].statusLabel)
    }

    @Test
    fun `a paused job reads Paused`() {
        val job = CronParse.job(Json.parseToJsonElement("""{"id":"p","enabled":false}"""))!!
        assertEquals("Paused", job.statusLabel)
    }

    @Test
    fun `runs read every answer shape and match their job`() {
        val nested = Json.parseToJsonElement(
            """{"runs":[{"session":{"id":"cron_j1_20261208_080000","title":" ","preview":"Done","last_active":1795700095.5,"model":"m"}}]}""",
        ).jsonObject
        val run = CronParse.runs(nested).single()
        assertEquals("Done", run.displayName)
        assertEquals(1_795_700_095L, run.lastActive)
        assertTrue(run.isRunOf("j1"))
        assertFalse(run.isRunOf("j"))
        assertTrue(run.opensChat)
        val items = Json.parseToJsonElement("""{"items":[{"id":"x","source":"cron_output","job_id":"j2"}]}""").jsonObject
        val out = CronParse.runs(items).single()
        assertTrue(out.isRunOf("j2"))
        assertFalse(out.opensChat)
    }

    // Draft

    @Test
    fun `a schedule draft becomes what Hermes is sent`() {
        assertEquals("0 8 * * 1-5", CronScheduleDraft(hour = 8, minute = 0, days = CronScheduleDraft.WEEKDAYS).scheduleString)
        assertEquals("30 7 * * *", CronScheduleDraft(hour = 7, minute = 30).scheduleString)
        assertEquals("0 9 * * 0,6", CronScheduleDraft(hour = 9, days = CronScheduleDraft.WEEKENDS).scheduleString)
        assertNull(CronScheduleDraft(days = emptySet()).scheduleString)
        assertEquals(
            "every 2h",
            CronScheduleDraft(mode = CronScheduleDraft.Mode.INTERVAL, intervalValue = 2).scheduleString,
        )
        assertEquals("0 9 * * 1", CronScheduleDraft(mode = CronScheduleDraft.Mode.CUSTOM, custom = "  0 9 * * 1 ").scheduleString)
        assertNull(CronScheduleDraft(mode = CronScheduleDraft.Mode.CUSTOM, custom = " ").scheduleString)
        assertEquals(
            "2026-12-08T10:00:00-05:00",
            CronScheduleDraft(
                mode = CronScheduleDraft.Mode.ONCE,
                runAt = Instant.parse("2026-12-08T15:00:42Z"),
                zone = toronto,
            ).scheduleString,
        )
        assertEquals(
            "2026-12-08T15:00:00Z",
            CronScheduleDraft(mode = CronScheduleDraft.Mode.ONCE, runAt = Instant.parse("2026-12-08T15:00:42Z"), zone = ZoneId.of("UTC")).scheduleString,
        )
    }

    @Test
    fun `a typed interval is clamped`() {
        assertEquals(1, CronScheduleDraft.typedInterval("0"))
        assertEquals(999, CronScheduleDraft.typedInterval("5000"))
        assertEquals(12, CronScheduleDraft.typedInterval("012"))
        assertNull(CronScheduleDraft.typedInterval(""))
        assertNull(CronScheduleDraft.typedInterval("ab"))
    }

    @Test
    fun `a job's schedule opens in the editor's shapes`() {
        val interval = CronScheduleDraft.from(CronSchedule(kind = "interval", minutes = 120), null)
        assertEquals(CronScheduleDraft.Mode.INTERVAL, interval.mode)
        assertEquals(CronScheduleDraft.IntervalUnit.HOURS, interval.intervalUnit)
        assertEquals(2, interval.intervalValue)
        val days = CronScheduleDraft.from(CronSchedule(kind = "interval", minutes = 2_880), null)
        assertEquals(CronScheduleDraft.IntervalUnit.DAYS, days.intervalUnit)
        val time = CronScheduleDraft.from(CronSchedule(kind = "cron", expr = "15 6 * * 1-5"), null)
        assertEquals(CronScheduleDraft.Mode.TIME, time.mode)
        assertEquals(6, time.hour)
        assertEquals(15, time.minute)
        assertEquals(CronScheduleDraft.WEEKDAYS, time.days)
        val custom = CronScheduleDraft.from(CronSchedule(kind = "cron", expr = "*/7 * * * *"), null)
        assertEquals(CronScheduleDraft.Mode.CUSTOM, custom.mode)
        assertEquals("*/7 * * * *", custom.scheduleString)
        val once = CronScheduleDraft.from(CronSchedule(kind = "once", runAt = "2026-12-08T15:00:00Z"), null)
        assertEquals(CronScheduleDraft.Mode.ONCE, once.mode)
        assertEquals(Instant.parse("2026-12-08T15:00:00Z"), once.runAt)
    }

    @Test
    fun `create body and edit updates`() {
        val draft = CronJobDraft(name = " Brief ", prompt = " Summarise ", schedule = CronScheduleDraft(hour = 8, days = CronScheduleDraft.WEEKDAYS), deliver = "origin")
        val body = draft.createBody()!!
        assertEquals("""{"name":"Brief","prompt":"Summarise","schedule":"0 8 * * 1-5","deliver":"origin"}""", body.toString())
        assertNull(CronJobDraft(name = "x", prompt = " ").createBody())

        val job = CronJob(id = "j", name = "Brief", prompt = "Summarise", deliver = "local", schedule = CronSchedule(kind = "cron", expr = "0 8 * * 1-5"))
        val original = CronJobDraft.from(job)
        assertEquals("{}", original.updates(original).toString())
        val changed = original.copy(prompt = "Summarise more", schedule = original.schedule.copy(hour = 9), deliver = "telegram")
        assertEquals(
            """{"prompt":"Summarise more","schedule":"0 9 * * 1-5","deliver":"telegram"}""",
            changed.updates(original).toString(),
        )
    }

    @Test
    fun `a script-only job saves without a prompt`() {
        val scriptOnly = CronJobDraft(runsAgent = false, script = "check.sh")
        assertTrue(scriptOnly.canSave)
        assertEquals(
            """{"name":"","prompt":"","schedule":"0 8 * * *","deliver":"local","script":"check.sh","no_agent":true}""",
            scriptOnly.createBody().toString(),
        )
        assertFalse(CronJobDraft(runsAgent = false).canSave)
    }

    @Test
    fun `delivery choices keep a job's own target`() {
        val targets = listOf(CronDeliveryTarget("local", "local"), CronDeliveryTarget("telegram", "Telegram", homeTargetSet = false))
        assertEquals(targets, CronDeliveryTarget.choices(targets, "telegram"))
        assertEquals(targets + CronDeliveryTarget("origin", "origin"), CronDeliveryTarget.choices(targets, "origin"))
        assertEquals(listOf(CronDeliveryTarget("local", "local")), CronDeliveryTarget.choices(emptyList(), ""))
        assertEquals("Save only", CronDeliveryTarget.title("local"))
        assertEquals("Home channel", CronDeliveryTarget.title("origin"))
        assertEquals("Telegram", CronDeliveryTarget.title("telegram", "Telegram"))
        assertEquals("Slack", CronDeliveryTarget.title("slack"))
    }

    // Advanced card

    @Test
    fun `a job's monitor and continuity open in the draft and come back as Hermes stores them`() {
        val job = CronJob(
            id = "j",
            name = "Brief",
            prompt = "Summarise",
            deliver = "local",
            schedule = CronSchedule(kind = "cron", expr = "0 8 * * *"),
            contextFrom = listOf("other", "self"),
            monitorScript = "check.sh",
            monitorUrl = "https://example.com",
        )
        val draft = CronJobDraft.from(job)
        assertTrue(draft.continuity)
        assertEquals(listOf("other"), draft.contextFrom)
        assertEquals(CronMonitorMode.SCRIPT, draft.monitorMode)
        assertEquals("check.sh", draft.monitorScript)
        assertEquals("https://example.com", draft.monitorUrl)
        // Unchanged, an edit sends nothing.
        assertEquals("{}", draft.updates(draft).toString())
    }

    @Test
    fun `a new job's continuity and monitor become the body and one follow-up edit`() {
        val draft = CronJobDraft(
            name = "Brief",
            prompt = "Summarise",
            schedule = CronScheduleDraft(hour = 8),
            continuity = true,
            monitorMode = CronMonitorMode.URL,
            monitorUrl = " https://example.com/feed ",
        )
        assertEquals(
            """{"name":"Brief","prompt":"Summarise","schedule":"0 8 * * *","deliver":"local","context_from":["self"]}""",
            draft.createBody().toString(),
        )
        assertEquals(
            """{"monitor_url":"https://example.com/feed"}""",
            draft.createFollowUpUpdates().toString(),
        )
        // No monitor, no follow-up.
        assertNull(CronJobDraft(name = "B", prompt = "P").createFollowUpUpdates())
    }

    @Test
    fun `an edit carries a changed monitor, run mode and skills`() {
        val job = CronJob(id = "j", name = "Brief", prompt = "Summarise", schedule = CronSchedule(kind = "cron", expr = "0 8 * * *"))
        val original = CronJobDraft.from(job)
        val changed = original.copy(
            monitorMode = CronMonitorMode.SCRIPT,
            monitorScript = " watch.sh ",
            continuity = true,
            skills = listOf("research"),
        )
        assertEquals(
            """{"skills":["research"],"context_from":["self"],"monitor_script":"watch.sh","monitor_url":""}""",
            changed.updates(original).toString(),
        )
        // Turning the monitor off clears both fields.
        assertEquals(
            """{"monitor_script":"","monitor_url":""}""",
            changed.copy(monitorMode = CronMonitorMode.NONE, monitorScript = "").updates(changed).toString(),
        )
        // A script-only job sends no monitor at all (Hermes refuses that pairing).
        val scriptOnly = changed.copy(runsAgent = false, monitorMode = CronMonitorMode.SCRIPT)
        assertEquals(
            """{"no_agent":true,"monitor_script":"","monitor_url":""}""",
            scriptOnly.updates(changed).toString(),
        )
        assertNull(scriptOnly.createFollowUpUpdates())
    }

    // Scheduled-job Inbox delivery target helpers

    @Test
    fun `CronDeliveryTarget injects Inbox after local when available`() {
        val base = listOf(
            CronDeliveryTarget("local", "local"),
            CronDeliveryTarget("telegram", "Telegram"),
        )
        assertEquals(
            listOf("local", "inbox", "telegram"),
            CronDeliveryTarget.withInbox(base, available = true).map { it.id },
        )
        // No-op when unavailable or already present.
        assertEquals(base, CronDeliveryTarget.withInbox(base, available = false))
        val withInbox = CronDeliveryTarget.withInbox(base, available = true)
        assertEquals(withInbox, CronDeliveryTarget.withInbox(withInbox, available = true))
        // Appends when local is absent.
        assertEquals(
            listOf("telegram", "inbox"),
            CronDeliveryTarget.withInbox(listOf(CronDeliveryTarget("telegram", "Telegram")), available = true).map { it.id },
        )
    }

    @Test
    fun `CronDeliveryTarget whenInboxAnswers seeds local and inbox when targets were empty`() {
        assertEquals(
            listOf("local", "inbox"),
            CronDeliveryTarget.whenInboxAnswers(emptyList(), HermesInboxAvailability.AVAILABLE).map { it.id },
        )
        // Choices built from fallback targets keep "Save only" (local) first even for non-local/script-only jobs.
        val fallback = CronDeliveryTarget.whenInboxAnswers(emptyList(), HermesInboxAvailability.AVAILABLE)
        assertEquals(
            listOf("local", "telegram"),
            CronDeliveryTarget.choices(fallback, current = "telegram", runsAgent = false).map { it.id },
        )
        assertTrue(CronDeliveryTarget.whenInboxAnswers(emptyList(), HermesInboxAvailability.UNKNOWN).isEmpty())
        assertTrue(CronDeliveryTarget.whenInboxAnswers(emptyList(), HermesInboxAvailability.UNSUPPORTED).isEmpty())
    }

    @Test
    fun `CronDeliveryTarget hides and strips inbox for script-only jobs`() {
        val targets = listOf(
            CronDeliveryTarget("local", "local"),
            CronDeliveryTarget("inbox", "inbox"),
            CronDeliveryTarget("telegram", "Telegram"),
        )
        assertEquals(
            listOf("local", "telegram"),
            CronDeliveryTarget.choices(targets, current = "local", runsAgent = false).map { it.id },
        )
        // Keeps inbox if the job currently uses it.
        assertEquals(
            listOf("local", "inbox", "telegram"),
            CronDeliveryTarget.choices(targets, current = "inbox", runsAgent = false).map { it.id },
        )
        assertEquals("local", CronDeliveryTarget.deliverForRunMode("inbox", runsAgent = false))
        assertEquals("telegram", CronDeliveryTarget.deliverForRunMode("inbox,telegram", runsAgent = false))
        assertEquals("inbox", CronDeliveryTarget.deliverForRunMode("inbox", runsAgent = true))
    }

    @Test
    fun `CronDeliveryTarget formats Inbox, Save only, Home channel, and multi-target strings`() {
        assertEquals("Inbox", CronDeliveryTarget.title("inbox"))
        assertEquals("Save only", CronDeliveryTarget.title("local"))
        assertEquals("Home channel", CronDeliveryTarget.title("origin"))
        assertEquals("Save only", CronDeliveryTarget.titleForDeliver(null))
        assertEquals("Inbox", CronDeliveryTarget.titleForDeliver("inbox"))
        assertEquals("Home channel", CronDeliveryTarget.titleForDeliver("origin"))
        assertEquals("Inbox, telegram", CronDeliveryTarget.titleForDeliver("inbox,telegram"))
    }

    @Test
    fun `a script run's document gives what the script printed`() {
        val header = "# Cron Job: weight\n\n**Job ID:** j1\n**Run Time:** 2026-12-23 07:00:17\n**Mode:** no_agent (script)\n"
        assertEquals("{\"a\":1}\n\n---\n\nend", CronParse.scriptOutput("$header\n---\n\n{\"a\":1}\n\n---\n\nend\n"))
        assertEquals("line", CronParse.scriptOutput("$header\n---\n\nline\n".replace("\n", "\r\n")))
        val silent = "$header**Status:** silent (empty output)\n"
        val failed = "$header**Status:** script failed\n\nboom\n"
        assertNull(CronParse.scriptOutput(silent))
        assertNull(CronParse.scriptOutput(failed))
        assertTrue(CronParse.scriptFailed(failed))
        // What a script prints never counts as Hermes' own verdict.
        assertFalse(CronParse.scriptFailed("$header\n---\n\nx\n**Status:** script failed\n"))
        assertFalse(CronParse.scriptFailed(silent))
    }
}
