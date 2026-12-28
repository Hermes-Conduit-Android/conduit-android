package app.conduit.android.data

import app.conduit.android.net.DashboardHttpException
import app.conduit.android.proto.BotProfile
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
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/**
 * What the plugin holds one of your agents to in one room with other people's
 * agents (iOS `RoomChoices`): the join card sets them for a room someone else
 * hosts. Port of `RoomChoices.swift`.
 */
data class RoomChoices(
    /** `talk`, `look`, `data` or `custom`. */
    val tools: String,
    val customTools: List<String> = emptyList(),
    /** `helps`, `ask` or `nothing`. */
    val share: String,
    val searchChats: Boolean,
    /** `joins`, `asked` or `listens`. */
    val takesPart: String = "joins",
    val dailyLimit: Int = 40,
    val note: String = "",
    /** Run work (plugin 0.137+); null from a plugin without it. */
    val runWork: Boolean? = null,
    /** False while the room has none of its own: these are the agent's defaults. */
    val saved: Boolean = true,
) {
    /** Every choice, as the plugin takes them (run work only when the plugin has it). */
    fun body(): JsonObject = buildJsonObject {
        put("tools", tools)
        put("custom_tools", buildJsonArray { customTools.forEach { add(JsonPrimitive(it)) } })
        put("share", share)
        put("search_chats", searchChats)
        put("takes_part", takesPart)
        put("daily_limit", dailyLimit)
        put("note", note)
        runWork?.let { put("run_work", it) }
    }

    companion object {
        const val NOTE_LIMIT = 1000

        /** The note cut to the plugin's limit, which counts code points. */
        fun clippedNote(text: String): String {
            if (text.codePointCount(0, text.length) <= NOTE_LIMIT) return text
            return text.substring(0, text.offsetByCodePoints(0, NOTE_LIMIT))
        }

        /** The turns a day the join card offers, with [value] among them when it is another (1 to 500). */
        fun dailyLimitSteps(value: Int): List<Int> = (listOf(5, 10, 20, 40, 80, 150, 300, 500, value)).toSortedSet().toList()

        /** Choices as the plugin shows them, or null without the three every plugin sends. */
        fun parse(value: JsonElement?, saved: Boolean): RoomChoices? {
            val obj = value as? JsonObject ?: return null
            val tools = obj.str("tools") ?: return null
            val share = obj.str("share") ?: return null
            val search = (obj["search_chats"] as? JsonPrimitive)?.booleanOrNull ?: return null
            return RoomChoices(
                tools = tools,
                customTools = (obj["custom_tools"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty(),
                share = share,
                searchChats = search,
                takesPart = obj.str("takes_part") ?: "joins",
                dailyLimit = (obj["daily_limit"] as? JsonPrimitive)?.intOrNull ?: 40,
                note = obj.str("note") ?: "",
                runWork = (obj["run_work"] as? JsonPrimitive)?.booleanOrNull,
                saved = saved,
            )
        }
    }
}

private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

/** A room someone you've linked invited this Hermes to, as the plugin shows it (iOS `RoomInvite`). */
data class RoomInvite(
    val link: String,
    val roomId: String,
    /** Who invited you, by the name the Link shows them; empty for a Link without one. */
    val from: String,
    val name: String,
    val people: List<String>,
    val hostAgents: List<String>,
    /** How many of your agents it has places for. */
    val places: Int,
    val expiresAtSeconds: Long?,
    /** `waiting`, `joined`, `declined`, `started`, `cancelled`, `left`, `ended` or `lapsed`; a newer status is kept. */
    val status: String,
    val reason: String?,
    val joined: List<Agent>,
    /** The profiles that can join, in the plugin's order. */
    val profiles: List<String>,
    val choices: Map<String, RoomChoices>,
    val gone: List<Agent> = emptyList(),
    val justMe: Boolean = false,
    val justMeOffered: Boolean = false,
    val removed: Boolean = false,
) {
    data class Agent(val profile: String, val displayName: String, val handle: String? = null, val reason: String? = null)

    /** The Link and the room: the same room over another Link is another invite. */
    val id: String get() = "$link/$roomId"
}

/** One of your bots joining a room it is invited to (iOS `RoomInviteAgent`). */
data class RoomInviteAgent(val profile: String, val handle: String, val displayName: String, val choices: RoomChoices) {
    /** As the plugin takes it, with every choice. */
    fun body(): JsonObject = buildJsonObject {
        put("profile", profile)
        put("handle", handle)
        put("display_name", displayName)
        put("choices", choices.body())
    }

    companion object {
        /**
         * Your bots with the handles a room of your own bots would give them,
         * each with its choices; null when one has none or two would claim one handle.
         */
        fun agents(bots: List<BotProfile>, choices: Map<String, RoomChoices>): List<RoomInviteAgent>? {
            val handles = GroupMentions.roomHandles(bots) ?: return null
            return bots.zip(handles).map { (bot, handle) ->
                RoomInviteAgent(bot.name, handle, bot.displayLabel, choices[bot.name] ?: return null)
            }
        }
    }
}

/** What Group Chats lists of the invites (iOS `RoomInviteRows`). */
object RoomInviteRows {
    /**
     * Those waiting on you or on the room, and those that started, ran out, or were
     * cancelled or ended until removed. One you declined or left was your own doing.
     */
    fun rows(invites: List<RoomInvite>, dismissed: Set<String>): List<RoomInvite> = invites.filter { invite ->
        when (invite.status) {
            "waiting", "joined" -> true
            "started", "cancelled", "lapsed", "ended" -> !invite.removed && invite.id !in dismissed
            else -> false
        }
    }

    /** One waiting on you or on the room stays. */
    fun canRemove(invite: RoomInvite): Boolean = invite.status != "waiting" && invite.status != "joined"
}

/** How many of your bots the join card brings (iOS `RoomInviteLimits`). */
object RoomInviteLimits {
    /** The host refuses more: a room has six agents, and one is the inviter's (`room_invites.py`). */
    const val MAX_AGENTS = 5

    fun canPick(picked: Int, places: Int): Boolean = picked < minOf(places, MAX_AGENTS)

    fun canJoin(picked: Int, places: Int): Boolean = picked >= 1 && picked <= minOf(places, MAX_AGENTS)

    /** The bots picked that the invite no longer lists. */
    fun unlisted(picked: Set<String>, profiles: List<String>): Set<String> = picked - profiles.toSet()
}

/** What Group Chats and the join card say about an invite (iOS `RoomInviteText`). */
object RoomInviteText {
    fun sender(invite: RoomInvite): String = invite.from.ifEmpty { tr("Someone you've linked with") }

    fun line(invite: RoomInvite): String {
        val sender = sender(invite)
        return when (invite.status) {
            "waiting" -> trf("%s invited you", sender)
            "joined" -> tr("You joined, waiting for the room to start")
            "started" -> if (invite.justMe) tr("Started, and you're in it without your agents") else tr("Started with your agents in it")
            "lapsed" -> tr("The invite ran out")
            "declined" -> tr("You declined")
            "left" -> if (invite.justMe) tr("You left") else tr("Your agents left")
            "cancelled" -> when (invite.reason) {
                "withdrawn" -> trf("%s took it back", sender)
                "lapsed" -> tr("It ran out before the room started")
                "too_few" -> tr("Too few joined, so it didn't start")
                "start_failed" -> tr("Their Hermes couldn't start it")
                "refused" -> tr("It started, but your agents couldn't be added")
                "started_without_you" -> tr("It started without you")
                else -> tr("It was called off")
            }
            "ended" -> when (invite.reason) {
                "removed" -> trf("%s took your agents out", sender)
                "disbanded" -> trf("%s ended the room", sender)
                else -> tr("It ended")
            }
            else -> tr("It ended")
        }
    }

    /** A row's line: one waiting on you says until when. */
    fun rowLine(invite: RoomInvite, locale: Locale = formattingLocale(), zone: ZoneId = ZoneId.systemDefault()): String {
        val at = invite.expiresAtSeconds
        if (invite.status != "waiting" || at == null) return line(invite)
        val label = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
            .withLocale(locale).format(Instant.ofEpochSecond(at).atZone(zone))
        return trf("%s invited you, answer by %s", sender(invite), label)
    }

    /** Why an answer didn't go. A 504 is the mailbox taking longer than the request: the answer is still on its way. */
    fun answerRefusal(error: Throwable, joining: Boolean): String {
        if (error is DashboardHttpException && error.status == 504) {
            return tr("Your Hermes is still sending your answer. The invite shows it once it has.")
        }
        val words = (error as? DashboardHttpException)?.userMessage ?: (error.message ?: error.toString())
        return if (joining) trf("Could not join: %s", words) else trf("Could not decline: %s", words)
    }
}

/**
 * The plugin's invites routes (iOS `RoomInvitesClient`). Like the drafts', they take no
 * profile: the invites are the installation's. An answer waits on the rooms mailbox,
 * which takes it to the host.
 */
class RoomInvitesApi(private val request: RoomPluginRequest) {

    suspend fun invites(): List<RoomInvite> = parseList(request.call("GET", PATH, null))

    /** Joins with [agents], or declines with none; [justMe] joins with none of them. */
    suspend fun answer(invite: RoomInvite, agents: List<RoomInviteAgent>, justMe: Boolean = false): RoomInvite {
        val body = buildJsonObject {
            put("link", invite.link)
            put("room_id", invite.roomId)
            put("agents", buildJsonArray { agents.forEach { add(it.body()) } })
            if (justMe) put("just_me", true)
        }
        val response = request.call("POST", "$PATH/answer", body)
        if ((response["ok"] as? JsonPrimitive)?.booleanOrNull != true) throw RoomInviteMalformed()
        return parseInvite(response["invite"]) ?: throw RoomInviteMalformed()
    }

    /** Takes a finished invite off Group Chats on the Hermes, so every phone stops listing it. */
    suspend fun remove(invite: RoomInvite): RoomInvite {
        val body = buildJsonObject { put("link", invite.link); put("room_id", invite.roomId) }
        val response = request.call("POST", "$PATH/remove", body)
        if ((response["ok"] as? JsonPrimitive)?.booleanOrNull != true) throw RoomInviteMalformed()
        return parseInvite(response["invite"]) ?: throw RoomInviteMalformed()
    }

    companion object {
        const val PATH = "/api/plugins/conduit_push/rooms/invites"

        /** An invite the list can't show (no room, Link, name or status) is left out, not the whole list. */
        fun parseList(response: JsonObject): List<RoomInvite> {
            if ((response["ok"] as? JsonPrimitive)?.booleanOrNull != true) throw RoomInviteMalformed()
            val rows = response["invites"] as? JsonArray ?: throw RoomInviteMalformed()
            return rows.mapNotNull { parseInvite(it) }
        }

        fun parseInvite(value: JsonElement?): RoomInvite? {
            val obj = value as? JsonObject ?: return null
            val roomId = obj.str("room_id")?.takeIf { it.isNotEmpty() } ?: return null
            val link = obj.str("link")?.takeIf { it.isNotEmpty() } ?: return null
            val name = obj.str("name") ?: return null
            val status = obj.str("status")?.takeIf { it.isNotEmpty() } ?: return null
            val profiles = ArrayList<String>()
            val choices = LinkedHashMap<String, RoomChoices>()
            for (entry in (obj["profiles"] as? JsonArray).orEmpty()) {
                val e = entry as? JsonObject ?: continue
                val profile = e.str("profile")?.takeIf { it.isNotEmpty() } ?: continue
                if (profile in choices) continue
                val read = RoomChoices.parse(e["choices"], saved = false) ?: continue
                profiles += profile
                choices[profile] = read
            }
            return RoomInvite(
                link = link,
                roomId = roomId,
                from = obj.str("from") ?: "",
                name = name,
                people = (obj["people"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.contentOrNull },
                hostAgents = (obj["agents"] as? JsonArray).orEmpty().mapNotNull { ((it as? JsonObject)?.str("display_name")) },
                places = (obj["slots"] as? JsonPrimitive)?.intOrNull ?: 0,
                expiresAtSeconds = (obj["expires_at"] as? JsonPrimitive)?.doubleOrNull?.takeIf { it > 0 }?.toLong(),
                status = status,
                reason = obj.str("reason")?.takeIf { it.isNotEmpty() },
                joined = agents(obj["joined"]),
                profiles = profiles,
                choices = choices,
                gone = goneAgents(obj["gone"]),
                justMe = (obj["just_me"] as? JsonPrimitive)?.booleanOrNull ?: false,
                justMeOffered = (obj["just_me_offered"] as? JsonPrimitive)?.booleanOrNull ?: false,
                removed = (obj["removed"] as? JsonPrimitive)?.booleanOrNull ?: false,
            )
        }

        private fun goneAgents(value: JsonElement?): List<RoomInvite.Agent> = (value as? JsonArray).orEmpty().mapNotNull {
            val a = it as? JsonObject ?: return@mapNotNull null
            RoomInvite.Agent(a.str("profile") ?: return@mapNotNull null, a.str("display_name") ?: return@mapNotNull null, a.str("handle"), a.str("reason"))
        }

        private fun agents(value: JsonElement?): List<RoomInvite.Agent> = (value as? JsonArray).orEmpty().mapNotNull {
            val a = it as? JsonObject ?: return@mapNotNull null
            RoomInvite.Agent(a.str("profile") ?: return@mapNotNull null, a.str("display_name") ?: return@mapNotNull null)
        }
    }
}

/** A room-plugin call with no profile: `method`, `path`, JSON body. */
fun interface RoomPluginRequest {
    suspend fun call(method: String, path: String, body: JsonObject?): JsonObject
}

class RoomInviteMalformed : IOException(tr("Hermes answered in a way this version of Conduit doesn't understand. Update Conduit and try again."))

/** The invites Group Chats last read; an invite just answered takes its own place (iOS `LinkedRoomInvites.adopt`). */
fun List<RoomInvite>.adopting(invite: RoomInvite): List<RoomInvite> {
    val at = indexOfFirst { it.id == invite.id }
    return if (at >= 0) toMutableList().also { it[at] = invite } else listOf(invite) + this
}
