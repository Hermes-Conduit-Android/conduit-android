package app.conduit.android.data

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put

/**
 * An agent-built home-screen widget (#365): declarative spec in a
 * ```conduit-widget fence supporting KWGT-grade theming, horizontal rows,
 * live clocks, metrics, progress bars, sparklines, status badges,
 * bidirectional checklists, toggles, counters, programmable vector canvases
 * with tap grids and bounded tick loops, custom local buttons, 60fps HTML5
 * overlays, single-call multi-block refresh, and JSON-path URL bindings.
 */
data class AgentWidgetSpec(
    val id: String? = null,
    val title: String,
    val refreshMinutes: Int = DEFAULT_REFRESH_MINUTES,
    val blocks: List<AgentWidgetBlock>,
    val style: AgentWidgetStyle? = null,
    val refresh: AgentWidgetRefreshSource? = null,
    val vars: Map<String, JsonElement> = emptyMap(),
    val tickMs: Int? = null,
    val onTick: List<AgentWidgetOp> = emptyList(),
    val events: Map<String, List<AgentWidgetOp>> = emptyMap(),
) {
    fun leafBlocks(): List<AgentWidgetBlock> =
        blocks.flatMap { if (it is AgentWidgetBlock.Row) it.children else listOf(it) }

    fun findBlock(id: String): AgentWidgetBlock? =
        leafBlocks().firstOrNull { it.id == id } ?: blocks.firstOrNull { it.id == id }

    companion object {
        const val DEFAULT_REFRESH_MINUTES = 30
        const val MIN_REFRESH_MINUTES = 15
        const val MAX_REFRESH_MINUTES = 60
        const val FENCE_LANGUAGE = "conduit-widget"
    }
}

sealed interface AgentWidgetRefreshSource {
    data class Prompt(val prompt: String) : AgentWidgetRefreshSource
    data class Url(val url: String) : AgentWidgetRefreshSource
}

data class AgentWidgetChecklistItem(val id: String, val text: String, val done: Boolean = false)
data class AgentWidgetStatusValue(val level: String = "neutral", val detail: String = "")

/** One block of a widget. [id] is stable across edits so state follows it. */
sealed interface AgentWidgetBlock {
    val id: String
    val visibleIf: String? get() = null

    data class Text(
        override val id: String, val label: String?, val value: String, val binding: AgentWidgetBinding?,
        val size: String? = null, val weight: String? = null, val align: String? = null,
        val font: String? = null, val color: String? = null, val maxLines: Int? = null,
        override val visibleIf: String? = null,
    ) : AgentWidgetBlock

    data class Metric(
        override val id: String, val label: String?, val value: String, val subvalue: String? = null,
        val size: String? = null, val align: String? = null, val color: String? = null,
        val binding: AgentWidgetBinding? = null, override val visibleIf: String? = null,
    ) : AgentWidgetBlock

    data class Clock(
        override val id: String, val format: String = "HH:mm", val timezone: String? = null,
        val size: String? = "xl", val weight: String? = "bold", val align: String? = null,
        val font: String? = null, val color: String? = null, override val visibleIf: String? = null,
    ) : AgentWidgetBlock

    data class ListBlock(
        override val id: String, val label: String?, val binding: AgentWidgetBinding?,
        val items: List<String> = emptyList(), val bullet: Boolean = true, override val visibleIf: String? = null,
    ) : AgentWidgetBlock

    data class Checklist(
        override val id: String, val label: String? = null, val items: List<AgentWidgetChecklistItem> = emptyList(),
        val editable: Boolean = true, val binding: AgentWidgetBinding? = null, val syncPrompt: String? = null,
        override val visibleIf: String? = null,
    ) : AgentWidgetBlock

    data class Progress(
        override val id: String, val label: String? = null, val value: Float = 0f, val max: Float = 100f,
        val displayValue: String? = null, val color: String? = null, val binding: AgentWidgetBinding? = null,
        override val visibleIf: String? = null,
    ) : AgentWidgetBlock

    data class Status(
        override val id: String, val label: String, val detail: String? = null, val level: String = "neutral",
        val binding: AgentWidgetBinding? = null, override val visibleIf: String? = null,
    ) : AgentWidgetBlock

    data class Sparkline(
        override val id: String, val label: String? = null, val values: List<Float> = emptyList(),
        val color: String? = null, val binding: AgentWidgetBinding? = null, override val visibleIf: String? = null,
    ) : AgentWidgetBlock

    data class CanvasBlock(
        override val id: String, val width: Int = 260, val height: Int = 160, val background: String? = null,
        val cornerRadius: Int = 14, val onTap: String? = null, val tapGrid: AgentWidgetTapGrid? = null,
        val shapes: List<AgentWidgetShape> = emptyList(), override val visibleIf: String? = null,
    ) : AgentWidgetBlock

    data class Toggle(
        override val id: String, val label: String, val checked: Boolean = false,
        val onPrompt: String? = null, val offPrompt: String? = null, val confirm: String? = null,
        override val visibleIf: String? = null,
    ) : AgentWidgetBlock

    data class Counter(
        override val id: String, val label: String, val unit: String?, val step: Int, val value: Int,
        val onChangePrompt: String? = null, override val visibleIf: String? = null,
    ) : AgentWidgetBlock

    data class Button(
        override val id: String, val label: String, val action: AgentWidgetAction,
        val style: String? = null, val color: String? = null, override val visibleIf: String? = null,
    ) : AgentWidgetBlock

    data class Input(
        override val id: String, val placeholder: String, val prompt: String? = null,
        val targetBlock: String? = null, override val visibleIf: String? = null,
    ) : AgentWidgetBlock

    data class Divider(override val id: String, override val visibleIf: String? = null) : AgentWidgetBlock
    data class Spacer(override val id: String, val heightDp: Int = 8, override val visibleIf: String? = null) : AgentWidgetBlock
    data class Row(override val id: String, val children: List<AgentWidgetBlock>, override val visibleIf: String? = null) : AgentWidgetBlock
}

sealed interface AgentWidgetBinding {
    data class Prompt(val prompt: String) : AgentWidgetBinding
    data class Cron(val job: String) : AgentWidgetBinding
    data object Pulse : AgentWidgetBinding
    data class Url(val url: String, val jsonPath: String? = null, val format: String? = null) : AgentWidgetBinding
    data class JsonPath(val path: String, val format: String? = null) : AgentWidgetBinding
    data object Local : AgentWidgetBinding
}

sealed interface AgentWidgetAction {
    data class Prompt(val prompt: String, val confirm: String? = null) : AgentWidgetAction
    data class InputPrompt(val prompt: String, val placeholder: String = "Type a message…", val confirm: String? = null) : AgentWidgetAction
    data object Refresh : AgentWidgetAction
    data class Open(val url: String) : AgentWidgetAction
    data class Event(val event: String? = null, val ops: List<AgentWidgetOp> = emptyList()) : AgentWidgetAction
    data class Html(val html: String, val title: String? = null) : AgentWidgetAction
}

data class AgentWidgetState(
    val values: Map<String, String> = emptyMap(),
    val items: Map<String, List<String>> = emptyMap(),
    val counters: Map<String, Int> = emptyMap(),
    val checklists: Map<String, List<AgentWidgetChecklistItem>> = emptyMap(),
    val toggles: Map<String, Boolean> = emptyMap(),
    val progress: Map<String, Float> = emptyMap(),
    val statuses: Map<String, AgentWidgetStatusValue> = emptyMap(),
    val sparklines: Map<String, List<Float>> = emptyMap(),
    val subvalues: Map<String, String> = emptyMap(),
    val updatedAt: Long = 0L,
    val callsDate: String = "",
    val callsToday: Int = 0,
    val error: String? = null,
    val running: Map<String, Long> = emptyMap(),
    val sessionId: String? = null,
    val sessionTurns: Int = 0,
    val vars: Map<String, JsonElement> = emptyMap(),
    val localRevs: Map<String, Long> = emptyMap(),
)

data class AgentWidgetRecord(
    val id: String,
    val spec: AgentWidgetSpec,
    val dashboardId: String,
    val profile: String,
    val appWidgetId: Int? = null,
    val state: AgentWidgetState = AgentWidgetState(),
    val createdAt: Long = 0L,
    val nonce: String = "",
)

/** Parsing, limits, and JSON serialization for [AgentWidgetSpec]. */
object AgentWidgetParse {
    const val MAX_TITLE = 60
    const val MAX_LABEL = 40
    const val MAX_VALUE = 500
    const val MAX_ITEMS = 8
    const val MAX_CHECKLIST_ITEMS = 10
    const val MAX_BLOCKS = 8
    const val MAX_ROW_CHILDREN = 4
    const val MAX_SPARKLINE_POINTS = 24
    const val MAX_PROMPT = 2500
    const val MAX_URL = 600
    const val MAX_CONFIRM = 80
    const val MAX_ID = 64

    private val FENCE_LINE = Regex("""^ {0,3}(`{3,}|~{3,})(.*)$""")
    private val DONE_CHECK = Regex("""^(?:[-*•]\s+)?\[([xX✓])\]\s*(.+)$""")
    private val TODO_CHECK = Regex("""^(?:[-*•]\s+)?\[\s?\]\s*(.+)$""")
    private val STRIP_BULLET = Regex("""^(•\s*|[-*]\s+)""")

    fun parse(json: String): AgentWidgetSpec? =
        (runCatching { Json.parseToJsonElement(json.trim()) }.getOrNull() as? JsonObject)?.let(::fromJson)

    fun fromMarkdown(markdown: String): AgentWidgetSpec? {
        var open: String? = null
        var isWidget = false
        val body = StringBuilder()
        for (line in markdown.lines()) {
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
            val closes = fence != null && info.isEmpty() && fence.groupValues[1][0] == open[0] && fence.groupValues[1].length >= open.length
            if (closes) {
                if (isWidget) return parse(body.toString())
                open = null
            } else if (isWidget) body.append(line).append('\n')
        }
        return null
    }

    fun fromJson(root: JsonObject): AgentWidgetSpec? {
        val title = root.text("title", MAX_TITLE) ?: return null
        val blocks = (root["blocks"] as? JsonArray)?.take(MAX_BLOCKS)?.mapIndexedNotNull { i, el ->
            block(el as? JsonObject ?: return@mapIndexedNotNull null, "b$i", allowRow = true)
        }?.takeIf { it.isNotEmpty() } ?: return null
        val ids = blocks.flatMap { if (it is AgentWidgetBlock.Row) listOf(it.id) + it.children.map { c -> c.id } else listOf(it.id) }
        if (ids.toSet().size != ids.size) return null
        val refresh = (root.integer("refresh_minutes") ?: AgentWidgetSpec.DEFAULT_REFRESH_MINUTES)
            .coerceIn(AgentWidgetSpec.MIN_REFRESH_MINUTES, AgentWidgetSpec.MAX_REFRESH_MINUTES)
        return AgentWidgetSpec(
            id = root.text("id", MAX_ID)?.takeIf(::isSafeId),
            title = title,
            refreshMinutes = refresh,
            blocks = blocks,
            style = parseStyle(root.obj("style")) ?: root.text("theme", 32)?.let { AgentWidgetStyle(theme = it) },
            refresh = parseRefreshSource(root.obj("refresh")),
            vars = AgentWidgetScriptCodec.parseVars(root.obj("vars")),
            tickMs = root.integer("tick_ms")?.coerceIn(120, 5_000),
            onTick = AgentWidgetScriptCodec.parseOps(root["on_tick"] as? JsonArray),
            events = AgentWidgetScriptCodec.parseEvents(root.obj("events")),
        )
    }

    private fun parseStyle(o: JsonObject?): AgentWidgetStyle? {
        o ?: return null
        val grad = (o["gradient"] as? JsonArray)?.mapNotNull {
            (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.trim()?.takeIf { s -> AgentWidgetTheme.parseColor(s) != null }
        }?.take(3)?.takeIf { it.size >= 2 }
        return AgentWidgetStyle(
            theme = o.text("theme", 32), background = o.colorText("background"),
            backgroundOpacity = (o.number("background_opacity") ?: o.number("opacity"))?.toFloat()?.coerceIn(0f, 1f),
            gradient = grad, gradientAngle = o.integer("gradient_angle"),
            textColor = o.colorText("text_color"), mutedColor = o.colorText("muted_color"),
            accentColor = o.colorText("accent_color"), surfaceColor = o.colorText("surface_color"),
            borderColor = o.colorText("border_color"), borderWidth = o.number("border_width")?.toFloat()?.coerceIn(0f, 4f),
            cornerRadius = o.integer("corner_radius")?.coerceIn(0, 36), padding = o.integer("padding")?.coerceIn(0, 24),
            font = AgentWidgetTheme.normalizeFont(o.text("font", 16)), textShadow = o.bool("text_shadow"),
            showHeader = o.bool("show_header"), showFooter = o.bool("show_footer"),
        ).takeIf { it != AgentWidgetStyle() }
    }

    private fun parseRefreshSource(o: JsonObject?): AgentWidgetRefreshSource? = when (o?.string("kind")?.trim()?.lowercase(Locale.US)) {
        "prompt" -> o.text("prompt", MAX_PROMPT)?.let(AgentWidgetRefreshSource::Prompt)
        "url" -> o.webUrl("url")?.let(AgentWidgetRefreshSource::Url)
        else -> null
    }

    private fun block(o: JsonObject, fallbackId: String, allowRow: Boolean): AgentWidgetBlock? {
        val id = o.text("id", MAX_ID)?.takeIf(::isSafeId) ?: fallbackId
        val vis = o.text("visible_if", 180) ?: o.text("when", 180)
        return when (o.string("type")?.trim()?.lowercase(Locale.US)) {
            "text" -> AgentWidgetBlock.Text(
                id, o.text("label", MAX_LABEL), o.text("value", MAX_VALUE).orEmpty(), binding(o.obj("binding")),
                o.text("size", 12), o.text("weight", 12), o.text("align", 12),
                AgentWidgetTheme.normalizeFont(o.text("font", 16)), o.colorText("color"), o.integer("max_lines")?.coerceIn(1, 12), vis,
            )
            "metric", "stat", "kpi" -> AgentWidgetBlock.Metric(
                id, o.text("label", MAX_LABEL), o.text("value", 80).orEmpty(),
                o.text("subvalue", 120) ?: o.text("delta", 120), o.text("size", 12), o.text("align", 12),
                o.colorText("color"), binding(o.obj("binding")), vis,
            )
            "clock", "time" -> AgentWidgetBlock.Clock(
                id, o.text("format", 32) ?: "HH:mm", o.text("timezone", 48), o.text("size", 12) ?: "xl",
                o.text("weight", 12) ?: "bold", o.text("align", 12), AgentWidgetTheme.normalizeFont(o.text("font", 16)),
                o.colorText("color"), vis,
            )
            "list" -> AgentWidgetBlock.ListBlock(
                id, o.text("label", MAX_LABEL), binding(o.obj("binding")),
                (o["items"] as? JsonArray).orEmpty().take(MAX_ITEMS)
                    .mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.trim()?.takeIf(String::isNotEmpty)?.let { s -> cut(s, 120) } },
                o.bool("bullet") ?: true, vis,
            )
            "checklist", "todo", "todos" -> AgentWidgetBlock.Checklist(
                id, o.text("label", MAX_LABEL), parseChecklistItems(o["items"] as? JsonArray),
                o.bool("editable") ?: true, binding(o.obj("binding")),
                o.text("sync_prompt", MAX_PROMPT) ?: o.text("on_change_prompt", MAX_PROMPT), vis,
            )
            "progress", "bar", "gauge" -> AgentWidgetBlock.Progress(
                id, o.text("label", MAX_LABEL), o.number("value")?.toFloat() ?: 0f,
                o.number("max")?.toFloat()?.takeIf { it > 0f } ?: 100f,
                o.text("display_value", 40) ?: o.text("unit", 16), o.colorText("color"), binding(o.obj("binding")), vis,
            )
            "status", "badge" -> o.text("label", MAX_LABEL)?.let { lbl ->
                AgentWidgetBlock.Status(
                    id, lbl, o.text("detail", 120) ?: o.text("value", 120),
                    o.text("level", 24) ?: o.text("state", 24) ?: "neutral", binding(o.obj("binding")), vis,
                )
            }
            "sparkline", "chart" -> AgentWidgetBlock.Sparkline(
                id, o.text("label", MAX_LABEL),
                (o["values"] as? JsonArray).orEmpty().take(MAX_SPARKLINE_POINTS)
                    .mapNotNull { (it as? JsonPrimitive)?.doubleOrNull?.takeIf { d -> d.isFinite() }?.toFloat() },
                o.colorText("color"), binding(o.obj("binding")), vis,
            )
            "canvas", "game", "draw" -> {
                val tg = o.obj("tap_grid")?.let { g ->
                    g.text("event", MAX_ID)?.takeIf(::isSafeId)?.let { ev ->
                        AgentWidgetTapGrid((g.integer("cols") ?: 3).coerceIn(1, 6), (g.integer("rows") ?: 3).coerceIn(1, 6), ev)
                    }
                }
                AgentWidgetBlock.CanvasBlock(
                    id, (o.integer("width") ?: 260).coerceIn(100, 480), (o.integer("height") ?: 160).coerceIn(60, 320),
                    o.colorText("background"), (o.integer("corner_radius") ?: 14).coerceIn(0, 32),
                    o.text("on_tap", MAX_ID)?.takeIf(::isSafeId), tg,
                    AgentWidgetScriptCodec.parseShapes(o["shapes"] as? JsonArray), vis,
                )
            }
            "toggle", "switch" -> o.text("label", MAX_LABEL)?.let { lbl ->
                AgentWidgetBlock.Toggle(
                    id, lbl, o.bool("checked") ?: o.bool("value") ?: false,
                    o.text("on_prompt", MAX_PROMPT), o.text("off_prompt", MAX_PROMPT), o.text("confirm", MAX_CONFIRM), vis,
                )
            }
            "counter" -> AgentWidgetBlock.Counter(
                id, o.text("label", MAX_LABEL) ?: "Count", o.text("unit", 16),
                (o.integer("step") ?: 1).coerceIn(1, 100), o.integer("value") ?: 0,
                o.text("on_change_prompt", MAX_PROMPT), vis,
            )
            "button" -> o.text("label", MAX_LABEL)?.let { lbl ->
                action(o.obj("action"))?.let { act ->
                    AgentWidgetBlock.Button(id, lbl, act, o.text("style", 16), o.colorText("color"), vis)
                }
            }
            "input" -> AgentWidgetBlock.Input(
                id, o.text("placeholder", MAX_LABEL) ?: "Ask your agent",
                o.text("prompt", MAX_PROMPT), o.text("target_block", MAX_ID)?.takeIf(::isSafeId), vis,
            )
            "divider", "line" -> AgentWidgetBlock.Divider(id, vis)
            "spacer" -> AgentWidgetBlock.Spacer(id, (o.integer("height") ?: o.integer("height_dp") ?: 8).coerceIn(4, 32), vis)
            "row" -> if (!allowRow) null else ((o["blocks"] ?: o["children"]) as? JsonArray)?.take(MAX_ROW_CHILDREN)
                ?.mapIndexedNotNull { i, el -> block(el as? JsonObject ?: return@mapIndexedNotNull null, "${id}_$i", false) }
                ?.takeIf { it.isNotEmpty() }?.let { AgentWidgetBlock.Row(id, it, vis) }
            else -> null
        }
    }

    private fun parseChecklistItems(array: JsonArray?): List<AgentWidgetChecklistItem> = uniqueChecklistIds(
        array.orEmpty().take(MAX_CHECKLIST_ITEMS).mapIndexedNotNull { i, el ->
            when (el) {
                is JsonPrimitive -> if (el.isString) parseChecklistLine(el.content, "i$i") else null
                is JsonObject -> (el.text("text", 120) ?: el.text("label", 120))?.let { txt ->
                    AgentWidgetChecklistItem(el.text("id", MAX_ID)?.takeIf(::isSafeId) ?: "i$i", txt, el.bool("done") ?: el.bool("checked") ?: false)
                }
                else -> null
            }
        },
    )

    internal fun uniqueChecklistIds(items: List<AgentWidgetChecklistItem>): List<AgentWidgetChecklistItem> {
        val seen = HashSet<String>(items.size)
        return items.mapIndexed { i, item ->
            var id = item.id.take(MAX_ID)
            if (!seen.add(id)) {
                var n = i
                do {
                    val suffix = "_$n"
                    id = item.id.take((MAX_ID - suffix.length).coerceAtLeast(1)) + suffix
                    n++
                } while (!seen.add(id))
            }
            if (id == item.id) item else item.copy(id = id)
        }
    }

    internal fun parseChecklistLine(raw: String, fallbackId: String): AgentWidgetChecklistItem? {
        val t = raw.trim().ifEmpty { return null }
        DONE_CHECK.find(t)?.let { return AgentWidgetChecklistItem(fallbackId, cut(it.groupValues[2].trim(), 120), true) }
        TODO_CHECK.find(t)?.let { return AgentWidgetChecklistItem(fallbackId, cut(it.groupValues[1].trim(), 120), false) }
        val clean = t.replace(STRIP_BULLET, "").trim().ifEmpty { return null }
        return AgentWidgetChecklistItem(fallbackId, cut(clean, 120), false)
    }

    private fun binding(o: JsonObject?): AgentWidgetBinding? = when (o?.string("kind")?.trim()?.lowercase(Locale.US)) {
        "prompt" -> o.text("prompt", MAX_PROMPT)?.let(AgentWidgetBinding::Prompt)
        "cron" -> o.text("job", MAX_ID)?.let(AgentWidgetBinding::Cron)
        "pulse" -> AgentWidgetBinding.Pulse
        "url" -> o.webUrl("url")?.let { AgentWidgetBinding.Url(it, o.text("json_path", 120) ?: o.text("path", 120), o.text("format", 80)) }
        "json", "json_path" -> (o.text("path", 120) ?: o.text("json_path", 120))?.let { AgentWidgetBinding.JsonPath(it, o.text("format", 80)) }
        "local" -> AgentWidgetBinding.Local
        else -> null
    }

    private fun action(o: JsonObject?): AgentWidgetAction? = when (o?.string("kind")?.trim()?.lowercase(Locale.US)) {
        "prompt" -> o.text("prompt", MAX_PROMPT)?.let { AgentWidgetAction.Prompt(it, o.text("confirm", MAX_CONFIRM)) }
        "input_prompt" -> o.text("prompt", MAX_PROMPT)?.let {
            AgentWidgetAction.InputPrompt(it, o.text("placeholder", MAX_LABEL) ?: "Type a message…", o.text("confirm", MAX_CONFIRM))
        }
        "refresh" -> AgentWidgetAction.Refresh
        "open" -> o.webUrl("url")?.let(AgentWidgetAction::Open)
        "event", "script" -> {
            val ev = o.text("event", MAX_ID)?.takeIf(::isSafeId)
            val ops = AgentWidgetScriptCodec.parseOps(o["ops"] as? JsonArray)
            if (ev == null && ops.isEmpty()) null else AgentWidgetAction.Event(ev, ops)
        }
        "set" -> o.text("var", MAX_ID)?.takeIf(::isSafeId)?.let { v ->
            val expr = o.string("expr")?.trim()?.takeIf { it.isNotEmpty() && it.length <= 240 }
                ?: (o["value"] as? JsonPrimitive)?.let { p ->
                    if (p.isString) {
                        val escaped = p.content
                            .replace("\\", "\\\\")
                            .replace("'", "\\'")
                            .replace("\n", "\\n")
                            .replace("\t", "\\t")
                        "'$escaped'"
                    } else p.content
                }?.takeIf { it.isNotEmpty() && it.length <= 240 }
                ?: return null
            AgentWidgetAction.Event(ops = listOf(AgentWidgetOp.Set(v, expr)))
        }
        "html", "game", "webapp" -> o.string("html")?.trim()?.takeIf { it.isNotEmpty() && it.length <= AgentWidgetScriptCodec.MAX_HTML }
            ?.let { AgentWidgetAction.Html(it, o.text("title", MAX_TITLE)) }
        else -> null
    }

    fun toJson(spec: AgentWidgetSpec): JsonObject = buildJsonObject {
        putOpt("id", spec.id)
        put("title", spec.title)
        put("refresh_minutes", spec.refreshMinutes)
        spec.style?.let { put("style", styleJson(it)) }
        spec.refresh?.let { r ->
            put("refresh", buildJsonObject {
                when (r) {
                    is AgentWidgetRefreshSource.Prompt -> { put("kind", "prompt"); put("prompt", r.prompt) }
                    is AgentWidgetRefreshSource.Url -> { put("kind", "url"); put("url", r.url) }
                }
            })
        }
        if (spec.vars.isNotEmpty()) put("vars", AgentWidgetScriptCodec.encodeVars(spec.vars))
        spec.tickMs?.let { put("tick_ms", it) }
        if (spec.onTick.isNotEmpty()) put("on_tick", AgentWidgetScriptCodec.encodeOps(spec.onTick))
        if (spec.events.isNotEmpty()) put("events", AgentWidgetScriptCodec.encodeEvents(spec.events))
        put("blocks", buildJsonArray { spec.blocks.forEach { add(blockJson(it)) } })
    }

    private fun styleJson(s: AgentWidgetStyle): JsonObject = buildJsonObject {
        putOpt("theme", s.theme); putOpt("background", s.background)
        s.backgroundOpacity?.let { put("background_opacity", it) }
        s.gradient?.let { g -> put("gradient", buildJsonArray { g.forEach { add(JsonPrimitive(it)) } }) }
        s.gradientAngle?.let { put("gradient_angle", it) }
        putOpt("text_color", s.textColor); putOpt("muted_color", s.mutedColor)
        putOpt("accent_color", s.accentColor); putOpt("surface_color", s.surfaceColor)
        putOpt("border_color", s.borderColor); s.borderWidth?.let { put("border_width", it) }
        s.cornerRadius?.let { put("corner_radius", it) }; s.padding?.let { put("padding", it) }
        putOpt("font", s.font); s.textShadow?.let { put("text_shadow", it) }
        s.showHeader?.let { put("show_header", it) }; s.showFooter?.let { put("show_footer", it) }
    }

    private fun blockJson(b: AgentWidgetBlock): JsonObject = buildJsonObject {
        put("id", b.id); putOpt("visible_if", b.visibleIf)
        when (b) {
            is AgentWidgetBlock.Text -> {
                put("type", "text"); putOpt("label", b.label); put("value", b.value)
                b.binding?.let { put("binding", bindingJson(it)) }
                putOpt("size", b.size); putOpt("weight", b.weight); putOpt("align", b.align)
                putOpt("font", b.font); putOpt("color", b.color); b.maxLines?.let { put("max_lines", it) }
            }
            is AgentWidgetBlock.Metric -> {
                put("type", "metric"); putOpt("label", b.label); put("value", b.value); putOpt("subvalue", b.subvalue)
                putOpt("size", b.size); putOpt("align", b.align); putOpt("color", b.color)
                b.binding?.let { put("binding", bindingJson(it)) }
            }
            is AgentWidgetBlock.Clock -> {
                put("type", "clock"); put("format", b.format); putOpt("timezone", b.timezone)
                putOpt("size", b.size); putOpt("weight", b.weight); putOpt("align", b.align)
                putOpt("font", b.font); putOpt("color", b.color)
            }
            is AgentWidgetBlock.ListBlock -> {
                put("type", "list"); putOpt("label", b.label); b.binding?.let { put("binding", bindingJson(it)) }
                if (b.items.isNotEmpty()) put("items", buildJsonArray { b.items.forEach { add(JsonPrimitive(it)) } })
                if (!b.bullet) put("bullet", false)
            }
            is AgentWidgetBlock.Checklist -> {
                put("type", "checklist"); putOpt("label", b.label); put("editable", b.editable)
                if (b.items.isNotEmpty()) put("items", encodeChecklist(b.items))
                b.binding?.let { put("binding", bindingJson(it)) }; putOpt("sync_prompt", b.syncPrompt)
            }
            is AgentWidgetBlock.Progress -> {
                put("type", "progress"); putOpt("label", b.label); put("value", b.value); put("max", b.max)
                putOpt("display_value", b.displayValue); putOpt("color", b.color); b.binding?.let { put("binding", bindingJson(it)) }
            }
            is AgentWidgetBlock.Status -> {
                put("type", "status"); put("label", b.label); putOpt("detail", b.detail); put("level", b.level)
                b.binding?.let { put("binding", bindingJson(it)) }
            }
            is AgentWidgetBlock.Sparkline -> {
                put("type", "sparkline"); putOpt("label", b.label)
                if (b.values.isNotEmpty()) put("values", buildJsonArray { b.values.forEach { add(JsonPrimitive(it)) } })
                putOpt("color", b.color); b.binding?.let { put("binding", bindingJson(it)) }
            }
            is AgentWidgetBlock.CanvasBlock -> {
                put("type", "canvas"); put("width", b.width); put("height", b.height)
                putOpt("background", b.background); put("corner_radius", b.cornerRadius); putOpt("on_tap", b.onTap)
                b.tapGrid?.let { g -> put("tap_grid", buildJsonObject { put("cols", g.cols); put("rows", g.rows); put("event", g.event) }) }
                put("shapes", AgentWidgetScriptCodec.encodeShapes(b.shapes))
            }
            is AgentWidgetBlock.Toggle -> {
                put("type", "toggle"); put("label", b.label); put("checked", b.checked)
                putOpt("on_prompt", b.onPrompt); putOpt("off_prompt", b.offPrompt); putOpt("confirm", b.confirm)
            }
            is AgentWidgetBlock.Counter -> {
                put("type", "counter"); put("label", b.label); putOpt("unit", b.unit)
                put("step", b.step); put("value", b.value); putOpt("on_change_prompt", b.onChangePrompt)
            }
            is AgentWidgetBlock.Button -> {
                put("type", "button"); put("label", b.label); put("action", actionJson(b.action))
                putOpt("style", b.style); putOpt("color", b.color)
            }
            is AgentWidgetBlock.Input -> {
                put("type", "input"); put("placeholder", b.placeholder); putOpt("prompt", b.prompt); putOpt("target_block", b.targetBlock)
            }
            is AgentWidgetBlock.Divider -> put("type", "divider")
            is AgentWidgetBlock.Spacer -> { put("type", "spacer"); put("height", b.heightDp) }
            is AgentWidgetBlock.Row -> { put("type", "row"); put("blocks", buildJsonArray { b.children.forEach { add(blockJson(it)) } }) }
        }
    }

    internal fun encodeChecklist(items: List<AgentWidgetChecklistItem>): JsonArray = buildJsonArray {
        items.forEach { add(buildJsonObject { put("id", it.id); put("text", it.text); put("done", it.done) }) }
    }

    private fun bindingJson(b: AgentWidgetBinding): JsonObject = buildJsonObject {
        when (b) {
            is AgentWidgetBinding.Prompt -> { put("kind", "prompt"); put("prompt", b.prompt) }
            is AgentWidgetBinding.Cron -> { put("kind", "cron"); put("job", b.job) }
            AgentWidgetBinding.Pulse -> put("kind", "pulse")
            is AgentWidgetBinding.Url -> { put("kind", "url"); put("url", b.url); putOpt("json_path", b.jsonPath); putOpt("format", b.format) }
            is AgentWidgetBinding.JsonPath -> { put("kind", "json"); put("path", b.path); putOpt("format", b.format) }
            AgentWidgetBinding.Local -> put("kind", "local")
        }
    }

    private fun actionJson(a: AgentWidgetAction): JsonObject = buildJsonObject {
        when (a) {
            is AgentWidgetAction.Prompt -> { put("kind", "prompt"); put("prompt", a.prompt); putOpt("confirm", a.confirm) }
            is AgentWidgetAction.InputPrompt -> { put("kind", "input_prompt"); put("prompt", a.prompt); put("placeholder", a.placeholder); putOpt("confirm", a.confirm) }
            AgentWidgetAction.Refresh -> put("kind", "refresh")
            is AgentWidgetAction.Open -> { put("kind", "open"); put("url", a.url) }
            is AgentWidgetAction.Event -> { put("kind", "event"); putOpt("event", a.event); if (a.ops.isNotEmpty()) put("ops", AgentWidgetScriptCodec.encodeOps(a.ops)) }
            is AgentWidgetAction.Html -> { put("kind", "html"); put("html", a.html); putOpt("title", a.title) }
        }
    }

    fun isSafeId(id: String): Boolean = id.length in 1..MAX_ID && id.all { it.isLetterOrDigit() || it == '-' || it == '_' }
    private fun cut(text: String, max: Int): String = if (text.length <= max) text else text.substring(0, max).trimEnd()
    private fun JsonObjectBuilder.putOpt(key: String, v: String?) { v?.let { put(key, it) } }
    private fun JsonObject.string(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.text(key: String, max: Int) = string(key)?.trim()?.takeIf { it.isNotEmpty() }?.let { cut(it, max) }
    private fun JsonObject.colorText(key: String) = text(key, 24)?.takeIf { AgentWidgetTheme.parseColor(it) != null }
    private fun JsonObject.bool(key: String) = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
    private fun JsonObject.number(key: String) = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull?.takeIf { it.isFinite() }
    private fun JsonObject.integer(key: String) = number(key)?.takeIf { it == it.toInt().toDouble() }?.toInt()
    private fun JsonObject.obj(key: String) = this[key] as? JsonObject
    private fun JsonObject.webUrl(key: String) = string(key)?.trim()?.takeIf { it.length <= MAX_URL && (it.startsWith("https://") || it.startsWith("http://")) }
}

/** Pure widget state rules: counters, checklists, toggles, local scripts, JSON paths, call budget. */
object AgentWidgetLogic {
    const val DAILY_CALL_CAP = 30
    const val CONFIRM_WINDOW_MS = 15_000L
    const val MAX_SESSION_TURNS = 12
    const val ACTION_STALE_MS = 3 * 60_000L
    const val REFRESH_SLACK_MS = 2 * 60_000L

    private val BULLET = Regex("""^(•\s*|[-*]\s+)""")
    private val PATH_TOKEN = Regex("""([^.\[\]]+)|\[(\d+)\]""")
    private val NUM_RE = Regex("""-?\d+(?:\.\d+)?""")
    private val FENCED_JSON = Regex("""```(?:json)?\s*\n([\s\S]*?)\n```""")
    private val STATUS_PREFIX = Regex("""^(?:ok|up|warn|warning|error|down|info)\s*:\s*""", RegexOption.IGNORE_CASE)
    private val ERROR_WORD = Regex("""\b(unhealthy|offline|failed|critical|down)\b""")
    private val WARN_WORD = Regex("""\b(degraded|warning)\b""")
    private val OK_WORD = Regex("""\b(online|healthy)\b""")

    private fun bumpRev(state: AgentWidgetState, blockId: String): Map<String, Long> =
        state.localRevs + (blockId to ((state.localRevs[blockId] ?: 0L) + 1L))

    fun today(now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): String =
        Instant.ofEpochMilli(now).atZone(zone).toLocalDate().toString()

    fun callsToday(state: AgentWidgetState, today: String): Int = if (state.callsDate == today) state.callsToday else 0
    fun canCall(state: AgentWidgetState, today: String): Boolean = callsToday(state, today) < DAILY_CALL_CAP
    fun recordCall(state: AgentWidgetState, today: String): AgentWidgetState = state.copy(callsDate = today, callsToday = callsToday(state, today) + 1)

    fun counterValue(block: AgentWidgetBlock.Counter, state: AgentWidgetState): Int = state.counters[block.id] ?: block.value
    fun applyCounter(block: AgentWidgetBlock.Counter, state: AgentWidgetState, delta: Int): AgentWidgetState =
        state.copy(
            counters = state.counters + (block.id to (counterValue(block, state) + delta * block.step).coerceIn(0, 9999)),
            localRevs = bumpRev(state, block.id),
        )

    fun toggleValue(block: AgentWidgetBlock.Toggle, state: AgentWidgetState): Boolean = state.toggles[block.id] ?: block.checked
    fun applyToggle(block: AgentWidgetBlock.Toggle, state: AgentWidgetState): AgentWidgetState =
        state.copy(
            toggles = state.toggles + (block.id to !toggleValue(block, state)),
            localRevs = bumpRev(state, block.id),
        )

    fun checklistItems(block: AgentWidgetBlock.Checklist, state: AgentWidgetState): List<AgentWidgetChecklistItem> =
        state.checklists[block.id] ?: block.items

    fun canAddChecklistItem(block: AgentWidgetBlock.Checklist, state: AgentWidgetState): Boolean =
        checklistItems(block, state).size < AgentWidgetParse.MAX_CHECKLIST_ITEMS

    fun toggleChecklistItem(block: AgentWidgetBlock.Checklist, state: AgentWidgetState, itemId: String): AgentWidgetState =
        state.copy(
            checklists = state.checklists + (block.id to checklistItems(block, state).map { if (it.id == itemId) it.copy(done = !it.done) else it }),
            localRevs = bumpRev(state, block.id),
        )

    fun addChecklistItem(block: AgentWidgetBlock.Checklist, state: AgentWidgetState, text: String): AgentWidgetState {
        val clean = text.trim().take(120).ifEmpty { return state }
        val cur = checklistItems(block, state)
        if (cur.size >= AgentWidgetParse.MAX_CHECKLIST_ITEMS) return state
        val used = cur.mapTo(HashSet()) { it.id }
        val base = "u${System.currentTimeMillis()}"
        var id = "${base}_${cur.size}"
        var n = cur.size + 1
        while (id in used) { id = "${base}_${n++}" }
        return state.copy(
            checklists = state.checklists + (block.id to (cur + AgentWidgetChecklistItem(id, clean, false))),
            localRevs = bumpRev(state, block.id),
        )
    }

    fun clearCompletedChecklist(block: AgentWidgetBlock.Checklist, state: AgentWidgetState): AgentWidgetState =
        state.copy(
            checklists = state.checklists + (block.id to checklistItems(block, state).filterNot { it.done }),
            localRevs = bumpRev(state, block.id),
        )

    fun resolvedVars(spec: AgentWidgetSpec, state: AgentWidgetState): Map<String, JsonElement> =
        if (spec.vars.isEmpty() && state.vars.isEmpty()) emptyMap() else spec.vars + state.vars

    fun isVisible(block: AgentWidgetBlock, spec: AgentWidgetSpec, state: AgentWidgetState): Boolean =
        block.visibleIf?.let { AgentWidgetEngine.evalBool(it, resolvedVars(spec, state)) } ?: true

    fun interpolate(text: String, spec: AgentWidgetSpec, state: AgentWidgetState): String {
        val vars = resolvedVars(spec, state)
        return if (vars.isEmpty() || "{{" !in text) text else AgentWidgetEngine.interpolate(text, vars)
    }

    fun runEvent(
        spec: AgentWidgetSpec, state: AgentWidgetState, event: String? = null,
        inlineOps: List<AgentWidgetOp> = emptyList(), locals: Map<String, JsonElement> = emptyMap(),
    ): Pair<AgentWidgetState, ScriptRunResult> {
        val ops = buildList { event?.let { spec.events[it]?.let(::addAll) }; addAll(inlineOps) }
        val res = AgentWidgetEngine.runOps(ops, resolvedVars(spec, state), spec.events, locals)
        return state.copy(vars = res.vars) to res
    }

    fun runTick(spec: AgentWidgetSpec, state: AgentWidgetState): Pair<AgentWidgetState, ScriptRunResult> {
        val res = AgentWidgetEngine.runOps(spec.onTick, resolvedVars(spec, state), spec.events)
        return state.copy(vars = res.vars) to res
    }

    fun textValue(block: AgentWidgetBlock.Text, state: AgentWidgetState): String = state.values[block.id]?.takeIf { it.isNotBlank() } ?: block.value
    fun textValue(block: AgentWidgetBlock.Text, spec: AgentWidgetSpec, state: AgentWidgetState): String = interpolate(textValue(block, state), spec, state)
    fun metricValue(block: AgentWidgetBlock.Metric, state: AgentWidgetState): String = state.values[block.id]?.takeIf { it.isNotBlank() } ?: block.value
    fun metricValue(block: AgentWidgetBlock.Metric, spec: AgentWidgetSpec, state: AgentWidgetState): String = interpolate(metricValue(block, state), spec, state)
    fun metricSubvalue(block: AgentWidgetBlock.Metric, state: AgentWidgetState): String? = state.subvalues[block.id]?.takeIf { it.isNotBlank() } ?: block.subvalue
    fun metricSubvalue(block: AgentWidgetBlock.Metric, spec: AgentWidgetSpec, state: AgentWidgetState): String? = metricSubvalue(block, state)?.let { interpolate(it, spec, state) }
    fun listItems(block: AgentWidgetBlock.ListBlock, state: AgentWidgetState): List<String> = state.items[block.id] ?: block.items
    fun progressValue(block: AgentWidgetBlock.Progress, state: AgentWidgetState): Float = (state.progress[block.id] ?: block.value).coerceIn(0f, block.max)
    fun statusValue(block: AgentWidgetBlock.Status, state: AgentWidgetState): AgentWidgetStatusValue = state.statuses[block.id] ?: AgentWidgetStatusValue(block.level, block.detail.orEmpty())
    fun sparklineValues(block: AgentWidgetBlock.Sparkline, state: AgentWidgetState): List<Float> = state.sparklines[block.id] ?: block.values

    fun sparklineDescription(label: String?, values: List<Float>): String {
        if (values.isEmpty()) return label?.takeIf { it.isNotBlank() }?.let { trf("%s: no data", it) } ?: tr("No data")
        fun fmt(v: Float) = if (v == v.toInt().toFloat()) v.toInt().toString() else String.format(Locale.US, "%.1f", v)
        val summary = trf("%s points, min %s, max %s, latest %s", values.size, fmt(values.min()), fmt(values.max()), fmt(values.last()))
        return label?.takeIf { it.isNotBlank() }?.let { "$it: $summary" } ?: summary
    }

    fun progressDisplay(block: AgentWidgetBlock.Progress, state: AgentWidgetState): String {
        state.values[block.id]?.takeIf { it.isNotBlank() }?.let { return it }
        val v = progressValue(block, state)
        val num = if (v == v.toInt().toFloat()) v.toInt().toString() else String.format(Locale.US, "%.1f", v)
        val unit = block.displayValue ?: return "${if (block.max > 0f) ((v / block.max) * 100f).toInt() else 0}%"
        return when {
            "{value}" in unit -> unit.replace("{value}", num)
            unit.length <= 4 && unit.none(Char::isDigit) -> "$num$unit"
            else -> unit
        }
    }

    fun updatedLabel(updatedAt: Long, now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): String {
        if (updatedAt <= 0L) return ""
        val at = Instant.ofEpochMilli(updatedAt).atZone(zone)
        val fmt = if (at.toLocalDate() == Instant.ofEpochMilli(now).atZone(zone).toLocalDate()) {
            DateTimeFormatter.ofPattern("HH:mm", Locale.getDefault())
        } else DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT, FormatStyle.SHORT).withLocale(Locale.getDefault())
        return fmt.format(at)
    }

    fun newId(): String = UUID.randomUUID().toString()

    fun buttonResult(blockId: String, state: AgentWidgetState, now: Long = System.currentTimeMillis()): String? {
        val started = state.running[blockId]
        return if (started != null && now - started > ACTION_STALE_MS) null else state.values[blockId].orEmpty()
    }

    fun ownsDashboard(recordDashboardId: String, activeDashboardId: String?): Boolean =
        recordDashboardId.isNotBlank() && recordDashboardId.equals(activeDashboardId?.trim(), ignoreCase = true)

    fun isDue(spec: AgentWidgetSpec, state: AgentWidgetState, now: Long = System.currentTimeMillis()): Boolean =
        state.updatedAt <= 0L || now - state.updatedAt >= spec.refreshMinutes * 60_000L - REFRESH_SLACK_MS

    fun stateSummaryJson(spec: AgentWidgetSpec, state: AgentWidgetState): String {
        val obj = buildJsonObject {
            for (b in spec.leafBlocks()) when (b) {
                is AgentWidgetBlock.Counter -> put(b.id, counterValue(b, state))
                is AgentWidgetBlock.Toggle -> put(b.id, toggleValue(b, state))
                is AgentWidgetBlock.Checklist -> put(b.id, AgentWidgetParse.encodeChecklist(checklistItems(b, state)))
                else -> Unit
            }
            resolvedVars(spec, state).takeIf { it.isNotEmpty() }?.let { put("vars", AgentWidgetScriptCodec.encodeVars(it)) }
        }
        return if (obj.isEmpty()) "{}" else obj.toString()
    }

    fun renderPrompt(
        template: String, spec: AgentWidgetSpec, state: AgentWidgetState,
        input: String? = null, change: String? = null, stateOverride: String? = null,
        now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault(),
    ): String {
        val dt = Instant.ofEpochMilli(now).atZone(zone)
        var out = template
            .replace("{{date}}", dt.toLocalDate().toString())
            .replace("{{time}}", DateTimeFormatter.ofPattern("HH:mm", Locale.US).format(dt))
        if ("{{state}}" in template) {
            out = out.replace("{{state}}", stateOverride ?: stateSummaryJson(spec, state))
        }
        if (input != null) out = out.replace("{{input}}", input)
        if (change != null) out = out.replace("{{change}}", change)
        if (input != null && "{{input}}" !in template) out += "\nUser input: $input"
        if (change != null && "{{change}}" !in template) out += "\nUser change: $change"
        return out
    }

    fun extractJsonPath(root: JsonElement, path: String): JsonElement? {
        val tokens = PATH_TOKEN.findAll(path.trim()).toList().ifEmpty { return null }
        var cur = root
        for (m in tokens) {
            val idx = m.groupValues[2].toIntOrNull()
            cur = when {
                idx != null -> (cur as? JsonArray)?.getOrNull(idx) ?: return null
                cur is JsonObject -> cur[m.groupValues[1]] ?: return null
                cur is JsonArray -> m.groupValues[1].toIntOrNull()?.let { cur.getOrNull(it) } ?: return null
                else -> return null
            }
        }
        return cur
    }

    fun formatExtracted(el: JsonElement, format: String? = null): String? {
        val raw = when (el) {
            is JsonPrimitive -> el.contentOrNull?.trim()
            is JsonArray -> el.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }.joinToString("\n")
            is JsonObject -> (el["text"] as? JsonPrimitive)?.contentOrNull ?: (el["value"] as? JsonPrimitive)?.contentOrNull ?: el.toString()
        }?.takeIf { it.isNotEmpty() } ?: return null
        return when {
            format.isNullOrBlank() -> raw
            "{value}" in format -> format.replace("{value}", raw)
            else -> "$raw$format"
        }
    }

    fun applyBlockValue(block: AgentWidgetBlock, state: AgentWidgetState, el: JsonElement): AgentWidgetState = when (block) {
        is AgentWidgetBlock.Text -> formatExtracted(el)?.take(AgentWidgetParse.MAX_VALUE)?.let { state.copy(values = state.values + (block.id to it)) } ?: state
        is AgentWidgetBlock.Metric -> if (el is JsonObject) {
            val v = (el["value"] as? JsonPrimitive)?.contentOrNull?.trim()?.take(80)
            val sub = ((el["subvalue"] ?: el["delta"]) as? JsonPrimitive)?.contentOrNull?.trim()?.take(120)
            state.copy(
                values = if (v != null) state.values + (block.id to v) else state.values,
                subvalues = if (sub != null) state.subvalues + (block.id to sub) else state.subvalues,
            )
        } else {
            val parts = formatExtracted(el)?.take(160)?.split("\n", limit = 2) ?: return state
            state.copy(
                values = state.values + (block.id to parts[0].trim().take(80)),
                subvalues = parts.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }?.let { state.subvalues + (block.id to it.take(120)) } ?: state.subvalues,
            )
        }
        is AgentWidgetBlock.ListBlock -> when (el) {
            is JsonArray -> {
                val list = el.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty)?.take(120) }.take(AgentWidgetParse.MAX_ITEMS)
                if (el.isEmpty() || list.isNotEmpty()) state.copy(items = state.items + (block.id to list)) else state
            }
            else -> {
                val list = formatExtracted(el)?.let(::asItems).orEmpty()
                if (list.isEmpty()) state else state.copy(items = state.items + (block.id to list))
            }
        }
        is AgentWidgetBlock.Checklist -> when (el) {
            is JsonArray -> {
                val items = AgentWidgetParse.uniqueChecklistIds(
                    el.take(AgentWidgetParse.MAX_CHECKLIST_ITEMS).mapIndexedNotNull { i, itemEl ->
                        when (itemEl) {
                            is JsonPrimitive -> itemEl.contentOrNull?.let { AgentWidgetParse.parseChecklistLine(it, "a$i") }
                            is JsonObject -> ((itemEl["text"] ?: itemEl["label"]) as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let { txt ->
                                val id = (itemEl["id"] as? JsonPrimitive)?.contentOrNull?.takeIf(AgentWidgetParse::isSafeId) ?: "a$i"
                                val done = ((itemEl["done"] ?: itemEl["checked"]) as? JsonPrimitive)?.booleanOrNull ?: false
                                AgentWidgetChecklistItem(id, txt.take(120), done)
                            }
                            else -> null
                        }
                    },
                )
                if (el.isEmpty() || items.isNotEmpty()) state.copy(checklists = state.checklists + (block.id to items)) else state
            }
            else -> {
                val items = AgentWidgetParse.uniqueChecklistIds(
                    formatExtracted(el)?.lines()?.mapIndexedNotNull { i, l -> AgentWidgetParse.parseChecklistLine(l, "a$i") }?.take(AgentWidgetParse.MAX_CHECKLIST_ITEMS).orEmpty(),
                )
                if (items.isEmpty()) state else state.copy(checklists = state.checklists + (block.id to items))
            }
        }
        is AgentWidgetBlock.Progress -> {
            val num = when (el) {
                is JsonObject -> (el["value"] as? JsonPrimitive)?.doubleOrNull?.toFloat()
                is JsonPrimitive -> el.doubleOrNull?.toFloat() ?: NUM_RE.find(el.content)?.value?.toFloatOrNull()
                else -> null
            } ?: return state
            val label = ((el as? JsonObject)?.get("display_value") as? JsonPrimitive)?.contentOrNull?.trim()?.take(40)
            state.copy(
                progress = state.progress + (block.id to num.coerceIn(0f, block.max)),
                values = if (label != null) state.values + (block.id to label) else state.values,
            )
        }
        is AgentWidgetBlock.Status -> if (el is JsonObject) {
            val level = ((el["level"] ?: el["state"]) as? JsonPrimitive)?.contentOrNull?.trim() ?: block.level
            val detail = ((el["detail"] ?: el["value"] ?: el["text"]) as? JsonPrimitive)?.contentOrNull?.trim()?.take(120).orEmpty()
            state.copy(statuses = state.statuses + (block.id to AgentWidgetStatusValue(level, detail)))
        } else {
            val txt = formatExtracted(el)?.take(120) ?: return state
            state.copy(statuses = state.statuses + (block.id to parseStatusText(txt, block.level)))
        }
        is AgentWidgetBlock.Sparkline -> when (el) {
            is JsonArray -> {
                val nums = el.mapNotNull { (it as? JsonPrimitive)?.doubleOrNull?.takeIf { d -> d.isFinite() }?.toFloat() }
                if (el.isEmpty() || nums.isNotEmpty()) state.copy(sparklines = state.sparklines + (block.id to nums.takeLast(AgentWidgetParse.MAX_SPARKLINE_POINTS))) else state
            }
            else -> {
                val nums = NUM_RE.findAll(formatExtracted(el).orEmpty()).mapNotNull { it.value.toFloatOrNull() }.toList()
                if (nums.isEmpty()) state else state.copy(sparklines = state.sparklines + (block.id to nums.takeLast(AgentWidgetParse.MAX_SPARKLINE_POINTS)))
            }
        }
        is AgentWidgetBlock.Counter -> (el as? JsonPrimitive)?.doubleOrNull?.toInt()?.coerceIn(0, 9999)?.let { state.copy(counters = state.counters + (block.id to it)) } ?: state
        is AgentWidgetBlock.Toggle -> (el as? JsonPrimitive)?.booleanOrNull?.let { state.copy(toggles = state.toggles + (block.id to it)) } ?: state
        else -> state
    }

    fun isLocallyEditable(block: AgentWidgetBlock): Boolean =
        block is AgentWidgetBlock.Checklist || block is AgentWidgetBlock.Counter || block is AgentWidgetBlock.Toggle

    fun applyStructuredReply(
        spec: AgentWidgetSpec,
        state: AgentWidgetState,
        reply: String,
        expectedLocalRevs: Map<String, Long>? = null,
    ): AgentWidgetState? {
        val obj = extractJsonObject(reply) ?: return null
        val map = (obj["blocks"] as? JsonObject) ?: obj
        var next = state
        var applied = 0
        for (b in spec.leafBlocks()) {
            val el = map[b.id] ?: continue
            if (expectedLocalRevs != null && isLocallyEditable(b) && (next.localRevs[b.id] ?: 0L) != (expectedLocalRevs[b.id] ?: 0L)) {
                applied++
                continue
            }
            next = applyBlockValue(b, next, el)
            applied++
        }
        return if (applied > 0) next else null
    }

    internal fun extractJsonObject(raw: String): JsonObject? {
        val t = raw.trim()
        (runCatching { Json.parseToJsonElement(t) }.getOrNull() as? JsonObject)?.let { return it }
        FENCED_JSON.find(t)?.groupValues?.get(1)?.let { f ->
            (runCatching { Json.parseToJsonElement(f.trim()) }.getOrNull() as? JsonObject)?.let { return it }
        }
        val first = t.indexOf('{'); val last = t.lastIndexOf('}')
        return if (first in 0 until last) runCatching { Json.parseToJsonElement(t.substring(first, last + 1)) }.getOrNull() as? JsonObject else null
    }

    private fun parseStatusText(text: String, fallback: String): AgentWidgetStatusValue {
        val l = text.lowercase(Locale.US)
        val level = when {
            l.startsWith("error:") || l.startsWith("down:") -> "error"
            l.startsWith("warn:") || l.startsWith("warning:") -> "warn"
            l.startsWith("ok:") || l.startsWith("up:") -> "ok"
            l.startsWith("info:") -> "info"
            ERROR_WORD.containsMatchIn(l) -> "error"
            WARN_WORD.containsMatchIn(l) -> "warn"
            OK_WORD.containsMatchIn(l) -> "ok"
            else -> fallback
        }
        return AgentWidgetStatusValue(level, text.replace(STATUS_PREFIX, "").trim())
    }

    fun carryState(old: AgentWidgetSpec, new: AgentWidgetSpec, state: AgentWidgetState): AgentWidgetState {
        val before = old.leafBlocks().associateBy { it.id }
        val same = new.leafBlocks().filter { b -> before[b.id]?.let(::source) == source(b) }.map { it.id }.toSet()
        val keepVars = new.vars.isNotEmpty() || new.events.isNotEmpty() || new.onTick.isNotEmpty()
        return state.copy(
            values = state.values.filterKeys { it in same }, items = state.items.filterKeys { it in same },
            counters = state.counters.filterKeys { it in same }, checklists = state.checklists.filterKeys { it in same },
            toggles = state.toggles.filterKeys { it in same }, progress = state.progress.filterKeys { it in same },
            statuses = state.statuses.filterKeys { it in same }, sparklines = state.sparklines.filterKeys { it in same },
            subvalues = state.subvalues.filterKeys { it in same }, running = state.running.filterKeys { it in same },
            localRevs = state.localRevs.filterKeys { it in same },
            vars = if (keepVars) state.vars else emptyMap(),
            error = null,
        )
    }

    private fun source(b: AgentWidgetBlock): Any = when (b) {
        is AgentWidgetBlock.Text -> "text" to b.binding
        is AgentWidgetBlock.Metric -> "metric" to b.binding
        is AgentWidgetBlock.Clock -> "clock" to b.format
        is AgentWidgetBlock.ListBlock -> "list" to b.binding
        is AgentWidgetBlock.Checklist -> "checklist" to b.binding
        is AgentWidgetBlock.Progress -> "progress" to b.binding
        is AgentWidgetBlock.Status -> "status" to b.binding
        is AgentWidgetBlock.Sparkline -> "sparkline" to b.binding
        is AgentWidgetBlock.Toggle -> "toggle" to (b.onPrompt to b.offPrompt)
        is AgentWidgetBlock.Button -> "button" to b.action
        is AgentWidgetBlock.Input -> "input" to (b.prompt to b.targetBlock)
        else -> b.javaClass.simpleName
    }

    fun actionKey(action: AgentWidgetAction.Prompt): String = actionKey(action.prompt, action.confirm)
    fun actionKey(prompt: String, confirm: String?): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest((prompt + "\u0000" + confirm.orEmpty()).toByteArray(Charsets.UTF_8))
            .take(8).joinToString("") { "%02x".format(it) }

    fun checklistTargetKey(block: AgentWidgetBlock.Checklist): String =
        actionKey("${block.id}\u0000${block.label.orEmpty()}", block.syncPrompt)

    fun asItems(text: String): List<String> = text.lines()
        .map { it.trim().replace(BULLET, "").trim() }
        .filter { it.isNotEmpty() }
        .take(AgentWidgetParse.MAX_ITEMS)
        .map { if (it.length <= 120) it else it.substring(0, 120).trimEnd() }
}

/** JSON codec for persisted [AgentWidgetRecord] lists. */
object AgentWidgetCodec {
    fun encodeRecord(r: AgentWidgetRecord): JsonObject = buildJsonObject {
        put("id", r.id); put("spec", AgentWidgetParse.toJson(r.spec))
        put("dashboardId", r.dashboardId); put("profile", r.profile)
        r.appWidgetId?.let { put("appWidgetId", it) }
        put("createdAt", r.createdAt); put("nonce", r.nonce); put("state", encodeState(r.state))
    }

    fun decodeRecord(el: JsonElement?): AgentWidgetRecord? {
        val o = el as? JsonObject ?: return null
        val id = (o["id"] as? JsonPrimitive)?.contentOrNull?.takeIf(AgentWidgetParse::isSafeId) ?: return null
        val spec = (o["spec"] as? JsonObject)?.let(AgentWidgetParse::fromJson) ?: return null
        return AgentWidgetRecord(
            id = id, spec = spec,
            dashboardId = (o["dashboardId"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
            profile = (o["profile"] as? JsonPrimitive)?.contentOrNull?.ifEmpty { "default" } ?: "default",
            appWidgetId = (o["appWidgetId"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull(),
            state = decodeState(o["state"]),
            createdAt = (o["createdAt"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0L,
            nonce = (o["nonce"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
        )
    }

    fun encodeState(s: AgentWidgetState): JsonObject = buildJsonObject {
        putMap("values", s.values) { JsonPrimitive(it) }
        putMap("items", s.items) { l -> buildJsonArray { l.forEach { add(JsonPrimitive(it)) } } }
        putMap("counters", s.counters) { JsonPrimitive(it) }
        putMap("checklists", s.checklists, omitEmpty = true) { AgentWidgetParse.encodeChecklist(it) }
        putMap("toggles", s.toggles, omitEmpty = true) { JsonPrimitive(it) }
        putMap("progress", s.progress, omitEmpty = true) { JsonPrimitive(it) }
        putMap("statuses", s.statuses, omitEmpty = true) { buildJsonObject { put("level", it.level); put("detail", it.detail) } }
        putMap("sparklines", s.sparklines, omitEmpty = true) { l -> buildJsonArray { l.forEach { add(JsonPrimitive(it)) } } }
        putMap("subvalues", s.subvalues, omitEmpty = true) { JsonPrimitive(it) }
        put("updatedAt", s.updatedAt); put("callsDate", s.callsDate); put("callsToday", s.callsToday)
        s.error?.let { put("error", it) }
        putMap("running", s.running) { JsonPrimitive(it) }
        s.sessionId?.let { put("sessionId", it) }
        if (s.sessionTurns > 0) put("sessionTurns", s.sessionTurns)
        if (s.vars.isNotEmpty()) put("vars", AgentWidgetScriptCodec.encodeVars(s.vars))
        putMap("localRevs", s.localRevs, omitEmpty = true) { JsonPrimitive(it) }
    }

    fun decodeState(el: JsonElement?): AgentWidgetState {
        val o = el as? JsonObject ?: return AgentWidgetState()
        return AgentWidgetState(
            values = o.readMap("values") { (it as? JsonPrimitive)?.contentOrNull },
            items = o.readMap("items") { (it as? JsonArray)?.mapNotNull { x -> (x as? JsonPrimitive)?.contentOrNull } },
            counters = o.readMap("counters") { (it as? JsonPrimitive)?.contentOrNull?.toIntOrNull() },
            checklists = o.readMap("checklists") { arr ->
                (arr as? JsonArray)?.mapNotNull { itemEl ->
                    val x = itemEl as? JsonObject ?: return@mapNotNull null
                    val id = (x["id"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                    val txt = (x["text"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                    AgentWidgetChecklistItem(id, txt, (x["done"] as? JsonPrimitive)?.booleanOrNull ?: false)
                }
            },
            toggles = o.readMap("toggles") { (it as? JsonPrimitive)?.booleanOrNull },
            progress = o.readMap("progress") { (it as? JsonPrimitive)?.doubleOrNull?.toFloat() },
            statuses = o.readMap("statuses") { v ->
                (v as? JsonObject)?.let { AgentWidgetStatusValue((it["level"] as? JsonPrimitive)?.contentOrNull ?: "neutral", (it["detail"] as? JsonPrimitive)?.contentOrNull.orEmpty()) }
            },
            sparklines = o.readMap("sparklines") { (it as? JsonArray)?.mapNotNull { x -> (x as? JsonPrimitive)?.doubleOrNull?.toFloat() } },
            subvalues = o.readMap("subvalues") { (it as? JsonPrimitive)?.contentOrNull },
            updatedAt = (o["updatedAt"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0L,
            callsDate = (o["callsDate"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
            callsToday = (o["callsToday"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0,
            error = (o["error"] as? JsonPrimitive)?.contentOrNull,
            running = o.readMap("running") { (it as? JsonPrimitive)?.contentOrNull?.toLongOrNull() },
            sessionId = (o["sessionId"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() },
            sessionTurns = (o["sessionTurns"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0,
            vars = AgentWidgetScriptCodec.parseVars(o["vars"] as? JsonObject),
            localRevs = o.readMap("localRevs") { (it as? JsonPrimitive)?.contentOrNull?.toLongOrNull() },
        )
    }

    fun encodeList(records: List<AgentWidgetRecord>): String = buildJsonArray { records.forEach { add(encodeRecord(it)) } }.toString()
    fun decodeList(raw: String?): List<AgentWidgetRecord> =
        if (raw.isNullOrBlank()) emptyList()
        else (runCatching { Json.parseToJsonElement(raw) }.getOrNull() as? JsonArray)?.mapNotNull(::decodeRecord).orEmpty()

    private fun <V> JsonObjectBuilder.putMap(key: String, map: Map<String, V>, omitEmpty: Boolean = false, encode: (V) -> JsonElement) {
        if (omitEmpty && map.isEmpty()) return
        put(key, buildJsonObject { map.forEach { (k, v) -> put(k, encode(v)) } })
    }

    private fun <V> JsonObject.readMap(key: String, decode: (JsonElement) -> V?): Map<String, V> =
        (this[key] as? JsonObject).orEmpty().mapNotNull { (k, v) -> decode(v)?.let { k to it } }.toMap()
}
