package app.conduit.android.data

import app.conduit.android.data.tr
import app.conduit.android.data.trf
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.time.temporal.WeekFields
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Hermes' scheduled (cron) jobs, ported from iOS `CronJob`, `CronSchedule`
 * and `CronRun` (`Conduit/Models/Models.swift:1375-1640`). Every field is read
 * leniently, so one odd field never costs a job its place in the list.
 */
data class CronSchedule(
    val display: String? = null,
    val expr: String? = null,
    val kind: String? = null,
    val minutes: Int? = null,
    val runAt: String? = null,
)

data class CronJob(
    val id: String,
    val name: String? = null,
    val prompt: String? = null,
    val enabled: Boolean = true,
    val deliver: String? = null,
    val lastError: String? = null,
    val lastRunAt: String? = null,
    val nextRunAt: String? = null,
    val noAgent: Boolean? = null,
    val schedule: CronSchedule? = null,
    val scheduleDisplay: String? = null,
    val script: String? = null,
    val skills: List<String> = emptyList(),
    /** Job ids whose latest output joins this run; "self" is continuity (the job's own previous output). */
    val contextFrom: List<String> = emptyList(),
    /** A cheap monitor run first each tick; its unchanged output suppresses the agent run. */
    val monitorScript: String? = null,
    /** A URL checked first each tick, as [monitorScript] checks a script. */
    val monitorUrl: String? = null,
    val state: String? = null,
    val model: String? = null,
    val provider: String? = null,
) {
    val displayName: String get() = name ?: id

    /** A finished one-shot job will not run again, even if the record still reads enabled. */
    val isFinished: Boolean get() = state?.lowercase() == COMPLETED_STATE

    /** Whether the job will run on its own: enabled and not finished. */
    val isActive: Boolean get() = enabled && !isFinished

    /** The Cron row's badge: Finished, Active or Paused. */
    val statusLabel: String
        get() = when {
            isFinished -> tr("Finished")
            isActive -> tr("Active")
            else -> tr("Paused")
        }

    companion object {
        const val COMPLETED_STATE = "completed"
    }
}

/** A Cron job action; [path] is the dashboard API path segment (iOS `CronJobAction`). */
enum class CronJobAction(val path: String) { PAUSE("pause"), RESUME("resume"), TRIGGER("trigger") }

data class CronRun(
    val id: String,
    val lastActive: Long?,
    val model: String?,
    val preview: String?,
    val profile: String?,
    val startedAt: Long?,
    val title: String?,
    val jobId: String?,
    val source: String?,
    /** The scheduler's execution this run is (`cron_execution_id`), when Hermes names one. */
    val executionId: String? = null,
    /** What its notification came to, when the notifier has a record ([CronPushOutcome.merged]). */
    val pushOutcome: CronPushOutcome? = null,
    /** Still running, so it has no final answer yet. */
    val isActive: Boolean = false,
    /** Hermes says it failed; older ones don't, see [CronParse.scriptFailed]. */
    val failed: Boolean = false,
) {
    /** The run's name: its title, else its preview, else its id. A blank one is no name. */
    val displayName: String
        get() = listOf(title, preview).firstNotNullOfOrNull { it?.trim()?.takeIf(String::isNotEmpty) } ?: id

    /** When the run happened: the last activity, or the start; a millisecond epoch is read as one. */
    fun timeLabel(locale: Locale = formattingLocale(), zone: ZoneId = ZoneId.systemDefault()): String {
        val raw = (lastActive ?: startedAt)?.takeIf { it > 0 } ?: return ""
        val seconds = if (raw > 10_000_000_000L) raw / 1000 else raw
        val at = Instant.ofEpochSecond(seconds).atZone(zone)
        return DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT).withLocale(locale).format(at)
    }

    /**
     * Whether this is a run of [job] (iOS `isRun(ofJob:)`): the job the gateway
     * names, else Hermes' run session id `cron_<job id>_<YYYYMMDD>_<HHMMSS>`.
     */
    fun isRunOf(job: String): Boolean {
        if (!jobId.isNullOrEmpty()) return jobId == job
        val prefix = "cron_${job}_"
        if (job.isEmpty() || !id.startsWith(prefix)) return false
        val stamp = id.removePrefix(prefix).split("_")
        return stamp.map { it.length } == listOf(8, 6) && stamp.all { part -> part.all { it in '0'..'9' } }
    }

    /**
     * Whether the run has a chat to open (iOS `opensChat`): an agent run
     * (`source` "cron"), or a row that doesn't say. A `cron_output` row has
     * only its output document.
     */
    val opensChat: Boolean
        get() {
            val s = source?.trim()
            return s.isNullOrEmpty() || s == "cron"
        }
}

object CronParse {

    fun job(element: JsonElement?): CronJob? {
        val o = element as? JsonObject ?: return null
        val id = text(o["id"])?.takeIf { it.isNotEmpty() } ?: return null
        return CronJob(
            id = id,
            name = text(o["name"]),
            prompt = text(o["prompt"]),
            enabled = bool(o["enabled"]) ?: true,
            deliver = text(o["deliver"]),
            lastError = text(o["last_error"]),
            lastRunAt = text(o["last_run_at"]),
            nextRunAt = text(o["next_run_at"]),
            noAgent = bool(o["no_agent"]),
            schedule = schedule(o["schedule"]),
            scheduleDisplay = text(o["schedule_display"]),
            script = text(o["script"]),
            skills = (o["skills"] as? JsonArray).orEmpty().mapNotNull(::text),
            contextFrom = (o["context_from"] as? JsonArray).orEmpty().mapNotNull(::text),
            monitorScript = text(o["monitor_script"]),
            monitorUrl = text(o["monitor_url"]),
            state = text(o["state"]),
            model = text(o["model"]),
            provider = text(o["provider"]),
        )
    }

    /** A schedule object; a bare string is Hermes' display text. */
    fun schedule(element: JsonElement?): CronSchedule? {
        if (element is JsonPrimitive && element !is JsonNull) return CronSchedule(display = element.contentOrNull)
        val o = element as? JsonObject ?: return null
        return CronSchedule(
            display = text(o["display"]),
            expr = text(o["expr"]),
            kind = text(o["kind"]),
            minutes = number(o["minutes"])?.roundToInt(),
            runAt = text(o["run_at"]),
        )
    }

    /** `GET /api/cron/jobs`: a bare array (as `_array`) or `{jobs: [...]}`; sorted by name like iOS. */
    fun jobs(root: JsonObject): List<CronJob> {
        val values = (root["_array"] as? JsonArray) ?: (root["jobs"] as? JsonArray) ?: JsonArray(emptyList())
        return values.mapNotNull(::job).sortedBy { it.displayName.lowercase() }
    }

    /** A write's answer: the job itself, or under `job`. */
    fun writtenJob(root: JsonObject): CronJob? = job(root["job"] ?: root)

    /** Every shape the runs answer comes in (iOS `cronRunValues`). */
    fun runs(root: JsonObject): List<CronRun> {
        val values: List<JsonElement> = (root["runs"] as? JsonArray)
            ?: (root["items"] as? JsonArray)
            ?: (root["_array"] as? JsonArray)
            ?: (root["data"] as? JsonArray)
            ?: ((root["data"] as? JsonObject)?.let { (it["runs"] as? JsonArray) ?: (it["items"] as? JsonArray) })
            ?: ((root["runs"] as? JsonObject)?.let { (it["items"] as? JsonArray) ?: (it["results"] as? JsonArray) })
            ?: emptyList()
        return values.mapNotNull(::run)
    }

    fun run(element: JsonElement?): CronRun? {
        val raw = element as? JsonObject ?: return null
        val o = raw["session"] as? JsonObject ?: raw
        val id = text(o["id"] ?: o["session_id"] ?: o["run_id"])?.takeIf { it.isNotEmpty() } ?: return null
        fun nonBlank(e: JsonElement?): String? = (e as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
        return CronRun(
            id = id,
            lastActive = long(o["last_active"] ?: o["lastActive"]),
            model = text(o["model"]),
            preview = nonBlank(o["preview"]) ?: nonBlank(o["summary"]),
            profile = text(o["profile"]),
            startedAt = long(o["started_at"] ?: o["startedAt"]),
            title = nonBlank(o["title"]) ?: nonBlank(o["name"]),
            jobId = listOf("job_id", "cron_job_id").firstNotNullOfOrNull { key ->
                (o[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotEmpty() }
            },
            source = text(o["source"]) ?: text(raw["source"]),
            executionId = text(o["cron_execution_id"])?.takeIf { it.isNotEmpty() }
                ?: text(raw["cron_execution_id"])?.takeIf { it.isNotEmpty() },
            isActive = bool(o["is_active"]) ?: false,
            // An agent run carries the verdict; a script run has it only in its title.
            failed = (o["execution_outcome"] as? JsonObject)?.let { text(it["status"]) } == "failed" ||
                (text(o["source"]) == "cron_output" && text(o["title"]).orEmpty().startsWith("FAILED")),
        )
    }

    private const val SCRIPT_BODY = "**Mode:** no_agent (script)\n\n---\n\n"
    private const val SCRIPT_FAILED = "\n**Status:** script failed\n"

    /**
     * What a script-only job printed, from the document Hermes keeps of the
     * run (`_run_no_agent_job` in its scheduler), or null when it printed
     * nothing or failed.
     */
    fun scriptOutput(document: String): String? =
        document.replace("\r\n", "\n").substringAfter(SCRIPT_BODY, "").trim().ifEmpty { null }

    fun scriptFailed(document: String): Boolean =
        SCRIPT_FAILED in document.replace("\r\n", "\n").substringBefore(SCRIPT_BODY)

    /** `GET /api/cron/delivery-targets`. */
    fun deliveryTargets(root: JsonObject): List<CronDeliveryTarget> =
        (root["targets"] as? JsonArray).orEmpty().mapNotNull { element ->
            val o = element as? JsonObject ?: return@mapNotNull null
            val id = text(o["id"])?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            CronDeliveryTarget(id, text(o["name"])?.takeIf { it.isNotEmpty() } ?: id, bool(o["home_target_set"]) ?: true)
        }

    /**
     * `GET /api/cron/blueprints`: Hermes' ready-made jobs, in its order
     * (iOS `CronBlueprint.init?(_:)`). A field of an unknown type is
     * dropped, and a repeated field name keeps its first, so the form's
     * identities stay unique.
     */
    fun blueprints(root: JsonObject): List<CronBlueprint> =
        (root["blueprints"] as? JsonArray).orEmpty().mapNotNull { element ->
            val o = element as? JsonObject ?: return@mapNotNull null
            val key = text(o["key"])?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val seenFieldNames = mutableSetOf<String>()
            val fields = (o["fields"] as? JsonArray).orEmpty().map { raw ->
                val field = raw as? JsonObject
                val name = field?.let { text(it["name"]) }
                val kind = field?.let { f -> CronBlueprint.Kind.entries.firstOrNull { it.wire == text(f["type"]) } }
                if (field == null || name == null || kind == null || !seenFieldNames.add(name)) {
                    null
                } else {
                    CronBlueprint.Field(
                        name = name,
                        kind = kind,
                        label = text(field["label"])?.takeIf { it.isNotEmpty() } ?: name,
                        defaultValue = text(field["default"]).orEmpty(),
                        options = (field["options"] as? JsonArray).orEmpty()
                            .map { text(it).orEmpty() }
                            .filter { it.isNotEmpty() },
                        optional = bool(field["optional"]) ?: false,
                        help = text(field["help"]) ?: "",
                    )
                }
            }.filterNotNull()
            CronBlueprint(
                key = key,
                title = text(o["title"])?.takeIf { it.isNotEmpty() } ?: key,
                summary = text(o["description"]) ?: "",
                category = text(o["category"]) ?: "",
                scheduleText = text(o["scheduleHuman"]) ?: "",
                fields = fields,
            )
        }

    private fun text(e: JsonElement?): String? {
        val p = e as? JsonPrimitive ?: return null
        if (p is JsonNull) return null
        return p.contentOrNull
    }

    private fun bool(e: JsonElement?): Boolean? = (e as? JsonPrimitive)?.takeIf { it !is JsonNull }?.booleanOrNull

    private fun number(e: JsonElement?): Double? = (e as? JsonPrimitive)?.takeIf { it !is JsonNull }?.doubleOrNull

    /** Hermes writes epochs as floats (1795700095.023133); a float truncates. */
    private fun long(e: JsonElement?): Long? {
        val p = e as? JsonPrimitive ?: return null
        if (p is JsonNull) return null
        p.contentOrNull?.toLongOrNull()?.let { return it }
        val d = p.doubleOrNull ?: return null
        return if (d.isFinite()) d.toLong() else null
    }
}

/** Where a job's output goes: `local` (saved only), `inbox`, or a connected platform's home channel. */
data class CronDeliveryTarget(val id: String, val name: String, val homeTargetSet: Boolean = true) {
    companion object {
        const val INBOX_ID = "inbox"
        private val DEFAULT_LOCAL = listOf(CronDeliveryTarget("local", "local"))

        /** Inserts `inbox` right after `local` (or at the end) when the server supports Inbox. */
        fun withInbox(targets: List<CronDeliveryTarget>, available: Boolean): List<CronDeliveryTarget> {
            if (!available || targets.any { it.id == INBOX_ID }) return targets
            val afterLocal = targets.indexOfFirst { it.id == "local" }.let { if (it >= 0) it + 1 else targets.size }
            return targets.toMutableList().apply { add(afterLocal, CronDeliveryTarget(INBOX_ID, INBOX_ID)) }
        }

        /** Updates an open sheet's targets once Inbox availability resolves to [HermesInboxAvailability.AVAILABLE]. */
        fun whenInboxAnswers(targets: List<CronDeliveryTarget>, availability: HermesInboxAvailability): List<CronDeliveryTarget> =
            if (availability == HermesInboxAvailability.AVAILABLE) withInbox(targets.ifEmpty { DEFAULT_LOCAL }, available = true) else targets

        /** Picker choices: Hermes' targets plus [current] when unlisted; script-only jobs omit `inbox` unless already selected. */
        fun choices(targets: List<CronDeliveryTarget>, current: String, runsAgent: Boolean = true): List<CronDeliveryTarget> {
            val base = targets.ifEmpty { DEFAULT_LOCAL }
            val listed = if (runsAgent) base else base.filterNot { it.id == INBOX_ID && it.id != current }
            return if (current.isEmpty() || listed.any { it.id == current }) listed else listed + CronDeliveryTarget(current, current)
        }

        /** Strips `inbox` when switching a job to script-only, preserving other comma-separated targets. */
        fun deliverForRunMode(deliver: String, runsAgent: Boolean): String {
            if (runsAgent) return deliver
            val parts = deliver.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            if (parts.none { it.equals(INBOX_ID, ignoreCase = true) }) return deliver
            return parts.filterNot { it.equals(INBOX_ID, ignoreCase = true) }.joinToString(",").ifEmpty { "local" }
        }

        /** A target's name in the pickers (iOS `title(id:name:)`). */
        fun title(id: String, name: String? = null): String = when (id) {
            "local" -> tr("Save only")
            "origin" -> tr("Home channel")
            INBOX_ID -> tr("Inbox")
            else -> if (!name.isNullOrEmpty() && name != id) name else id.replaceFirstChar { it.uppercase() }
        }

        /** Formats a job's `deliver` string for the detail view (matching iOS `CronDeliveryTarget.title(deliver:)`). */
        fun titleForDeliver(deliver: String?): String = deliver.orEmpty()
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString(", ") { token ->
                val lower = token.lowercase()
                if (lower == "local" || lower == "origin" || lower == INBOX_ID) title(lower) else token
            }
            .ifEmpty { title("local") }
    }
}

/**
 * iOS `AppLanguage.formattingLocale` (AppLanguage.swift:253-267): dates and
 * times follow the app language (Settings > Appearance > App language), else
 * the phone's locale when Conduit ships its language, else English, never
 * mixed into a sentence in another language. See [AppLanguages.formattingLocale].
 */
fun formattingLocale(device: Locale = Locale.getDefault()): Locale =
    AppLanguages.formattingLocale(AppLanguages.selection, device)

/**
 * Cron wording, ported from iOS `CronScheduleText`
 * (`Conduit/Models/CronScheduleText.swift`): a schedule in plain words
 * ("Weekdays at 8:00 AM") instead of the cron expression Hermes keeps, and
 * a next run that says "Monday 8:00 AM" rather than "in 1 day".
 *
 * Not ported: the profile-zone label iOS appends to a wall-clock schedule
 * (`ProfileTimeZone.scheduleZoneLabel`), and locale list formatting (day
 * names join in English: "Monday, Wednesday, and Friday").
 */
object CronScheduleText {

    fun describe(job: CronJob, locale: Locale = formattingLocale()): String? {
        job.schedule?.let { schedule -> describe(schedule, locale)?.let { return it } }
        val display = job.scheduleDisplay ?: job.schedule?.display ?: job.schedule?.expr ?: return null
        // An older Hermes sends only the display text, which for a cron job is the expression itself.
        return describe(display, locale) ?: display
    }

    fun describe(schedule: CronSchedule, locale: Locale = formattingLocale(), zone: ZoneId = ZoneId.systemDefault()): String? {
        when (schedule.kind?.lowercase()) {
            "interval" -> schedule.minutes?.takeIf { it > 0 }?.let { return describeInterval(it) }
            "once" -> schedule.runAt?.let { raw ->
                parseDate(raw, zone)?.let { return trf("Once, %s", absoluteDateText(it, locale, zone)) }
            }
            else -> (schedule.expr ?: schedule.display)?.let { expr -> describe(expr, locale)?.let { return it } }
        }
        return null
    }

    /** Hermes' "every N minutes" schedules. */
    fun describeInterval(minutes: Int): String = when {
        minutes == 1 -> tr("Every minute")
        minutes == 60 -> tr("Every hour")
        minutes == 1_440 -> tr("Every day")
        minutes % 1_440 == 0 -> trf("Every %s days", minutes / 1_440)
        minutes % 60 == 0 -> trf("Every %s hours", minutes / 60)
        else -> trf("Every %s minutes", minutes)
    }

    /**
     * A five-field cron expression in words, or null for a pattern this
     * doesn't cover (several hours, ranges of days of the month, steps that
     * don't divide evenly…). The time is the schedule's wall clock.
     */
    fun describe(expression: String, locale: Locale = formattingLocale()): String? {
        val fields = expression.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (fields.size != 5) return null
        val (minute, hour, dayOfMonth, month, dayOfWeek) = fields
        if (month != "*") return null

        if (hour == "*" && dayOfMonth == "*" && dayOfWeek == "*") {
            if (minute == "*") return tr("Every minute")
            step(minute)?.let { if (60 % it == 0) return if (it == 1) tr("Every minute") else describeInterval(it) }
            val value = minute.toIntOrNull()
            if (value != null && value in 0..59) {
                if (value == 0) return tr("Every hour")
                return trf("Every hour at :%s", value.toString().padStart(2, '0'))
            }
            return null
        }
        val hourStep = step(hour)
        if (hourStep != null && 24 % hourStep == 0 && minute.toIntOrNull() == 0 && dayOfMonth == "*" && dayOfWeek == "*") {
            return if (hourStep == 1) tr("Every hour") else describeInterval(hourStep * 60)
        }

        val minuteValue = minute.toIntOrNull()?.takeIf { it in 0..59 } ?: return null
        val hourValue = hour.toIntOrNull()?.takeIf { it in 0..23 } ?: return null
        val time = timeText(hourValue, minuteValue, locale)

        if (dayOfMonth == "*") {
            if (dayOfWeek == "*") return trf("Daily at %s", time)
            val days = weekdays(dayOfWeek) ?: return null
            return when (days) {
                (1..5).toSet() -> trf("Weekdays at %s", time)
                setOf(0, 6) -> trf("Weekends at %s", time)
                (0..6).toSet() -> trf("Daily at %s", time)
                else -> trf("Every %s at %s", weekdayNames(days, locale), time)
            }
        }
        if (dayOfWeek == "*") {
            val day = dayOfMonth.toIntOrNull()
            if (day != null && day in 1..31) return trf("Monthly on day %s at %s", day, time)
        }
        return null
    }

    /** A step field, "star slash N" (or "0/N"), as N. */
    private fun step(field: String): Int? {
        val parts = field.split("/")
        if (parts.size != 2 || (parts[0] != "*" && parts[0] != "0")) return null
        return parts[1].toIntOrNull()?.takeIf { it > 0 }
    }

    /**
     * The days a day-of-week field names, Sunday as 0 (cron's 7 too), or null
     * when it uses something other than numbers, lists and ranges.
     */
    fun weekdays(field: String): Set<Int>? {
        val days = mutableSetOf<Int>()
        for (item in field.split(",").filter { it.isNotEmpty() }) {
            val bounds = item.split("-")
            when (bounds.size) {
                1 -> {
                    val day = bounds[0].toIntOrNull()?.takeIf { it in 0..7 } ?: return null
                    days += day % 7
                }
                2 -> {
                    val start = bounds[0].toIntOrNull()?.takeIf { it in 0..7 } ?: return null
                    val end = bounds[1].toIntOrNull()?.takeIf { it in 0..7 } ?: return null
                    if (start > end) return null
                    for (day in start..end) days += day % 7
                }
                else -> return null
            }
        }
        return days.ifEmpty { null }
    }

    /** Cron Sunday-as-0 to [DayOfWeek]. */
    private fun dayOfWeek(cronDay: Int): DayOfWeek = if (cronDay == 0) DayOfWeek.SUNDAY else DayOfWeek.of(cronDay)

    private fun weekdayNames(days: Set<Int>, locale: Locale): String {
        val first = WeekFields.of(locale).firstDayOfWeek
        val ordered = (0..6).map { first.plus(it.toLong()) }
        val wanted = days.map(::dayOfWeek).toSet()
        val names = ordered.filter { it in wanted }.map { it.getDisplayName(TextStyle.FULL, locale) }
        return when (names.size) {
            1 -> names[0]
            2 -> "${names[0]} and ${names[1]}"
            else -> names.dropLast(1).joinToString(", ") + ", and " + names.last()
        }
    }

    private fun timeText(hour: Int, minute: Int, locale: Locale): String =
        DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale)
            .format(java.time.LocalTime.of(hour, minute))

    // Next run

    /** Runs nearer than this read as "in 3 hours"; later ones as a day and time. */
    const val RELATIVE_HORIZON_SECONDS = 20L * 60 * 60

    /**
     * When a run happens, for "Next run …": "in 25 minutes", "in 3 hours",
     * "tomorrow at 8:00 AM", "Monday 8:00 AM", "Oct 27, 8:00 AM".
     */
    fun runTimeText(
        date: Instant,
        now: Instant = Instant.now(),
        locale: Locale = formattingLocale(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): String {
        val interval = date.epochSecond - now.epochSecond
        if (interval < RELATIVE_HORIZON_SECONDS) {
            val magnitude = abs(interval)
            val (count, unit) = when {
                magnitude < 90 * 60 -> maxOf(1L, (magnitude / 60.0).roundToInt().toLong()) to "minute"
                magnitude < RELATIVE_HORIZON_SECONDS -> (magnitude / 3_600.0).roundToInt().toLong() to "hour"
                // Only an overdue run gets here: "3 days ago", not "72 hours ago".
                else -> (magnitude / 86_400.0).roundToInt().toLong() to "day"
            }
            val noun = if (count == 1L) unit else "${unit}s"
            return if (interval < 0) "$count $noun ago" else "in $count $noun"
        }
        val timeFormat = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale)
        val at = date.atZone(zone)
        val dayOffset = ChronoUnit.DAYS.between(now.atZone(zone).toLocalDate(), at.toLocalDate())
        val time = timeFormat.format(at)
        return when {
            // Later today but too far off for "in N hours" says "today", like tomorrow.
            dayOffset == 0L -> "today at $time"
            dayOffset == 1L -> "tomorrow at $time"
            dayOffset < 7 -> "${at.dayOfWeek.getDisplayName(TextStyle.FULL, locale)} $time"
            at.year == now.atZone(zone).year ->
                "${DateTimeFormatter.ofPattern("MMM d", locale).format(at)}, $time"
            else -> "${DateTimeFormatter.ofPattern("MMM d, y", locale).format(at)}, $time"
        }
    }

    /** A run's full date and time, for the job's details. */
    fun absoluteDateText(date: Instant, locale: Locale = formattingLocale(), zone: ZoneId = ZoneId.systemDefault()): String {
        val at = date.atZone(zone)
        val day = DateTimeFormatter.ofPattern("EEE, MMM d, y", locale).format(at)
        return "$day, ${DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale).format(at)}"
    }

    /**
     * Hermes' run times: an ISO string with or without an offset (a bare one
     * is the device's wall clock), or an epoch in seconds or milliseconds.
     */
    fun parseDate(raw: String, zone: ZoneId = ZoneId.systemDefault()): Instant? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        text.toDoubleOrNull()?.let { number ->
            if (!number.isFinite() || number <= 0) return null
            val seconds = if (number > 10_000_000_000.0) number / 1000 else number
            return Instant.ofEpochMilli((seconds * 1000).toLong())
        }
        runCatching { return OffsetDateTime.parse(text).toInstant() }
        runCatching { return Instant.parse(text) }
        runCatching { return LocalDateTime.parse(text).atZone(zone).toInstant() }
        runCatching { return LocalDate.parse(text).atStartOfDay(zone).toInstant() }
        return null
    }
}

/**
 * A schedule as the editor shows it (iOS `CronScheduleDraft`). [scheduleString]
 * is what Hermes is sent: a cron expression, "every 30m", an ISO timestamp, or
 * the text as typed.
 */
data class CronScheduleDraft(
    val mode: Mode = Mode.TIME,
    /** The schedule's wall clock: the profile zone Hermes runs schedules in. */
    val hour: Int = 8,
    val minute: Int = 0,
    /** Days of the week, Sunday as 0; all seven is every day. */
    val days: Set<Int> = EVERY_DAY,
    val intervalValue: Int = 1,
    val intervalUnit: IntervalUnit = IntervalUnit.HOURS,
    val runAt: Instant = Instant.now().plusSeconds(3600),
    val custom: String = "",
    val zone: ZoneId = ZoneId.systemDefault(),
) {
    enum class Mode { TIME, INTERVAL, ONCE, CUSTOM }

    enum class IntervalUnit(val minutes: Int, val suffix: String) {
        MINUTES(1, "m"), HOURS(60, "h"), DAYS(1_440, "d")
    }

    private val dayOfWeekField: String
        get() = when (days) {
            EVERY_DAY -> "*"
            WEEKDAYS -> "1-5"
            else -> days.sorted().joinToString(",")
        }

    /** What Hermes is sent, or null while the draft isn't a schedule yet (no day, no interval, nothing typed). */
    val scheduleString: String?
        get() = when (mode) {
            Mode.TIME -> if (days.isEmpty()) null else "$minute $hour * * $dayOfWeekField"
            Mode.INTERVAL -> if (intervalValue > 0) "every $intervalValue${intervalUnit.suffix}" else null
            // An instant with this phone's offset, so the profile's zone doesn't move it.
            Mode.ONCE -> RUN_AT_FORMAT.format(runAt.truncatedTo(ChronoUnit.MINUTES).atZone(zone))
            Mode.CUSTOM -> custom.trim().ifEmpty { null }
        }

    /** The draft as Hermes would parse it, for the plain-words preview. */
    val previewSchedule: CronSchedule?
        get() {
            val text = scheduleString ?: return null
            return when (mode) {
                Mode.TIME, Mode.CUSTOM -> CronSchedule(expr = text, kind = "cron")
                Mode.INTERVAL -> CronSchedule(kind = "interval", minutes = intervalValue * intervalUnit.minutes)
                Mode.ONCE -> CronSchedule(kind = "once", runAt = text)
            }
        }

    companion object {
        val EVERY_DAY: Set<Int> = (0..6).toSet()
        val WEEKDAYS: Set<Int> = (1..5).toSet()
        val WEEKENDS: Set<Int> = setOf(0, 6)

        /** The interval field's bounds; a typed number is clamped into them. */
        val INTERVAL_RANGE = 1..999

        private val RUN_AT_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX")

        /**
         * A typed interval as a number: digits only, clamped into
         * [INTERVAL_RANGE] (0 reads as 1, 5000 as 999). Null while no digit is typed.
         */
        fun typedInterval(text: String): Int? {
            val digits = text.filter { it in '0'..'9' }
            if (digits.isEmpty()) return null
            val significant = digits.trimStart('0')
            val width = INTERVAL_RANGE.last.toString().length
            val number = significant.toIntOrNull()
            if (significant.length > width || number == null) {
                return if (significant.isEmpty()) INTERVAL_RANGE.first else INTERVAL_RANGE.last
            }
            return number.coerceIn(INTERVAL_RANGE.first, INTERVAL_RANGE.last)
        }

        /** "M H * * D" with a plain minute and hour, as (hour, minute, days). */
        fun timeOfDay(expression: String): Triple<Int, Int, Set<Int>>? {
            val fields = expression.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (fields.size != 5 || fields[2] != "*" || fields[3] != "*") return null
            val minute = fields[0].toIntOrNull()?.takeIf { it in 0..59 } ?: return null
            val hour = fields[1].toIntOrNull()?.takeIf { it in 0..23 } ?: return null
            if (fields[4] == "*") return Triple(hour, minute, EVERY_DAY)
            val days = CronScheduleText.weekdays(fields[4]) ?: return null
            return Triple(hour, minute, days)
        }

        /**
         * A job's schedule in the editor's shapes; anything else is kept as
         * custom text so saving unchanged leaves it alone (iOS `init(schedule:display:)`).
         */
        fun from(schedule: CronSchedule?, display: String?): CronScheduleDraft {
            val kind = schedule?.kind?.lowercase()
            val minutes = schedule?.minutes
            if (kind == "interval" && minutes != null && minutes > 0) {
                val unit = when {
                    minutes % IntervalUnit.DAYS.minutes == 0 -> IntervalUnit.DAYS
                    minutes % IntervalUnit.HOURS.minutes == 0 -> IntervalUnit.HOURS
                    else -> IntervalUnit.MINUTES
                }
                return CronScheduleDraft(mode = Mode.INTERVAL, intervalUnit = unit, intervalValue = minutes / unit.minutes)
            }
            if (kind == "once") {
                schedule?.runAt?.let(CronScheduleText::parseDate)?.let {
                    return CronScheduleDraft(mode = Mode.ONCE, runAt = it)
                }
            }
            val expression = schedule?.expr ?: schedule?.display ?: display ?: ""
            timeOfDay(expression)?.let { (hour, minute, days) ->
                return CronScheduleDraft(mode = Mode.TIME, hour = hour, minute = minute, days = days)
            }
            return CronScheduleDraft(mode = Mode.CUSTOM, custom = expression)
        }
    }
}

/** The editor's change monitor: none, a pre-run script, or a URL checked first (iOS `CronMonitorMode`). */
enum class CronMonitorMode { NONE, SCRIPT, URL }

/**
 * The editor's form: a new job's POST body, or only the fields that changed
 * for an edit's PUT, so whatever the form doesn't show stays as it is (iOS
 * `CronJobDraft`). Name, prompt, schedule and delivery always show; the
 * Advanced card holds the run mode, pre-run [script], change monitor,
 * [skills] and [continuity]. A job's model and reasoning are edited on iOS
 * only, and are left untouched here.
 */
data class CronJobDraft(
    val name: String = "",
    val prompt: String = "",
    val schedule: CronScheduleDraft = CronScheduleDraft(),
    val deliver: String = "local",
    /** A pre-run script under Hermes' scripts folder; its output joins the prompt, or with `no_agent` is the message. */
    val script: String = "",
    /** A job that runs no agent has no prompt or model to pin. */
    val runsAgent: Boolean = true,
    /** The skills loaded before the prompt runs. */
    val skills: List<String> = emptyList(),
    /** Each run sees the job's own previous output (`context_from`'s "self"). */
    val continuity: Boolean = false,
    /** Other jobs whose latest output joins this run; "self" is [continuity], never a ref of its own here. */
    val contextFrom: List<String> = emptyList(),
    val monitorMode: CronMonitorMode = CronMonitorMode.NONE,
    val monitorScript: String = "",
    val monitorUrl: String = "",
) {
    val canSave: Boolean
        get() {
            if (schedule.scheduleString == null) return false
            if (!runsAgent) return script.trim().isNotEmpty()
            return prompt.trim().isNotEmpty() || script.trim().isNotEmpty() || skills.isNotEmpty()
        }

    /** What the continuity toggle turns into: Hermes stores it as the reserved "self" entry. */
    private val savedContextFrom: List<String>
        get() = if (continuity) contextFrom + "self" else contextFrom

    /**
     * The monitor as Hermes stores it: one source, empty when off, and none
     * for a script-only job (Hermes refuses that pairing).
     */
    private val savedMonitor: Pair<String, String>
        get() {
            if (!runsAgent) return "" to ""
            return when (monitorMode) {
                CronMonitorMode.NONE -> "" to ""
                CronMonitorMode.SCRIPT -> monitorScript.trim() to ""
                CronMonitorMode.URL -> "" to monitorUrl.trim()
            }
        }

    /**
     * What Hermes' create cannot take yet: a new job's monitor, saved as one
     * edit after the job exists (iOS `createFollowUpUpdates`; the reasoning
     * is the Model page's, which this editor doesn't show).
     */
    fun createFollowUpUpdates(): JsonObject? {
        if (!runsAgent) return null
        val (monitorScriptValue, monitorUrlValue) = savedMonitor
        if (monitorScriptValue.isEmpty() && monitorUrlValue.isEmpty()) return null
        return buildJsonObject {
            if (monitorScriptValue.isNotEmpty()) put("monitor_script", monitorScriptValue)
            if (monitorUrlValue.isNotEmpty()) put("monitor_url", monitorUrlValue)
        }
    }

    /** `POST /api/cron/jobs`, or null while the draft can't be saved. */
    fun createBody(): JsonObject? {
        if (!canSave) return null
        val scheduleString = schedule.scheduleString ?: return null
        return buildJsonObject {
            put("name", name.trim())
            put("prompt", prompt.trim())
            put("schedule", scheduleString)
            put("deliver", deliver)
            if (script.trim().isNotEmpty()) put("script", script.trim())
            if (!runsAgent) put("no_agent", true)
            if (skills.isNotEmpty()) put("skills", buildJsonArray { skills.forEach { add(JsonPrimitive(it)) } })
            val context = savedContextFrom
            if (context.isNotEmpty()) put("context_from", buildJsonArray { context.forEach { add(JsonPrimitive(it)) } })
        }
    }

    /** `PUT /api/cron/jobs/<id>`'s `updates`: what differs from [original]. */
    fun updates(original: CronJobDraft): JsonObject = buildJsonObject {
        if (name.trim() != original.name.trim()) put("name", name.trim())
        if (prompt.trim() != original.prompt.trim()) put("prompt", prompt.trim())
        val scheduleString = schedule.scheduleString
        if (scheduleString != null && scheduleString != original.schedule.scheduleString) put("schedule", scheduleString)
        if (deliver != original.deliver) put("deliver", deliver)
        if (script.trim() != original.script.trim()) put("script", script.trim())
        if (runsAgent != original.runsAgent) put("no_agent", !runsAgent)
        if (skills != original.skills) {
            put("skills", buildJsonArray { skills.forEach { add(JsonPrimitive(it)) } })
        }
        if (savedContextFrom != original.savedContextFrom) {
            put("context_from", buildJsonArray { savedContextFrom.forEach { add(JsonPrimitive(it)) } })
        }
        val monitor = savedMonitor
        if (monitor != original.savedMonitor) {
            put("monitor_script", monitor.first)
            put("monitor_url", monitor.second)
        }
    }

    companion object {
        fun from(job: CronJob): CronJobDraft {
            val refs = job.contextFrom.map { it.trim() }.filter { it.isNotEmpty() }
            val monitorScript = job.monitorScript ?: ""
            val monitorUrl = job.monitorUrl ?: ""
            val runsAgent = job.noAgent != true
            val monitorMode = when {
                runsAgent && monitorScript.trim().isNotEmpty() -> CronMonitorMode.SCRIPT
                runsAgent && monitorUrl.trim().isNotEmpty() -> CronMonitorMode.URL
                else -> CronMonitorMode.NONE
            }
            return CronJobDraft(
                name = job.name ?: "",
                prompt = job.prompt ?: "",
                schedule = CronScheduleDraft.from(job.schedule, job.scheduleDisplay),
                deliver = job.deliver?.takeIf { it.isNotEmpty() } ?: "local",
                script = job.script ?: "",
                runsAgent = runsAgent,
                skills = job.skills.map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
                continuity = refs.any { it.equals(SELF, ignoreCase = true) },
                contextFrom = refs.filterNot { it.equals(SELF, ignoreCase = true) },
                monitorMode = monitorMode,
                monitorScript = monitorScript,
                monitorUrl = monitorUrl,
            )
        }

        /** Hermes' reserved `context_from` entry for the job's own previous output. */
        const val SELF = "self"
    }
}
