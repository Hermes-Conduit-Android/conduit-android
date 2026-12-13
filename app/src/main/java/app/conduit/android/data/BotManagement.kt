package app.conduit.android.data

import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.proto.BotProfile
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.text.Normalizer
import java.util.Base64

/**
 * Bot management: create, edit, duplicate, pictures. Ported from iOS
 * `Conduit/Services/BotManagement.swift`.
 *
 * A bot is an ordinary Hermes profile, so every write goes to the gateway
 * that owns the profile and every Hermes client sees the same result:
 * identity through `profiles.create`, look in `ui_meta['hermes-bots']`
 * (`profiles.configure`), the picture in the profile's asset store
 * (`profiles.set_asset` / `profiles.get_asset`). Data URLs never go into
 * ui_meta.
 */
object BotManagement {
    /** The `ui_meta` namespace Desktop's bots plugin owns. */
    const val UI_META_KEY = "hermes-bots"

    /** The asset name `profiles.set_asset` accepts. */
    const val AVATAR_ASSET = "avatar"

    /** Avatars are stored as a small square, like Desktop's uploads. */
    const val AVATAR_EDGE = 256

    /** The profile Desktop and the gateway refuse to delete. */
    fun isDefaultProfile(name: String): Boolean = name.trim().lowercase() == "default"
}

// MARK: - Profile id

/**
 * Upstream `slugifyProfileName` / `botProfileIdentity`: the profile id the
 * backend accepts (ASCII only), derived from whatever the user typed as the
 * bot's name. Accented Latin folds to its base letters; every other letter or
 * digit becomes a deterministic `u<hex>` token so a CJK name never slugs to
 * "" and leaves Create disabled.
 */
object BotProfileSlug {
    const val MAX_LENGTH = 64

    fun slug(raw: String): String {
        val source = Normalizer.normalize(raw.trim(), Normalizer.Form.NFC)
        val folded = StringBuilder()
        var i = 0
        while (i < source.length) {
            val cp = source.codePointAt(i)
            i += Character.charCount(cp)
            if (!isLetterOrNumber(cp)) {
                folded.appendCodePoint(cp)
                continue
            }
            val base = withoutMarks(String(Character.toChars(cp)))
            if (base.isNotEmpty() && base.all { it.code < 128 && it.isLetterOrDigit() }) {
                folded.append(base)
            } else {
                folded.append("-u").append(Integer.toHexString(cp)).append('-')
            }
        }
        val out = StringBuilder()
        var pendingDash = false
        for (ch in folded.toString().lowercase()) {
            if (isSlugChar(ch)) {
                if (pendingDash && out.isNotEmpty()) out.append('-')
                pendingDash = false
                out.append(ch)
            } else {
                pendingDash = true
            }
        }
        var slug = collapseDashes(out.toString()).trim('-')
        if (slug.length <= MAX_LENGTH) return slug
        // Cut at the last token boundary so no `u<hex>` token is split.
        val cut = slug.substring(0, MAX_LENGTH)
        if (slug[MAX_LENGTH] == '-') return cut.trim('-')
        val boundary = cut.lastIndexOf('-')
        slug = if (boundary > 0) cut.substring(0, boundary).trim('-') else cut
        return slug
    }

    /** `hermes_cli.profiles`' id rule: `^[a-z0-9][a-z0-9_-]{0,63}$`. */
    fun isValid(slug: String): Boolean {
        if (slug.isEmpty() || slug.length > MAX_LENGTH) return false
        if (!isLowerAsciiOrDigit(slug[0])) return false
        return slug.all(::isSlugChar)
    }

    /** The display title a name implies: whatever the user typed, unless it already reads like the id. */
    fun title(forName: String): String {
        val name = forName.trim()
        return if (name == slug(name)) "" else name
    }

    private fun isLetterOrNumber(cp: Int): Boolean = when (Character.getType(cp).toByte()) {
        Character.UPPERCASE_LETTER, Character.LOWERCASE_LETTER, Character.TITLECASE_LETTER,
        Character.MODIFIER_LETTER, Character.OTHER_LETTER,
        Character.DECIMAL_DIGIT_NUMBER, Character.LETTER_NUMBER, Character.OTHER_NUMBER,
        -> true
        else -> false
    }

    private fun isLowerAsciiOrDigit(c: Char) = c in 'a'..'z' || c in '0'..'9'

    private fun isSlugChar(c: Char) = isLowerAsciiOrDigit(c) || c == '_' || c == '-'

    private fun collapseDashes(value: String): String {
        val result = StringBuilder()
        for (c in value) {
            if (c == '-' && result.isNotEmpty() && result.last() == '-') continue
            result.append(c)
        }
        return result.toString()
    }

    /** NFKD with every combining mark removed: `é` becomes `e`. */
    private fun withoutMarks(value: String): String {
        val decomposed = Normalizer.normalize(value, Normalizer.Form.NFKD)
        val out = StringBuilder()
        for (c in decomposed) {
            when (Character.getType(c).toByte()) {
                Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.ENCLOSING_MARK -> Unit
                else -> out.append(c)
            }
        }
        return out.toString()
    }
}

// MARK: - Avatar color

/**
 * `ui_meta['hermes-bots'].color` as Desktop writes it: a CSS color string, in
 * practice one of its `hsl(H 68% 58%)` swatches or a hex value.
 */
object BotAvatarColor {
    data class Rgb(val red: Double, val green: Double, val blue: Double)

    /** Desktop's `PROFILE_SWATCHES`: twelve evenly spaced hues. */
    val swatches: List<String> = (0 until 12).map { "hsl(${it * 30} 68% 58%)" }

    /** Desktop's fixed look for the primary (`default`) profile. */
    const val PRIMARY_HEX = "#8b5cf6"

    /** Parses `hsl(...)`/`hsla(...)` (space or comma separated) and `#rgb`/`#rrggbb`. */
    fun rgb(css: String): Rgb? {
        val value = css.trim().lowercase()
        if (value.startsWith("#")) return hexRgb(value.drop(1))
        if (!value.startsWith("hsl")) return null
        val open = value.indexOf('(')
        val close = value.lastIndexOf(')')
        if (open < 0 || close < open) return null
        val parts = value.substring(open + 1, close)
            .split(' ', ',', '/')
            .map { it.trim('%', 'd', 'e', 'g') }
            .filter { it.isNotEmpty() }
        if (parts.size < 3) return null
        val hue = parts[0].toDoubleOrNull() ?: return null
        val saturation = parts[1].toDoubleOrNull() ?: return null
        val lightness = parts[2].toDoubleOrNull() ?: return null
        return hslToRgb(hue, saturation / 100, lightness / 100)
    }

    /**
     * Desktop's `profileColor(name)`: `hsl(hash % 360 68% 58%)`, the hash the
     * JS `(h * 31 + charCode) >>> 0` loop over UTF-16 units. `default` is
     * painted a fixed violet.
     */
    fun fallbackRgb(name: String): Rgb {
        val key = name.trim()
        if (key.isEmpty() || key == "default") return rgb(PRIMARY_HEX) ?: Rgb(0.55, 0.36, 0.96)
        var hash = 0L
        for (unit in key) hash = (hash * 31 + unit.code) and 0xFFFFFFFFL
        return hslToRgb((hash % 360).toDouble(), 0.68, 0.58)
    }

    fun hslToRgb(hue: Double, saturation: Double, lightness: Double): Rgb {
        val h = ((hue % 360) + 360) % 360 / 360
        val s = saturation.coerceIn(0.0, 1.0)
        val l = lightness.coerceIn(0.0, 1.0)
        if (s <= 0) return Rgb(l, l, l)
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
        return Rgb(channel(h + 1.0 / 3), channel(h), channel(h - 1.0 / 3))
    }

    private fun hexRgb(hex: String): Rgb? {
        val digits = if (hex.length == 3) hex.map { "$it$it" }.joinToString("") else hex
        if (digits.length != 6) return null
        val v = digits.toLongOrNull(16) ?: return null
        return Rgb(((v shr 16) and 0xff) / 255.0, ((v shr 8) and 0xff) / 255.0, (v and 0xff) / 255.0)
    }
}

// MARK: - ui_meta writes

object BotMetaPatch {
    /**
     * Keys that must never travel in ui_meta: data URLs go to the asset store
     * (Desktop strips them the same way), and `chat` is a dead legacy pointer.
     */
    val strippedKeys: Set<String> = setOf("image", "pet", "chat")

    /**
     * The full `hermes-bots` value to write. The gateway replaces the key
     * wholesale, so every field another client stored is carried over from
     * the roster's copy and only the patched fields change. A null patch
     * value deletes that field.
     */
    fun merged(existing: JsonObject, patch: Map<String, JsonElement?>): JsonObject {
        val result = LinkedHashMap<String, JsonElement>(existing)
        for ((key, value) in patch) {
            if (value != null) result[key] = value else result.remove(key)
        }
        for (key in strippedKeys) result.remove(key)
        return JsonObject(result)
    }
}

/**
 * Duplicate in the Bots list, as Desktop's `duplicateBot` does it: a full
 * `clone_from` copy named `<name>-2` (the first free number), with the
 * original's look and a "(copy)" title.
 */
object BotDuplicate {
    /** The first free `<name>-N`, the base cut so the suffix fits 64 characters. Null past `-99`. */
    fun name(base: String, taken: List<String>): String? {
        val used = taken.map { it.lowercase() }.toSet()
        for (n in 2 until 100) {
            val suffix = "-$n"
            val candidate = base.take(64 - suffix.length) + suffix
            if (candidate.lowercase() !in used) return candidate
        }
        return null
    }

    /** `profiles.create` for the copy. Desktop sends only these three. */
    fun createParams(name: String, source: BotProfile): JsonObject = buildJsonObject {
        put("name", name)
        put("clone_from", source.name)
        put("description", source.profileDescription)
    }

    /**
     * The copy's ui_meta: the original's look without its `created`, `hidden`
     * or `pinned`, titled "<title> (copy)". [photoCopied] false drops a photo
     * `imageKind` the copy's asset store doesn't hold.
     */
    fun meta(source: BotProfile, photoCopied: Boolean = true): JsonObject {
        val merged = BotMetaPatch.merged(
            source.botMeta,
            mapOf("created" to null, "hidden" to null, "pinned" to null),
        ).toMutableMap()
        if (!photoCopied && (merged["imageKind"] as? JsonPrimitive)?.contentOrNull?.lowercase() == "photo") {
            merged.remove("imageKind")
        }
        val title = source.botTitle.orEmpty().trim()
        merged["title"] = JsonPrimitive(if (title.isEmpty()) "" else "$title (copy)")
        return JsonObject(merged)
    }
}

/** How the ui_meta half of a `profiles.configure` landed. */
enum class BotMetaWriteOutcome {
    /** `applied.ui_meta == true`. */
    Persisted,

    /** Another client wrote the key since our roster snapshot (CAS mismatch). */
    Conflict,

    /** The gateway speaks the contract and reported the write did not apply. */
    Failed,

    /** An older gateway with no `applied` contract. */
    Unsupported;

    companion object {
        fun of(configureResult: JsonElement): BotMetaWriteOutcome {
            val applied = (configureResult as? JsonObject)?.get("applied") as? JsonObject ?: return Unsupported
            if ((applied["ui_meta"] as? JsonPrimitive)?.booleanOrNull == true) return Persisted
            val conflicts = applied["ui_meta_conflicts"] as? JsonObject
            return if (conflicts != null && conflicts.isNotEmpty()) Conflict else Failed
        }
    }
}

/** The non-ui_meta sections of a `profiles.configure` answer that reported failure. */
object BotConfigureSections {
    fun failed(result: JsonElement, among: List<String>): List<String> {
        val applied = (result as? JsonObject)?.get("applied") as? JsonObject ?: JsonObject(emptyMap())
        return among.filter { (applied[it] as? JsonPrimitive)?.booleanOrNull == false }
    }
}

// MARK: - SOUL

/**
 * Upstream `composeSoul`: the SOUL a new bot is born with. Newer backends
 * inject the bot-to-bot messaging protocol into every session themselves
 * (`profiles.list` `bot_mode_protocol`); older ones need the section appended.
 */
object BotSoul {
    const val PROTOCOL_HEADING = "## Messaging other agents"

    fun compose(
        name: String,
        title: String,
        description: String,
        customSoul: String,
        serverInjectsProtocol: Boolean,
        roster: List<BotProfile>,
    ): String {
        val custom = customSoul.trim()
        if (custom.isNotEmpty()) {
            if (serverInjectsProtocol || custom.contains(PROTOCOL_HEADING)) return custom
            return custom + "\n\n" + messagingProtocol(name, roster)
        }
        val display = if (title.trim().isEmpty()) name else title
        val mission = description.trim()
        val lines = mutableListOf("# $display", "")
        if (mission.isNotEmpty()) {
            lines += listOf("**Mission:** $mission", "")
        }
        lines += listOf(
            "You are $display, a persistent named agent (profile `$name`) on this machine.",
            "You keep your own memory, skills, and conversation history across sessions.",
        )
        val identity = lines.joinToString("\n")
        return if (serverInjectsProtocol) identity else identity + "\n\n" + messagingProtocol(name, roster)
    }

    /** Upstream `messagingProtocolSection`, verbatim in substance. */
    fun messagingProtocol(name: String, roster: List<BotProfile>): String {
        val handle = name
        // Meta-hidden bots stay out, as they do on the roster.
        val teammates = roster.filter { it.name != name && !it.isHiddenByMeta }
        val lines = mutableListOf(
            PROTOCOL_HEADING,
            "",
            "You work alongside other named agents. Every agent (including you) has",
            "ONE canonical conversation titled \"Bot Chat\" — created with the agent,",
            "so it always exists. Agent-to-agent messages are delivered straight",
            "into it, like a DM. To message a teammate, run:",
            "",
            "```",
            "hermes -p <agent-name> chat --in ~ -c \"Bot Chat\" --create-if-missing -Q -q \"Message from 🤖 $handle (@$handle): your message\"",
            "",
            "Run the send with background=true and notify_on_complete=true on the",
            "terminal tool, then finish your turn — the reply arrives later as a",
            "background process notification. Never block waiting for it.",
            "```",
            "",
            "(`--in ~ -c \"Bot Chat\" --create-if-missing` resumes their canonical",
            "conversation in the home workspace, creating it if the target has no",
            "\"Bot Chat\" yet. `-Q` keeps output clean. Always open with the",
            "\"Message from 🤖 $handle (@$handle):\" prefix so they know",
            "who is talking (the @handle lets the app show your avatar to them).",
            "Their reply prints to stdout — relay the relevant part back to the",
            "user, and say which agent it came from.)",
            "",
            "If a message in YOUR chat starts with \"Message from 🤖 <name>\", it is",
            "a teammate messaging you, not the user. Answer it directly — your reply",
            "reaches them via their own delivery — and use the same command if you",
            "need to start a conversation yourself.",
            "",
            "When the user writes @<agent-name> or says \"ask <name> to ...\" /",
            "\"tell <name> ...\", that is a handoff: message that agent, wait for the",
            "reply, and report back.",
            "",
            "The roster grows over time — run `hermes profile list` for the LIVE",
            "teammate list before a handoff. Teammates when you were created:",
        )
        if (teammates.isEmpty()) {
            lines += "- (none yet)"
        } else {
            lines += teammates.map { bot ->
                val detail = bot.profileDescription.trim()
                if (detail.isEmpty()) "- `${bot.name}`" else "- `${bot.name}` — $detail"
            }
        }
        return lines.joinToString("\n")
    }
}

// MARK: - Avatar images

object BotAvatarImage {
    /**
     * The image bytes of a `profiles.get_asset` answer: `found` plus a
     * `data:image/...;base64,` URL. Null for an absent or unreadable asset.
     */
    fun imageData(getAssetResult: JsonElement): ByteArray? {
        val obj = getAssetResult as? JsonObject ?: return null
        if ((obj["found"] as? JsonPrimitive)?.booleanOrNull != true) return null
        val dataUrl = (obj["data"] as? JsonPrimitive)?.contentOrNull ?: return null
        val payload = if (dataUrl.startsWith("data:")) {
            val comma = dataUrl.indexOf(',')
            if (comma < 0 || !dataUrl.substring(0, comma).endsWith(";base64")) return null
            dataUrl.substring(comma + 1)
        } else {
            dataUrl
        }
        return try {
            Base64.getMimeDecoder().decode(payload)
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    fun dataUrl(png: ByteArray): String = "data:image/png;base64," + Base64.getEncoder().encodeToString(png)

    /**
     * The side of the center square a picture of [width] x [height] is cropped
     * to, scaled so it ends [BotManagement.AVATAR_EDGE] wide: the crop origin
     * and size in the source's pixels (Desktop's normalization before
     * `profiles.set_asset`).
     */
    fun centerCrop(width: Int, height: Int): Triple<Int, Int, Int>? {
        if (width <= 0 || height <= 0) return null
        val side = minOf(width, height)
        return Triple((width - side) / 2, (height - side) / 2, side)
    }
}

// MARK: - Editor models

/** What `profiles.describe` returns that the bot editor needs. */
data class BotProfileDetails(
    val description: String = "",
    val soul: String = "",
    /** The profile's own `model.provider` / `model.default`; empty when it has no pin of its own. */
    val provider: String = "",
    val model: String = "",
    val capabilities: BotCapabilities = BotCapabilities(),
) {
    companion object {
        fun parse(result: JsonElement): BotProfileDetails? {
            val obj = result as? JsonObject ?: return null
            val model = obj["model"] as? JsonObject
            return BotProfileDetails(
                description = str(obj["description"]) ?: "",
                soul = str(obj["soul"]) ?: "",
                provider = str(model?.get("provider")) ?: "",
                model = str(model?.get("default")) ?: "",
                capabilities = BotCapabilities.describe(obj),
            )
        }
    }
}

private fun str(el: JsonElement?): String? =
    (el as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull

/** One skill, toolset or MCP server a profile can turn on or off. */
@Serializable
data class BotCapability(
    val name: String,
    val label: String? = null,
    val description: String = "",
    val toolCount: Int? = null,
    val enabled: Boolean,
) {
    val id: String get() = name
}

/** `profiles.describe`'s skills, toolsets and MCP servers (upstream `AdvancedProfileConfig`). */
@Serializable
data class BotCapabilities(
    val skills: List<BotCapability> = emptyList(),
    val toolsets: List<BotCapability> = emptyList(),
    val mcpServers: List<BotCapability> = emptyList(),
    /** `toolsets_pinned`: the profile saves its own toolset list. */
    val toolsetsPinned: Boolean? = null,
) {
    val isEmpty: Boolean get() = skills.isEmpty() && toolsets.isEmpty() && mcpServers.isEmpty()

    enum class Kind { Skills, Toolsets, McpServers }

    private fun list(kind: Kind) = when (kind) {
        Kind.Skills -> skills
        Kind.Toolsets -> toolsets
        Kind.McpServers -> mcpServers
    }

    /** Whether the toolset at [index] may be turned off: never the last one on. */
    fun canTurnOffToolset(index: Int): Boolean {
        val row = toolsets.getOrNull(index) ?: return true
        if (!row.enabled) return true
        return toolsets.count { it.enabled } > 1
    }

    /**
     * Turns one row of [kind] on or off by name (Hermes' answer can replace
     * the kept lists under the rows, so never by position). The last toolset
     * on stays on: no tools would save as Hermes' defaults.
     */
    fun setEnabled(kind: Kind, name: String, on: Boolean): BotCapabilities {
        val rows = list(kind)
        val index = rows.indexOfFirst { it.name == name }
        if (index < 0) return this
        if (kind == Kind.Toolsets && !on && !canTurnOffToolset(index)) return this
        val updated = rows.toMutableList().also { it[index] = it[index].copy(enabled = on) }
        return when (kind) {
            Kind.Skills -> copy(skills = updated)
            Kind.Toolsets -> copy(toolsets = updated)
            Kind.McpServers -> copy(mcpServers = updated)
        }
    }

    /**
     * The lists as Hermes holds them once it took [sections] (as
     * [appliedSections] names them) of [edited].
     */
    fun taking(sections: List<String>, edited: BotCapabilities): BotCapabilities {
        var lists = this
        if ("skills" in sections) lists = lists.copy(skills = edited.skills)
        if ("toolsets" in sections) {
            lists = lists.copy(
                toolsets = edited.toolsets,
                toolsetsPinned = edited.toolsetsPinned == true || edited.toolsets.any { !it.enabled },
            )
        }
        if ("mcp_servers" in sections) lists = lists.copy(mcpServers = edited.mcpServers)
        return lists
    }

    companion object {
        fun describe(obj: JsonObject): BotCapabilities {
            fun rows(key: String): List<BotCapability> =
                (obj[key] as? JsonArray).orEmpty().mapNotNull { row ->
                    val item = row as? JsonObject ?: return@mapNotNull null
                    val name = str(item["name"])?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                    BotCapability(
                        name = name,
                        label = str(item["label"])?.trim()?.takeIf { it.isNotEmpty() },
                        description = str(item["description"]) ?: "",
                        toolCount = (item["tool_count"] as? JsonPrimitive)?.intOrNull,
                        // An MCP entry without the flag is on, as the runtime reads it.
                        enabled = (item["enabled"] as? JsonPrimitive)?.booleanOrNull ?: (key == "mcp_servers"),
                    )
                }
            return BotCapabilities(
                skills = rows("skills").sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name }),
                toolsets = rows("toolsets"),
                mcpServers = rows("mcp_servers"),
                toolsetsPinned = (obj["toolsets_pinned"] as? JsonPrimitive)?.booleanOrNull ?: false,
            )
        }

        private fun enabledNames(rows: List<BotCapability>): Set<String> =
            rows.filter { it.enabled }.map { it.name }.toSet()

        /**
         * The `profiles.configure` sections for what [edited] changed from
         * [original]; an untouched section is never written. Toolsets all on
         * clear the pin so the platform default applies, but only for a
         * profile without a list of its own. An empty list can't say "none",
         * so the editor keeps the last tool on; MCP is a plain on/off per
         * server, so an empty list does mean none.
         */
        fun configureParams(original: BotCapabilities, edited: BotCapabilities): JsonObject = buildJsonObject {
            if (enabledNames(edited.skills) != enabledNames(original.skills)) {
                put("disabled_skills", buildJsonArray { edited.skills.filter { !it.enabled }.forEach { add(JsonPrimitive(it.name)) } })
            }
            if (enabledNames(edited.toolsets) != enabledNames(original.toolsets)) {
                val enabled = edited.toolsets.filter { it.enabled }.map { it.name }
                val backToDefault = enabled.size == edited.toolsets.size && original.toolsetsPinned != true
                put("enabled_toolsets", buildJsonArray { if (!backToDefault) enabled.forEach { add(JsonPrimitive(it)) } })
            }
            if (enabledNames(edited.mcpServers) != enabledNames(original.mcpServers)) {
                put("enabled_mcp_servers", buildJsonArray { edited.mcpServers.filter { it.enabled }.forEach { add(JsonPrimitive(it.name)) } })
            }
        }

        /** The `applied` keys [configureParams] sections report under. */
        fun appliedSections(params: JsonObject): List<String> = buildList {
            if (params["disabled_skills"] != null) add("skills")
            if (params["enabled_toolsets"] != null) add("toolsets")
            if (params["enabled_mcp_servers"] != null) add("mcp_servers")
        }

        /** "12 of 20 on" for a list, or null when it's empty. */
        fun onSummary(rows: List<BotCapability>): String? {
            if (rows.isEmpty()) return null
            return trf("%s of %s on", rows.count { it.enabled }, rows.size)
        }
    }
}

/** The bot editor's form, shared by create and edit (iOS `BotEditorDraft`). */
@Serializable
data class BotEditorDraft(
    val name: String = "",
    val description: String = "",
    val soul: String = "",
    /** The bot's color string: its starter face's once one is picked, a color Hermes kept, or null for its face's own. */
    val color: String? = null,
    /** The starter face picked in the editor; null leaves the bot's own, or gives a new bot the first free one. */
    val face: Int? = null,
    /** A freshly chosen picture (normalized PNG). Null = unchanged. */
    @Transient val newAvatarPng: ByteArray? = null,
    /** The user removed the existing picture. */
    val removesAvatar: Boolean = false,
    /** The category the bot is filed under, null for none. */
    val category: String? = null,
    // Advanced (Desktop's New Bot "Advanced" section).
    /** The profile a new bot copies its settings from; "" for a fresh profile with the bundled skills. */
    val cloneFrom: String = BotCreateRequest.MAIN_PROFILE,
    /** A provider and model pin. Both empty: inherit. */
    val provider: String = "",
    val model: String = "",
    /** The bot's reasoning (`agent.reasoning_effort`). Empty: keep Start From's. */
    val reasoning: String = "",
    val reasoningBaseline: String? = null,
    /** Share (not copy) the main profile's keys and accounts. */
    val shareAuth: Boolean = true,
    /** Skip the bundled skills. */
    val noSkills: Boolean = false,
    val capabilities: BotCapabilities? = null,
    val capabilitiesBaseline: BotCapabilities? = null,
) {
    /** The reasoning to write: a level picked for a new bot, or one changed from what an edited bot holds. Null writes nothing. */
    val reasoningToSave: String?
        get() {
            val picked = reasoning.trim()
            if (picked.isEmpty()) return null
            val baseline = reasoningBaseline ?: return picked
            return if (picked == baseline) null else picked
        }

    // Compared through their text, as hashCode does: `==` on two drafts would come back to this
    // equals and recurse forever. Every field but the picture is a primitive or a data class, so
    // its text compares by value; the picture, the one array, is left out of the text and compared
    // by content.
    override fun equals(other: Any?): Boolean =
        other is BotEditorDraft &&
            copy(newAvatarPng = null).toString() == other.copy(newAvatarPng = null).toString() &&
            (newAvatarPng?.contentEquals(other.newAvatarPng) ?: (other.newAvatarPng == null))

    override fun hashCode(): Int = copy(newAvatarPng = null).toString().hashCode()
}

/** Upstream `create-dialog.tsx` `ensureAgentCreated`: the `profiles.create` parameters for a new bot. */
object BotCreateRequest {
    /** The profile Desktop clones by default. */
    const val MAIN_PROFILE = "default"

    fun params(slug: String, description: String, soul: String, draft: BotEditorDraft): JsonObject = buildJsonObject {
        put("name", slug)
        put("description", description)
        put("soul", soul)
        put("no_skills", draft.noSkills)
        put("share_auth", draft.shareAuth)
        val cloneFrom = draft.cloneFrom.trim()
        // Omitted = a fresh profile with the bundled skills.
        if (cloneFrom.isNotEmpty()) put("clone_from", cloneFrom)
        val provider = draft.provider.trim()
        val model = draft.model.trim()
        // The gateway pins a model only with both; one alone inherits.
        if (provider.isNotEmpty() && model.isNotEmpty()) {
            put("provider", provider)
            put("model", model)
        }
    }

    /**
     * Whether a model the create asked for was pinned. `profiles.create`
     * reports a failed pin only as `model_set: false`; an older gateway that
     * omits the key counts as pinned.
     */
    fun modelPinned(params: JsonObject, result: JsonElement): Boolean {
        if (params["model"] == null) return true
        return ((result as? JsonObject)?.get("model_set") as? JsonPrimitive)?.booleanOrNull != false
    }
}

/** `setup.runtime_check` for a new bot: can its profile reach a model? Only an explicit `ok: false` counts. */
object BotRuntimeCheck {
    fun needsModel(result: JsonElement?): Boolean =
        ((result as? JsonObject)?.get("ok") as? JsonPrimitive)?.booleanOrNull == false
}

/** A `profiles.configure` model pin the gateway would not write unasked: its `confirm_message`. */
object BotModelConfirmation {
    fun message(result: JsonElement): String? {
        val obj = result as? JsonObject ?: return null
        if ((obj["confirm_required"] as? JsonPrimitive)?.booleanOrNull != true) return null
        // `warning` is the older gateways' name for the same text.
        val text = listOf(obj["confirm_message"], obj["warning"])
            .mapNotNull { str(it)?.trim() }
            .firstOrNull { it.isNotEmpty() }
        return text ?: tr("Hermes requires confirmation before using this model.")
    }
}

/** What a create or edit came to (iOS `BotSaveResult`). */
sealed interface BotSaveResult {
    /** `warning`: the bot was written but a best-effort part (look, picture, personality) was not. */
    data class Saved(val warning: String? = null, val needsModel: Boolean = false) : BotSaveResult

    /** Everything else saved; the model pin waits for the user to confirm the gateway's message. */
    data class ConfirmModel(val message: String) : BotSaveResult

    data class Failed(val message: String) : BotSaveResult
}
