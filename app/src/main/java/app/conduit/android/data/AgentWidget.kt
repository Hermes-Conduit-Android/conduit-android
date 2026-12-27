package app.conduit.android.data

import android.icu.text.DisplayContext
import android.icu.text.RelativeDateTimeFormatter
import android.icu.text.RelativeDateTimeFormatter.AbsoluteUnit
import android.icu.text.RelativeDateTimeFormatter.Direction
import android.icu.text.RelativeDateTimeFormatter.RelativeUnit
import android.icu.util.ULocale
import app.conduit.android.data.AgentWidgetLogic.PATH
import app.conduit.android.data.AgentWidgetLogic.valueAt
import java.text.NumberFormat
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.UUID
import kotlin.math.abs
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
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

sealed interface AgentWidgetTap {
    data class Page(val page: String) : AgentWidgetTap
    data object Chat : AgentWidgetTap
    data class Open(val url: String) : AgentWidgetTap

    val key: String get() = AgentWidgetLogic.fingerprint(toString())

    val label: String get() = when (this) {
        is Page -> trf("Tap opens Live Page \"%s\"", page)
        Chat -> tr("Tap opens Bot Chat")
        is Open -> trf("Tap opens %s", url)
    }
}

/**
 * An agent-built home-screen widget (#365): the agent replies in chat with a
 * small declarative spec in a ```conduit-widget fence, Conduit draws it as a
 * card, and "Add to home screen" pins it. The widget stays connected to the
 * agent through the same bindings and actions the spec names.
 *
 * Pure data and rules (no Android), so the parser and the limits are
 * JVM-testable. The Android side lives in `launch/AgentWidget*.kt`.
 */
data class AgentWidgetSpec(
    /** Stable id when the agent edits an existing widget; null for a new one. */
    val id: String? = null,
    val title: String,
    val refreshMinutes: Int = DEFAULT_REFRESH_MINUTES,
    val blocks: List<AgentWidgetBlock>,
    /** One source whose JSON answer fills every `$.path` in the spec. */
    val binding: AgentWidgetBinding? = null,
    /** The values for those paths until [binding] first answers. */
    val data: JsonObject? = null,
    val showTitle: Boolean = true,
    val colors: Map<String, String> = emptyMap(),
    val pictures: Map<String, String> = emptyMap(),
    val picture: String? = null,
    val pictureWide: String? = null,
    val chat: Boolean = false,
    val tap: AgentWidgetTap? = null,
    val maxAge: MaxAge? = null,
    val health: Set<WidgetTotal> = emptySet(),
    /** Totals counted from one named app only. The rest use Health Connect's own merged total. */
    val healthApps: Map<WidgetTotal, String> = emptyMap(),
    val visibility: Map<String, Visibility> = emptyMap(),
    val layout: Map<String, Layout> = emptyMap(),
    val truncated: Boolean = false,
) {
    val usesLayout get() = layout.isNotEmpty() || pictureWide != null

    val usesLauncherPreview get() = usesLayout || binding is AgentWidgetBinding.Page || tap != null ||
        chat || health.isNotEmpty() || colors.isNotEmpty() || pictures.isNotEmpty() || picture != null ||
        maxAge != null || visibility.isNotEmpty() || blocks.any {
            when (it) {
                is AgentWidgetBlock.Repeat -> true
                is AgentWidgetBlock.Text -> it.headline || it.quote || it.stylePath != null
                is AgentWidgetBlock.Button -> it.primary || it.action is AgentWidgetAction.Page
                is AgentWidgetBlock.Stat -> it.empty != null
                is AgentWidgetBlock.Progress -> it.empty != null
                is AgentWidgetBlock.Badge, is AgentWidgetBlock.Countdown -> true
                else -> false
            }
        }

    val hasBinding: Boolean get() = binding != null || blocks.any {
        val source = when (it) {
            is AgentWidgetBlock.Text -> it.binding
            is AgentWidgetBlock.ListBlock -> it.binding
            else -> null
        }
        source != null && source != AgentWidgetBinding.Local
    }

    fun expires(data: JsonObject?, now: Long, fetched: Long = 0): Long {
        val checked = if (maxAge == null) fetched else maxAge.checked(data, now) ?: return 0
        return checked + (maxAge?.minutes ?: DEFAULT_AGE_INTERVALS * refreshMinutes) * 60_000L
    }

    fun oldPicture(wide: Boolean): String? = maxAge?.run {
        (if (wide) pictureWide?.takeIf { it in pictures } else null) ?: picture?.takeIf { it in pictures }
    }

    fun pictureName(data: JsonObject?, wide: Boolean = false, now: Long = System.currentTimeMillis()): String? {
        if (maxAge != null && now >= expires(data, now)) oldPicture(wide)?.let { return it }
        val pick = (if (wide) pictureWide ?: picture else picture) ?: return null
        val name = if (PATH.matches(pick)) (valueAt(pick, data) as? JsonPrimitive)?.takeIf { it.isString }?.content else pick
        return name?.takeIf { it in pictures }
    }

    data class MaxAge(
        val time: String, val minutes: Int? = null, val headline: String? = null,
        val picture: String? = null, val pictureWide: String? = null,
    ) {
        fun checked(data: JsonObject?, now: Long): Long? {
            val raw = (valueAt(time, data) as? JsonPrimitive)?.contentOrNull ?: return null
            return runCatching {
                raw.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { (it * 1000).toLong() }
                    ?: java.time.OffsetDateTime.parse(raw).toInstant().toEpochMilli()
            }.getOrNull()?.takeIf { it <= now + CLOCK_SKEW_MINUTES * 60_000L }
        }
    }

    data class Layout(
        val beside: Boolean = false,
        val right: Boolean = false,
        val auto: Boolean = false,
        val bottom: Boolean = false,
        val width: Int = 100,
        val icon: Icon? = null,
    )

    data class Icon(val picture: String, val frames: Int, val value: JsonPrimitive, val max: Double?) {
        fun frame(data: JsonObject?): Int? {
            val raw = if (value.isString) valueAt(value.content, data) as? JsonPrimitive else value
            val number = raw?.doubleOrNull?.takeIf(Double::isFinite) ?: return null
            val index = if (max == null) number else number * (frames - 1) / max
            return index.toInt().coerceIn(0, frames - 1)
        }
    }

    data class Visibility(val showIf: String?, val hideIf: String?)

    companion object {
        internal const val DEFAULT_AGE_INTERVALS = 3
        internal const val CLOCK_SKEW_MINUTES = 5
        const val DEFAULT_REFRESH_MINUTES = 30
        const val MIN_REFRESH_MINUTES = 15
        const val MAX_REFRESH_MINUTES = 24 * 60
        const val FENCE_LANGUAGE = "conduit-widget"
    }
}

/** One block of a widget. [id] is stable across edits so state follows it. */
sealed interface AgentWidgetBlock {
    val id: String

    data class Text(
        override val id: String,
        val label: String?,
        val value: String,
        val binding: AgentWidgetBinding?,
        val headline: Boolean = false,
        val quote: Boolean = false,
        /** Where the data says which style to use, so one block can show a quote or an ordinary line. */
        val stylePath: String? = null,
    ) : AgentWidgetBlock

    data class ListBlock(
        override val id: String,
        val label: String?,
        val binding: AgentWidgetBinding?,
        val items: List<String> = emptyList(),
        val bullets: Boolean = true,
    ) : AgentWidgetBlock

    /** A big number, with a small unit and how much it changed. */
    data class Stat(
        override val id: String,
        val label: String?,
        val value: String,
        val unit: String?,
        val delta: String?,
        /** "up" or "down": the direction that is good news. */
        val deltaGood: String?,
        val caption: String?,
        val empty: String? = null,
    ) : AgentWidgetBlock

    /** A bar filled from 0 to 1. */
    data class Progress(
        override val id: String,
        val label: String?,
        val value: String,
        val startLabel: String?,
        val endLabel: String?,
        val caption: String?,
        val empty: String? = null,
    ) : AgentWidgetBlock

    /** A short status in a pill. [tone] is as written: "good", "warn", "bad" or a `$.path`; anything else is neutral. */
    data class Badge(override val id: String, val text: String, val tone: String?) : AgentWidgetBlock

    /** The days to or since [date]. Drawn as a [Text] block. */
    data class Countdown(
        override val id: String, val label: String?, val date: String, val headline: Boolean = false,
    ) : AgentWidgetBlock

    /** Series of numbers over the same days (or any steps), with an optional goal line. */
    data class Chart(
        override val id: String,
        val label: String?,
        val series: List<Series>,
        val goal: String?,
        val caption: String?,
    ) : AgentWidgetBlock

    /** One series: a line, or dots. [points] is as written, so it may still hold a `$.path`. */
    data class Series(val points: JsonArray, val dots: Boolean) {
        /** The numbers; null is a step without one. */
        val values: List<Double?> get() = points.map { (it as? JsonPrimitive)?.doubleOrNull?.takeIf(Double::isFinite) }
    }

    data class Counter(
        override val id: String,
        val label: String,
        val unit: String?,
        val step: Int,
        val value: Int,
    ) : AgentWidgetBlock

    data class Repeat(
        override val id: String,
        val items: String,
        val max: Int,
        val text: String,
        val caption: String?,
        val buttons: List<Button>,
        val headline: Boolean = false,
    ) : AgentWidgetBlock

    data class Button(
        override val id: String,
        val label: String,
        val action: AgentWidgetAction,
        val primary: Boolean = false,
    ) : AgentWidgetBlock

    /** A text box: tapping it opens the widget's page, where you can type to the agent. */
    data class Input(
        override val id: String,
        val placeholder: String,
    ) : AgentWidgetBlock
}

/** Where a block's content comes from. */
sealed interface AgentWidgetBinding {
    data class Page(val page: String) : AgentWidgetBinding

    /** A one-shot session to the agent; the reply's first lines become the value. */
    data class Prompt(val prompt: String) : AgentWidgetBinding

    /** What the latest run of a Hermes cron job said, by name or id. */
    data class Cron(val job: String) : AgentWidgetBinding

    /** The top card of the Pulse feed. */
    data object Pulse : AgentWidgetBinding

    /** An approved URL, read as plain text (or a JSON `text`/`value` field). */
    data class Url(val url: String) : AgentWidgetBinding

    /** On-device state: counters and lists kept on this phone. */
    data object Local : AgentWidgetBinding
}

/** What tapping a button does. */
sealed interface AgentWidgetAction {
    val confirm: String? get() = null

    data class Page(val page: String, val key: String, val value: String, override val confirm: String?, val undo: String? = null) : AgentWidgetAction

    /** Sends [prompt] to the agent; [confirm] asks for a second tap first. */
    data class Prompt(val prompt: String, override val confirm: String? = null) : AgentWidgetAction

    /** Refreshes the widget's bindings now. */
    data object Refresh : AgentWidgetAction

    /** Opens [url] in the browser (http/https only). */
    data class Open(val url: String) : AgentWidgetAction
}

/** What the phone remembers for one widget: resolved values, counters and the daily call count. */
data class AgentWidgetState(
    val values: Map<String, String> = emptyMap(),
    val items: Map<String, List<String>> = emptyMap(),
    val counters: Map<String, Int> = emptyMap(),
    val updatedAt: Long = 0L,
    /** The last refresh that ended, failed ones too. A failing source must not be asked again at every sweep. */
    val triedAt: Long = 0L,
    val callsDate: String = "",
    val callsToday: Int = 0,
    val error: String? = null,
    /** Button prompts in flight: block id -> when they started. */
    val running: Map<String, Long> = emptyMap(),
    /** The latest answer to the widget's own binding. */
    val data: JsonObject? = null,
    /** Page keys awaiting a save, and the expiry of successful saves still listed in the answer. */
    val saving: Map<String, Long> = emptyMap(),
    val hidden: Map<String, Long> = emptyMap(),
    val savedUntil: Long = 0,
    /** Exact resolved action to tap time. Choices can share a page key. */
    val offers: Map<String, Long> = emptyMap(),
    val health: AgentWidgetHealth? = null,
    val undoing: Map<String, Long> = emptyMap(),
    /** Not 0 while a save has changed the page and it hasn't been read since. Each save sets a later time. */
    val reread: Long = 0L,
) {
    fun offer(action: AgentWidgetAction.Page, now: Long = System.currentTimeMillis()): Long? {
        if (offers.isEmpty() || action.undo == null) return null
        return offers[AgentWidgetLogic.actionKey(action)]?.takeIf { now - it in 0 until AgentWidgetLogic.UNDO_MS }
    }

    fun restoring(key: String, now: Long = System.currentTimeMillis()) =
        undoing[key]?.let { now - it in 0..AgentWidgetLogic.ACTION_STALE_MS } == true

    fun busy(key: String, now: Long = System.currentTimeMillis()): Boolean =
        (hidden[key] ?: 0L) > now ||
            listOfNotNull(saving[key], undoing[key]).any { now - it in 0..AgentWidgetLogic.ACTION_STALE_MS }
}

/** One widget record: its spec, which dashboard/profile it belongs to, and its state. */
data class AgentWidgetRecord(
    val id: String,
    val spec: AgentWidgetSpec,
    val dashboardId: String,
    val profile: String,
    val placements: Set<Int> = emptySet(),
    val state: AgentWidgetState = AgentWidgetState(),
    val createdAt: Long = 0L,
    /**
     * Unique per saved record, never reused: delayed pin callbacks and job
     * results carry it, so a deleted widget's work can't land on a new one
     * that happens to reuse its id.
     */
    val nonce: String = "",
) {
    /** The spec as the widget shows it, with its data filled in. */
    val shown get() = shown(null)
    fun shown(clock: java.text.DateFormat?) = AgentWidgetLogic.filled(spec, state.data ?: spec.data, state, clock = clock)

    fun expires(now: Long) = spec.expires(state.data ?: spec.data, now, state.updatedAt)

    /** The title for its chats, or "" when it comes from an answer: what a source says stays on the widget. */
    val chatTitle: String get() = if (PATH.matches(spec.title)) "" else spec.title
}

/** Parsing, limits and the pure rules behind a widget. */
object AgentWidgetParse {
    const val MAX_TITLE = 60
    const val MAX_LABEL = 40
    const val MAX_VALUE = 500
    const val MAX_ITEMS = 20
    const val MAX_BLOCKS = 20
    const val MAX_PROMPT = 32_000
    const val MAX_URL = 2_000
    const val MAX_CONFIRM = 80
    const val MAX_ID = 64
    const val MAX_UNIT = 16
    const val MAX_CAPTION = 80
    const val MAX_SERIES = 6

    /** A year of days. */
    const val MAX_POINTS = 366

    /** The longest JSON answer a widget keeps, in characters. All widgets are saved together on every change. */
    const val MAX_DATA = 65_536

    /** The longest `$.path` a field may hold in place of its value. */
    internal const val MAX_PATH = 120
    internal const val MAX_ITEM_LENGTH = 120
    internal const val MAX_PICTURES = 10
    internal const val MAX_FILE_PATH = 512
    internal const val MAX_FRAMES = 24
    private const val MAX_APP = 200
    private val APP_NAME = Regex("""[A-Za-z]\w*(?:\.[A-Za-z]\w*)+""")
    internal const val MAX_ROWS = 3
    internal const val MAX_BUTTONS = 2
    internal const val MAX_STEP = 100
    internal const val MIN_WIDTH = 40

    /** Stored records wrap a widget's JSON a few levels deeper, and one that can't be read back loses every widget. */
    @OptIn(ExperimentalSerializationApi::class)
    private val shallowJson = Json { maxNestingDepth = 64 }

    private val FENCE_LINE = Regex("""^ {0,3}(`{3,}|~{3,})(.*)$""")

    /** Parses a spec from JSON; null when it isn't a usable widget. */
    fun parse(json: String): AgentWidgetSpec? {
        val root = runCatching { shallowJson.parseToJsonElement(json.trim()) }.getOrNull() as? JsonObject ?: return null
        return fromJson(root)
    }

    /**
     * The first top-level ```conduit-widget fence in [markdown], parsed; null
     * when there is none or it's invalid. A widget fence shown as an example
     * inside another (longer) fence is not a widget, as in the chat renderer.
     */
    fun fromMarkdown(markdown: String): AgentWidgetSpec? {
        var open: String? = null
        var isWidget = false
        val body = StringBuilder()
        for (line in markdown.lines()) {
            // A backtick info string can't contain a backtick (that's inline code), as in MarkdownSplitter.
            val fence = FENCE_LINE.find(line)?.takeUnless { it.groupValues[1][0] == '`' && '`' in it.groupValues[2] }
            val info = fence?.groupValues?.get(2)?.trim().orEmpty()
            if (open == null) {
                if (fence != null) {
                    open = fence.groupValues[1]
                    isWidget = info.substringBefore(' ').equals(AgentWidgetSpec.FENCE_LANGUAGE, ignoreCase = true)
                    body.clear()
                }
                continue
            }
            val closes = fence != null && info.isEmpty() &&
                fence.groupValues[1][0] == open[0] && fence.groupValues[1].length >= open.length
            if (closes) {
                if (isWidget) return parse(body.toString())
                open = null
            } else if (isWidget) {
                body.append(line).append('\n')
            }
        }
        return null
    }

    fun fromJson(root: JsonObject): AgentWidgetSpec? {
        val title = root.text("title", MAX_TITLE) ?: return null
        val rawBlocks = root["blocks"] as? JsonArray ?: return null
        // Check even actions past the display limits. Only the spec can name the page.
        var page: String? = null
        fun allowed(obj: JsonObject?): Boolean {
            if (!obj?.string("kind")?.trim().equals("page", ignoreCase = true)) return true
            val id = obj?.string("page")?.takeIf(PagesApi::isPageId) ?: return false
            if (page != null && page != id) return false
            page = id
            return true
        }
        val target = root.obj("tap")
        if (!allowed(root.obj("binding"))) return null
        val tap = when (target?.string("kind")?.trim()?.lowercase(Locale.US)) {
            "page" -> AgentWidgetTap.Page(target.string("page")?.takeIf(PagesApi::isPageId) ?: return null)
            "chat" -> AgentWidgetTap.Chat
            "open" -> AgentWidgetTap.Open(target.webUrl("url") ?: return null)
            else -> if ("tap" !in root) null else return null
        }
        for (obj in rawBlocks.filterIsInstance<JsonObject>()) {
            if (!allowed(obj.obj("binding")) || !allowed(obj.obj("action"))) return null
            for (button in (obj["buttons"] as? JsonArray).orEmpty()) {
                if (!allowed((button as? JsonObject)?.obj("action"))) return null
            }
        }
        val healthApps = mutableMapOf<WidgetTotal, String>()
        val health = (root["health"] as? JsonArray).orEmpty().mapNotNull { entry ->
            val named = entry as? JsonObject
            val name = named?.get("total") ?: entry
            val total = WidgetTotal.entries.find { name == JsonPrimitive(it.key) } ?: return@mapNotNull null
            if (named != null && "app" in named) {
                // A mistyped app or a total it cannot count must not quietly fall back to the merged total.
                if (!total.byApp) return null
                healthApps[total] = named.string("app")?.takeIf { it.length <= MAX_APP && APP_NAME.matches(it) } ?: return null
            }
            total
        }.toSet()
        val pictures = root.obj("pictures")?.entries.orEmpty().take(MAX_PICTURES).mapNotNull { (name, value) ->
            val path = (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return@mapNotNull null
            if (!isSafeId(name) || !WorkspacePaths.isExact(path) || !WorkspacePaths.isAbsolute(path) ||
                (path.startsWith("~") && !path.startsWith("~/")) || path.length > MAX_FILE_PATH ||
                '$' in path || path.any { it.isISOControl() } || path.startsWith("//") ||
                ".." in path.split('/', '\\') ||
                path.substringAfterLast('.').lowercase() !in setOf("png", "jpg", "jpeg", "webp")
            ) return@mapNotNull null
            name to path
        }.toMap()
        val layout = mutableMapOf<String, AgentWidgetSpec.Layout>()
        val visibility = mutableMapOf<String, AgentWidgetSpec.Visibility>()
        val blocks = rawBlocks.take(MAX_BLOCKS).mapIndexedNotNull { index, element ->
            val obj = element as? JsonObject ?: return@mapIndexedNotNull null
            val block = block(obj, index, health.isNotEmpty()) ?: return@mapIndexedNotNull null
            val icon = when (block) {
                is AgentWidgetBlock.Text, is AgentWidgetBlock.Stat, is AgentWidgetBlock.Progress ->
                    obj.obj("icon")?.let { icon(it, pictures) }
                else -> null
            }
            val position = AgentWidgetSpec.Layout(
                icon = icon,
                beside = block !is AgentWidgetBlock.Repeat && obj["beside"] == JsonPrimitive(true),
                right = obj.string("side") == "right",
                auto = obj.string("side") == "auto",
                bottom = obj.string("place") == "bottom",
                width = obj.integer("width")?.takeIf { it in MIN_WIDTH..100 } ?: 100,
            )
            if (position != AgentWidgetSpec.Layout()) layout[block.id] = position
            if ("show_if" in obj || "hide_if" in obj) {
                val show = obj.path("show_if")
                val hide = obj.path("hide_if")
                if (("show_if" in obj && show == null) || ("hide_if" in obj && hide == null)) return null
                visibility[block.id] = AgentWidgetSpec.Visibility(show, hide)
            }
            block
        }
        if (blocks.isEmpty()) return null
        // State is keyed by block id, so two blocks may never share one
        // (an explicit "b1" can collide with a generated fallback id).
        if (blocks.map { it.id }.toSet().size != blocks.size) return null
        val refresh = (root.integer("refresh_minutes") ?: AgentWidgetSpec.DEFAULT_REFRESH_MINUTES)
            .coerceIn(AgentWidgetSpec.MIN_REFRESH_MINUTES, AgentWidgetSpec.MAX_REFRESH_MINUTES)
        return AgentWidgetSpec(
            id = root.text("id", MAX_ID)?.takeIf(::isSafeId),
            title = title,
            refreshMinutes = refresh,
            blocks = blocks,
            visibility = visibility,
            layout = layout,
            truncated = rawBlocks.size > MAX_BLOCKS,
            health = health,
            healthApps = healthApps,
            colors = listOf("background", "text", "button", "accent", "quote").mapNotNull { key ->
                root.obj("colors")?.string(key)?.takeIf { it.matches(Regex("#[0-9A-Fa-f]{6}")) }?.let { key to it }
            }.toMap(),
            picture = root.string("picture")?.takeIf { it.length <= MAX_PATH },
            pictureWide = root.string("picture_wide")?.takeIf { it.length <= MAX_PATH },
            pictures = pictures,
            tap = tap,
            chat = root["chat"] == JsonPrimitive(true),
            maxAge = root.obj("max_age")?.let {
                AgentWidgetSpec.MaxAge(
                    it.path("time") ?: return null,
                    if ("minutes" !in it) null else it.integer("minutes")?.takeIf { n -> n > 0 } ?: return null,
                    it.string("headline")?.trim()?.take(MAX_VALUE)?.ifBlank { null },
                    it.string("picture")?.takeIf(::isSafeId), it.string("picture_wide")?.takeIf(::isSafeId),
                )
            },
            binding = binding(root.obj("binding"), widget = true)
                ?.takeUnless { it == AgentWidgetBinding.Pulse || it == AgentWidgetBinding.Local },
            data = root.obj("data")?.takeIf { it.toString().length <= MAX_DATA },
            showTitle = root.flag("show_title"),
        )
    }

    /** The JSON object in an answer, with or without a code fence or words around it. */
    fun data(answer: String): JsonObject? {
        val start = answer.indexOf('{')
        val end = answer.lastIndexOf('}') + 1
        if (start < 0 || end - start !in 2..MAX_DATA) return null
        return runCatching { shallowJson.parseToJsonElement(answer.substring(start, end)) }.getOrNull() as? JsonObject
    }

    /** Reapply the parser's limits after filling ordinary display fields. */
    internal fun draw(block: AgentWidgetBlock, data: JsonObject?, hasSource: Boolean, localHealth: Boolean): AgentWidgetBlock {
        val raw = blockJson(block)
        if (!hasSource && "empty" !in raw) return block
        fun fill(element: JsonElement): JsonElement = when (element) {
            is JsonArray -> JsonArray(element.map { fill(it) })
            is JsonObject -> JsonObject(element.mapValues { (key, value) -> if (key == "binding") value else fill(value) })
            is JsonPrimitive -> if (element.isString && PATH.matches(element.content)) {
                val result = valueAt(element.content, data) ?: JsonPrimitive("")
                val total = (result as? JsonPrimitive)?.doubleOrNull
                if (localHealth && total != null && total >= 1000 && AgentWidgetLogic.healthPath(element.content) &&
                    block !is AgentWidgetBlock.Chart && !(block is AgentWidgetBlock.Progress && element == raw["value"])
                ) JsonPrimitive(NumberFormat.getNumberInstance().format(total)) else result
            } else element
        }
        val drawn = fill(raw) as JsonObject
        drawn.text("empty", MAX_VALUE)?.let { empty ->
            val value = raw.string("value").orEmpty()
            val result = valueAt(value, data)
            if (localHealth && AgentWidgetLogic.healthPath(value) && result == null) {
                return AgentWidgetBlock.Text(block.id, drawn.text("label", MAX_LABEL), "…", null)
            }
            if (value.isEmpty() || PATH.matches(value) && (result ?: JsonNull) == JsonNull) {
                return AgentWidgetBlock.Text(block.id, drawn.text("label", MAX_LABEL), empty, null)
            }
        }
        return block(drawn, 0) ?: block
    }

    private fun icon(obj: JsonObject, pictures: Map<String, String>): AgentWidgetSpec.Icon? {
        val picture = obj.string("picture")?.takeIf { it in pictures } ?: return null
        val frames = if ("frames" in obj) obj.integer("frames")?.takeIf { it in 1..MAX_FRAMES } ?: return null else 1
        val value = obj["value"] as? JsonPrimitive ?: return null
        if (value.isString && obj.path("value") == null) return null
        if (!value.isString && value.doubleOrNull?.isFinite() != true) return null
        val max = (obj["max"] as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull
        if ("max" in obj && (max == null || !max.isFinite() || max <= 0)) return null
        return AgentWidgetSpec.Icon(picture, frames, value, max)
    }

    private fun block(obj: JsonObject, index: Int, localHealth: Boolean = false): AgentWidgetBlock? {
        val id = obj.text("id", MAX_ID)?.takeIf(::isSafeId) ?: "b$index"
        return when (obj.string("type")?.trim()?.lowercase(Locale.US)) {
            "text" -> AgentWidgetBlock.Text(
                id = id,
                label = obj.text("label", MAX_LABEL),
                value = obj.text("value", MAX_VALUE).orEmpty(),
                binding = binding(obj.obj("binding")),
                headline = obj.string("style") == "headline",
                quote = obj.string("style") == "quote",
                stylePath = obj.path("style"),
            )
            "list" -> AgentWidgetBlock.ListBlock(
                id = id,
                label = obj.text("label", MAX_LABEL),
                binding = binding(obj.obj("binding")),
                items = AgentWidgetLogic.asItems(
                    flat(obj["items"]).mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.joinToString("\n"),
                ),
                bullets = obj.flag("bullets"),
            )
            "stat" -> AgentWidgetBlock.Stat(
                id = id,
                label = obj.text("label", MAX_LABEL),
                value = obj.text("value", MAX_LABEL).orEmpty(),
                unit = obj.text("unit", MAX_UNIT),
                delta = obj.text("delta", MAX_LABEL),
                deltaGood = obj.text("delta_good", MAX_LABEL)?.lowercase(Locale.US)?.takeIf { it == "up" || it == "down" },
                caption = obj.text("caption", MAX_CAPTION),
                empty = obj.text("empty", MAX_VALUE),
            )
            "progress" -> AgentWidgetBlock.Progress(
                id = id,
                label = obj.text("label", MAX_LABEL),
                value = obj.text("value", MAX_LABEL).orEmpty(),
                startLabel = obj.text("start_label", MAX_LABEL),
                endLabel = obj.text("end_label", MAX_LABEL),
                caption = obj.text("caption", MAX_CAPTION),
                empty = obj.text("empty", MAX_VALUE),
            )
            "badge" -> AgentWidgetBlock.Badge(id, obj.text("text", MAX_LABEL).orEmpty(), obj.text("tone", MAX_LABEL))
            "countdown" -> AgentWidgetBlock.Countdown(
                id, obj.text("label", MAX_LABEL), obj.text("date", MAX_LABEL).orEmpty(),
                headline = obj.string("style") == "headline",
            )
            "chart" -> AgentWidgetBlock.Chart(
                id = id,
                label = obj.text("label", MAX_LABEL),
                series = (obj["series"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().take(MAX_SERIES).map {
                    AgentWidgetBlock.Series(
                        points = JsonArray(flat(it["points"]).takeLast(MAX_POINTS)),
                        dots = it.string("style")?.trim().equals("dots", ignoreCase = true),
                    )
                },
                goal = obj.text("goal", MAX_LABEL),
                caption = obj.text("caption", MAX_CAPTION),
            )
            "counter" -> AgentWidgetBlock.Counter(
                id = id,
                label = obj.text("label", MAX_LABEL) ?: "Count",
                unit = obj.text("unit", MAX_UNIT),
                step = (obj.integer("step") ?: 1).coerceIn(1, MAX_STEP),
                value = obj.integer("value") ?: 0,
            )
            "repeat" -> AgentWidgetBlock.Repeat(
                id, obj.path("items") ?: return null,
                (obj.integer("max") ?: MAX_ROWS).coerceIn(1, MAX_ROWS),
                obj.text("text", MAX_VALUE) ?: return null,
                obj.text("caption", MAX_CAPTION),
                (obj["buttons"] as? JsonArray).orEmpty().take(MAX_BUTTONS).mapIndexedNotNull { i, raw ->
                    (raw as? JsonObject)?.let { button(it, "$id:$i", localHealth) }
                        ?.takeUnless { it.action is AgentWidgetAction.Prompt }
                },
                headline = obj.string("style") == "headline",
            )
            "button" -> button(obj, id, localHealth)
            "input" -> AgentWidgetBlock.Input(
                id = id,
                placeholder = obj.text("placeholder", MAX_LABEL) ?: "Ask your agent",
            )
            else -> null
        }
    }

    private fun button(obj: JsonObject, id: String, localHealth: Boolean): AgentWidgetBlock.Button? {
        val label = obj.text("label", MAX_LABEL) ?: return null
        return AgentWidgetBlock.Button(id, label, action(obj.obj("action"), localHealth) ?: return null, obj["primary"] == JsonPrimitive(true))
    }

    private fun binding(obj: JsonObject?, widget: Boolean = false): AgentWidgetBinding? {
        obj ?: return null
        return when (obj.string("kind")?.trim()?.lowercase(Locale.US)) {
            "page" -> if (widget) obj.string("page")?.let(AgentWidgetBinding::Page) else null
            "prompt" -> obj.text("prompt", MAX_PROMPT)?.let(AgentWidgetBinding::Prompt)
            "cron" -> obj.text("job", MAX_VALUE)?.let(AgentWidgetBinding::Cron)
            "pulse" -> AgentWidgetBinding.Pulse
            "url" -> obj.webUrl("url")?.let(AgentWidgetBinding::Url)
            "local" -> AgentWidgetBinding.Local
            else -> null
        }
    }

    private fun action(obj: JsonObject?, localHealth: Boolean): AgentWidgetAction? {
        obj ?: return null
        return when (obj.string("kind")?.trim()?.lowercase(Locale.US)) {
            "prompt" -> obj.text("prompt", MAX_PROMPT)?.let {
                AgentWidgetAction.Prompt(it, obj.text("confirm", MAX_CONFIRM))
            }
            "page" -> AgentWidgetAction.Page(
                obj.string("page") ?: return null,
                obj.string("key")?.takeIf { it.length in 1..MAX_VALUE } ?: return null,
                obj.string("value")?.take(MAX_VALUE) ?: return null,
                obj.text("confirm", MAX_CONFIRM),
                obj.string("undo")?.take(MAX_VALUE),
            ).takeUnless { page ->
                localHealth && listOfNotNull(page.key, page.value, page.undo).any { text ->
                    PATH.findAll(text).any { AgentWidgetLogic.healthPath(it.value) }
                }
            }
            "refresh" -> AgentWidgetAction.Refresh
            "open" -> obj.webUrl("url")?.let(AgentWidgetAction::Open)
            else -> null
        }
    }

    /** The spec as the JSON the agent wrote (minus anything the limits dropped). */
    fun toJson(spec: AgentWidgetSpec): JsonObject = buildJsonObject {
        spec.id?.let { put("id", it) }
        put("title", spec.title)
        spec.maxAge?.let { age ->
            put("max_age", buildJsonObject {
                put("time", age.time)
                age.minutes?.let { put("minutes", it) }
                age.headline?.let { put("headline", it) }
                age.picture?.let { put("picture", it) }
                age.pictureWide?.let { put("picture_wide", it) }
            })
        }
        if (spec.colors.isNotEmpty()) put("colors", buildJsonObject { spec.colors.forEach { (k, v) -> put(k, v) } })
        spec.picture?.let { put("picture", it) }
        spec.pictureWide?.let { put("picture_wide", it) }
        if (spec.pictures.isNotEmpty()) put("pictures", buildJsonObject { spec.pictures.forEach { (k, v) -> put(k, v) } })
        if (spec.health.isNotEmpty()) put("health", JsonArray(spec.health.map { total ->
            val app = spec.healthApps[total] ?: return@map JsonPrimitive(total.key)
            buildJsonObject { put("total", total.key); put("app", app) }
        }))
        if (spec.chat) put("chat", true)
        spec.tap?.let { tap ->
            put("tap", buildJsonObject {
                when (tap) {
                    is AgentWidgetTap.Page -> { put("kind", "page"); put("page", tap.page) }
                    AgentWidgetTap.Chat -> put("kind", "chat")
                    is AgentWidgetTap.Open -> { put("kind", "open"); put("url", tap.url) }
                }
            })
        }
        if (!spec.showTitle) put("show_title", false)
        put("refresh_minutes", spec.refreshMinutes)
        spec.binding?.let { put("binding", bindingJson(it)) }
        spec.data?.let { put("data", it) }
        put("blocks", buildJsonArray {
            spec.blocks.forEach { add(blockJson(it, spec.visibility[it.id], spec.layout[it.id])) }
        })
    }

    internal fun blockJson(
        block: AgentWidgetBlock, visibility: AgentWidgetSpec.Visibility? = null, layout: AgentWidgetSpec.Layout? = null,
    ): JsonObject = buildJsonObject {
        layout?.icon?.let { icon ->
            put("icon", buildJsonObject {
                put("picture", icon.picture)
                put("frames", icon.frames)
                put("value", icon.value)
                icon.max?.let { put("max", it) }
            })
        }
        if (layout?.beside == true) put("beside", true)
        if (layout?.right == true) put("side", "right")
        if (layout?.auto == true) put("side", "auto")
        if (layout?.bottom == true) put("place", "bottom")
        if (layout != null && layout.width != 100) put("width", layout.width)
        visibility?.showIf?.let { put("show_if", it) }
        visibility?.hideIf?.let { put("hide_if", it) }
        put("id", block.id)
        when (block) {
            is AgentWidgetBlock.Text -> {
                put("type", "text")
                if (block.headline) put("style", "headline") else if (block.quote) put("style", "quote")
                else block.stylePath?.let { put("style", it) }
                block.label?.let { put("label", it) }
                put("value", block.value)
                block.binding?.let { put("binding", bindingJson(it)) }
            }
            is AgentWidgetBlock.ListBlock -> {
                put("type", "list")
                block.label?.let { put("label", it) }
                block.binding?.let { put("binding", bindingJson(it)) }
                if (block.items.isNotEmpty()) put("items", buildJsonArray { block.items.forEach { add(JsonPrimitive(it)) } })
                if (!block.bullets) put("bullets", false)
            }
            is AgentWidgetBlock.Stat -> {
                put("type", "stat")
                block.label?.let { put("label", it) }
                put("value", block.value)
                block.unit?.let { put("unit", it) }
                block.delta?.let { put("delta", it) }
                block.deltaGood?.let { put("delta_good", it) }
                block.caption?.let { put("caption", it) }
                block.empty?.let { put("empty", it) }
            }
            is AgentWidgetBlock.Progress -> {
                put("type", "progress")
                block.label?.let { put("label", it) }
                put("value", block.value)
                block.startLabel?.let { put("start_label", it) }
                block.endLabel?.let { put("end_label", it) }
                block.caption?.let { put("caption", it) }
                block.empty?.let { put("empty", it) }
            }
            is AgentWidgetBlock.Badge -> {
                put("type", "badge")
                put("text", block.text)
                block.tone?.let { put("tone", it) }
            }
            is AgentWidgetBlock.Countdown -> {
                put("type", "countdown")
                if (block.headline) put("style", "headline")
                block.label?.let { put("label", it) }
                put("date", block.date)
            }
            is AgentWidgetBlock.Chart -> {
                put("type", "chart")
                block.label?.let { put("label", it) }
                put("series", buildJsonArray {
                    block.series.forEach { add(buildJsonObject { put("points", it.points); put("style", if (it.dots) "dots" else "line") }) }
                })
                block.goal?.let { put("goal", it) }
                block.caption?.let { put("caption", it) }
            }
            is AgentWidgetBlock.Counter -> {
                put("type", "counter")
                put("label", block.label)
                block.unit?.let { put("unit", it) }
                put("step", block.step)
                put("value", block.value)
            }
            is AgentWidgetBlock.Repeat -> {
                put("type", "repeat")
                if (block.headline) put("style", "headline")
                put("items", block.items)
                put("max", block.max)
                put("text", block.text)
                block.caption?.let { put("caption", it) }
                put("buttons", buildJsonArray {
                    block.buttons.forEach { add(blockJson(it)) }
                })
            }
            is AgentWidgetBlock.Button -> {
                put("type", "button")
                if (block.primary) put("primary", true)
                put("label", block.label)
                put("action", actionJson(block.action))
            }
            is AgentWidgetBlock.Input -> {
                put("type", "input")
                put("placeholder", block.placeholder)
            }
        }
    }

    private fun bindingJson(binding: AgentWidgetBinding): JsonObject = buildJsonObject {
        when (binding) {
            is AgentWidgetBinding.Prompt -> { put("kind", "prompt"); put("prompt", binding.prompt) }
            is AgentWidgetBinding.Cron -> { put("kind", "cron"); put("job", binding.job) }
            AgentWidgetBinding.Pulse -> put("kind", "pulse")
            is AgentWidgetBinding.Url -> { put("kind", "url"); put("url", binding.url) }
            is AgentWidgetBinding.Page -> { put("kind", "page"); put("page", binding.page) }
            AgentWidgetBinding.Local -> put("kind", "local")
        }
    }

    internal fun actionJson(action: AgentWidgetAction): JsonObject = buildJsonObject {
        when (action) {
            is AgentWidgetAction.Prompt -> {
                put("kind", "prompt")
                put("prompt", action.prompt)
            }
            is AgentWidgetAction.Page -> {
                put("kind", "page")
                put("page", action.page)
                put("key", action.key)
                put("value", action.value)
                action.undo?.let { put("undo", it) }
            }
            AgentWidgetAction.Refresh -> put("kind", "refresh")
            is AgentWidgetAction.Open -> { put("kind", "open"); put("url", action.url) }
        }
        action.confirm?.let { put("confirm", it) }
    }

    fun isSafeId(id: String): Boolean =
        id.length in 1..MAX_ID && id.all { it.isLetterOrDigit() || it == '-' || it == '_' }

    /** [text] within [max] characters; a `$.path` stands for its value, which is cut once it is filled in. */
    private fun cut(text: String, max: Int): String =
        if (text.length <= max || (text.length <= MAX_PATH && PATH.matches(text))) text
        else text.substring(0, max).trimEnd()

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** A string, or a number as written: a widget's data often holds plain numbers. */
    private fun JsonObject.text(key: String, max: Int): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let { cut(it, max) }

    /** An on-by-default switch: only a literal `false` turns it off. */
    private fun JsonObject.flag(key: String): Boolean = (this[key] as? JsonPrimitive)?.booleanOrNull != false

    /** A value or (nested) array as one flat list, so an array filled in from a path lands in its place. */
    private fun flat(element: JsonElement?): List<JsonElement> = when (element) {
        null -> emptyList()
        is JsonArray -> element.flatMap(::flat)
        else -> listOf(element)
    }

    private fun JsonObject.integer(key: String): Int? =
        (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toDoubleOrNull()
            ?.takeIf { it.isFinite() && it == it.toInt().toDouble() }?.toInt()

    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

    private fun JsonObject.path(key: String): String? =
        string(key)?.takeIf { it.length <= MAX_PATH && PATH.matches(it) }

    private fun JsonObject.webUrl(key: String): String? =
        string(key)?.trim()?.takeIf { it.length <= MAX_URL && (it.startsWith("https://") || it.startsWith("http://")) }
}

/** The rules a widget's state follows: counters, the daily call cap, lock hiding. */
object AgentWidgetLogic {
    /** Each widget may call the agent at most this many times a day (#365, Claude's cap). */
    const val DAILY_CALL_CAP = 30
    internal const val MAX_COUNT = 9999
    internal const val UNDO_MS = 10_000L
    internal const val HIDE_MS = 24 * 60 * 60_000L
    const val CONFIRM_WINDOW_MS = 15_000L

    fun today(now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): String =
        Instant.ofEpochMilli(now).atZone(zone).toLocalDate().toString()

    fun callsToday(state: AgentWidgetState, today: String): Int =
        if (state.callsDate == today) state.callsToday else 0

    fun canCall(state: AgentWidgetState, today: String): Boolean = callsToday(state, today) < DAILY_CALL_CAP

    fun recordCall(state: AgentWidgetState, today: String): AgentWidgetState =
        state.copy(callsDate = today, callsToday = callsToday(state, today) + 1)

    fun counterValue(block: AgentWidgetBlock.Counter, state: AgentWidgetState): Int =
        state.counters[block.id] ?: block.value

    fun applyCounter(block: AgentWidgetBlock.Counter, state: AgentWidgetState, delta: Int): AgentWidgetState {
        val next = (counterValue(block, state) + delta * block.step).coerceIn(0, MAX_COUNT)
        return state.copy(counters = state.counters + (block.id to next))
    }

    /** What a text block shows: its resolved value, or its placeholder while it has none. */
    fun textValue(block: AgentWidgetBlock.Text, state: AgentWidgetState): String =
        state.values[block.id]?.takeIf { it.isNotBlank() } ?: block.value

    fun listItems(block: AgentWidgetBlock.ListBlock, state: AgentWidgetState): List<String> =
        state.items[block.id]?.takeIf { it.isNotEmpty() } ?: block.items

    fun listText(block: AgentWidgetBlock.ListBlock, state: AgentWidgetState): String =
        listItems(block, state).joinToString("\n") { if (block.bullets) "• $it" else it }

    /** A reference into the widget's data: `$.weight`, `$.week[0].steps`. */
    internal val PATH = Regex("""\$(?:\.[\w-]+|\[\d+])+""")
    private val STEP = Regex("""[\w-]+""")

    private fun AgentWidgetSpec.localPath(path: String) =
        path == "$.fresh" || (path == "$.stale" && maxAge != null) || (health.isNotEmpty() && healthPath(path))

    internal fun healthPath(path: String) = STEP.find(path)?.value == "health"

    internal fun valueAt(path: String, data: JsonElement?): JsonElement? =
        STEP.findAll(path).fold(data) { node, step ->
            when (node) {
                is JsonObject -> node[step.value]
                is JsonArray -> step.value.toIntOrNull()?.let(node::getOrNull)
                else -> null
            }
        }

    /** Substitute once. Missing or non-scalar fields must never leave a usable key prefix. */
    private fun expand(template: String, data: JsonElement?): String? {
        if ('$' !in template) return template
        val text = StringBuilder()
        var start = 0
        for (match in PATH.findAll(template)) {
            val field = (valueAt(match.value, data) as? JsonPrimitive)?.contentOrNull?.ifEmpty { null } ?: return null
            text.append(template, start, match.range.first).append(field)
            start = match.range.last + 1
        }
        return text.append(template, start, template.length).toString()
    }

    private fun resolve(button: AgentWidgetBlock.Button, data: JsonElement?): AgentWidgetBlock.Button? {
        val action = button.action as? AgentWidgetAction.Page ?: return button
        val key = expand(action.key, data)?.takeIf(PagesApi.DATA_KEY::matches) ?: return null
        val value = expand(action.value, data)?.take(AgentWidgetParse.MAX_VALUE) ?: return null
        val undo = action.undo?.let { expand(it, data)?.take(AgentWidgetParse.MAX_VALUE) ?: return null }
        return button.copy(action = action.copy(key = key, value = value, undo = undo))
    }

    private fun AgentWidgetBlock.Repeat.rows(data: JsonObject?): List<AgentWidgetBlock.Repeat> {
        val list = valueAt(items, data) as? JsonArray ?: return emptyList()
        val rows = list.map { item ->
            copy(
                text = expand(text, item).orEmpty().take(AgentWidgetParse.MAX_VALUE).ifBlank { "…" },
                caption = caption?.let { expand(it, item)?.take(AgentWidgetParse.MAX_CAPTION) },
                buttons = buttons.mapNotNull { button ->
                    val resolved = resolve(button, item) ?: return@mapNotNull null
                    val key = (resolved.action as? AgentWidgetAction.Page)?.key ?: item.hashCode()
                    resolved.copy(id = "${button.id}:$key")
                },
            )
        }
        // A key shared by two items cannot identify either one safely.
        fun key(button: AgentWidgetBlock.Button) = (button.action as? AgentWidgetAction.Page)?.key ?: button.id
        val counts = rows.flatMap { row -> row.buttons.map(::key).distinct() }.groupingBy { it }.eachCount()
        if (counts.values.all { it == 1 }) return rows
        return rows.map { row -> row.copy(buttons = row.buttons.filter { counts[key(it)] == 1 }) }
    }

    // Keep the tapped item at its old position through refreshes, including a page
    // read that already reflects the save. Other items still get the new answer.
    fun keepOffers(record: AgentWidgetRecord, answer: JsonObject): JsonObject {
        val state = record.state
        if (state.offers.isEmpty() && state.undoing.isEmpty()) return answer
        val old = state.data ?: record.spec.data ?: return answer
        var data = answer
        for (repeat in record.spec.blocks.filterIsInstance<AgentWidgetBlock.Repeat>()) {
            val before = valueAt(repeat.items, old) as? JsonArray ?: continue
            val pinned = repeat.rows(old).mapIndexedNotNull { index, row ->
                row.buttons.firstNotNullOfOrNull { button ->
                    val action = button.action as? AgentWidgetAction.Page
                    if (action != null && (state.offer(action) != null || state.restoring(action.key))) action.key to index else null
                }
            }.toMap()
            if (pinned.isEmpty()) continue
            val incoming = (valueAt(repeat.items, data) as? JsonArray).orEmpty()
            val items = repeat.rows(data).mapIndexedNotNull { index, row ->
                incoming[index].takeUnless { row.keys().any(pinned::containsKey) }
            }.toMutableList()
            for (index in pinned.values) items.add(minOf(index, items.size), before[index])
            val path = STEP.findAll(repeat.items).map { it.value }.toList()
            fun replace(node: JsonElement?, depth: Int): JsonElement {
                if (depth == path.size) return JsonArray(items)
                val key = path[depth]
                if (node is JsonArray) return JsonArray(node.mapIndexed { i, child ->
                    if (i.toString() == key) replace(child, depth + 1) else child
                })
                val obj = (node as? JsonObject).orEmpty()
                return JsonObject(obj + (key to replace(obj[key], depth + 1)))
            }
            data = replace(data, 0) as JsonObject
        }
        return data
    }

    /** Resolve labels after checking keys, so a missing label cannot bring a saved item back. */
    private fun AgentWidgetBlock.Repeat.labeledRows(
        data: JsonObject?, state: AgentWidgetState? = null, now: Long = 0,
    ): List<AgentWidgetBlock.Repeat> {
        val list = valueAt(items, data) as? JsonArray ?: return emptyList()
        return rows(data).mapIndexedNotNull { index, row ->
            val buttons = row.buttons.mapNotNull { button ->
                if (!PATH.matches(button.label)) return@mapNotNull button
                val label = expand(button.label, list[index])?.trim()?.take(AgentWidgetParse.MAX_LABEL)?.trimEnd()
                if (label.isNullOrEmpty()) return@mapNotNull null
                // A new label needs its own tap and confirmation.
                button.copy(id = "${button.id}:${fingerprint(label)}", label = label)
            }
            if (state != null) {
                val undo = buttons.firstOrNull {
                    val action = it.action as? AgentWidgetAction.Page
                    action != null && state.offer(action, now) != null
                }
                if (undo != null) return@mapIndexedNotNull row.copy(buttons = listOf(undo.copy(label = tr("Undo"))))
                if (row.keys().any { state.busy(it, now) && !state.restoring(it, now) }) return@mapIndexedNotNull null
            }
            row.copy(buttons = buttons)
        }
    }

    private fun AgentWidgetBlock.Repeat.keys() = buttons.mapNotNull { (it.action as? AgentWidgetAction.Page)?.key }

    /** Check the whole list, including items that have moved below the display limit. */
    fun listedKeys(spec: AgentWidgetSpec, data: JsonObject?): Set<String> =
        spec.blocks.filterIsInstance<AgentWidgetBlock.Repeat>().flatMap { repeat ->
            repeat.rows(data).flatMap { it.keys() }
        }.toSet()

    fun button(record: AgentWidgetRecord, id: String): AgentWidgetBlock.Button? {
        val data = record.state.data ?: record.spec.data
        return when (val block = record.spec.blocks.find { it.id == id.substringBefore(':') }) {
            is AgentWidgetBlock.Button -> block.takeIf { it.id == id }?.let { resolve(it, data) }
            is AgentWidgetBlock.Repeat -> block.labeledRows(data).flatMap { it.buttons }.singleOrNull { it.id == id }
            else -> null
        }
    }

    internal fun displayData(
        spec: AgentWidgetSpec, data: JsonObject?, state: AgentWidgetState, now: Long, clock: java.text.DateFormat? = null,
    ) =
        if (spec.health.isEmpty()) data else
            JsonObject(data.orEmpty() + ("health" to (state.health?.display(now, clock = clock) ?: JsonNull)))

    /** Both previews and the launcher use the same visibility, limits and item scope. */
    fun filled(
        spec: AgentWidgetSpec, data: JsonObject?, state: AgentWidgetState = AgentWidgetState(),
        now: Long = System.currentTimeMillis(), clock: java.text.DateFormat? = null,
    ): AgentWidgetSpec {
        val hasSource = spec.binding != null || spec.data != null || spec.health.isNotEmpty()
        val bindingData = if (spec.health.isNotEmpty() && data?.containsKey("health") == true) {
            JsonObject(data - "health")
        } else data
        val display = displayData(spec, bindingData, state, now, clock)
        val rows = spec.blocks.filterIsInstance<AgentWidgetBlock.Repeat>().associateWith { repeat ->
            repeat.labeledRows(bindingData, state, now).take(repeat.max)
        }
        val fresh = spec.maxAge != null && now < spec.expires(bindingData, now)
        fun presentAt(path: String): Boolean {
            if (path == "$.fresh") return fresh
            if (path == "$.stale" && spec.maxAge != null) return !fresh
            return when (val value = valueAt(path, display)) {
                null, JsonNull -> false
                is JsonArray -> {
                    val lists = rows.filterKeys { it.items == path }
                    if (lists.isEmpty()) value.isNotEmpty() else lists.values.any { it.isNotEmpty() }
                }
                is JsonObject -> value.isNotEmpty()
                is JsonPrimitive -> value.content.isNotEmpty() && (value.isString || value.booleanOrNull != false)
            }
        }
        fun visible(block: AgentWidgetBlock): Boolean {
            val rule = spec.visibility[block.id] ?: return true
            if (spec.binding != null && data == null && rule.hideIf != null && !spec.localPath(rule.hideIf)) return false
            return rule.showIf?.let(::presentAt) != false && rule.hideIf?.let(::presentAt) != true
        }
        val headline = spec.maxAge?.headline?.takeUnless { fresh }
        var hasHeadline = headline != null && rows.any { (block, items) -> block.headline && items.isNotEmpty() && visible(block) }
        val blocks = buildList {
            for (block in spec.blocks) {
                val large = (block as? AgentWidgetBlock.Text)?.headline ?: (block as? AgentWidgetBlock.Countdown)?.headline
                if (headline != null && large == true) {
                    if (!hasHeadline) add(AgentWidgetBlock.Text(block.id, null, headline, null, headline = true))
                    hasHeadline = true
                    continue
                }
                if (!visible(block)) continue
                when (block) {
                    is AgentWidgetBlock.Repeat -> addAll(rows.getValue(block))
                    is AgentWidgetBlock.Button -> resolve(block, data)?.let { add(it) }
                    else -> {
                        val drawn = AgentWidgetParse.draw(block, display, hasSource, spec.health.isNotEmpty())
                        add(if (drawn is AgentWidgetBlock.Countdown) countdownText(drawn, now) else drawn)
                    }
                }
            }
        }
        val title = if (hasSource && PATH.matches(spec.title)) {
            expand(spec.title, bindingData).orEmpty().trim().take(AgentWidgetParse.MAX_TITLE).ifEmpty { "…" }
        } else spec.title
        return spec.copy(title = title, blocks = blocks)
    }

    /** Whole calendar days from today to [date], in [zone]; null when it isn't a real date. */
    fun daysUntil(date: String, now: Long, zone: ZoneId = ZoneId.systemDefault()): Long? = runCatching {
        val day = if ('T' in date) OffsetDateTime.parse(date).atZoneSameInstant(zone).toLocalDate() else LocalDate.parse(date)
        ChronoUnit.DAYS.between(Instant.ofEpochMilli(now).atZone(zone).toLocalDate(), day)
    }.getOrNull()

    private fun countdownText(block: AgentWidgetBlock.Countdown, now: Long): AgentWidgetBlock.Text {
        val words = daysUntil(block.date, now)?.let { days ->
            val format = RelativeDateTimeFormatter.getInstance(ULocale.forLocale(formattingLocale()), null,
                RelativeDateTimeFormatter.Style.LONG, DisplayContext.CAPITALIZATION_FOR_BEGINNING_OF_SENTENCE)
            when (days) {
                0L -> format.format(Direction.THIS, AbsoluteUnit.DAY)
                1L -> format.format(Direction.NEXT, AbsoluteUnit.DAY)
                -1L -> format.format(Direction.LAST, AbsoluteUnit.DAY)
                else -> format.format(abs(days).toDouble(), if (days > 0) Direction.NEXT else Direction.LAST, RelativeUnit.DAYS)
            }
        }
        return AgentWidgetBlock.Text(block.id, block.label, words ?: "…", null, headline = block.headline)
    }

    private fun paths(spec: AgentWidgetSpec) = buildSet {
        fun collect(text: String?, prefix: String = "") {
            if (text == null) return
            for (match in PATH.findAll(text)) {
                val path = if (prefix.isEmpty()) match.value else prefix + match.value.drop(1)
                if (!spec.localPath(path)) add(path)
            }
        }
        collect(spec.title)
        collect(spec.picture)
        collect(spec.pictureWide)
        collect(spec.maxAge?.time)
        for (block in spec.blocks) {
            val rule = spec.visibility[block.id]
            collect(spec.layout[block.id]?.icon?.value?.content)
            collect(rule?.showIf)
            collect(rule?.hideIf)
            val fields = AgentWidgetParse.blockJson(block)
            if (block is AgentWidgetBlock.Repeat) {
                collect(block.items)
                collect((fields - "items").toString(), "${block.items}[]")
            } else collect(fields.toString())
        }
    }

    fun pageData(spec: AgentWidgetSpec, data: JsonObject): JsonObject {
        val keys = paths(spec).mapTo(mutableSetOf()) { STEP.find(it)?.value }
        return JsonObject(data.filterKeys { it in keys })
    }

    fun dataPrompt(spec: AgentWidgetSpec, prompt: String): String {
        val paths = paths(spec)
        return "$prompt\n\nReply with one JSON object and nothing else. The widget reads these paths from it: ${paths.joinToString()}"
    }

    /** A progress block's fill, 0 to 1, or null while it has no number. */
    fun fraction(block: AgentWidgetBlock.Progress): Double? =
        block.value.toDoubleOrNull()?.takeIf(Double::isFinite)?.coerceIn(0.0, 1.0)

    fun percent(block: AgentWidgetBlock.Progress): String =
        fraction(block)?.let { NumberFormat.getPercentInstance().format(it) } ?: "…"

    /** A stat's change: "-0.8" shows as "▼ 0.8" and is spoken as "down 0.8". [good] is null when it is neither. */
    data class Delta(val text: String, val spoken: String, val good: Boolean?)

    fun delta(block: AgentWidgetBlock.Stat): Delta? {
        val change = block.delta ?: return null
        val amount = change.trimStart('-', '−', '+', '▼', '▲').trim()
        if (amount.none { it in '1'..'9' }) return Delta(change, change, null)
        val down = change[0] in "-−▼"
        return Delta(
            text = (if (down) "▼ " else "▲ ") + amount,
            spoken = if (down) trf("down %s", amount) else trf("up %s", amount),
            good = block.deltaGood?.let { (it == "down") == down },
        )
    }

    /** What a screen reader says for a chart: its label, where the line starts and ends, and the goal. */
    fun chartDescription(block: AgentWidgetBlock.Chart): String {
        val main = (block.series.firstOrNull { !it.dots } ?: block.series.firstOrNull())?.points.orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.takeIf { point -> point.doubleOrNull != null }?.content }
        return listOfNotNull(
            block.label ?: tr("Chart"),
            if (main.isEmpty()) null else trf("from %s to %s", main.first(), main.last()),
            block.goal?.let { trf("goal %s", it) },
        ).joinToString(", ")
    }

    fun footerTime(record: AgentWidgetRecord, now: Long = System.currentTimeMillis()): Long {
        val state = record.state
        record.spec.maxAge?.let { return it.checked(state.data ?: record.spec.data, now) ?: state.updatedAt }
        if (record.spec.health.isEmpty()) return state.updatedAt
        val health = state.health?.takeIf { it.current(now, ZoneId.systemDefault()) }
        val oldest = health?.totals?.values?.minOfOrNull { it.at }
        val binding = state.updatedAt.takeIf { record.spec.hasBinding && it > 0 }
        return listOfNotNull(oldest, binding).minOrNull() ?: 0L
    }

    /** A new record id; the agent may name one, otherwise a UUID. */
    fun newId(): String = UUID.randomUUID().toString()

    /** A list bullet: "•", or "-"/"*" followed by a space (so "-5 °C" keeps its minus). */
    private val BULLET = Regex("""^(•\s*|[-*]\s+)""")

    /** A button prompt still showing "…" after this long didn't finish (the process may have died). */
    const val ACTION_STALE_MS = 3 * 60_000L

    /** What shows under a button: its last result, or null when its run never finished (show a note instead). */
    fun buttonResult(blockId: String, state: AgentWidgetState, now: Long = System.currentTimeMillis()): String? {
        val started = state.running[blockId]
        if (started != null && now - started > ACTION_STALE_MS) return null
        return state.values[blockId].orEmpty()
    }

    /** Slack for the periodic sweep, so a widget on a 30-minute interval isn't skipped for being 20 s early. */
    const val REFRESH_SLACK_MS = 2 * 60_000L

    /**
     * Whether a widget may talk to the signed-in dashboard: only the one it
     * was saved on. A widget saved without a dashboard never talks to any.
     */
    fun ownsDashboard(recordDashboardId: String, activeDashboardId: String?): Boolean =
        recordDashboardId.isNotBlank() && recordDashboardId.equals(activeDashboardId?.trim(), ignoreCase = true)

    /** Whether a periodic sweep should refresh this widget yet, by its own `refresh_minutes`. */
    fun isDue(spec: AgentWidgetSpec, state: AgentWidgetState, now: Long = System.currentTimeMillis()): Boolean =
        maxOf(state.updatedAt, state.triedAt).let { it <= 0L || now - it >= spec.refreshMinutes * 60_000L - REFRESH_SLACK_MS }

    /**
     * The state an edited widget keeps: resolved content only for blocks
     * whose source (binding or action) is unchanged, counters only for
     * blocks that are still counters. The next refresh fills the rest.
     */
    fun carryState(old: AgentWidgetSpec, new: AgentWidgetSpec, state: AgentWidgetState): AgentWidgetState {
        val samePageSource = old.blocks == new.blocks && old.binding == new.binding && old.data == new.data
        val before = old.blocks.associateBy { it.id }
        val same = new.blocks.filter { block -> before[block.id]?.let(::source) == source(block) }.map { it.id }.toSet()
        return state.copy(
            health = state.health.takeIf { old.health == new.health && old.healthApps == new.healthApps },
            values = state.values.filterKeys { it in same },
            items = state.items.filterKeys { it in same },
            counters = state.counters.filterKeys { it in same },
            running = state.running.filterKeys { it in same },
            saving = if (samePageSource) state.saving else emptyMap(),
            savedUntil = if (samePageSource) state.savedUntil else 0,
            offers = if (samePageSource) state.offers else emptyMap(),
            undoing = if (samePageSource) state.undoing else emptyMap(),
            reread = if (old.binding == new.binding) state.reread else 0L,
            hidden = if (samePageSource) state.hidden else emptyMap(),
            error = null,
            data = state.data.takeIf { old.binding == new.binding && old.data == new.data },
        )
    }

    /**
     * The state [record] keeps once [spec] is saved over it for [profile]. Another profile must not show
     * what the last one's sources said; its button prompts that are still running can't report back any more.
     */
    fun stateAfterSaving(record: AgentWidgetRecord, spec: AgentWidgetSpec, profile: String): AgentWidgetState {
        val kept = carryState(record.spec, spec, record.state)
        if (profile.ifBlank { "default" } == record.profile) return kept
        return AgentWidgetState(
            values = kept.running.mapValues { tr("Interrupted — check the chat") },
            counters = kept.counters,
            callsDate = kept.callsDate,
            callsToday = kept.callsToday,
        )
    }

    private fun source(block: AgentWidgetBlock): Any = when (block) {
        is AgentWidgetBlock.Text -> "text" to block.binding
        is AgentWidgetBlock.ListBlock -> "list" to block.binding
        is AgentWidgetBlock.Button -> "button" to block.action
        is AgentWidgetBlock.Repeat -> block
        is AgentWidgetBlock.Counter -> "counter"
        is AgentWidgetBlock.Input -> "input"
        is AgentWidgetBlock.Stat, is AgentWidgetBlock.Progress, is AgentWidgetBlock.Chart,
        is AgentWidgetBlock.Badge, is AgentWidgetBlock.Countdown -> "data"
    }

    /** Identifies one exact action, so a confirmation can't carry over to an edited one. */
    fun actionKey(action: AgentWidgetAction): String {
        // Preserve confirmations already armed for existing prompt buttons.
        val text = if (action is AgentWidgetAction.Prompt) action.prompt + "\u0000" + action.confirm.orEmpty()
        else AgentWidgetParse.actionJson(action).toString()
        return if (action is AgentWidgetAction.Page) pageKey(action.page, action.key) + fingerprint(text) else fingerprint(text)
    }

    /** Starts the [actionKey] of every choice for [key] on [page], so an old offer is still known after its row changes. */
    internal fun pageKey(page: String, key: String) = fingerprint(page + "\u0000" + key)

    internal fun fingerprint(text: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }

    /** A resolved reply as list lines: non-blank lines, bullets stripped, at most [AgentWidgetParse.MAX_ITEMS]. */
    fun asItems(text: String): List<String> =
        text.lines().map { it.trim().replace(BULLET, "").trim() }
            .filter { it.isNotEmpty() }
            .take(AgentWidgetParse.MAX_ITEMS)
            .map { it.take(AgentWidgetParse.MAX_ITEM_LENGTH).trimEnd() }
}

/** JSON for the stored records (spec, state and placement). */
object AgentWidgetCodec {
    fun encodeRecord(record: AgentWidgetRecord): JsonObject = buildJsonObject {
        put("id", record.id)
        put("spec", AgentWidgetParse.toJson(record.spec))
        put("dashboardId", record.dashboardId)
        put("profile", record.profile)
        if (record.placements.isNotEmpty()) put("placements", JsonArray(record.placements.map(::JsonPrimitive)))
        put("createdAt", record.createdAt)
        put("nonce", record.nonce)
        put("state", encodeState(record.state))
    }

    fun decodeRecord(element: JsonElement?): AgentWidgetRecord? {
        val obj = element as? JsonObject ?: return null
        val id = (obj["id"] as? JsonPrimitive)?.contentOrNull?.takeIf(AgentWidgetParse::isSafeId) ?: return null
        val spec = (obj["spec"] as? JsonObject)?.let(AgentWidgetParse::fromJson) ?: return null
        return AgentWidgetRecord(
            id = id,
            spec = spec,
            dashboardId = (obj["dashboardId"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
            profile = (obj["profile"] as? JsonPrimitive)?.contentOrNull?.ifEmpty { "default" } ?: "default",
            placements = ((obj["placements"] as? JsonArray) ?: listOfNotNull(obj["appWidgetId"]))
                .mapNotNullTo(mutableSetOf()) { (it as? JsonPrimitive)?.contentOrNull?.toIntOrNull() },
            state = decodeState(obj["state"]),
            createdAt = (obj["createdAt"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0L,
            nonce = (obj["nonce"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
        )
    }

    fun encodeState(state: AgentWidgetState): JsonObject = buildJsonObject {
        put("values", buildJsonObject { state.values.forEach { (k, v) -> put(k, v) } })
        put("items", buildJsonObject {
            state.items.forEach { (k, v) -> put(k, buildJsonArray { v.forEach { add(JsonPrimitive(it)) } }) }
        })
        put("counters", buildJsonObject { state.counters.forEach { (k, v) -> put(k, v) } })
        put("updatedAt", state.updatedAt)
        if (state.triedAt > 0) put("triedAt", state.triedAt)
        put("callsDate", state.callsDate)
        put("callsToday", state.callsToday)
        state.error?.let { put("error", it) }
        state.data?.let { put("data", it) }
        fun times(entries: Map<String, Long>) = buildJsonObject { entries.forEach { (k, v) -> put(k, v) } }
        put("running", times(state.running))
        if (state.saving.isNotEmpty()) put("saving", times(state.saving))
        if (state.savedUntil > 0) put("savedUntil", state.savedUntil)
        state.health?.let { put("health", Json.encodeToJsonElement(AgentWidgetHealth.serializer(), it)) }
        if (state.offers.isNotEmpty()) put("offers", times(state.offers))
        if (state.undoing.isNotEmpty()) put("undoing", times(state.undoing))
        if (state.reread > 0) put("reread", state.reread)
        if (state.hidden.isNotEmpty()) put("hidden", times(state.hidden))
    }

    fun decodeState(element: JsonElement?): AgentWidgetState {
        val obj = element as? JsonObject ?: return AgentWidgetState()
        fun stringMap(key: String): Map<String, String> =
            (obj[key] as? JsonObject).orEmpty().mapNotNull { (k, v) ->
                (v as? JsonPrimitive)?.contentOrNull?.let { k to it }
            }.toMap()
        fun times(key: String) = stringMap(key).mapNotNull { (k, v) -> v.toLongOrNull()?.let { k to it } }.toMap()
        return AgentWidgetState(
            values = stringMap("values"),
            items = (obj["items"] as? JsonObject).orEmpty().mapNotNull { (k, v) ->
                val list = (v as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                if (list == null) null else k to list
            }.toMap(),
            counters = (obj["counters"] as? JsonObject).orEmpty().mapNotNull { (k, v) ->
                (v as? JsonPrimitive)?.contentOrNull?.toIntOrNull()?.let { k to it }
            }.toMap(),
            updatedAt = (obj["updatedAt"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0L,
            triedAt = (obj["triedAt"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0L,
            callsDate = (obj["callsDate"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
            callsToday = (obj["callsToday"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0,
            error = (obj["error"] as? JsonPrimitive)?.contentOrNull,
            running = times("running"),
            saving = times("saving"),
            hidden = times("hidden"),
            savedUntil = (obj["savedUntil"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0,
            health = obj["health"]?.let { runCatching { Json.decodeFromJsonElement(AgentWidgetHealth.serializer(), it) }.getOrNull() },
            offers = times("offers"),
            undoing = times("undoing"),
            reread = (obj["reread"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0L,
            data = obj["data"] as? JsonObject,
        )
    }

    fun encodeList(records: List<AgentWidgetRecord>): String =
        buildJsonArray { records.forEach { add(encodeRecord(it)) } }.toString()

    fun decodeList(raw: String?): List<AgentWidgetRecord> {
        if (raw.isNullOrBlank()) return emptyList()
        val array = runCatching { Json.parseToJsonElement(raw) }.getOrNull() as? JsonArray ?: return emptyList()
        return array.mapNotNull(::decodeRecord)
    }
}
