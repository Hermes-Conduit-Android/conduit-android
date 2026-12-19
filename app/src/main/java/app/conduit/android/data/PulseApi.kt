package app.conduit.android.data

import app.conduit.android.net.DashboardHttp
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException

/**
 * Pulse's dashboard routes (`/api/plugins/conduit_push/pulse…`), ported from
 * iOS `Conduit/Services/PulseFeed.swift` and `PulseSettings.swift`
 * (`PulseClient`). Pulse is one per host, so the routes take no profile.
 * The models and the lenient JSON readers live in [Pulse.kt] ([PulseParse]);
 * this file adds the settings state, what Pulse learned and left out, and
 * the calls themselves.
 */
class PulseApi(
    private val http: DashboardHttp,
    private val capabilities: () -> NotifierPluginCapabilities = { NotifierPluginCapabilities() },
) {

    /** GET /pulse/feed; [proposals] brings suggestion cards, [looks] each card's pick. */
    suspend fun feed(proposals: Boolean = true, looks: Boolean = true): PulseFeedPage {
        val query = mutableListOf<Pair<String, String>>()
        if (proposals) query += "proposals" to "1"
        if (looks) query += "looks" to "1"
        val page = PulseParse.feedPage(http.json("GET", "$BASE/feed", query))
        if (page == null) throw IOException("Hermes answered the Pulse feed without a cards list.")
        return page
    }

    /** Marks [ids] seen, or every card the feed shows for null. */
    suspend fun markSeen(ids: List<Int>? = null, proposals: Boolean = false) {
        val body = buildJsonObject {
            if (ids == null) put("ids", JsonNull)
            else put("ids", buildJsonArray { ids.forEach { add(JsonPrimitive(it)) } })
            if (proposals) put("proposals", true)
        }
        http.json("POST", "$BASE/feed/seen", body = body)
    }

    /** A thumbs rating; the lessons it made and, for Wrong time, when the card comes back. */
    suspend fun rate(card: Int, up: Boolean, reason: PulseDownReason? = null): PulseRated {
        val body = buildJsonObject {
            put("card", card)
            put("rating", if (up) "up" else "down")
            if (reason != null && !up) put("reason", reason.wire)
        }
        val answer = http.json("POST", "$BASE/rate", body = body)
        return PulseRated(
            lessons = PulseParse.lessons(answer["learned"]),
            restUntil = PulseParse.time(answer["rest_until"]),
        )
    }

    /** Marks a card done, or takes the mark off; whether it changed. */
    suspend fun markDone(card: Int, done: Boolean): Boolean {
        val body = buildJsonObject {
            put("card", card)
            put("done", done)
        }
        return PulseParse.bool(http.json("POST", "$BASE/done", body = body)["changed"]) ?: false
    }

    /** Do it on a card: Pulse reads the chat it opened once Hermes has answered (iOS `acted(card:chat:newChat:)`). */
    suspend fun acted(card: Int, chat: PulseActedChat? = null, newChat: Boolean = false) {
        http.json("POST", "$BASE/acted", body = actedBody(card, chat, newChat, capabilities()))
    }

    /** Not now, or Put back; whether it changed, and when the card comes back. */
    suspend fun dismiss(card: Int, dismissed: Boolean, until: PulseRest? = null): PulseDismissal {
        val body = buildJsonObject {
            put("card", card)
            put("dismissed", dismissed)
            if (until != null) put("until", until.wire)
        }
        val answer = http.json("POST", "$BASE/dismiss", body = body)
        return PulseDismissal(
            changed = PulseParse.bool(answer["changed"]) ?: false,
            restUntil = PulseParse.time(answer["rest_until"]),
        )
    }

    /** Everything Settings > Pulse shows (iOS `PulseState`). */
    suspend fun state(): PulseState =
        PulseStateParse.state(http.json("GET", BASE))
            ?: throw IOException("Hermes answered Pulse's settings without saying whether Pulse is on.")

    /** Changes settings; answers with the new state. */
    suspend fun update(changes: JsonObject): PulseState =
        PulseStateParse.state(http.json("PUT", BASE, body = changes))
            ?: throw IOException("Hermes answered Pulse's settings without saying whether Pulse is on.")

    /** Sends today's look through the chats now (POST /pulse/report). */
    suspend fun sendReport() {
        http.json("POST", "$BASE/report", body = buildJsonObject {})
    }

    /** GET /pulse/learned: lessons, the loudness ladder, and what learning holds. */
    suspend fun learned(): PulseLearned {
        val answer = http.json("GET", "$BASE/learned")
        return PulseStateParse.learned(answer)
            ?: throw IOException("Hermes answered what Pulse learned without a lessons list.")
    }

    /** Undoes one lesson (POST /pulse/learned/undo). */
    suspend fun undoLesson(lesson: Int): PulseLearned {
        val answer = http.json(
            "POST", "$BASE/learned/undo",
            body = buildJsonObject { put("id", lesson) },
        )
        return PulseStateParse.learned(answer)
            ?: throw IOException("Hermes answered what Pulse learned without a lessons list.")
    }

    /** Forgets what Pulse learned about one thing, or everything for null (POST /pulse/learned/reset). */
    suspend fun resetPreference(preference: PulsePreference?): PulseLearned {
        val body = if (preference != null) {
            buildJsonObject {
                put("scope", preference.scope)
                put("value", preference.value)
            }
        } else {
            buildJsonObject {
                put("scope", "everything")
                put("value", "")
            }
        }
        val answer = http.json("POST", "$BASE/learned/reset", body = body)
        return PulseStateParse.learned(answer)
            ?: throw IOException("Hermes answered what Pulse learned without a lessons list.")
    }

    /** Sets one kind's loudness on the ladder (PUT /pulse/levels). */
    suspend fun setLevel(level: PulseLevel, kind: String): PulseLearned {
        val body = buildJsonObject {
            put("kind", kind)
            put("level", level.wire)
        }
        val answer = http.json("PUT", "$BASE/levels", body = body)
        return PulseStateParse.learned(answer)
            ?: throw IOException("Hermes answered what Pulse learned without a lessons list.")
    }

    /** What the latest reports left out, and why (GET /pulse/left_out). */
    suspend fun leftOut(): List<PulseLeftOut> {
        val answer = http.json("GET", "$BASE/left_out")
        val entries = answer["left_out"] as? JsonArray
            ?: throw IOException("Hermes answered what Pulse left out without its list.")
        return entries.mapNotNull(PulseStateParse::leftOut)
    }

    /** Makes a card of something a report left out (POST /pulse/left_out/bring_up). */
    suspend fun bringUp(id: Int): PulseCard {
        val answer = http.json(
            "POST", "$BASE/left_out/bring_up",
            body = buildJsonObject { put("id", id) },
        )
        return PulseParse.card(answer["card"])
            ?: throw IOException("Hermes brought the item up without its card.")
    }

    /** Add on a suggestion (POST /pulse/proposals/{id}/add): returns the proposal with its `change_id`. */
    suspend fun addProposal(id: Int): PulseProposal = proposalAction(id, "add")

    /** Not now on a suggestion (POST /pulse/proposals/{id}/dismiss): it won't be added, and its card goes. */
    suspend fun dismissProposal(id: Int): PulseProposal = proposalAction(id, "dismiss")

    /** Undo on an added suggestion (POST /pulse/proposals/{id}/undo): returns the proposal with its `undo_id`. */
    suspend fun undoProposal(id: Int): PulseProposal = proposalAction(id, "undo")

    private suspend fun proposalAction(id: Int, action: String): PulseProposal {
        val answer = http.json("POST", "$BASE/proposals/$id/$action", body = buildJsonObject {})
        return PulseParse.proposal(answer["proposal"])
            ?: throw IOException("Hermes answered the suggestion without the suggestion.")
    }

    companion object {
        const val BASE = "/api/plugins/conduit_push/pulse"

        /**
         * The acted body (iOS rules): `card` always; `chat` only when given,
         * `new_chat` only for a new chat with no chat named. Each goes only
         * when the plugin reports it, so older servers get just `card`.
         */
        fun actedBody(card: Int, chat: PulseActedChat?, newChat: Boolean, caps: NotifierPluginCapabilities): JsonObject =
            buildJsonObject {
                put("card", card)
                if (chat != null && caps.reports("pulse_acted_chat")) {
                    put("chat", buildJsonObject { put("profile", chat.profile); put("id", chat.id) })
                }
                if (newChat && chat == null && caps.reports("pulse_do_it_elsewhere")) put("new_chat", true)
            }
    }
}

/** The chat a Do it opened, as `acted` names it (iOS `PulseActedChat`). */
data class PulseActedChat(val profile: String, val id: String)

/** The chat Pulse speaks in (iOS `PulseHomeChat`). */
data class PulseHomeChat(val id: String, val title: String = "", val pinned: Boolean = false)

/**
 * Everything Settings > Pulse shows (iOS `PulseState`, GET /pulse). Only the
 * fields the Android settings section reads and writes are kept; the rest of
 * the plugin's answer is ignored, as iOS' lenient reader does.
 */
data class PulseState(
    val enabled: Boolean = false,
    val running: Boolean = false,
    val staleBuild: Boolean = false,
    /** Why the dashboard can't run Pulse while it isn't running; "" for the restart hint. */
    val hostProblem: String = "",
    val homeChat: PulseHomeChat? = null,
    val homeProblem: String = "",
    /** The profile Pulse runs in; null from an older plugin. */
    val profile: String? = null,
    /** The title Pulse looks for its chat by; "Pulse" when the plugin names none. */
    val homeTitle: String = "Pulse",
    val dailyReport: Boolean = false,
    /** "HH:MM" times, as the plugin sends them. */
    val reportTimes: List<String> = emptyList(),
    /** The morning brief's time, "HH:MM". */
    val briefTime: String = "07:00",
    val memory: Boolean = false,
    /** Memory keeps deadlines from the Shortcuts inbox; null from an older plugin. */
    val inboxDeadlines: Boolean? = null,
    /** Pulse's turns look things up before they write; null from an older plugin. */
    val lookFirst: Boolean? = null,
    /** Pulse reads where the user is; off until the user turns it on; null from an older plugin. */
    val whereYouAre: Boolean? = null,
    /** This phone shares its location in the background now, which Where you are reads. */
    val whereReady: Boolean = false,
    /** Walking past: with Where you are, the phone watches a few kinds of shop; on by default; null from an older plugin. */
    val walkingPast: Boolean? = null,
    /** A private Pulse push says only that Pulse has something; null from an older plugin. */
    val privatePushes: Boolean? = null,
    /** Follow-ups on promises and to-dos are on. */
    val followups: Boolean = false,
    /** How much Pulse nudges: one of [PulseNudgeText.levels]. */
    val nudge: String = PulseNudgeText.DEFAULT_LEVEL,
    /** Memory items by kind. */
    val memoryCounts: Map<String, Int> = emptyMap(),
    /** Weekdays Pulse keeps to itself, Monday 0 to Sunday 6. */
    val quietDays: List<Int> = emptyList(),
    val quietUntil: Long? = null,
    val quietNow: PulseQuietReason? = null,
    val quietEndsAt: Long? = null,
    val night: PulseNight? = null,
) {
    /** Settings > Pulse says to update Hermes rather than restart the dashboard. */
    val hermesTooOld: Boolean get() = enabled && !running && hostProblem == "hermes_too_old"
}

/** How much Pulse nudges (iOS `PulseNudge`). */
object PulseNudgeText {
    val levels = listOf("gentle", "balanced", "eager")
    const val DEFAULT_LEVEL = "balanced"

    fun title(level: String): String = when (level) {
        "gentle" -> tr("Gentle")
        "eager" -> tr("Eager")
        else -> tr("Balanced")
    }

    fun detail(level: String): String = when (level) {
        "gentle" -> tr("Only what's worth interrupting you for: one reminder a day, and promises checked less often.")
        "eager" -> tr("Small things too: six reminders a day, and promises checked sooner.")
        else -> tr("A heads-up on what's open or coming due: three reminders a day.")
    }
}

/** GET /pulse/learned (iOS `PulseLearned`). */
data class PulseLearned(
    val lessons: List<PulseLesson> = emptyList(),
    val levels: Map<String, PulseLevel> = emptyMap(),
    /** What learning holds, strongest first; empty from an older plugin. */
    val preferences: List<PulsePreference> = emptyList(),
)

/**
 * Something the latest reports, or the latest look ahead, considered and
 * left out, and why (iOS `PulseLeftOut`, GET /pulse/left_out).
 */
data class PulseLeftOut(
    val id: Int,
    /** What it's about (a report item's topic, as its card would say). */
    val kind: String = "",
    val text: String,
    /** Why it stayed out: "quieted", "muted", "off", "over_limit", "skipped", "not_picked", "resting" or "unanswered". */
    val decision: String = "",
    val skip: String = "",
    /** What learning held against it, for one learning kept out. */
    val learned: PulsePreference? = null,
    val chatTitle: String = "",
    val createdAt: Long? = null,
    /** "report", or "look_ahead" for the daily look two weeks ahead; "" before 0.88.0. */
    val from: String = "",
    /** The card Bring it up made of it; null until then. */
    val cardId: Int? = null,
) {
    /** Kept out by what the user taught Pulse or set, rather than by the report's own picking. */
    val isKeptOut: Boolean get() = decision in KEPT_OUT

    /** Left out by the daily look ahead rather than a report. */
    val isLookAhead: Boolean get() = from == "look_ahead"

    /** Why it stayed out, in a line. */
    val reason: String
        get() = when (decision) {
            "quieted" -> tr("What you did with cards like this kept it out")
            "muted" -> tr("You said things from this chat aren't relevant")
            "off" -> tr("You turned this kind off")
            "over_limit" -> if (isLookAhead) tr("Picked, but the look ahead was full") else tr("Picked, but the report was full")
            "not_picked" -> if (isLookAhead) tr("Not picked in the look ahead") else tr("Not picked for the report")
            "unanswered" -> if (isLookAhead) tr("The look ahead passed over it") else tr("The report passed over it")
            "resting" -> if (skip == "rated") tr("Resting after your thumbs down") else tr("Resting after you said Not now")
            else -> when (skip) {
                "done" -> tr("Already done")
                "covered" -> tr("Your calendar, reminders or a scheduled job covers it")
                "underway" -> tr("You or Hermes are already on it")
                "raised" -> tr("Brought up lately, and nothing changed since")
                "rated" -> tr("You said before that it wasn't useful")
                "minor" -> tr("Too minor to bring up")
                "shapeless" -> tr("Didn't fit a card type")
                else -> tr("Pulse chose to leave it out")
            }
        }

    companion object {
        private val KEPT_OUT = setOf("quieted", "muted", "off")
    }
}

/** Reading Pulse's settings, learned and left-out JSON, as iOS' `init?(json:)` does. */
object PulseStateParse {

    /** Null unless the body is Pulse's state (it says whether Pulse is on). */
    fun state(root: JsonObject): PulseState? {
        val enabled = PulseParse.bool(root["enabled"]) ?: return null
        val homeChat = (root["home_chat"] as? JsonObject)?.let { chat ->
            val id = PulseParse.text(chat["id"])?.takeIf { it.isNotEmpty() } ?: return@let null
            PulseHomeChat(
                id = id,
                title = PulseParse.text(chat["title"]).orEmpty(),
                pinned = PulseParse.bool(chat["pinned"]) ?: false,
            )
        }
        val briefTime = PulseParse.text(root["brief_time"])
            ?.takeIf { PulseReportTime.minutes(it) != null } ?: "07:00"
        val nudge = PulseParse.text(root["nudge"])
            ?.takeIf { it in PulseNudgeText.levels } ?: PulseNudgeText.DEFAULT_LEVEL
        return PulseState(
            enabled = enabled,
            running = PulseParse.bool(root["running"]) ?: false,
            staleBuild = PulseParse.bool(root["stale_build"]) ?: false,
            hostProblem = PulseParse.text(root["host_problem"]).orEmpty(),
            homeChat = homeChat,
            homeProblem = PulseParse.text(root["home_problem"]).orEmpty(),
            profile = PulseParse.text(root["profile"])?.trim()?.takeIf { it.isNotEmpty() },
            homeTitle = PulseParse.text(root["home_title"])?.takeIf { it.isNotEmpty() } ?: "Pulse",
            dailyReport = PulseParse.bool(root["daily_report"]) ?: false,
            reportTimes = PulseParse.strings(root["report_times"])
                .filter { PulseReportTime.minutes(it) != null },
            briefTime = briefTime,
            memory = PulseParse.bool(root["memory"]) ?: false,
            inboxDeadlines = PulseParse.bool(root["inbox_deadlines"]),
            lookFirst = PulseParse.bool(root["look_first"]),
            whereYouAre = PulseParse.bool(root["where"]),
            whereReady = PulseParse.bool(root["where_ready"]) ?: false,
            walkingPast = PulseParse.bool(root["spots"]),
            privatePushes = PulseParse.bool(root["private_pushes"]),
            followups = PulseParse.bool(root["followups"]) ?: false,
            nudge = nudge,
            memoryCounts = counts(root["memory_counts"]),
            quietDays = quietDays(root["quiet_days"]),
            quietUntil = PulseParse.time(root["quiet_until"]),
            quietNow = PulseQuietReason.from(PulseParse.text(root["quiet_now"])),
            quietEndsAt = PulseParse.time(root["quiet_ends_at"]),
            night = PulseParse.night(root["night"]),
        )
    }

    /** Null when it isn't a learned answer (no lessons list). */
    fun learned(root: JsonObject): PulseLearned? {
        val lessons = root["lessons"] as? JsonArray ?: return null
        return PulseLearned(
            lessons = lessons.mapNotNull(PulseParse::lesson),
            levels = PulseParse.levels(root["levels"]),
            preferences = (root["preferences"] as? JsonArray).orEmpty()
                .mapNotNull { PulseParse.preference(it) },
        )
    }

    fun leftOut(element: JsonElement?): PulseLeftOut? {
        val o = element as? JsonObject ?: return null
        val id = PulseParse.int(o["id"]) ?: return null
        val text = PulseParse.text(o["text"])
        if (text.isNullOrEmpty()) return null
        val chatTitle = PulseParse.text(o["chat_title"]).orEmpty()
        return PulseLeftOut(
            id = id,
            kind = PulseParse.text(o["kind"]).orEmpty(),
            text = text,
            decision = PulseParse.text(o["decision"]).orEmpty(),
            skip = PulseParse.text(o["skip"]).orEmpty(),
            learned = PulseParse.preference(
                o["learned"],
                chatPlace = PulsePreference.chatPlace(
                    PulseParse.text(o["profile"]).orEmpty(),
                    PulseParse.text(o["chat_id"]).orEmpty(),
                ),
                chatTitle = chatTitle,
            ),
            chatTitle = chatTitle,
            createdAt = PulseParse.time(o["created_at"]),
            from = PulseParse.text(o["from"]).orEmpty(),
            cardId = PulseParse.int(o["card_id"]),
        )
    }

    /** `{name: count}` objects (memory items by kind). */
    fun counts(element: JsonElement?): Map<String, Int> {
        val o = element as? JsonObject ?: return emptyMap()
        val found = LinkedHashMap<String, Int>()
        for ((key, raw) in o) {
            PulseParse.int(raw)?.let { found[key] = it }
        }
        return found
    }

    /** The plugin's weekdays (Monday 0 to Sunday 6), valid and in order. */
    fun quietDays(element: JsonElement?): List<Int> =
        (element as? JsonArray).orEmpty()
            .mapNotNull { PulseParse.int(it) }
            .filter { it in 0 until 7 }
            .distinct()
            .sorted()
}
