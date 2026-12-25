package app.conduit.android.proto

import app.conduit.android.data.BotCategories
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

/**
 * Hermes Bot Mode: the bot roster and the canonical Bot Chat (iOS
 * `Conduit/Services/BotModeModels.swift`).
 *
 * A bot is an ordinary Hermes profile; its canonical DM is the profile's ONE
 * session titled exactly "Bot Chat". Identity is the NAME, consulted on every
 * open — never a stored client-side session pointer.
 */
object BotMode {
    /** A wire constant, never a user-facing literal (iOS `canonicalChatTitle`). */
    const val CANONICAL_CHAT_TITLE = "Bot Chat"

    /** Upper bound for the per-profile exact-title lookup (iOS `lookupSessionLimit`). */
    const val LOOKUP_SESSION_LIMIT = 200

    /** The `ui_meta` key bots keep their presentation under (iOS `BotManagement.uiMetaKey`). */
    const val UI_META_KEY = "hermes-bots"

    fun isDefaultProfile(name: String): Boolean = name.trim().lowercase() == "default"
}

/** The roster's `canonical_session` field (iOS `BotCanonicalSession`). */
data class BotCanonicalSession(
    val id: String,
    val resolvedId: String?,
    val lastActive: Double?,
    val preview: String?,
)

/** A bot's category as its profile keeps it: `sectionId` + `sectionName` (iOS `BotCategoryTag`). */
data class BotCategoryTag(val id: String, val name: String)

/** One roster row: a Hermes profile as Bot Mode presents it (iOS `BotProfile`). */
data class BotProfile(
    /** The profile name, the wire identity every bot-scoped RPC addresses. */
    val name: String,
    /** `ui_meta['hermes-bots'].title`, the user's customized bot title. */
    val botTitle: String? = null,
    val displayName: String = "",
    val profileDescription: String = "",
    val model: String? = null,
    val provider: String? = null,
    val hasAvatar: Boolean = false,
    val isPinned: Boolean = false,
    val isHiddenByMeta: Boolean = false,
    val appearanceColor: String? = null,
    val canonicalSession: BotCanonicalSession? = null,
    /** `last_session.last_active`, the freshest human conversation. */
    val lastActive: Double? = null,
    val previousNames: List<String> = emptyList(),
    val isDefault: Boolean = false,
    /** The raw `ui_meta['hermes-bots']` object, kept whole for round trips. */
    val botMeta: JsonObject = JsonObject(emptyMap()),
    /** The starter face it wears while it has no picture (see [StarterFaces.assign]). */
    val starterFace: Int? = null,
    val category: BotCategoryTag? = null,
    /** `ui_meta_revisions['hermes-bots']`: the compare-and-swap revision a ui_meta write is built from (null on a gateway without revisions). */
    val botMetaRevision: Int? = null,
    /** The combined dashboard it lives on when that isn't the one on screen; null for this dashboard's. */
    val dashboardId: String? = null,
    /** Names the picture it wears, so a changed one is read again; null until known (`BotPictureRevisions`). */
    val pictureRevision: String? = null,
) {
    val id: String get() = name

    /** Tells two dashboards' bots of one name apart where they share a list. */
    val key: String get() = if (dashboardId == null) name else "$dashboardId\u001F$name"

    /** Its starter face, if the roster gave it one. */
    val faceLook: StarterFace? get() = starterFace?.let { StarterFaces.face(it) }

    /** Its color: the one Hermes keeps for it, else its starter face's. */
    val shownColor: String?
        get() = appearanceColor?.trim()?.takeIf { it.isNotEmpty() } ?: faceLook?.hex

    /** Removable from Conduit: never the gateway's primary profile. */
    val isDeletable: Boolean get() = !isDefault && !BotMode.isDefaultProfile(name)

    /**
     * Upstream `displayName`: the customized title, else the profile's display
     * name, else the profile name capitalized (iOS `displayLabel`).
     */
    val displayLabel: String
        get() {
            val title = botTitle?.trim().orEmpty()
            if (title.isNotEmpty()) return title
            val shown = displayName.trim()
            // A display name that is only the id names it no more than the id.
            if (shown.isEmpty() || shown == name) return name.replaceFirstChar { it.uppercase() }
            return shown
        }

    /** The canonical chat positively confirmed by the roster, if any. */
    val canonicalSessionId: String? get() = canonicalSession?.id?.trim()?.takeIf { it.isNotEmpty() }

    /** When it last talked: the Bot Chat's, else the newest conversation's. */
    val lastActivity: Double? get() = canonicalSession?.lastActive ?: lastActive

    companion object {
        /** Roster ordering: pinned first, then newest activity, ties by name (iOS `displayOrder`). */
        fun displayOrder(bots: List<BotProfile>): List<BotProfile> =
            bots.sortedWith { a, b ->
                when {
                    a.isPinned != b.isPinned -> if (a.isPinned) -1 else 1
                    (a.lastActivity ?: 0.0) != (b.lastActivity ?: 0.0) ->
                        (b.lastActivity ?: 0.0).compareTo(a.lastActivity ?: 0.0)
                    else -> a.name.compareTo(b.name)
                }
            }
    }
}

/** A `profiles.list` answer reduced to what Bots Home consumes (iOS `BotRosterSnapshot`). */
data class BotRosterSnapshot(
    val bots: List<BotProfile>,
    val supportsBotProtocol: Boolean = false,
    /** The `profiles.list` answer as Hermes sent it, kept so the phone can save it. */
    val raw: JsonObject? = null,
)

object BotRosterParse {

    /** Null when [result] is not a profiles envelope: a decode failure, never "no bots". */
    fun roster(result: JsonElement): BotRosterSnapshot? {
        val obj = result as? JsonObject ?: return null
        val rows = obj["profiles"] as? JsonArray ?: return null
        val bots = rows.mapNotNull { (it as? JsonObject)?.let(::row) }
        return BotRosterSnapshot(
            bots = StarterFaces.assign(bots),
            supportsBotProtocol = bool(obj["bot_mode_protocol"]) ?: false,
            raw = obj,
        )
    }

    private fun row(obj: JsonObject): BotProfile? {
        val name = string(obj["name"])?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val meta = (obj["ui_meta"] as? JsonObject)?.get(BotMode.UI_META_KEY) as? JsonObject
        return BotProfile(
            name = name,
            botTitle = string(meta?.get("title")),
            displayName = string(obj["display_name"]) ?: "",
            profileDescription = string(obj["description"]) ?: "",
            model = string(obj["model"]),
            provider = string(obj["provider"]),
            hasAvatar = bool(obj["has_avatar"]) ?: false,
            isPinned = bool(meta?.get("pinned")) ?: false,
            isHiddenByMeta = bool(meta?.get("hidden")) ?: false,
            appearanceColor = string(meta?.get("color")),
            canonicalSession = canonical(obj["canonical_session"]),
            lastActive = number((obj["last_session"] as? JsonObject)?.get("last_active")),
            previousNames = (obj["previous_names"] as? JsonArray)
                ?.mapNotNull { string(it)?.takeIf { s -> s.isNotEmpty() } }
                ?: emptyList(),
            isDefault = bool(obj["is_default"]) ?: false,
            botMeta = meta ?: JsonObject(emptyMap()),
            category = BotCategories.tag(meta),
            botMetaRevision = (obj["ui_meta_revisions"] as? JsonObject)?.let { revisions ->
                if (revisions[BotMode.UI_META_KEY] == null) 0 else int(revisions[BotMode.UI_META_KEY])
            },
        )
    }

    private fun canonical(el: JsonElement?): BotCanonicalSession? {
        val obj = el as? JsonObject ?: return null
        val id = string(obj["id"])?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return BotCanonicalSession(
            id = id,
            resolvedId = string(obj["resolved_id"])?.trim(),
            lastActive = number(obj["last_active"]),
            preview = string(obj["preview"]),
        )
    }

    internal fun string(el: JsonElement?): String? =
        (el as? JsonPrimitive)?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.contentOrNull

    internal fun bool(el: JsonElement?): Boolean? = (el as? JsonPrimitive)?.booleanOrNull

    internal fun number(el: JsonElement?): Double? = (el as? JsonPrimitive)?.doubleOrNull

    internal fun int(el: JsonElement?): Int? = (el as? JsonPrimitive)?.intOrNull
}

/** One `session.list` row as the canonical-chat lookup reads it (iOS `BotChatLookupRow`). */
data class BotChatLookupRow(
    val id: String,
    val resolvedId: String? = null,
    val title: String? = null,
    val rootTitle: String? = null,
) {
    /** Upstream `isCanonicalBotChatHistory`: the root title wins when present. */
    fun isCanonicalTitle(): Boolean {
        val root = rootTitle?.trim().orEmpty()
        if (root.isNotEmpty()) return root == BotMode.CANONICAL_CHAT_TITLE
        return title?.trim().orEmpty() == BotMode.CANONICAL_CHAT_TITLE
    }

    /** The lineage tip when present, else the durable row. */
    val resumeTargetId: String get() = resolvedId?.trim()?.takeIf { it.isNotEmpty() } ?: id
}

object BotChatLookupParse {
    /**
     * FAIL-CLOSED: one malformed row makes the whole answer unreliable, and an
     * unreliable lookup must read as failure (null), because "empty" is what
     * authorizes creating the forever chat (iOS `BotChatLookupDecoder`).
     */
    fun rows(result: JsonElement): List<BotChatLookupRow>? {
        val sessions = (result as? JsonObject)?.get("sessions") as? JsonArray ?: return null
        val out = ArrayList<BotChatLookupRow>(sessions.size)
        for (row in sessions) {
            val obj = row as? JsonObject ?: return null
            val id = BotRosterParse.string(obj["id"])?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            out += BotChatLookupRow(
                id = id,
                resolvedId = BotRosterParse.string(obj["resolved_id"]),
                title = BotRosterParse.string(obj["title"]),
                rootTitle = BotRosterParse.string(obj["root_title"]),
            )
        }
        return out
    }
}

/** What the canonical-chat consultation decided (iOS `BotChatResolution`). */
sealed interface BotChatResolution {
    data class OpenExisting(val registryId: String, val resumeId: String) : BotChatResolution
    data object Create : BotChatResolution
}

/** The lookup answered empty while the roster still confirms a canonical chat: never mint. */
class BotChatUnconfirmedAbsence : Exception("This bot's chat could not be confirmed. Try again.")

object BotChatResolver {
    /** iOS `BotChatResolver.resolve`: open the confirmed row, or create only once absence is confirmed. */
    fun resolve(rows: List<BotChatLookupRow>, rosterCanonicalId: String?): Result<BotChatResolution> {
        val canonicalRows = rows.filter { it.isCanonicalTitle() }
        if (canonicalRows.isNotEmpty()) {
            // Legacy forks can leave more than one canonical-titled row; the
            // roster's registry breaks the tie so the open attaches to the same chat.
            val confirmed = rosterCanonicalId?.trim().orEmpty()
            val pinned = if (confirmed.isNotEmpty()) {
                canonicalRows.firstOrNull { it.id == confirmed || it.resolvedId == confirmed }
            } else {
                null
            }
            val match = pinned ?: canonicalRows[0]
            return Result.success(BotChatResolution.OpenExisting(match.id, match.resumeTargetId))
        }
        if (!rosterCanonicalId?.trim().isNullOrEmpty()) {
            return Result.failure(BotChatUnconfirmedAbsence())
        }
        return Result.success(BotChatResolution.Create)
    }

    /** iOS `BotChatTitleCollision`: another writer took the canonical title; adopt, don't mint. */
    fun isTitleCollision(error: Throwable): Boolean {
        if (error is app.conduit.android.net.RpcError && error.code == 4022) return true
        return (error.message ?: "").lowercase().contains("already in use")
    }
}

/** One starter face: its color and the parts it is drawn from (iOS `StarterFace`). */
data class StarterFace(
    val hue: Double,
    val saturation: Double,
    val antenna: Antenna,
    val bolts: Boolean,
    val head: Head,
    val eyes: Eyes,
) {
    enum class Antenna { None, Pair, Ball, Nub }
    enum class Head { Square, Round, Wide }
    enum class Eyes { Dots, Pills, WideDots, BigDots }

    /** The face's color, behind the head (a near-gray face sits a little darker). */
    val rgb: Triple<Double, Double, Double>
        get() = hslToRgb(hue, saturation, if (saturation < 0.3) 0.5 else 0.58)

    /** The face's color as a bot's color is written in ui_meta. */
    val hex: String
        get() {
            val (r, g, b) = rgb
            fun c(v: Double) = Math.round(v * 255).toInt().coerceIn(0, 255).toString(16).padStart(2, '0')
            return "#" + c(r) + c(g) + c(b)
        }

    /** The head: near white, in the face's hue. */
    val headRgb: Triple<Double, Double, Double> get() = hslToRgb(hue, 0.35, 0.94)

    /** The eyes and bolts: near black, in the face's hue. */
    val inkRgb: Triple<Double, Double, Double> get() = hslToRgb(hue, 0.4, 0.16)

    companion object {
        /** iOS `BotAvatarColor.hslToRGB` (BotManagement.swift:197). */
        fun hslToRgb(hue: Double, saturation: Double, lightness: Double): Triple<Double, Double, Double> {
            val h = ((hue % 360) + 360) % 360 / 360
            val s = saturation.coerceIn(0.0, 1.0)
            val l = lightness.coerceIn(0.0, 1.0)
            if (s <= 0) return Triple(l, l, l)
            val q = if (l < 0.5) l * (1 + s) else l + s - l * s
            val p = 2 * l - q
            fun channel(t0: Double): Double {
                var t = t0
                if (t < 0) t += 1
                if (t > 1) t -= 1
                return when {
                    t < 1.0 / 6 -> p + (q - p) * 6 * t
                    t < 0.5 -> q
                    t < 2.0 / 3 -> p + (q - p) * (2.0 / 3 - t) * 6
                    else -> p
                }
            }
            return Triple(channel(h + 1.0 / 3), channel(h), channel(h - 1.0 / 3))
        }
    }
}

/** The twelve starter faces and who wears which (iOS `StarterFaces`). */
object StarterFaces {
    /** The ui_meta key that holds a bot's face number. */
    const val META_KEY = "face"

    val set: List<StarterFace> = listOf(
        StarterFace(262.0, 0.62, StarterFace.Antenna.Pair, true, StarterFace.Head.Square, StarterFace.Eyes.Dots),
        StarterFace(205.0, 0.58, StarterFace.Antenna.None, false, StarterFace.Head.Square, StarterFace.Eyes.Dots),
        StarterFace(12.0, 0.70, StarterFace.Antenna.Ball, true, StarterFace.Head.Wide, StarterFace.Eyes.Pills),
        StarterFace(158.0, 0.52, StarterFace.Antenna.None, true, StarterFace.Head.Round, StarterFace.Eyes.Dots),
        StarterFace(40.0, 0.78, StarterFace.Antenna.Nub, false, StarterFace.Head.Square, StarterFace.Eyes.WideDots),
        StarterFace(318.0, 0.58, StarterFace.Antenna.Pair, false, StarterFace.Head.Round, StarterFace.Eyes.BigDots),
        StarterFace(225.0, 0.60, StarterFace.Antenna.None, true, StarterFace.Head.Wide, StarterFace.Eyes.Dots),
        StarterFace(180.0, 0.55, StarterFace.Antenna.Ball, false, StarterFace.Head.Square, StarterFace.Eyes.Pills),
        StarterFace(350.0, 0.72, StarterFace.Antenna.None, false, StarterFace.Head.Round, StarterFace.Eyes.WideDots),
        StarterFace(95.0, 0.48, StarterFace.Antenna.Pair, true, StarterFace.Head.Square, StarterFace.Eyes.BigDots),
        StarterFace(290.0, 0.58, StarterFace.Antenna.Nub, true, StarterFace.Head.Wide, StarterFace.Eyes.Dots),
        StarterFace(215.0, 0.18, StarterFace.Antenna.Ball, false, StarterFace.Head.Round, StarterFace.Eyes.Dots),
    )

    /** Face [index]. Past the twelve the hue steps by the golden angle so neighbors stay apart. */
    fun face(index: Int): StarterFace {
        val i = maxOf(0, index)
        if (i < set.size) return set[i]
        val antennas = StarterFace.Antenna.entries
        val heads = StarterFace.Head.entries
        val eyes = StarterFace.Eyes.entries
        return StarterFace(
            hue = (262 + i * 137.508) % 360,
            saturation = 0.6,
            antenna = antennas[i % antennas.size],
            bolts = i % 2 == 1,
            head = heads[(i / 2) % heads.size],
            eyes = eyes[(i / 3) % eyes.size],
        )
    }

    /** The face number a bot's ui_meta holds, if any. */
    fun storedFace(meta: JsonObject): Int? = BotRosterParse.int(meta[META_KEY])?.takeIf { it >= 0 }

    /**
     * The bots with their faces: the one each holds (ui_meta's, else the one a
     * kept copy carries), then the first free face for each of the rest, in the
     * order they were made. Two bots holding the same face both keep it.
     */
    fun assign(bots: List<BotProfile>): List<BotProfile> {
        val faces = HashMap<String, Int>()
        val taken = HashSet<Int>()
        for (bot in bots) {
            val face = storedFace(bot.botMeta) ?: bot.starterFace
            if (face != null) {
                faces[bot.name] = face
                taken += face
            }
        }
        var next = 0
        for (bot in bots.filter { faces[it.name] == null }.sortedWith(::madeEarlier)) {
            while (next in taken) next++
            faces[bot.name] = next
            taken += next
        }
        return bots.map { it.copy(starterFace = faces[it.name]) }
    }

    /** The main bot first, then by `created`, then by name (a bot with no date after dated ones). */
    private fun madeEarlier(a: BotProfile, b: BotProfile): Int {
        val aMain = a.isDefault || BotMode.isDefaultProfile(a.name)
        val bMain = b.isDefault || BotMode.isDefaultProfile(b.name)
        if (aMain != bMain) return if (aMain) -1 else 1
        val aMade = BotRosterParse.number(a.botMeta["created"])
        val bMade = BotRosterParse.number(b.botMeta["created"])
        return when {
            aMade != null && bMade != null && aMade != bMade -> aMade.compareTo(bMade)
            aMade != null && bMade == null -> -1
            aMade == null && bMade != null -> 1
            else -> a.name.compareTo(b.name)
        }
    }
}
