package app.conduit.android.data

import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import java.util.UUID
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put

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
    /** One prompt, cron job or URL whose JSON answer fills every `$.path` in the spec. */
    val binding: AgentWidgetBinding? = null,
    /** The values for those paths until [binding] first answers. */
    val data: JsonObject? = null,
    val showTitle: Boolean = true,
) {
    companion object {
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
    ) : AgentWidgetBlock

    /** A bar filled from 0 to 1. */
    data class Progress(
        override val id: String,
        val label: String?,
        val value: String,
        val startLabel: String?,
        val endLabel: String?,
        val caption: String?,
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

    data class Button(
        override val id: String,
        val label: String,
        val action: AgentWidgetAction,
    ) : AgentWidgetBlock

    /** A text box: tapping it opens the widget's page, where you can type to the agent. */
    data class Input(
        override val id: String,
        val placeholder: String,
    ) : AgentWidgetBlock
}

/** Where a block's content comes from. */
sealed interface AgentWidgetBinding {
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
    /** Sends [prompt] to the agent; [confirm] asks for a second tap first. */
    data class Prompt(val prompt: String, val confirm: String? = null) : AgentWidgetAction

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
    val callsDate: String = "",
    val callsToday: Int = 0,
    val error: String? = null,
    /** Button prompts in flight: block id -> when they started. */
    val running: Map<String, Long> = emptyMap(),
    /** The latest answer to the widget's own binding. */
    val data: JsonObject? = null,
)

/** One widget record: its spec, which dashboard/profile it belongs to, and its state. */
data class AgentWidgetRecord(
    val id: String,
    val spec: AgentWidgetSpec,
    val dashboardId: String,
    val profile: String,
    val appWidgetId: Int? = null,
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
    val shown: AgentWidgetSpec get() = AgentWidgetLogic.filled(spec, state.data ?: spec.data)

    /** The title for its chats, or "" when it comes from an answer: what a source says stays on the widget. */
    val chatTitle: String get() = if (AgentWidgetLogic.PATH.matches(spec.title)) "" else spec.title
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
    private const val MAX_PATH = 120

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
        val blocks = rawBlocks.take(MAX_BLOCKS).mapIndexedNotNull { index, element ->
            block(element as? JsonObject ?: return@mapIndexedNotNull null, index)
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
            binding = binding(root.obj("binding"))
                ?.takeIf { it is AgentWidgetBinding.Prompt || it is AgentWidgetBinding.Cron || it is AgentWidgetBinding.Url },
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

    private fun block(obj: JsonObject, index: Int): AgentWidgetBlock? {
        val id = obj.text("id", MAX_ID)?.takeIf(::isSafeId) ?: "b$index"
        return when (obj.string("type")?.trim()?.lowercase(Locale.US)) {
            "text" -> AgentWidgetBlock.Text(
                id = id,
                label = obj.text("label", MAX_LABEL),
                value = obj.text("value", MAX_VALUE).orEmpty(),
                binding = binding(obj.obj("binding")),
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
            )
            "progress" -> AgentWidgetBlock.Progress(
                id = id,
                label = obj.text("label", MAX_LABEL),
                value = obj.text("value", MAX_LABEL).orEmpty(),
                startLabel = obj.text("start_label", MAX_LABEL),
                endLabel = obj.text("end_label", MAX_LABEL),
                caption = obj.text("caption", MAX_CAPTION),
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
                step = (obj.integer("step") ?: 1).coerceIn(1, 100),
                value = obj.integer("value") ?: 0,
            )
            "button" -> {
                val label = obj.text("label", MAX_LABEL) ?: return null
                val action = action(obj.obj("action")) ?: return null
                AgentWidgetBlock.Button(id = id, label = label, action = action)
            }
            "input" -> AgentWidgetBlock.Input(
                id = id,
                placeholder = obj.text("placeholder", MAX_LABEL) ?: "Ask your agent",
            )
            else -> null
        }
    }

    private fun binding(obj: JsonObject?): AgentWidgetBinding? {
        obj ?: return null
        return when (obj.string("kind")?.trim()?.lowercase(Locale.US)) {
            "prompt" -> obj.text("prompt", MAX_PROMPT)?.let(AgentWidgetBinding::Prompt)
            "cron" -> obj.text("job", MAX_VALUE)?.let(AgentWidgetBinding::Cron)
            "pulse" -> AgentWidgetBinding.Pulse
            "url" -> obj.webUrl("url")?.let(AgentWidgetBinding::Url)
            "local" -> AgentWidgetBinding.Local
            else -> null
        }
    }

    private fun action(obj: JsonObject?): AgentWidgetAction? {
        obj ?: return null
        return when (obj.string("kind")?.trim()?.lowercase(Locale.US)) {
            "prompt" -> obj.text("prompt", MAX_PROMPT)?.let {
                AgentWidgetAction.Prompt(it, obj.text("confirm", MAX_CONFIRM))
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
        if (!spec.showTitle) put("show_title", false)
        put("refresh_minutes", spec.refreshMinutes)
        spec.binding?.let { put("binding", bindingJson(it)) }
        spec.data?.let { put("data", it) }
        put("blocks", buildJsonArray {
            spec.blocks.forEach { add(blockJson(it)) }
        })
    }

    private fun blockJson(block: AgentWidgetBlock): JsonObject = buildJsonObject {
        put("id", block.id)
        when (block) {
            is AgentWidgetBlock.Text -> {
                put("type", "text")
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
            }
            is AgentWidgetBlock.Progress -> {
                put("type", "progress")
                block.label?.let { put("label", it) }
                put("value", block.value)
                block.startLabel?.let { put("start_label", it) }
                block.endLabel?.let { put("end_label", it) }
                block.caption?.let { put("caption", it) }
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
            is AgentWidgetBlock.Button -> {
                put("type", "button")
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
            AgentWidgetBinding.Local -> put("kind", "local")
        }
    }

    private fun actionJson(action: AgentWidgetAction): JsonObject = buildJsonObject {
        when (action) {
            is AgentWidgetAction.Prompt -> {
                put("kind", "prompt")
                put("prompt", action.prompt)
                action.confirm?.let { put("confirm", it) }
            }
            AgentWidgetAction.Refresh -> put("kind", "refresh")
            is AgentWidgetAction.Open -> { put("kind", "open"); put("url", action.url) }
        }
    }

    fun isSafeId(id: String): Boolean =
        id.length in 1..MAX_ID && id.all { it.isLetterOrDigit() || it == '-' || it == '_' }

    /** [text] within [max] characters; a `$.path` stands for its value, which is cut once it is filled in. */
    private fun cut(text: String, max: Int): String =
        if (text.length <= max || (text.length <= MAX_PATH && AgentWidgetLogic.PATH.matches(text))) text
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

    private fun JsonObject.webUrl(key: String): String? =
        string(key)?.trim()?.takeIf { it.length <= MAX_URL && (it.startsWith("https://") || it.startsWith("http://")) }
}

/** The rules a widget's state follows: counters, the daily call cap, lock hiding. */
object AgentWidgetLogic {
    /** Each widget may call the agent at most this many times a day (#365, Claude's cap). */
    const val DAILY_CALL_CAP = 30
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
        val next = (counterValue(block, state) + delta * block.step).coerceIn(0, 9999)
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

    /**
     * [spec] with every `$.path` read from [data], under the same limits as
     * values written in the spec itself. Bindings and whole buttons stay as
     * they are, so an answer can't change what a tap does or says it does.
     */
    fun filled(spec: AgentWidgetSpec, data: JsonObject?): AgentWidgetSpec {
        if (spec.binding == null && spec.data == null) return spec
        fun fill(element: JsonElement): JsonElement = when (element) {
            is JsonArray -> JsonArray(element.map { fill(it) })
            is JsonObject -> if ("action" in element) element else JsonObject(element.mapValues { (key, value) -> if (key == "binding") value else fill(value) })
            is JsonPrimitive -> if (element.isString && PATH.matches(element.content)) valueAt(element.content, data) else element
        }
        val drawn = fill(AgentWidgetParse.toJson(spec.copy(data = null))) as JsonObject
        // A title that has no value yet mustn't make the whole widget unreadable.
        return AgentWidgetParse.fromJson(drawn) ?: AgentWidgetParse.fromJson(JsonObject(drawn + ("title" to JsonPrimitive("…")))) ?: spec
    }

    private fun valueAt(path: String, data: JsonObject?): JsonElement =
        STEP.findAll(path).fold(data as JsonElement?) { node, step ->
            when (node) {
                is JsonObject -> node[step.value]
                is JsonArray -> step.value.toIntOrNull()?.let(node::getOrNull)
                else -> null
            }
        } ?: JsonPrimitive("")

    /** The prompt of a widget-wide binding, with the fields the blocks read, so the answer can fill them. */
    fun dataPrompt(spec: AgentWidgetSpec, prompt: String): String {
        val paths = PATH.findAll(AgentWidgetParse.toJson(spec.copy(binding = null, data = null)).toString()).map { it.value }.distinct()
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

    /** A short "Updated 14:05" line, or empty before the first refresh. */
    fun updatedLabel(updatedAt: Long, now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): String {
        if (updatedAt <= 0L) return ""
        val at = Instant.ofEpochMilli(updatedAt).atZone(zone)
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val format = if (at.toLocalDate() == today) DateTimeFormatter.ofPattern("HH:mm", Locale.getDefault())
        else DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT, FormatStyle.SHORT).withLocale(Locale.getDefault())
        return format.format(at)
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
        state.updatedAt <= 0L || now - state.updatedAt >= spec.refreshMinutes * 60_000L - REFRESH_SLACK_MS

    /**
     * The state an edited widget keeps: resolved content only for blocks
     * whose source (binding or action) is unchanged, counters only for
     * blocks that are still counters. The next refresh fills the rest.
     */
    fun carryState(old: AgentWidgetSpec, new: AgentWidgetSpec, state: AgentWidgetState): AgentWidgetState {
        val before = old.blocks.associateBy { it.id }
        val same = new.blocks.filter { block -> before[block.id]?.let(::source) == source(block) }.map { it.id }.toSet()
        return state.copy(
            values = state.values.filterKeys { it in same },
            items = state.items.filterKeys { it in same },
            counters = state.counters.filterKeys { it in same },
            running = state.running.filterKeys { it in same },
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
        is AgentWidgetBlock.Counter -> "counter"
        is AgentWidgetBlock.Input -> "input"
        is AgentWidgetBlock.Stat, is AgentWidgetBlock.Progress, is AgentWidgetBlock.Chart -> "data"
    }

    /** Identifies one exact prompt action, so a confirmation can't carry over to an edited one. */
    fun actionKey(action: AgentWidgetAction.Prompt): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest((action.prompt + "\u0000" + action.confirm.orEmpty()).toByteArray(Charsets.UTF_8))
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }

    /** A resolved reply as list lines: non-blank lines, bullets stripped, at most [AgentWidgetParse.MAX_ITEMS]. */
    fun asItems(text: String): List<String> =
        text.lines().map { it.trim().replace(BULLET, "").trim() }
            .filter { it.isNotEmpty() }
            .take(AgentWidgetParse.MAX_ITEMS)
            .map { if (it.length <= 120) it else it.substring(0, 120).trimEnd() }
}

/** JSON for the stored records (spec, state and placement). */
object AgentWidgetCodec {
    fun encodeRecord(record: AgentWidgetRecord): JsonObject = buildJsonObject {
        put("id", record.id)
        put("spec", AgentWidgetParse.toJson(record.spec))
        put("dashboardId", record.dashboardId)
        put("profile", record.profile)
        record.appWidgetId?.let { put("appWidgetId", it) }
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
            appWidgetId = (obj["appWidgetId"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull(),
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
        put("callsDate", state.callsDate)
        put("callsToday", state.callsToday)
        state.error?.let { put("error", it) }
        state.data?.let { put("data", it) }
        put("running", buildJsonObject { state.running.forEach { (k, v) -> put(k, v) } })
    }

    fun decodeState(element: JsonElement?): AgentWidgetState {
        val obj = element as? JsonObject ?: return AgentWidgetState()
        fun stringMap(key: String): Map<String, String> =
            (obj[key] as? JsonObject).orEmpty().mapNotNull { (k, v) ->
                (v as? JsonPrimitive)?.contentOrNull?.let { k to it }
            }.toMap()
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
            callsDate = (obj["callsDate"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
            callsToday = (obj["callsToday"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0,
            error = (obj["error"] as? JsonPrimitive)?.contentOrNull,
            running = (obj["running"] as? JsonObject).orEmpty().mapNotNull { (k, v) ->
                (v as? JsonPrimitive)?.contentOrNull?.toLongOrNull()?.let { k to it }
            }.toMap(),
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
