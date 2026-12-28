package app.conduit.android.data

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pulse's data, ported from iOS `Conduit/Services/PulseFeed.swift` and
 * `PulseLook.swift`: the cards Pulse brings (a follow-up on what Hermes
 * promised, a report item, a morning brief, a suggestion), the pick a card
 * was made from, and what the plugin answers. The plugin serves it all on
 * `/api/plugins/conduit_push/pulse`; see [PulseApi].
 *
 * Times are epoch milliseconds, as the rest of this app keeps them; the
 * plugin sends ISO strings or epochs and [PulseParse] reads either.
 */

/** A kind's loudness on the ladder, loudest first (iOS `PulseLevel`). */
enum class PulseLevel(val wire: String) {
    PUSH("push"),
    SCREEN("screen"),
    BRIEF("brief"),
    OFF("off");

    val title: String
        get() = when (this) {
            PUSH -> tr("Right away, with a notification")
            SCREEN -> tr("In Pulse, no notification")
            BRIEF -> tr("In the morning brief")
            OFF -> tr("Off")
        }

    companion object {
        fun from(raw: String?): PulseLevel? = entries.firstOrNull { it.wire == raw }
    }
}

/** Why Pulse is quiet now (iOS `PulseQuietReason`): a spell until a day, or a quiet weekday. */
enum class PulseQuietReason(val wire: String) {
    UNTIL("until"),
    DAY("day");

    companion object {
        fun from(raw: String?): PulseQuietReason? = entries.firstOrNull { it.wire == raw }
    }
}

/**
 * What Not now puts a card off until (iOS `PulseRest`). Wrong time puts a
 * card away at a time of the plugin's, told the same way.
 */
enum class PulseRest(val wire: String) {
    LATER_TODAY("later_today"),
    TOMORROW("tomorrow"),
    NEXT_WEEK("next_week");

    val title: String
        get() = when (this) {
            LATER_TODAY -> tr("Later today")
            TOMORROW -> tr("Tomorrow")
            NEXT_WEEK -> tr("Next week")
        }

    /** The Undo bar's line once a card is put off. */
    val undoMessage: String
        get() = when (this) {
            LATER_TODAY -> tr("Put off until later today. It comes back as new then.")
            TOMORROW -> tr("Put off until tomorrow. It comes back as new then.")
            NEXT_WEEK -> tr("Put off until next week. It comes back as new then.")
        }

    companion object {
        /**
         * What the dialog offers (iOS `PulseRest.choices`): later today only
         * while it is still today's to give, at 23:00, by the night's start,
         * or, at night, ten minutes before the next morning brief.
         */
        fun choices(
            now: Long = System.currentTimeMillis(),
            night: PulseNight? = null,
            briefMinutes: Int? = null,
            zone: ZoneId = ZoneId.systemDefault(),
        ): List<PulseRest> {
            val at = Instant.ofEpochMilli(now).atZone(zone)
            val minute = at.hour * 60 + at.minute
            var end = 23 * 60
            if (night != null) {
                if (night.contains(minute)) {
                    val today = (briefMinutes ?: (7 * 60)) - 10 - minute >= 30
                    return if (today) entries.toList() else listOf(TOMORROW, NEXT_WEEK)
                }
                if (night.start > minute) end = minOf(end, night.start)
            }
            return if (minute >= end - 30) listOf(TOMORROW, NEXT_WEEK) else entries.toList()
        }

        /** When a card put off comes back, as its cleared row says it (iOS `backText`). */
        fun backText(
            at: Long,
            now: Long = System.currentTimeMillis(),
            locale: Locale = formattingLocale(),
            zone: ZoneId = ZoneId.systemDefault(),
        ): String {
            val days = daysBetween(now, at, zone)
            if (days <= 0) return tr("Back later today")
            if (days == 1) return tr("Back tomorrow")
            if (days < 7) {
                val weekday = Instant.ofEpochMilli(at).atZone(zone).dayOfWeek.getDisplayName(TextStyle.FULL, locale)
                return trf("Back on %s", weekday)
            }
            return tr("Back next week")
        }

        /** The choice a time the plugin set comes to (iOS `returning`). */
        fun returning(
            at: Long,
            now: Long = System.currentTimeMillis(),
            zone: ZoneId = ZoneId.systemDefault(),
        ): PulseRest = when (daysBetween(now, at, zone)) {
            in Int.MIN_VALUE..0 -> LATER_TODAY
            1 -> TOMORROW
            else -> NEXT_WEEK
        }
    }
}

/** Days from [now] to [at]'s day, not from the clock (iOS `PulseRest.days`). */
internal fun daysBetween(now: Long, at: Long, zone: ZoneId = ZoneId.systemDefault()): Int {
    val from = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val to = Instant.ofEpochMilli(at).atZone(zone).toLocalDate()
    return ChronoUnit.DAYS.between(from, to).toInt()
}

/**
 * The night (iOS `PulseNight`): from [start] to [end], minutes after midnight
 * in Pulse's time zone. Pulse's notifications wait for the morning brief then,
 * and Not now's later today ends when it starts.
 */
data class PulseNight(val start: Int, val end: Int) {

    /** Whether a time of day, in minutes after midnight, is in it. */
    fun contains(minute: Int): Boolean =
        if (start < end) minute in start until end else minute >= start || minute < end

    /** PUT /pulse's "night": two "HH:MM" times. */
    val setting: List<String> get() = listOf(PulseReportTime.text(start), PulseReportTime.text(end))

    companion object {
        /** What Night turns on at: the plugin's default. */
        val default = PulseNight(22 * 60, 7 * 60)
    }
}

/** Report times as Pulse keeps them: "HH:MM" (iOS `PulseReportTime`). */
object PulseReportTime {
    /** The host refuses more (`pulse_control.py`). */
    const val MAX_COUNT = 12

    /** Minutes after midnight, or null for anything but "HH:MM". */
    fun minutes(text: String): Int? {
        val parts = text.split(":", limit = 2)
        if (parts.size != 2 || parts[0].length != 2 || parts[1].length != 2) return null
        val hour = parts[0].toIntOrNull() ?: return null
        val minute = parts[1].toIntOrNull() ?: return null
        if (hour !in 0 until 24 || minute !in 0 until 60) return null
        return hour * 60 + minute
    }

    fun text(minutes: Int): String {
        val clamped = ((minutes % 1_440) + 1_440) % 1_440
        return "%02d:%02d".format(Locale.ROOT, clamped / 60, clamped % 60)
    }

    /** Sorted and without repeats. */
    fun normalized(times: List<String>): List<String> =
        times.mapNotNull(::minutes).distinct().sorted().map(::text)

    /** A new time for Add: an hour after the last, or noon. */
    fun next(after: List<String>): String {
        val taken = after.mapNotNull(::minutes).toSet()
        var candidate = (after.mapNotNull(::minutes).maxOrNull() ?: 11 * 60) + 60
        for (step in 0 until 24) {
            if (!taken.contains(candidate % 1_440)) break
            candidate += 60
        }
        return text(candidate)
    }

    /** "HH:MM" as today's time, for the picker. */
    fun localTime(text: String): LocalTime {
        val total = minutes(text) ?: 0
        return LocalTime.of(total / 60, total % 60)
    }
}

/** Why a thumbs down (iOS `PulseDownReason`): each changes something different on the host. */
enum class PulseDownReason(val wire: String) {
    NOT_RELEVANT("not_relevant"),
    ALREADY_KNEW("already_knew"),
    TOO_LATE("too_late"),
    TOO_OFTEN("too_often"),
    WRONG_TIME("wrong_time");

    val title: String
        get() = when (this) {
            NOT_RELEVANT -> tr("Not relevant")
            ALREADY_KNEW -> tr("I already knew")
            TOO_LATE -> tr("Too late")
            TOO_OFTEN -> tr("Too often")
            WRONG_TIME -> tr("Wrong time")
        }

    companion object {
        fun from(raw: String?): PulseDownReason? = entries.firstOrNull { it.wire == raw }
    }
}

/** The kinds Pulse brings, and a report item's topic, as headings (iOS `PulseCardKind`). */
object PulseCardKind {

    const val PROPOSAL = "proposal"

    fun title(kind: String): String = when (kind) {
        "followup" -> tr("Follow-ups")
        "report" -> tr("Reports")
        "brief" -> tr("Morning brief")
        "noticed" -> tr("Noticed")
        PROPOSAL -> tr("Suggestion")
        else -> kind
    }

    /** A report item's topic (the plugin's `pulse_report.KINDS`). */
    fun topic(topic: String): String = when (topic) {
        "commitment" -> tr("Commitment")
        "promise" -> tr("Promise")
        "date" -> tr("Date")
        "follow-up" -> tr("Follow-up")
        "reminder" -> tr("Reminder")
        "watch" -> tr("Watching")
        "intention" -> tr("Plan")
        "interest" -> tr("Interest")
        "fact" -> tr("Worth knowing")
        "deadline" -> tr("Deadline")
        "next" -> tr("Next step")
        else -> tr("Noticed")
    }

    /** What a Pulse turn looked at, for Why?; null for a source this build doesn't know. */
    fun lookedSource(label: String): String? = when (label) {
        "calendar" -> tr("your calendar")
        "phone" -> tr("your phone")
        "contacts" -> tr("your contacts")
        "maps" -> tr("Maps")
        "web" -> tr("the web")
        "location" -> tr("where you are")
        else -> null
    }

    /** What a lesson is about: a card kind's heading, else a report item's topic. */
    fun name(kind: String): String = when (kind) {
        "followup", "report", "brief", "noticed" -> title(kind)
        "deadline" -> tr("Deadlines")
        "next" -> tr("Next steps")
        else -> topic(kind)
    }
}

/** A status a pick draws, in its colour (iOS `PulseLook.State`). */
enum class PulseLookState(val wire: String) {
    OK("ok"),
    WARN("warn"),
    FAIL("fail");

    companion object {
        fun from(raw: String?): PulseLookState? = entries.firstOrNull { it.wire == raw }
    }
}

/** Which way a number going is good news (iOS `PulseLook.Better`). */
enum class PulseBetter(val wire: String) {
    UP("up"),
    DOWN("down");

    companion object {
        fun from(raw: String?): PulseBetter? = entries.firstOrNull { it.wire == raw }
    }
}

/**
 * What a card draws besides its words (iOS `PulseLook.Body`): the pick it was
 * made from. The chat's `drawn` card body is not ported; such a pick shows
 * its words instead ([PulseLookBody.Plain]).
 */
sealed interface PulseLookBody {
    data object Plain : PulseLookBody
    data class Date(val day: Long, val what: String, val whose: String) : PulseLookBody
    data class Due(val due: Long, val hasTime: Boolean, val noticed: Long?) : PulseLookBody
    data class Runs(val job: String, val results: List<Boolean>) : PulseLookBody
    data class Promise(val said: String, val person: String, val place: String, val whenSaid: String) : PulseLookBody
    data class Status(val label: String, val state: PulseLookState) : PulseLookBody
    data class Steps(val names: List<String>, val at: Int) : PulseLookBody
    data class Number(
        val label: String,
        val value: Double,
        val unit: String,
        val was: Double?,
        val limit: Double?,
        val better: PulseBetter?,
    ) : PulseLookBody
    data class Waiting(val person: String, val what: String, val since: Long?) : PulseLookBody
    data class Found(val asked: String, val answer: String, val place: String) : PulseLookBody
    data class Brief(val summary: String, val today: List<String>, val open: List<String>, val held: Int) : PulseLookBody
}

/** Something a card's pick offers (iOS `PulseLook.Action`). */
data class PulseLookAction(
    /** "ask", "open", "draft", "done" or "later". */
    val does: String,
    val label: String,
    /** ask: the words for the chat's composer. draft: the message. open: the link. */
    val value: String,
    val url: String?,
)

/** The pick a card was made from (iOS `PulseLook`, plugin 0.150.0). */
data class PulseLook(
    val body: PulseLookBody,
    val line: String = "",
    val detail: String = "",
    val actions: List<PulseLookAction> = emptyList(),
    /** A calendar entry's card with no named step: a reminder, so no Do it. */
    val reminder: Boolean = false,
) {
    /** Something to draw beyond the words. */
    val drawsBody: Boolean get() = body != PulseLookBody.Plain

    /** The ask action, which takes the place of Do it. */
    val ask: PulseLookAction? get() = actions.firstOrNull { it.does == "ask" }

    /** The actions drawn as their own buttons: open and draft. */
    val extraActions: List<PulseLookAction> get() = actions.filter { it.does == "open" || it.does == "draft" }

    val offersLater: Boolean get() = actions.any { it.does == "later" }

    /** The morning brief in its parts, or null. */
    val briefParts: PulseLookBody.Brief? get() = body as? PulseLookBody.Brief
}

/**
 * A suggestion Pulse made instead of changing the phone (iOS `PulseProposal`).
 * Tapping Add or Undo pre-approves the resulting `change_id` / `undo_id` in
 * `PhoneSyncEngine` so the phone applies it without a redundant confirmation card.
 */
data class PulseProposal(
    val id: Int,
    val kind: String = "",
    val line: String = "",
    val state: State,
    val note: String = "",
    val expiresAt: Long? = null,
    val changeId: String? = null,
    val undoId: String? = null,
) {
    enum class State(val wire: String) {
        WAITING("waiting"),
        ADDING("adding"),
        ADDED("added"),
        CHANGED("changed"),
        FAILED("failed"),
        NOT_ADDED("not_added"),
        EXPIRED("expired"),
        REMOVING("removing"),
        REMOVED("removed");

        companion object {
            fun from(raw: String?): State? = entries.firstOrNull { it.wire == raw }
        }
    }

    val isEvent: Boolean get() = kind == "add_event"

    /** Still to settle: waiting for Add, or on its way to the phone. */
    val isOpen: Boolean get() = state == State.WAITING || state == State.ADDING

    val canUndo: Boolean get() = state == State.ADDED || state == State.CHANGED

    val isInFlight: Boolean get() = state == State.ADDING || state == State.REMOVING

    /** Where it stands, as its card says it once Add was tapped. */
    val stateText: String
        get() = when (state) {
            State.WAITING -> ""
            State.ADDING -> tr("Adding…")
            State.ADDED -> if (isEvent) tr("Added to your calendar") else tr("Added to your reminders")
            State.CHANGED -> tr("Added, then changed on your phone")
            State.FAILED -> tr("Couldn't add it")
            State.NOT_ADDED -> tr("Not added")
            State.EXPIRED -> tr("Expired")
            State.REMOVING -> tr("Removing…")
            State.REMOVED -> if (isEvent) tr("Removed from your calendar") else tr("Removed from your reminders")
        }
}

/** What Pulse learned about one thing (iOS `PulsePreference`, plugin 0.84.0). */
data class PulsePreference(
    /** "all", "kind", "place", "timely", "loud", "quiet" or "habit". */
    val scope: String,
    val value: String = "",
    val effect: Double = 0.0,
    val useful: Double = 0.0,
    val votes: Double = 0.0,
    val pushCount: Int = 0,
    val chatTitle: String = "",
    val quietParts: List<String> = emptyList(),
    val actsIn: List<String> = emptyList(),
) {
    val subject: String
        get() = when (scope) {
            "all" -> tr("Pulse's cards in general")
            "kind" -> trf("“%s” cards", PulseCardKind.name(value))
            "loud", "quiet" -> trf("How loudly “%s” cards come up", PulseCardKind.name(value))
            "habit" -> trf("When “%s” cards notify you", PulseCardKind.name(value))
            "timely" -> if (value == "yes") tr("What's overdue or due within a day") else tr("What isn't due within a day")
            else -> when {
                value.startsWith("area:") -> trf("Things about “%s”", PulsePlace.area(value.removePrefix("area:")))
                value.startsWith("source:") -> trf("Things from “%s”", PulsePlace.source(value.removePrefix("source:")))
                chatTitle.isEmpty() -> tr("Things from a chat")
                else -> trf("Things from “%s”", chatTitle)
            }
        }

    val detail: String
        get() = when (scope) {
            "loud" -> if (pushCount > 0) {
                tr("Louder") + " · " + trf("After %s notifications you acted on within the hour", pushCount)
            } else tr("Louder")
            "quiet" -> if (pushCount > 0) {
                tr("Quieter") + " · " + trf("After %s notifications you left alone", pushCount)
            } else tr("Quieter")
            "habit" -> (quietParts.map(::heldIn) + actsIn.map(::actedIn)).filter { it.isNotEmpty() }.joinToString(" · ")
            else -> buildList {
                add(if (effect > 0) tr("Brings up more") else tr("Brings up less"))
                add(strength)
                if (votes > 0) add(trf("Useful %s out of %s lately", number(useful), number(votes)))
            }.joinToString(" · ")
        }

    val strength: String
        get() {
            val size = abs(effect)
            return if (size >= 1.5) tr("Strong effect") else if (size >= 0.5) tr("Moderate effect") else tr("Slight effect")
        }

    private fun heldIn(part: String): String = when (part) {
        "morning" -> tr("No notifications in the morning")
        "midday" -> tr("No notifications in the middle of the day")
        "evening" -> tr("No notifications in the evening")
        else -> ""
    }

    private fun actedIn(part: String): String = when (part) {
        "morning" -> tr("You act on them in the morning")
        "midday" -> tr("You act on them in the middle of the day")
        "evening" -> tr("You act on them in the evening")
        "night" -> tr("You act on them at night")
        else -> ""
    }

    companion object {
        internal val SCOPES = setOf("all", "kind", "place", "timely", "loud", "quiet", "habit")
        internal val PARTS = listOf("morning", "midday", "evening")

        /** Votes count Do it and Done as parts of one, so they can be fractions. */
        fun number(value: Double): String =
            String.format(Locale.getDefault(), "%.1f", value).trimEnd('0').trimEnd('.')

        /** A chat's place, as learning names it. */
        fun chatPlace(profile: String, chatId: String): String =
            if (chatId.isEmpty()) "" else "chat:$profile:$chatId"
    }
}

/** Where a learned place points when it isn't a chat (iOS `PulsePlace`). */
object PulsePlace {
    fun area(area: String): String = when (area) {
        "work" -> tr("Work and career")
        "personal" -> tr("Personal matters")
        "health" -> tr("Health and wellbeing")
        "home" -> tr("Home and household")
        "money" -> tr("Money and finances")
        "social" -> tr("Friends and family")
        "travel" -> tr("Trips and travel")
        else -> tr("Other matters")
    }

    fun source(source: String): String = when (source) {
        "calendar" -> tr("Calendar")
        "reminders" -> tr("Reminders")
        "notes" -> tr("Hermes' notes")
        "jobs" -> tr("Scheduled jobs")
        "tools" -> tr("Tools")
        "inbox" -> tr("Shortcuts inbox")
        else -> tr("Chats")
    }
}

/** Something a rating taught Pulse, which the user can undo (iOS `PulseLesson`). */
data class PulseLesson(
    val id: Int,
    val kind: String = "",
    /** "level", "rule", "sooner", "seen", "reset" or "part". */
    val what: String,
    val value: String = "",
    val cause: String = "",
    val createdAt: Long? = null,
    val chatTitle: String = "",
) {
    /** The lesson in a line, in the app's language. */
    val text: String
        get() = when (what) {
            "level" -> trf("%s: %s", PulseCardKind.name(kind), PulseLevel.from(value)?.title ?: value)
            "rule" -> trf("No updates about “%s”", value)
            "sooner" -> if (kind == "followup") tr("Check on promises sooner")
            else trf("%s: Bring up sooner", PulseCardKind.name(kind))
            "seen" -> if (kind == "followup") tr("Skip news you already saw in the chat")
            else trf("%s: Skip what you already know", PulseCardKind.name(kind))
            "reset" -> if (kind == "everything") tr("Forgot everything learned before this")
            else trf("Reset: %s", PulsePreference(scope = kind, value = value, chatTitle = chatTitle).subject)
            "part" -> {
                val name = PulseCardKind.name(kind)
                when (value) {
                    "morning" -> trf("%s: No notifications in the morning", name)
                    "midday" -> trf("%s: No notifications in the middle of the day", name)
                    "evening" -> trf("%s: No notifications in the evening", name)
                    "night" -> trf("%s: No notifications at night", name)
                    else -> trf("%s: No notifications at that time of day", name)
                }
            }
            else -> what
        }
}

/**
 * One thing Pulse brought the user (iOS `PulseCard`): a follow-up on what
 * Hermes promised, a report on what it saw in the chats, or the morning
 * brief.
 */
data class PulseCard(
    val id: Int,
    /** "followup", "noticed" (one of a report's items), "report", "brief" or "proposal". */
    val kind: String = "",
    /** The loudness it went out at: "push", "screen" or "brief". */
    val level: String = "",
    /** What Hermes promised, in Pulse's words. */
    val title: String = "",
    /** Hermes' own words in the chat. */
    val quote: String = "",
    val news: String = "",
    /** Why Pulse spoke up. */
    val why: String = "",
    val profile: String = "",
    val chatId: String = "",
    val chatTitle: String = "",
    /** The Kanban task whose worker's session its chat is; "" for an unnamed task, null otherwise. */
    val kanbanTask: String? = null,
    /** Why Do it goes past the card's chat: "gateway" or "idle"; null when Do it opens it. */
    val doItElsewhere: String? = null,
    /** Hermes' `messages.id` of the promise in its chat. */
    val messageId: Int? = null,
    val createdAt: Long? = null,
    val seenAt: Long? = null,
    val briefedAt: Long? = null,
    /** The promise or to-do a follow-up is about (memory's item). */
    val itemId: Int? = null,
    /** What a report item is about ("date", "promise"…) on a "noticed" card. */
    val topic: String = "",
    /** Why it came back after a Do it that stalled: "unsent" or "not_done"; "" for a card that never came back. */
    val back: String = "",
    val backActedAt: Long? = null,
    /** When Do it was last tapped on it, null for never. */
    var actedAt: Long? = null,
    /** The morning brief it went out in. */
    val brief: String = "",
    var dismissedAt: Long? = null,
    var restUntil: Long? = null,
    var doneAt: Long? = null,
    /** "user" or "pulse"; "moved"/"calendar" for one Pulse put away following the calendar. */
    var doneBy: String = "",
    /** "up", "down" or "". */
    var rating: String = "",
    var reason: String = "",
    var ratedAt: Long? = null,
    /** The biggest part what Pulse learned played in bringing it up. */
    val learned: PulsePreference? = null,
    /** What the turn that brought it up looked at first, by source label. */
    val looked: List<String> = emptyList(),
    var proposal: PulseProposal? = null,
    /** What it shows besides its words, and its actions. */
    val look: PulseLook? = null,
    /** What it's about, as Pulse keys it ("item:41"), and when Pulse last rewrote it. */
    val subject: String = "",
    val updatedAt: Long? = null,
) {
    /** Rewritten since it was made: a job failed again, a step moved on. */
    val wasUpdated: Boolean
        get() {
            val created = createdAt ?: return false
            val updated = updatedAt ?: return false
            return updated - created >= 1_000
        }

    /** Held for the morning brief and not in one yet. */
    val isHeld: Boolean get() = level == PulseLevel.BRIEF.wire && briefedAt == null

    /** Put away by Wrong time, not by Not now. */
    val isAwayForWrongTime: Boolean
        get() {
            val dismissed = dismissedAt ?: return false
            val rated = ratedAt ?: return false
            return reason == PulseDownReason.WRONG_TIME.wire && abs(dismissed - rated) < 1_000
        }

    /** One of a report's items, on its own card. */
    val isNoticed: Boolean get() = kind == "noticed"

    /** A report item Pulse found on its own: nothing remembered is behind it. */
    val isFound: Boolean get() = isNoticed && itemId == null

    /** A suggestion Pulse made instead of changing the phone. */
    val isProposal: Boolean get() = kind == PulseCardKind.PROPOSAL

    /** Done or swiped away, or a suggestion that's settled. */
    val isCleared: Boolean
        get() = doneAt != null || dismissedAt != null || (isProposal && proposal?.isOpen != true)

    /** Do it was tapped and it isn't done or put away yet. */
    val isInProgress: Boolean
        get() {
            val acted = actedAt ?: return false
            if (isCleared) return false
            val created = createdAt ?: return true
            return acted >= created
        }

    /** Put away by Not now or Wrong time, and not done meanwhile. */
    val isResting: Boolean get() = dismissedAt != null && doneAt == null

    /** Pulse put it away following the calendar. */
    val isPutAwayByCalendar: Boolean get() = !isResting && (doneBy == "moved" || doneBy == "calendar")

    /** A cleared card's label: what put it away and when it comes back, or who saw it done. */
    val clearedTitle: String
        get() {
            if (isProposal) return proposal?.stateText?.ifEmpty { tr("Done") } ?: tr("Done")
            if (!isResting) {
                return when (doneBy) {
                    "pulse" -> tr("Done, seen in the chat")
                    "moved" -> tr("The day changed")
                    "calendar" -> tr("No longer on the calendar")
                    else -> tr("Done")
                }
            }
            val away = if (isAwayForWrongTime) PulseDownReason.WRONG_TIME.title else tr("Not now")
            val back = restUntil ?: return away
            return away + " · " + PulseRest.backText(back)
        }

    /** Follow-ups and report items take ratings; a whole report or a brief is Hermes' own reply. */
    val isRatable: Boolean get() = kind == "followup" || isNoticed

    /** A follow-up, or a report item drawn from something Pulse remembers, can be marked done. */
    val canBeDone: Boolean get() = (kind == "followup" || isNoticed) && itemId != null

    /** Do it has a reminder to leave in the composer. */
    val hasReminder: Boolean get() = !(news.isEmpty() && title.isEmpty())

    /** It can be acted on from the chat it came from, or a new one for a deadline or a task's worker. */
    val isActionable: Boolean
        get() = (kind == "followup" || (isNoticed && itemId != null)) &&
            (chatId.isNotEmpty() || topic == "deadline" || kanbanTask != null) &&
            hasReminder

    /** The card's heading: a report item's topic, else its kind. */
    val heading: String get() = if (isNoticed) PulseCardKind.topic(topic) else PulseCardKind.title(kind)

    /** "In progress · Do it 5 min. ago", for an in-progress card. */
    fun inProgressText(now: Long = System.currentTimeMillis()): String? {
        if (!isInProgress) return null
        val acted = actedAt ?: return null
        return trf("In progress · Do it %s", PulseText.relative(acted, now))
    }

    /** Why a card came back after a Do it that stalled, in the app's language. */
    fun backText(now: Long = System.currentTimeMillis()): String? {
        val acted = backActedAt ?: return null
        val whenText = PulseText.relative(acted, now)
        return when (back) {
            "unsent" -> trf("You tapped Do it %s but didn't send it.", whenText)
            "not_done" -> trf("You tapped Do it %s, and it isn't done yet.", whenText)
            else -> null
        }
    }

    /** What the turn that brought it up looked at first, as its Why? says it. */
    val lookedText: String?
        get() {
            val names = looked.mapNotNull(PulseCardKind::lookedSource)
            if (names.isEmpty()) return null
            return trf("Before writing this, Pulse looked at %s.", names.joinToString(", "))
        }

    /**
     * What Do it leaves in that chat's composer (iOS `actionMessage`): the
     * reminder, and an ask that fits what the card is about.
     */
    val actionMessage: String
        get() {
            val reminder = if (news.isEmpty()) title else news
            val task = kanbanTask
            if (task != null) {
                return if (task.isEmpty()) {
                    trf("Pulse reminded me: %s\n\nIt came up in the work on a Kanban task. Find the task on the board, and if it's stuck, get it going again.", reminder)
                } else {
                    trf("Pulse reminded me: %s\n\nIt came up in the work on Kanban task %s. Check the task on the board, and if it's stuck, get it going again.", reminder, task)
                }
            }
            if (showsProblem) {
                return trf("Pulse brought this up: %s\n\nFind out what's wrong and fix it.", reminder)
            }
            return when (val kindOf = if (kind == "followup") "promise" else topic) {
                "promise" -> trf("Pulse reminded me: %s\n\nGo ahead with it now.", reminder)
                "commitment", "reminder", "intention", "follow-up", "next" ->
                    trf("Pulse reminded me: %s\n\nLet's take care of it now.", reminder)
                "date" -> trf("Pulse brought this up: %s\n\nHelp me get ready for it.", reminder)
                "deadline" -> trf("Pulse brought this up: %s\n\nHelp me take care of it before then.", reminder)
                "watch" -> trf("Pulse brought this up: %s\n\nWhere does that stand now?", reminder)
                "interest" -> trf("Pulse brought this up: %s\n\nTell me more.", reminder)
                else -> {
                    check(kindOf.isNotEmpty() || kindOf.isEmpty())
                    trf("Pulse brought this up: %s\n\nLet's look into it.", reminder)
                }
            }
        }

    /** Where the card came from, for Do it's message in another chat. */
    val cameFromLine: String
        get() {
            val session = if (profile.isEmpty()) chatId else "$profile/$chatId"
            return if (chatTitle.isEmpty()) {
                trf("This came up in another chat of mine (session %s). Look there if you need more of what was said.", session)
            } else {
                trf("This came up in my chat “%s” (session %s). Look there if you need more of what was said.", chatTitle, session)
            }
        }

    /** Whether the card's look shows something wrong: a warning or failing status, or a failed job run. */
    val showsProblem: Boolean
        get() = when (val body = look?.body) {
            is PulseLookBody.Status -> body.state != PulseLookState.OK
            is PulseLookBody.Runs -> body.results.lastOrNull() == false
            else -> false
        }

    /** Its look quotes what was promised, so the card's own quote would say it twice. */
    val drawsPromise: Boolean get() = look?.body is PulseLookBody.Promise
}

/** GET /pulse/feed (iOS `PulseFeedPage`). */
data class PulseFeedPage(
    val cards: List<PulseCard> = emptyList(),
    val unseen: Int = 0,
    val levels: Map<String, PulseLevel> = emptyMap(),
    /** Pulse's own chat, behind the screen; null from an older plugin, or before it's made. */
    val homeChatId: String? = null,
    /** The profile Pulse runs in. */
    val profile: String? = null,
    /** Why Pulse is quiet now, and when it speaks up again. */
    val quietNow: PulseQuietReason? = null,
    val quietEndsAt: Long? = null,
    /** Pulse's turns failing in a row, in the plugin's own words; null while they get through. */
    val trouble: String? = null,
    val night: PulseNight? = null,
    /** The morning brief's time in minutes into the day; null from an older plugin. */
    val briefTime: Int? = null,
)

/** The plugin's answer to Not now or Put back (iOS `PulseDismissal`). */
data class PulseDismissal(val changed: Boolean, val restUntil: Long? = null)

/** The plugin's answer to a rating (iOS `PulseRated`). */
data class PulseRated(val lessons: List<PulseLesson> = emptyList(), val restUntil: Long? = null)

/**
 * Reading the plugin's JSON, as iOS' `init?(json:)` does: every field is
 * lenient, so one odd field never costs a card its place.
 */
object PulseParse {

    fun card(element: JsonElement?): PulseCard? {
        val o = element as? JsonObject ?: return null
        val id = int(o["id"]) ?: return null
        val profile = text(o["profile"]).orEmpty()
        val chatId = text(o["chat_id"]).orEmpty()
        val chatTitle = text(o["chat_title"]).orEmpty()
        return PulseCard(
            id = id,
            kind = text(o["kind"]).orEmpty(),
            level = text(o["level"]).orEmpty(),
            title = text(o["title"]).orEmpty(),
            quote = text(o["quote"]).orEmpty(),
            news = text(o["news"]).orEmpty(),
            why = text(o["why"]).orEmpty(),
            profile = profile,
            chatId = chatId,
            chatTitle = chatTitle,
            kanbanTask = text(o["kanban_task"]),
            doItElsewhere = text(o["do_it_elsewhere"])?.takeIf { it.isNotEmpty() },
            messageId = int(o["message_id"]),
            createdAt = time(o["created_at"]),
            seenAt = time(o["seen_at"]),
            briefedAt = time(o["briefed_at"]),
            itemId = int(o["item_id"]),
            topic = text(o["topic"]).orEmpty(),
            back = text(o["back"]).orEmpty(),
            backActedAt = time(o["back_acted_at"]),
            actedAt = time(o["acted_at"]),
            brief = text(o["brief"]).orEmpty(),
            dismissedAt = time(o["dismissed_at"]),
            restUntil = time(o["rest_until"]),
            doneAt = time(o["done_at"]),
            doneBy = text(o["done_by"]).orEmpty(),
            rating = text(o["rating"]).orEmpty(),
            reason = text(o["reason"]).orEmpty(),
            ratedAt = time(o["rated_at"]),
            learned = preference(
                o["learned"],
                chatPlace = PulsePreference.chatPlace(profile, chatId),
                chatTitle = chatTitle,
            ),
            looked = strings(o["looked"]),
            proposal = proposal(o["proposal"]),
            look = look(o["look"]),
            subject = text(o["subject"]).orEmpty(),
            updatedAt = time(o["updated_at"]),
        )
    }

    /** GET /pulse/feed's body; null when it isn't a feed answer (no cards list). */
    fun feedPage(root: JsonObject): PulseFeedPage? {
        val cards = root["cards"] as? JsonArray ?: return null
        val home = text(root["home_chat_id"])?.trim()
        val trouble = text(root["trouble"])?.trim()
        return PulseFeedPage(
            cards = cards.mapNotNull(::card),
            unseen = int(root["unseen"]) ?: 0,
            levels = levels(root["levels"]),
            homeChatId = home?.takeIf { it.isNotEmpty() },
            profile = text(root["profile"])?.trim()?.takeIf { it.isNotEmpty() },
            quietNow = PulseQuietReason.from(text(root["quiet_now"])),
            quietEndsAt = if (PulseQuietReason.from(text(root["quiet_now"])) == null) null else time(root["quiet_ends_at"]),
            trouble = trouble?.takeIf { it.isNotEmpty() },
            night = night(root["night"]),
            briefTime = text(root["brief_time"])?.let(PulseReportTime::minutes),
        )
    }

    fun levels(element: JsonElement?): Map<String, PulseLevel> {
        val o = element as? JsonObject ?: return emptyMap()
        val found = LinkedHashMap<String, PulseLevel>()
        for ((kind, raw) in o) {
            PulseLevel.from(text(raw))?.let { found[kind] = it }
        }
        return found
    }

    fun night(element: JsonElement?): PulseNight? {
        val times = element as? JsonArray ?: return null
        if (times.size != 2) return null
        val start = text(times[0])?.let(PulseReportTime::minutes) ?: return null
        val end = text(times[1])?.let(PulseReportTime::minutes) ?: return null
        if (start == end) return null
        return PulseNight(start, end)
    }

    fun proposal(element: JsonElement?): PulseProposal? {
        val o = element as? JsonObject ?: return null
        val id = int(o["id"]) ?: return null
        val state = PulseProposal.State.from(text(o["state"])) ?: return null
        return PulseProposal(
            id = id,
            kind = text(o["kind"]).orEmpty(),
            line = text(o["line"]).orEmpty(),
            state = state,
            note = text(o["note"]).orEmpty(),
            expiresAt = time(o["expires_at"]),
            changeId = text(o["change_id"])?.takeIf { it.isNotEmpty() },
            undoId = text(o["undo_id"])?.takeIf { it.isNotEmpty() },
        )
    }

    fun action(element: JsonElement?): PulseLookAction? {
        val o = element as? JsonObject ?: return null
        val does = text(o["does"])?.takeIf { it in setOf("ask", "open", "draft", "done", "later") } ?: return null
        val label = text(o["label"]).orEmpty().trim()
        val value = when (does) {
            "ask" -> text(o["say"]).orEmpty()
            "draft" -> text(o["text"]).orEmpty()
            "open" -> text(o["url"]).orEmpty()
            else -> ""
        }
        val needsValue = does == "ask" || does == "draft" || does == "open"
        if (label.isEmpty() && needsValue) return null
        if (needsValue && value.trim().isEmpty()) return null
        // The links a chat card's open button may open, as the plugin's check allows.
        if (does == "open" && !value.startsWith("http://") && !value.startsWith("https://") &&
            !value.startsWith("mailto:") && !value.startsWith("tel:") && !value.startsWith("sms:") &&
            !value.startsWith("maps:") && !value.startsWith("geo:")
        ) {
            return null
        }
        return PulseLookAction(does = does, label = label, value = value, url = if (does == "open") value else null)
    }

    fun look(element: JsonElement?): PulseLook? {
        val o = element as? JsonObject ?: return null
        val shape = text(o["shape"]) ?: return null
        val facts = o["facts"] as? JsonObject ?: JsonObject(emptyMap())
        val actions = mutableListOf<PulseLookAction>()
        for (raw in (o["actions"] as? JsonArray).orEmpty()) {
            if (actions.size >= 2) break
            val action = action(raw) ?: continue
            if (actions.none { it.does == action.does }) actions += action
        }
        return PulseLook(
            body = lookBody(shape, facts) ?: PulseLookBody.Plain,
            line = text(o["line"]).orEmpty(),
            detail = text(o["detail"]).orEmpty(),
            actions = actions,
            reminder = bool(o["reminder"]) ?: false,
        )
    }

    private fun lookBody(shape: String, facts: JsonObject): PulseLookBody? {
        fun fact(key: String): String = text(facts[key]).orEmpty().trim()
        return when (shape) {
            "date" -> {
                val day = day(fact("day")) ?: return null
                PulseLookBody.Date(day.first, fact("what"), fact("whose"))
            }
            "due" -> {
                val due = day(fact("due")) ?: return null
                PulseLookBody.Due(due.first, due.second, day(fact("noticed"))?.first)
            }
            "runs" -> {
                val raw = facts["results"] as? JsonArray ?: return null
                val results = raw.mapNotNull(::text)
                if (results.size != raw.size || results.isEmpty()) return null
                if (results.any { it != "ok" && it != "fail" }) return null
                PulseLookBody.Runs(fact("job"), results.takeLast(10).map { it == "ok" })
            }
            "promise" -> {
                if (fact("said").isEmpty()) return null
                PulseLookBody.Promise(fact("said"), fact("person"), fact("where"), fact("when"))
            }
            "status" -> {
                val label = fact("label")
                val state = PulseLookState.from(fact("state")) ?: return null
                if (label.isEmpty()) return null
                PulseLookBody.Status(label, state)
            }
            "steps" -> {
                val raw = facts["names"] as? JsonArray ?: return null
                val names = raw.mapNotNull(::text)
                val at = int(facts["at"]) ?: return null
                if (names.size != raw.size || names.size < 2 || names.any { it.isEmpty() } || at !in names.indices) return null
                PulseLookBody.Steps(names, at)
            }
            "number" -> {
                val label = fact("label")
                val value = double(facts["value"]) ?: return null
                if (label.isEmpty() || !value.isFinite()) return null
                fun finite(key: String): Double? = double(facts[key])?.takeIf { it.isFinite() }
                PulseLookBody.Number(
                    label = label,
                    value = value,
                    unit = fact("unit"),
                    was = finite("was"),
                    limit = finite("limit"),
                    better = PulseBetter.from(fact("better")),
                )
            }
            "waiting" -> {
                val person = fact("person")
                val what = fact("what")
                if (person.isEmpty() || what.isEmpty()) return null
                PulseLookBody.Waiting(person, what, day(fact("since"))?.first)
            }
            "found" -> {
                val asked = fact("asked")
                val answer = fact("answer")
                val place = fact("where")
                if (asked.isEmpty() || answer.isEmpty() || place.isEmpty()) return null
                PulseLookBody.Found(asked, answer, place)
            }
            "brief" -> {
                val counts = facts["counts"] as? JsonObject ?: JsonObject(emptyMap())
                PulseLookBody.Brief(
                    summary = fact("summary"),
                    today = strings(facts["today"]),
                    open = strings(facts["open"]),
                    held = maxOf(0, int(counts["held"]) ?: 0),
                )
            }
            // "drawn" draws a chat card, which this build doesn't; the card shows its words.
            else -> null
        }
    }

    /** "2026-11-20" or "2026-11-20T15:00", in the phone's zone; null for a junk day. */
    fun day(value: String): Pair<Long, Boolean>? {
        if (value.isEmpty()) return null
        val parts = value.split("T", limit = 2)
        val dayParts = parts[0].split("-")
        if (dayParts.size != 3) return null
        val year = dayParts[0].toIntOrNull() ?: return null
        val month = dayParts[1].toIntOrNull() ?: return null
        val dayOfMonth = dayParts[2].toIntOrNull() ?: return null
        var hasTime = false
        var hour = 0
        var minute = 0
        if (parts.size == 2) {
            val clock = parts[1].split(":")
            if (clock.size != 2) return null
            hour = clock[0].toIntOrNull() ?: return null
            minute = clock[1].toIntOrNull() ?: return null
            if (hour !in 0 until 24 || minute !in 0 until 60) return null
            hasTime = true
        }
        return runCatching {
            val date = java.time.LocalDate.of(year, month, dayOfMonth)
            val at = date.atTime(hour, minute).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            at to hasTime
        }.getOrNull()
    }

    fun preference(element: JsonElement?, chatPlace: String = "", chatTitle: String = ""): PulsePreference? {
        val o = element as? JsonObject ?: return null
        val scope = text(o["scope"]) ?: return null
        if (scope !in PulsePreference.SCOPES) return null
        val effect = double(o["effect"]) ?: if (scope == "habit") 0.0 else return null
        val value = text(o["value"]).orEmpty()
        val named = text(o["chat_title"]).orEmpty()
        val quiet = strings(o["quiet"]).filter { it in PulsePreference.PARTS }
        val acts = strings(o["acts_in"]).filter { it in PulsePreference.PARTS || it == "night" }
        if (scope == "habit" && quiet.isEmpty()) return null
        return PulsePreference(
            scope = scope,
            value = value,
            effect = effect,
            useful = maxOf(0.0, double(o["useful"]) ?: 0.0),
            votes = maxOf(0.0, double(o["votes"]) ?: 0.0),
            pushCount = maxOf(0, int(o["pushes"]) ?: 0),
            chatTitle = if (named.isEmpty() && chatPlace.isNotEmpty() && value == chatPlace) chatTitle else named,
            quietParts = quiet,
            actsIn = acts,
        )
    }

    fun lesson(element: JsonElement?): PulseLesson? {
        val o = element as? JsonObject ?: return null
        val id = int(o["id"]) ?: return null
        val what = text(o["what"]) ?: return null
        return PulseLesson(
            id = id,
            kind = text(o["kind"]).orEmpty(),
            what = what,
            value = text(o["value"]).orEmpty(),
            cause = text(o["cause"]).orEmpty(),
            createdAt = time(o["created_at"]),
            chatTitle = text(o["chat_title"]).orEmpty(),
        )
    }

    fun lessons(element: JsonElement?): List<PulseLesson> =
        (element as? JsonArray).orEmpty().mapNotNull(::lesson)

    // Lenient field readers.

    internal fun text(element: JsonElement?): String? =
        (element as? JsonPrimitive)?.takeIf { it.isString }?.content

    internal fun bool(element: JsonElement?): Boolean? =
        (element as? JsonPrimitive)?.booleanOrNull

    internal fun int(element: JsonElement?): Int? {
        val primitive = element as? JsonPrimitive ?: return null
        if (primitive is JsonNull) return null
        return primitive.intOrNull ?: primitive.contentOrNull?.trim()?.toIntOrNull()
    }

    internal fun double(element: JsonElement?): Double? {
        val primitive = element as? JsonPrimitive ?: return null
        if (primitive is JsonNull) return null
        return primitive.doubleOrNull ?: primitive.contentOrNull?.trim()?.toDoubleOrNull()
    }

    /** Epoch milliseconds from an ISO string (with or without an offset) or an epoch. */
    internal fun time(element: JsonElement?): Long? {
        val primitive = element as? JsonPrimitive ?: return null
        if (primitive is JsonNull) return null
        val raw = primitive.contentOrNull?.trim().orEmpty()
        if (raw.isEmpty() || raw == "null") return null
        return CronScheduleText.parseDate(raw)?.toEpochMilli()
    }

    internal fun strings(element: JsonElement?): List<String> =
        (element as? JsonArray).orEmpty().mapNotNull(::text)
}

/**
 * The words on the Pulse screen that are about time (iOS `PulseTopicTint.stamp`,
 * `PulseLook.relativeDay`, `PulseRest.backText` and `PulseQuiet.backText`):
 * the app language's clock, and days said as days, never hard-coded English.
 */
object PulseText {

    /** A parsed wire day ("2026-11-20" or "2026-11-20T15:00") as the phone's time. */
    fun wireDate(raw: String, zone: ZoneId = ZoneId.systemDefault()): Long? =
        PulseParse.day(raw)?.first

    /** The time for today's, else the weekday and time (iOS `PulseTopicTint.stamp`). */
    fun stamp(
        at: Long,
        now: Long = System.currentTimeMillis(),
        locale: Locale = formattingLocale(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): String {
        val instant = Instant.ofEpochMilli(at)
        val time = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale).format(instant.atZone(zone))
        return if (daysBetween(now, at, zone) == 0) {
            time
        } else {
            val weekday = instant.atZone(zone).dayOfWeek.getDisplayName(TextStyle.SHORT, locale)
            "$weekday $time"
        }
    }

    /** A day in whole days ("today", "tomorrow", "in 3 days"), as iOS' named relative formatter says it. */
    fun relativeDay(
        at: Long,
        now: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): String {
        val days = daysBetween(now, at, zone)
        return when {
            days == 0 -> tr("today")
            days == 1 -> tr("tomorrow")
            days == -1 -> tr("yesterday")
            days > 1 -> trf("in %s days", days)
            else -> trf("%s days ago", -days)
        }
    }

    /** "5 min. ago", "in 2 hours": a clock time said relative to now. */
    fun relative(at: Long, now: Long = System.currentTimeMillis()): String {
        val seconds = (at - now) / 1000
        val magnitude = abs(seconds)
        val future = seconds > 0
        val (count, unit) = when {
            magnitude < 60 -> return if (future) tr("in a moment") else tr("just now")
            magnitude < 90 * 60 -> maxOf(1L, (magnitude / 60.0).roundToInt().toLong()) to "minute"
            magnitude < 20 * 3600 -> (magnitude / 3_600.0).roundToInt().toLong() to "hour"
            else -> (magnitude / 86_400.0).roundToInt().toLong() to "day"
        }
        val noun = if (count == 1L) unit else "${unit}s"
        return if (future) "$count $noun" else "$count $noun ago"
    }

    /** "08:00 · 2 left", or "08:00" for a brief that brought no cards. */
    fun briefStamp(
        createdAt: Long?,
        isSummary: Boolean,
        isHandled: Boolean,
        left: Int,
        locale: Locale = formattingLocale(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): String? {
        val time = createdAt?.let {
            DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale)
                .format(Instant.ofEpochMilli(it).atZone(zone))
        }
        if (isSummary) return time
        val leftText = if (isHandled) tr("All handled") else trf("%s left", left)
        return listOfNotNull(time, leftText).joinToString(" · ")
    }

    /** A date's day as the pick draws it: weekday, month and day. */
    fun dayLine(at: Long, locale: Locale = formattingLocale(), zone: ZoneId = ZoneId.systemDefault()): String =
        DateTimeFormatter.ofPattern("EEE MMM d", locale).format(Instant.ofEpochMilli(at).atZone(zone))

    /** A day and a time, for something due. */
    fun dueLine(
        at: Long,
        hasTime: Boolean,
        locale: Locale = formattingLocale(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): String {
        val atZone = Instant.ofEpochMilli(at).atZone(zone)
        return if (hasTime) {
            DateTimeFormatter.ofPattern("EEE MMM d, ", locale).format(atZone) +
                DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale).format(atZone)
        } else {
            DateTimeFormatter.ofPattern("EEE MMM d", locale).format(atZone)
        }
    }

    /** The last moment of [at]'s day, by which a due with no time is due. */
    fun endOfDay(at: Long, zone: ZoneId = ZoneId.systemDefault()): Long =
        Instant.ofEpochMilli(at).atZone(zone).toLocalDate().plusDays(1)
            .atStartOfDay(zone).toInstant().toEpochMilli() - 1
}

/** Where a Pulse topic's colour comes from (iOS `PulseTopicTint.color(topic:)`), as a named tone. */
enum class PulseTopicTone { ACCENT, BLUE, PURPLE, TEAL, GREEN, ORANGE, INDIGO, SECONDARY }

fun pulseTopicTone(topic: String): PulseTopicTone = when (topic) {
    "commitment", "promise", "follow-up" -> PulseTopicTone.ACCENT
    "date", "reminder" -> PulseTopicTone.BLUE
    "watch" -> PulseTopicTone.PURPLE
    "intention", "interest" -> PulseTopicTone.TEAL
    "fact" -> PulseTopicTone.GREEN
    "deadline" -> PulseTopicTone.ORANGE
    "next" -> PulseTopicTone.INDIGO
    else -> PulseTopicTone.SECONDARY
}
