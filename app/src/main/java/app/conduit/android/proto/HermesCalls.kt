package app.conduit.android.proto

import app.conduit.android.data.tr
import app.conduit.android.data.trf
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * Calls from Hermes (iOS issue 449), ported from `Conduit/Voice/HermesCalls.swift`
 * and `HermesTestCall.swift`: the call a push carries, the host's call
 * settings (the notifier plugin's `/calls` routes), and the words the test
 * call and the missed call say.
 */

/** The call a `call.requested` push carries: the relay's `call` object. */
data class HermesCallRequest(
    /** The host's watch id; empty when the push lost its call object. */
    val id: String,
    /** How the job ended, or what Hermes waits on; null when the push didn't say. */
    val kind: Kind?,
    /** The job's title (the user's own words); null with redaction on. */
    val title: String?,
    val sessionIds: List<String>,
    /** Why Hermes calls, in its words; null with redaction or previews off. */
    val reason: String? = null,
    /** A scheduled job's run placed it: its chat takes no messages. */
    val scheduled: Boolean = false,
) {
    enum class Kind(val wire: String) {
        Done("done"), Failed("failed"), Stopped("stopped"),

        /** Hermes waits on the user's approval (an alert call, iOS #449 step 4). */
        Approval("approval"),

        /** Hermes waits on the user's answer to a question. */
        Question("question"),
    }

    companion object {
        const val TYPE = "call.requested"
        const val MAX_TITLE = 120
        const val MAX_REASON = 200
        private val ID_PATTERN = Regex("^[A-Za-z0-9_-]{8,64}$")

        /**
         * The call a push of `call.requested` carries. One whose `call` object
         * was dropped (the relay's size guard) is still a call, without details.
         */
        fun parse(value: JsonElement?, type: String?): HermesCallRequest? {
            if (type != TYPE) return null
            val call = value as? JsonObject ?: JsonObject(emptyMap())
            val id = call.str("id")?.takeIf { ID_PATTERN.matches(it) } ?: ""
            val sessions = (call["session_ids"] as? JsonArray).orEmpty()
                .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() }
                .filter { it.isNotEmpty() }
            return HermesCallRequest(
                id = id,
                kind = call.str("kind")?.let { wire -> Kind.values().firstOrNull { it.wire == wire } },
                title = cleaned(call.str("title"), MAX_TITLE),
                sessionIds = sessions.take(4),
                reason = cleaned(call.str("reason"), MAX_REASON),
                scheduled = (call["scheduled"] as? JsonPrimitive)?.booleanOrNull == true,
            )
        }

        /** One line without double quotes (it is quoted to the model), clipped; null when nothing is left. */
        fun cleaned(text: String?, max: Int): String? {
            if (text == null) return null
            val oneLine = text.replace("\"", "'").split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ")
            return oneLine.takeIf { it.isNotEmpty() }?.take(max)
        }

        private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
    }
}

/** What the user did with a ringing call that the host should hear of (iOS `HermesCallOutcome`). */
enum class HermesCallOutcome(val wire: String) { Declined("declined"), Missed("missed") }

/**
 * A declined or missed call, told to the host so Hermes hears it in that
 * chat's next turn (plugin 0.15+; iOS `HermesCallOutcomeOutbox.Entry.payload`).
 */
data class HermesCallOutcomeReport(
    val callId: String,
    val outcome: HermesCallOutcome,
    val sessionIds: List<String>,
    val kind: String?,
    val title: String?,
    val reason: String?,
    val profile: String?,
    val atMillis: Long,
) {
    /** The plugin's body: how long ago rather than when, so the host's clock never matters. */
    fun payload(nowMillis: Long): JsonObject = buildJsonObject {
        put("call_id", callId)
        put("session_ids", buildJsonArray { sessionIds.forEach { add(JsonPrimitive(it)) } })
        put("outcome", outcome.wire)
        val age = ((nowMillis - atMillis) / 1000).coerceIn(0L, MAX_AGE_SECONDS)
        put("age_s", age.toInt())
        kind?.let { put("kind", it) }
        title?.let { put("title", it) }
        reason?.let { put("reason", it) }
    }

    companion object {
        /** Inside the day the plugin keeps one (calls_store.py OUTCOME_TTL_S). */
        const val MAX_AGE_SECONDS = 23L * 60 * 60

        /** Null for a call with no id: the host has nothing to match it to. */
        fun of(outcome: HermesCallOutcome, call: HermesCallRequest, fallbackSession: String?, profile: String?, atMillis: Long): HermesCallOutcomeReport? {
            if (call.id.isEmpty()) return null
            val sessions = call.sessionIds.ifEmpty { listOfNotNull(fallbackSession) }
            return HermesCallOutcomeReport(call.id, outcome, sessions, call.kind?.wire, call.title, call.reason, profile, atMillis)
        }
    }
}

/** The profile's call settings on the Hermes host (notifier plugin 0.13+). */
data class HermesCallSettings(
    val enabled: Boolean = false,
    val whenAsked: Boolean = true,
    /** Hermes may call on its own judgment (plugin 0.14+); null when the host lacks it. */
    val decides: Boolean? = null,
    /** Calls about an approval or question Hermes waits on, or a failed turn (0.14+). */
    val alerts: Boolean? = null,
    /** Alert calls wait 10 minutes while the user follows the turn on a screen (0.122+). */
    val quietAtScreen: Boolean? = null,
    val minGapSeconds: Int = 120,
    val perHour: Int = 6,
    val perDay: Int = 20,
    /** The user's own words on what's worth a call Hermes decides to make (0.16+). */
    val rules: String? = null,
    val avoidPlaces: List<String>? = null,
    val avoidUnknownPlace: Boolean? = null,
) {
    /** Only the settings the host has: an older plugin refuses unknown ones. */
    fun payload(): JsonObject = buildJsonObject {
        put("enabled", enabled)
        put("when_asked", whenAsked)
        put("min_gap_s", minGapSeconds)
        put("per_hour", perHour)
        put("per_day", perDay)
        decides?.let { put("decides", it) }
        alerts?.let { put("alerts", it) }
        quietAtScreen?.let { put("quiet_at_screen", it) }
        rules?.let { put("rules", it) }
        avoidPlaces?.let { places -> put("avoid_places", buildJsonArray { places.take(MAX_AVOID_PLACES).forEach { add(JsonPrimitive(it)) } }) }
        avoidUnknownPlace?.let { put("avoid_unknown_place", it) }
    }

    companion object {
        const val MAX_AVOID_PLACES = 20

        /** Null when the host's object lacks a required field (iOS `init?(json:)`). */
        fun parse(json: JsonElement?): HermesCallSettings? {
            val o = json as? JsonObject ?: return null
            fun bool(key: String) = (o[key] as? JsonPrimitive)?.booleanOrNull
            fun int(key: String) = (o[key] as? JsonPrimitive)?.intOrNull
            return HermesCallSettings(
                enabled = bool("enabled") ?: return null,
                whenAsked = bool("when_asked") ?: return null,
                decides = bool("decides"),
                alerts = bool("alerts"),
                quietAtScreen = bool("quiet_at_screen"),
                minGapSeconds = int("min_gap_s") ?: return null,
                perHour = int("per_hour") ?: return null,
                perDay = int("per_day") ?: return null,
                rules = (o["rules"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull,
                avoidPlaces = (o["avoid_places"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
                avoidUnknownPlace = bool("avoid_unknown_place"),
            )
        }
    }
}

/** What `GET /calls` answers: the settings, their bounds, and whether this profile is paired. */
data class HermesCallsStatus(
    val paired: Boolean,
    val settings: HermesCallSettings,
    val minGapBounds: IntRange = DEFAULT_MIN_GAP,
    val perHourBounds: IntRange = DEFAULT_PER_HOUR,
    val perDayBounds: IntRange = DEFAULT_PER_DAY,
    /** The longest "what's worth a call" note the host keeps. */
    val rulesMax: Int = DEFAULT_RULES_MAX,
    val watches: Int = 0,
) {
    companion object {
        val DEFAULT_MIN_GAP = 30..3_600
        val DEFAULT_PER_HOUR = 1..30
        val DEFAULT_PER_DAY = 1..60
        const val DEFAULT_RULES_MAX = 500

        fun parse(response: JsonObject): HermesCallsStatus? {
            if ((response["ok"] as? JsonPrimitive)?.booleanOrNull != true) return null
            val settings = HermesCallSettings.parse(response["settings"]) ?: return null
            val bounds = response["bounds"] as? JsonObject
            fun range(key: String, fallback: IntRange): IntRange {
                val entry = bounds?.get(key) as? JsonObject ?: return fallback
                val low = (entry["min"] as? JsonPrimitive)?.intOrNull ?: return fallback
                val high = (entry["max"] as? JsonPrimitive)?.intOrNull ?: return fallback
                return if (low <= high) low..high else fallback
            }
            return HermesCallsStatus(
                paired = (response["paired"] as? JsonPrimitive)?.booleanOrNull ?: false,
                settings = settings,
                minGapBounds = range("min_gap_s", DEFAULT_MIN_GAP),
                perHourBounds = range("per_hour", DEFAULT_PER_HOUR),
                perDayBounds = range("per_day", DEFAULT_PER_DAY),
                rulesMax = (response["rules_max"] as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 } ?: DEFAULT_RULES_MAX,
                watches = (response["watches"] as? JsonPrimitive)?.intOrNull ?: 0,
            )
        }
    }
}

/** Where the host's test ring went, as `POST /calls/test` answers (iOS `HermesTestCallResult`). */
data class HermesTestCallResult(
    val outcome: Outcome,
    /** The device calls ring, as it named itself when it paired. */
    val deviceName: String? = null,
    /** The first 8 characters of its relay installation id. */
    val deviceInstallation: String? = null,
    val ringRefused: String? = null,
    val reason: String? = null,
) {
    enum class Outcome(val wire: String) {
        Rang("rang"), NotRung("not_rung"), Muted("muted"), AppleRefused("apple_refused"),
        Refused("refused"), Blocked("blocked"), RelayFailed("relay_failed"), Computer("computer"), Nowhere("nowhere"),
    }

    /** It rang somewhere. */
    val rang: Boolean get() = outcome == Outcome.Rang || outcome == Outcome.Computer

    /** The device it went to is this one: its installation id starts with the one the host named. */
    fun wentHere(thisInstallationId: String?): Boolean {
        val short = deviceInstallation ?: return false
        val here = thisInstallationId ?: return false
        return short.length == 8 && here.lowercase().startsWith(short.lowercase())
    }

    /**
     * What Settings says (iOS strings, "iPhone" read as "phone"; Android has no Focus or Apple relay words).
     *
     * [directArmed] reads a `computer` outcome as this phone's own Direct
     * rings feed: the host calls whoever polls `/calls/rings` lately the
     * computer, and a Direct-armed phone is that poller, with no relay
     * pairing file for the host to name it by. [rangViaDirectFeed] says the
     * feed actually carried this test ring to the phone, which decides a
     * `relay_failed` outcome the feed ring then rang anyway.
     */
    fun message(thisInstallationId: String?, directArmed: Boolean = false, rangViaDirectFeed: Boolean = false): String {
        val here = wentHere(thisInstallationId)
        val name = deviceName ?: tr("The paired device")
        return when (outcome) {
            Outcome.Rang ->
                if (here) "Rang this phone. Answer it to hear that calls work."
                else trf("Rang %s. Calls from this profile go to that device.", name)
            Outcome.Computer ->
                if (directArmed) "Rang this phone. Answer it to hear that calls work."
                else "Rang Conduit on your computer. No phone is paired with this profile."
            Outcome.NotRung -> trf("%s got a notification instead of a ring.", name)
            Outcome.Muted -> trf("Nothing rang: %s turned off this kind of notification.", name)
            Outcome.AppleRefused -> "Nothing reached $name: the push service refused it (${reason ?: "?"})."
            Outcome.Refused -> tr("Nothing rang: the relay no longer knows this profile's devices. Pair this profile again in Settings > Notifications.")
            Outcome.Blocked -> tr("Nothing rang: something in front of the push relay, such as a firewall or blocklist, refused your Hermes host.")
            Outcome.RelayFailed ->
                if (rangViaDirectFeed) "Rang this phone. Answer it to hear that calls work."
                else tr("Nothing rang: the push relay couldn't take the call. Try again in a moment.")
            Outcome.Nowhere -> tr("Nothing rang: no device is paired with this profile, and no computer running Conduit is asking for its calls.")
        }
    }

    companion object {
        /** The chat a test ring names (the plugin's calls.TEST_CALL_SESSION). No chat has it. */
        const val TEST_SESSION_ID = "conduit-test-call"

        private val WORD = Regex("^[A-Za-z0-9_.' -]{1,80}$")

        private fun word(value: JsonElement?): String? =
            (value as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { WORD.matches(it) }

        fun parse(response: JsonObject): HermesTestCallResult? {
            if ((response["ok"] as? JsonPrimitive)?.booleanOrNull != true) return null
            val test = response["test"] as? JsonObject ?: return null
            val wire = (test["outcome"] as? JsonPrimitive)?.contentOrNull
            val outcome = Outcome.values().firstOrNull { it.wire == wire } ?: return null
            val device = test["device"] as? JsonObject
            val name = (device?.get("name") as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.take(64)
            return HermesTestCallResult(
                outcome = outcome,
                deviceName = name,
                deviceInstallation = word(device?.get("installation")),
                ringRefused = word(test["ring_refused"]),
                reason = word(test["reason"]),
            )
        }
    }
}

/** What the host says calls are ready for: whether "Hermes can call me" does anything yet. */
enum class HermesCallAvailability { Available, CallsOff, WhenAskedOff, NotPaired }

fun HermesCallsStatus.availability(): HermesCallAvailability = when {
    !paired -> HermesCallAvailability.NotPaired
    !settings.enabled -> HermesCallAvailability.CallsOff
    !settings.whenAsked -> HermesCallAvailability.WhenAskedOff
    else -> HermesCallAvailability.Available
}

/**
 * Whether "Hermes can call me" may be turned on for this profile: the host
 * says this profile is paired (a relay pairing exists for it), or this phone
 * is paired with it over Direct Connection — Android's transport with no
 * relay, whose pairing is app-local and armed by Settings > Notifications.
 * iOS has no Direct transport and gates on [HermesCallsStatus.paired] alone.
 */
fun HermesCallsStatus.canEnableCalls(directArmed: Boolean): Boolean = paired || directArmed

/** Words the call settings and a ringing call say (iOS `HermesCallCopy`, `HermesCallSettingsFormat`). */
object HermesCallCopy {
    /** "“Check the server” finished." and the like; [name] is the bot that calls. */
    fun outcome(kind: HermesCallRequest.Kind?, title: String?, name: String = DEFAULT_NAME): String {
        when (kind) {
            HermesCallRequest.Kind.Approval -> return if (name == DEFAULT_NAME) tr("Hermes needs your OK.") else trf("%s needs your OK.", name)
            HermesCallRequest.Kind.Question -> return if (name == DEFAULT_NAME) tr("Hermes has a question for you.") else trf("%s has a question for you.", name)
            else -> Unit
        }
        if (title == null) return when (kind) {
            HermesCallRequest.Kind.Done -> tr("Your job finished.")
            HermesCallRequest.Kind.Failed -> tr("Your job failed.")
            HermesCallRequest.Kind.Stopped -> tr("Your job stopped before finishing.")
            else -> tr("Your job ended.")
        }
        return when (kind) {
            HermesCallRequest.Kind.Done -> trf("“%s” finished.", title)
            HermesCallRequest.Kind.Failed -> trf("“%s” failed.", title)
            HermesCallRequest.Kind.Stopped -> trf("“%s” stopped before finishing.", title)
            else -> trf("“%s” ended.", title)
        }
    }

    const val DEFAULT_NAME = "Hermes"

    /** A ringing call that didn't connect. */
    fun missedCallTitle(name: String = DEFAULT_NAME): String =
        if (name == DEFAULT_NAME) tr("Missed call from Hermes") else trf("Missed call from %s", name)

    val TALK_ACTION: String get() = tr("Talk")
    val CALL_BACK_ACTION: String get() = tr("Call Back")
    val OPEN_CHAT_ACTION: String get() = tr("Open Chat")

    /** The spacing choices offered, inside the host's bounds, with the current one kept even when unusual. */
    fun gapChoices(bounds: IntRange, current: Int): List<Int> =
        (listOf(30, 60, 120, 300, 600, 1_800, 3_600).filter { it in bounds } + current).distinct().sorted()

    /** "2 minutes", "1 hour, 30 minutes", "45 seconds". */
    fun gap(seconds: Int): String {
        val h = seconds / 3600
        val m = seconds % 3600 / 60
        val s = seconds % 60
        fun unit(n: Int, word: String) = "$n $word" + if (n == 1) "" else "s"
        val parts = buildList {
            if (h > 0) add(unit(h, "hour"))
            if (m > 0) add(unit(m, "minute"))
            if (s > 0) add(unit(s, "second"))
        }
        return if (parts.isEmpty()) "0 seconds" else parts.joinToString(", ")
    }

    /** The note as the host keeps it: each line trimmed, no empty lines. */
    fun rules(text: String): String =
        text.lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n")

    /**
     * The host counts characters as Unicode scalars (Python): hold a note to its
     * limit in those, never cutting inside a surrogate pair. Null when it fits.
     */
    fun limitRules(text: String, max: Int): String? {
        if (text.codePointCount(0, text.length) <= max) return null
        val end = text.offsetByCodePoints(0, max)
        return text.substring(0, end)
    }
}
