package app.conduit.android.proto

import java.math.BigDecimal
import java.math.RoundingMode
import java.text.Normalizer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/*
 * The composed card: a card Hermes builds itself from sections of elements
 * (text, metrics, badges, icons, pictures, progress bars, dividers, fields,
 * buttons, charts and tables), with up to three buttons at its foot (iOS
 * `Cards/RichComposedCard.swift:1-190`, drawn in
 * `RichComposedCardViews.swift`). The rules are `RichCardSchema.swift`'s:
 * the card is first cleaned against card-schema.json (text cut to its
 * length, an invalid optional value dropped, at most 16 sections of 6
 * elements, 3 foot buttons), then the composed rules drop what can't be
 * trusted (`RichCardSchema.swift:500-690`, the plugin's `_element_rules`,
 * `_field_rules` and `_button_rules`).
 *
 * Parsing lives here rather than in `proto/Cards.kt`; only [CardKind] and
 * the branch in `Cards.parseCard` name the new kind there.
 */

// MARK: - The card

/** What a button row reads of the card it's on: a composed card, or any other card's [CardFoot]. */
interface ButtonCard {
    val title: String?
    /** The card as the host hears it: its normalized JSON (`RichCard.normalizedJSON`, `RichCard.swift:132-134`). */
    val json: JsonObject
    /** Every field in the card, in reading order. */
    val fields: List<CardField> get() = emptyList()
}

/** The buttons under a card that isn't composed (`RichCard.actions`). */
data class CardFoot(
    override val title: String?,
    override val json: JsonObject,
    val actions: List<CardButton>,
) : ButtonCard

/** A card made of sections, with buttons at its foot (`RichCard.swift` `.composed`). */
data class ComposedCard(
    override val id: Int,
    override val title: String?,
    override val live: String?,
    override val source: CardSource?,
    val sections: List<CardSection>,
    val actions: List<CardButton>,
    override val json: JsonObject,
) : RichCard, ButtonCard {
    override fun withLive(live: String?): ComposedCard {
        val written = json.toMutableMap()
        if (live == null) written.remove("live") else written["live"] = JsonPrimitive(live)
        return copy(live = live, json = JsonObject(written))
    }

    override val fields: List<CardField> get() = sections.flatMap { it.elements }.mapNotNull { it.field }

    /** Whether the card has state or code to run (`cards/runtime.js`). */
    val runsCode: Boolean get() = "state" in json || "code" in json

    /** The same card with the values its code gave it: [json] is this card's own, so every place stays the same. */
    fun redrawn(json: JsonObject): ComposedCard =
        copy(sections = ComposedCards.sections(json), actions = ComposedCards.actions(json), json = json)
}

/** A tone Hermes picks for an element; Conduit picks its color (`RichComposedCard.swift:19-25`). */
enum class CardTone(val wire: String) {
    Neutral("neutral"),
    Accent("accent"),
    Good("good"),
    Warning("warning"),
    Bad("bad"),
    ;

    companion object {
        fun of(wire: String?): CardTone = entries.firstOrNull { it.wire == wire } ?: Neutral
    }
}

enum class CardButtonAction(val wire: String) { Open("open"), Copy("copy"), Send("send"), Tap("tap"), Run("run") }

enum class CardButtonStyle(val wire: String) { Primary("primary"), Plain("plain"), Destructive("destructive") }

/** A button: opens a link, copies, sends a message as the user, or taps (`RichComposedCard.swift:27-62`). */
data class CardButton(
    val label: String,
    val action: CardButtonAction,
    /** tap: what Hermes hears was tapped. */
    val id: String?,
    /** open: the link; copy: the text; send: the message. */
    val target: String?,
    val symbol: String?,
    val style: CardButtonStyle,
    /** Asked before it goes. */
    val confirm: String?,
    /** Its place among its section's items or the card's actions, as the card's code names it. */
    val place: Int = 0,
) {
    /** An open button's link, when it's one the card may open (`RichComposedCard.swift:64-68`). */
    val openUrl: String? get() = target?.takeIf { action == CardButtonAction.Open && ComposedCards.isOpenable(it) }

    /**
     * Whether this phone can open [openUrl]: the web, the dialer, Messages
     * and Mail. The schema also allows maps:, calshow: and
     * x-apple-reminderkit: links, which only iOS opens, so a button holding
     * one is left out here, as iOS leaves out a link it can't open.
     */
    val opensOnThisPhone: Boolean
        get() {
            val lowered = openUrl?.lowercase() ?: return false
            return ComposedCards.androidSchemes.any { lowered.startsWith(it) }
        }
}

enum class CardFieldInput(val wire: String) { Text("text"), Choice("choice"), Toggle("toggle"), Date("date"), Number("number"),
    Slider("slider"), Stepper("stepper"), Segmented("segmented"),
}

/** Something the user fills in, sent with a tap button (`RichComposedCard.swift:70-146`). */
data class CardField(
    val id: String,
    val input: CardFieldInput,
    val label: String?,
    val value: String?,
    val lines: Int,
    val options: List<String>,
    val min: Double?,
    val max: Double?,
    val placeholder: String?,
    /** Slider and stepper: how far one move goes. */
    val step: Double = 1.0,
) {
    /**
     * What it starts filled in with: a toggle starts off; a date with no day
     * holds none, so a tap never sends a day the user didn't choose; a slider
     * or stepper starts within its ends, so what it shows is what a tap sends
     * (`RichComposedCard.swift:194-215`).
     */
    val startingValue: String
        get() = when (input) {
            CardFieldInput.Slider, CardFieldInput.Stepper -> {
                val low = min ?: if (input == CardFieldInput.Slider) 0.0 else Double.NEGATIVE_INFINITY
                written(number(value.orEmpty()).coerceIn(low, maxOf(low, max ?: Double.POSITIVE_INFINITY)))
            }
            else -> value ?: if (input == CardFieldInput.Toggle) "off" else ""
        }

    /** A slider's or stepper's value, or where it starts when [text] isn't a number, so it never sticks. */
    fun number(text: String): Double =
        text.trim().toDoubleOrNull()?.takeIf { it.isFinite() } ?: minOf(min ?: 0.0, max ?: Double.POSITIVE_INFINITY)

    /** [value] with no more decimals than the step and min have, so 0.1 + 0.2 reads 0.3. */
    fun rounded(value: Double): Double =
        BigDecimal.valueOf(value).setScale(maxOf(decimals(step), decimals(min ?: 0.0)), RoundingMode.HALF_UP).toDouble()

    /** One step up or down, or null when that would pass an end (checked after rounding). */
    fun stepped(value: Double, up: Boolean): Double? =
        rounded(value + if (up) step else -step).takeIf { (max == null || !up || it <= max) && (min == null || up || it >= min) }

    /** A slider's ends: 0 and 100 (or the value past it) where Hermes gave none. */
    fun sliderRange(value: Double): ClosedFloatingPointRange<Double> {
        val low = min ?: 0.0
        return low..maxOf(low, max ?: maxOf(100.0, value))
    }

    /** Where a slider dragged to [value] rests: the nearest step from its low end. */
    fun snapped(value: Double, range: ClosedFloatingPointRange<Double>): Double =
        rounded(range.start + Math.rint((value - range.start) / step) * step).coerceIn(range.start, range.endInclusive)

    /**
     * A number field's text as the schema writes it (a comma read as the
     * decimal point), or null when it isn't a number within min and max,
     * which the host would drop. Left empty, it's empty
     * (`RichComposedCard.swift:100-110`).
     */
    fun numberText(text: String): String? {
        val number = text.trim().replace(',', '.')
        if (number.isEmpty()) return ""
        if (!ComposedCards.numberPattern.matches(number)) return null
        val parsed = number.toDoubleOrNull() ?: return null
        if (min != null && parsed < min) return null
        if (max != null && parsed > max) return null
        return number
    }

    /** The range a number field takes, for the hint under one that's out of it (`:112-128`). */
    val numberRange: String
        get() {
            fun written(value: Double): String =
                if (value == Math.rint(value) && Math.abs(value) < 1e15) value.toLong().toString() else value.toString()
            return when {
                min != null && max != null -> "${written(min)} – ${written(max)}"
                min != null -> "≥ ${written(min)}"
                max != null -> "≤ ${written(max)}"
                else -> "123"
            }
        }

    companion object {
        /** What the host keeps of a text field's value (the plugin's MAX_VALUE_CHARS). */
        const val MaxTextCharacters = 2000

        /** A number in plain digits, never an exponent, as the host's number shape takes it. */
        fun written(value: Double): String =
            BigDecimal.valueOf(value).stripTrailingZeros().let { if (it.signum() == 0) "0" else it.toPlainString() }

        private fun decimals(value: Double): Int = BigDecimal.valueOf(value).stripTrailingZeros().scale().coerceIn(0, 20)
    }
}

enum class CardElementKind(val wire: String) {
    Text("text"), Metric("metric"), Badge("badge"), Icon("icon"), Image("image"),
    Progress("progress"), Divider("divider"), Field("field"), Button("button"),
    Chart("chart"), Table("table"),
}

enum class CardTextRole(val wire: String) { Heading("heading"), Body("body"), Caption("caption"), Mono("mono") }

/** One element of a section (`RichComposedCard.swift:148-190`). */
data class CardElement(
    val kind: CardElementKind,
    val text: String?,
    val role: CardTextRole,
    val tone: CardTone,
    val value: String?,
    val label: String?,
    val change: String?,
    val symbol: String?,
    val url: String?,
    val progress: Double?,
    val field: CardField?,
    val button: CardButton?,
    val chart: CardChart? = null,
    val table: CardTable? = null,
    /** Its place in its section's items, as the card's code names it. */
    val place: Int = 0,
)

enum class CardLayout(val wire: String) { Column("column"), Row("row"), Grid("grid"), Tabs("tabs") }

/** A group of elements, and what sits inside it; one marked [more] is folded until the card is opened (`:320-375`). */
data class CardSection(
    val layout: CardLayout,
    val more: Boolean,
    val elements: List<CardElement>,
    /** Its name, for a later section to sit inside it ([parent]). */
    val id: String? = null,
    val parent: String? = null,
    /** Grid: 2 to 4. */
    val columns: Int = 2,
    /** Inside a tabs section: its tab's label. */
    val label: String? = null,
    /** Its place in the card's sections, as the card's code names it. */
    val place: Int = 0,
) {
    val row: Boolean get() = layout == CardLayout.Row

    /** Where one of its elements is in the card, as the card's code names it. */
    fun path(item: Int): String = "sections.$place.items.$item"
}

/** A section with the sections inside it (`RichSectionNode`). */
class CardSectionNode(val section: CardSection, val inside: List<CardSectionNode>)

// MARK: - Parsing

internal fun composedCard(
    obj: JsonObject,
    id: Int,
    title: String?,
    live: String?,
    source: CardSource?,
): ComposedCard? {
    // State first, so a field's bind can name only a value the card has.
    val state = ComposedCards.state(obj["state"])
    val code = ComposedCards.code(obj["code"])
    val controls = ComposedCards.Controls(state.mapNotNull { it.string("name") }.toSet(), code != null)
    val sections = ComposedCards.schemaList(obj["sections"], ComposedCards.MaxSections, minimum = 1) {
        ComposedCards.sectionSchema(it)
    } ?: return null
    // Buttons and fields are checked over the whole card (ids, the one
    // primary), sections first, then the foot's actions.
    var ruled = ComposedCards.sectionRules(sections, controls)
    val given = ComposedCards.schemaList(obj["actions"], ComposedCards.MaxActions) { ComposedCards.buttonSchema(it, 40) }
    var actions = given.orEmpty().mapNotNull { ComposedCards.buttonRules(it, controls) }
    if (code == null) {
        // With no code no function runs, and a bind stays only when there is state for it to read.
        val drop = if (state.isEmpty()) setOf("on", "bind") else setOf("on")
        ruled = ruled.map { ComposedCards.without(it, drop) }
        // Nothing can bring a table its rows then.
        if (state.isEmpty()) ruled = ruled.map(ComposedCards::withoutEmptyTables)
        ruled = ComposedCards.pruned(ruled)
        actions = actions.map { JsonObject(it - drop) }
    }
    if (ruled.isEmpty()) return null
    val json = buildJsonObject {
        put("type", CardKind.Composed.wire)
        title?.let { put("title", it) }
        live?.let { put("live", it) }
        source?.let { s ->
            put(
                "source",
                buildJsonObject {
                    put("name", s.name)
                    s.url?.let { put("url", it) }
                },
            )
        }
        put("sections", JsonArray(ruled))
        if (state.isNotEmpty()) put("state", JsonArray(state))
        code?.let { put("code", it) }
        if (actions.isNotEmpty()) put("actions", JsonArray(actions))
    }
    val card = ComposedCard(id, title, live, source, emptyList(), emptyList(), json).redrawn(json)
    return card.takeIf { it.sections.isNotEmpty() }
}

object ComposedCards {
    const val MaxSections = 16
    const val MaxItems = 6
    const val MaxActions = 3
    const val MaxFields = 6
    private const val MaxDepth = 3
    private const val MaxState = 24
    private const val MaxCode = 8000
    val stateTypes = listOf("number", "text", "on", "numbers", "texts")

    /** The schema's openable schemes (`RichCardSchema.swift:547`). */
    val openSchemes = listOf("https://", "maps:", "tel:", "sms:", "mailto:", "calshow:", "x-apple-reminderkit:")

    /** Those a phone running this app can open. */
    val androidSchemes = listOf("https://", "tel:", "sms:", "mailto:")

    internal val numberPattern = Regex("^-?[0-9]+(\\.[0-9]+)?$")
    private val datePattern = Regex("^[0-9]{4}-[0-9]{2}-[0-9]{2}(T[0-9]{2}:[0-9]{2})?$")
    private const val OpenBanned = "\"'`\\<>"

    private val elementKinds = CardElementKind.entries.map { it.wire }
    private val roles = CardTextRole.entries.map { it.wire }
    private val tones = CardTone.entries.map { it.wire }
    private val inputs = CardFieldInput.entries.map { it.wire }
    private val actionNames = CardButtonAction.entries.map { it.wire }
    private val styles = CardButtonStyle.entries.map { it.wire }

    /** Each element kind's own fields, and those it needs (the plugin's `_ELEMENT_FIELDS`, `_ELEMENT_NEEDS`). */
    private val elementFields = mapOf(
        "text" to setOf("text", "role", "tone", "bind"),
        "metric" to setOf("value", "label", "change", "tone", "bind"),
        "badge" to setOf("text", "tone", "bind"),
        "icon" to setOf("symbol", "tone", "bind"),
        "image" to setOf("url", "label", "bind"),
        "progress" to setOf("progress", "label", "tone", "bind"),
        "divider" to emptySet(),
        "field" to setOf("id", "input", "label", "value", "lines", "options", "min", "max", "step", "placeholder", "on", "bind"),
        "button" to setOf("label", "action", "id", "target", "symbol", "style", "confirm", "on", "bind"),
        "chart" to setOf("chart", "label", "bind"),
        "table" to setOf("table", "label", "bind"),
    )

    /**
     * What each kind's bind may set. An image's url and an open button's
     * target never follow state, so nothing typed can leave in a link.
     */
    private val bindTargets = mapOf(
        "text" to setOf("text", "tone"),
        "metric" to setOf("value", "label", "change", "tone"),
        "badge" to setOf("text", "tone"),
        "icon" to setOf("tone"),
        "image" to setOf("label"),
        "progress" to setOf("progress", "label", "tone"),
        "field" to setOf("value"),
        "chart" to setOf("labels", "values", "label"),
        "table" to setOf("rows", "label"),
    )
    private val bindNames =
        listOf("text", "value", "change", "progress", "tone", "label", "target", "labels", "values", "rows")

    private val jsName = Regex("^[A-Za-z_$][A-Za-z0-9_$]*$")

    /** JavaScript's reserved words, and the names the card runtime gives the code (the plugin's `_JS_RESERVED`). */
    private val jsReserved = (
        "break case catch class const continue debugger default delete do else enum export extends false finally for " +
            "function if import in instanceof new null return super switch this throw true try typeof var void while " +
            "with yield let static implements interface package private protected public await async arguments eval " +
            "undefined NaN Infinity globalThis self state derive value __proto__"
        ).split(' ').toSet()

    private fun isJsName(name: String?): Boolean = name != null && jsName.matches(name) && name !in jsReserved
    private val elementNeeds = mapOf(
        "text" to listOf("text"),
        "metric" to listOf("value"),
        "badge" to listOf("text"),
        "icon" to listOf("symbol"),
        "image" to listOf("url"),
        "progress" to listOf("progress"),
        "divider" to emptyList(),
        "field" to listOf("id", "input"),
        "button" to listOf("label", "action"),
        "chart" to listOf("chart"),
        "table" to listOf("table"),
    )

    /** Which inputs each field-only key fits. */
    private val fieldExtras = mapOf(
        "lines" to setOf("text"), "placeholder" to setOf("text"), "options" to setOf("choice", "segmented"),
        "min" to setOf("number", "slider", "stepper"), "max" to setOf("number", "slider", "stepper"),
        "step" to setOf("slider", "stepper"),
    )

    /** What a card's buttons and fields have used so far. */
    internal class Controls(
        /** The card's state values, which a field's value can bind to. */
        val states: Set<String> = emptySet(),
        /** Whether there is code for a run button to call. */
        val hasCode: Boolean = false,
    ) {
        val fields = mutableSetOf<String>()
        val taps = mutableSetOf<String>()
        var primary = false
    }

    // MARK: Schema (card-schema.json, `RichCardSchema.normalize`)

    /**
     * The valid items of a schema array, stopping at its maxItems; null when
     * [minimum] aren't there (`RichCardSchema.swift:233-245`).
     */
    internal fun schemaList(
        value: JsonElement?,
        max: Int,
        minimum: Int = 0,
        item: (JsonElement) -> JsonObject?,
    ): List<JsonObject>? {
        val list = value as? JsonArray ?: return null
        val items = mutableListOf<JsonObject>()
        for (raw in list) {
            if (items.size == max) break
            item(raw)?.let { items += it }
        }
        return items.takeIf { it.size >= minimum }
    }

    private fun JsonObject.choice(key: String, allowed: List<String>): String? =
        text(key)?.let { given -> allowed.firstOrNull { it.equals(given, ignoreCase = true) } }

    internal fun sectionSchema(raw: JsonElement): JsonObject? {
        val obj = raw as? JsonObject ?: return null
        val items = schemaList(obj["items"], MaxItems) { elementSchema(it) } ?: return null
        return buildJsonObject {
            obj.choice("layout", CardLayout.entries.map { it.wire })?.let { put("layout", it) }
            obj.text("id", 32)?.let { put("id", it) }
            obj.text("in", 32)?.let { put("in", it) }
            obj.integer("columns")?.takeIf { it in 2..4 }?.let { put("columns", it) }
            obj.text("label", 40)?.let { put("label", it) }
            obj.boolean("more")?.let { put("more", it) }
            put("items", JsonArray(items))
        }
    }

    private fun elementSchema(raw: JsonElement): JsonObject? {
        val obj = raw as? JsonObject ?: return null
        val kind = obj.choice("kind", elementKinds) ?: return null
        return buildJsonObject {
            put("kind", kind)
            obj.text("text", 500)?.let { put("text", it) }
            obj.choice("role", roles)?.let { put("role", it) }
            obj.choice("tone", tones)?.let { put("tone", it) }
            obj.text("value", 2000)?.let { put("value", it) }
            obj.text("change", 40)?.let { put("change", it) }
            obj.webUrl("url")?.let { put("url", it) }
            obj.number("progress")?.takeIf { it in 0.0..1.0 }?.let { put("progress", it) }
            obj.choice("input", inputs)?.let { put("input", it) }
            obj.integer("lines")?.takeIf { it in 1..8 }?.let { put("lines", it) }
            options(obj["options"])?.let { put("options", it) }
            obj.number("min")?.let { put("min", it) }
            obj.number("max")?.let { put("max", it) }
            obj.number("step")?.takeIf { it >= 0 }?.let { put("step", it) }
            obj.text("placeholder", 80)?.let { put("placeholder", it) }
            obj.text("label", 80)?.let { put("label", it) }
            obj.choice("action", actionNames)?.let { put("action", it) }
            obj.text("id", 40)?.let { put("id", it) }
            obj.text("target", 1000)?.let { put("target", it) }
            obj.text("symbol", 60)?.let { put("symbol", it) }
            obj.choice("style", styles)?.let { put("style", it) }
            obj.text("confirm", 120)?.let { put("confirm", it) }
            obj.text("on", 40)?.let { put("on", it) }
            CardCharts.schema(obj["chart"])?.let { put("chart", it) }
            CardTable.schema(obj["table"])?.let { put("table", it) }
            binds(obj["bind"], 6, bindNames)?.let { put("bind", it) }
        }
    }

    private fun binds(value: JsonElement?, max: Int, names: List<String>): JsonArray? =
        schemaList(value, max) { raw ->
            val obj = raw as? JsonObject ?: return@schemaList null
            val to = obj.choice("to", names) ?: return@schemaList null
            val expr = obj.text("expr", 500) ?: return@schemaList null
            buildJsonObject {
                put("to", to)
                put("expr", expr)
            }
        }?.takeIf { it.isNotEmpty() }?.let(::JsonArray)

    /** The card's state: each value keeps its name and exactly one value (the plugin's `_state_rules`). */
    internal fun state(value: JsonElement?): List<JsonObject> {
        val names = mutableSetOf<String>()
        return schemaList(value, MaxState) { raw -> (raw as? JsonObject)?.let(::stateSchema) }.orEmpty().filter { entry ->
            val name = entry.string("name")
            isJsName(name) && name !in names && entry.size == 2 && names.add(name!!)
        }
    }

    private fun stateSchema(obj: JsonObject): JsonObject? {
        val name = obj.text("name", 32) ?: return null
        return buildJsonObject {
            put("name", name)
            if (obj.number("number") != null) put("number", obj.getValue("number"))
            obj.text("text", 500)?.let { put("text", it) }
            obj.boolean("on")?.let { put("on", it) }
            (obj["numbers"] as? JsonArray)?.let { list ->
                put("numbers", JsonArray(list.filter { it is JsonPrimitive && !it.isString && it.content.toDoubleOrNull()?.isFinite() == true }.take(200)))
            }
            (obj["texts"] as? JsonArray)?.let { list ->
                put(
                    "texts",
                    JsonArray(
                        list.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.let(::cleanText)?.ifEmpty { null } }
                            .take(100).map { JsonPrimitive(cut(it, 200)) },
                    ),
                )
            }
        }
    }

    /** The card's code, its line breaks and tabs kept; past its limit it's dropped, never cut (`_clean_code`). */
    internal fun code(value: JsonElement?): String? {
        val given = (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        val text = cleaned(given.replace("\r\n", "\n"), keeping = setOf('\n', '\t'))
        return text.takeIf { it.isNotBlank() && it.codePointCount(0, it.length) <= MaxCode }
    }

    /** A foot button as the schema cleans it: `label` and `action` required (`card-schema.json` `actions`). */
    internal fun buttonSchema(raw: JsonElement, labelMax: Int): JsonObject? {
        val obj = raw as? JsonObject ?: return null
        val label = obj.text("label", labelMax) ?: return null
        val action = obj.choice("action", actionNames) ?: return null
        return buildJsonObject {
            put("label", label)
            put("action", action)
            obj.text("id", 40)?.let { put("id", it) }
            obj.text("target", 1000)?.let { put("target", it) }
            obj.text("symbol", 60)?.let { put("symbol", it) }
            obj.choice("style", styles)?.let { put("style", it) }
            obj.text("confirm", 120)?.let { put("confirm", it) }
            obj.text("on", 40)?.let { put("on", it) }
            binds(obj["bind"], 2, listOf("label", "target"))?.let { put("bind", it) }
        }
    }

    /** Two to six options of up to 60 characters; fewer is no list at all. */
    private fun options(value: JsonElement?): JsonArray? {
        val list = value as? JsonArray ?: return null
        val kept = mutableListOf<String>()
        for (raw in list) {
            if (kept.size == 6) break
            val text = (raw as? JsonPrimitive)?.takeIf { it.isString }?.content?.let(::cleanText)
                ?.takeIf { it.isNotEmpty() } ?: continue
            kept += cut(text, 60)
        }
        if (kept.size < 2) return null
        return JsonArray(kept.map(::JsonPrimitive))
    }

    // MARK: Rules (`RichCardSchema.swift:609-690`)

    /** The sections as they nest: an `in` naming no earlier section, or too deep, puts one at the top (`_composed_rules`). */
    internal fun sectionRules(sections: List<JsonObject>, controls: Controls): List<JsonObject> {
        val depths = mutableMapOf<String, Int>()
        val layouts = mutableMapOf<String, String>()
        return pruned(
            sections.map { raw ->
                val section = raw.toMutableMap()
                val layout = raw.string("layout") ?: "column"
                if (layout != "grid") section.remove("columns")
                val parent = raw.string("in")?.takeIf { (depths[it] ?: MaxDepth) < MaxDepth }
                if (parent == null) section.remove("in")
                if (layouts[parent] != "tabs") section.remove("label")
                raw.string("id")?.let { id ->
                    if (id in depths) {
                        section.remove("id")
                    } else {
                        depths[id] = (parent?.let(depths::getValue) ?: 0) + 1
                        layouts[id] = layout
                    }
                }
                section["items"] = JsonArray(items(raw).mapNotNull { elementRules(it, controls) })
                JsonObject(section)
            },
        )
    }

    private fun items(section: JsonObject): List<JsonObject> =
        (section["items"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }

    /** The sections that hold something, from the last up, so an emptied one empties its parent too (`pruned_sections`). */
    internal fun pruned(sections: List<JsonObject>): List<JsonObject> {
        val holding = mutableSetOf<String>()
        return sections.asReversed().filter { section ->
            val kept = items(section).isNotEmpty() || section.string("id") in holding
            if (kept) section.string("in")?.let(holding::add)
            kept
        }.asReversed()
    }

    /** A section whose elements lack [keys]. */
    internal fun without(section: JsonObject, keys: Set<String>): JsonObject =
        JsonObject(section + ("items" to JsonArray(items(section).map { JsonObject(it - keys) })))

    /** A section whose tables all have rows: one with none stood only for those its bind would bring. */
    internal fun withoutEmptyTables(section: JsonObject): JsonObject =
        JsonObject(
            section + (
                "items" to JsonArray(
                    items(section).filterNot { it.string("kind") == "table" && (it.obj("table")?.get("rows") as? JsonArray).isNullOrEmpty() },
                )
                ),
        )

    /** Keeps the binds that set a value [element] has, once each (`_bind_rules`). */
    private fun bindRules(element: JsonObject, targets: Set<String>, controls: Controls): JsonObject {
        val given = element["bind"] as? JsonArray ?: return element
        val field = element.string("kind") == "field"
        val kept = given.mapNotNull { it as? JsonObject }
            .filter { it.string("to") in targets && (!field || it.string("expr") in controls.states) }
            .distinctBy { it.string("to") }
        return JsonObject(if (kept.isEmpty()) element - "bind" else element + ("bind" to JsonArray(kept)))
    }

    private fun elementRules(raw: JsonObject, controls: Controls): JsonObject? {
        val kind = (raw["kind"] as? JsonPrimitive)?.content ?: return null
        val fields = elementFields[kind] ?: return null
        val element = JsonObject(raw.filterKeys { it == "kind" || it in fields })
        for (key in elementNeeds[kind].orEmpty()) if (element[key] == null) return null
        return when (kind) {
            "image" -> element.takeIf { isHttps(it["url"]) }
            "field" -> fieldRules(element, controls)
                ?.let { if (isJsName(it.string("on"))) it else JsonObject(it - "on") }
            "button" -> buttonRules(element, controls)
            "chart" -> element.obj("chart")?.let(CardCharts::rules)?.let { JsonObject(element + ("chart" to it)) }
            "table" -> element.obj("table")?.let { CardTable.rules(it, allowsNone = bindsRows(element)) }
                ?.let { JsonObject(element + ("table" to it)) }
            else -> element
        }?.let { if (kind in bindTargets) bindRules(it, bindTargets.getValue(kind), controls) else it }
    }

    /** A filter can match nothing: a table whose rows follow the state keeps its place with none. */
    private fun bindsRows(element: JsonObject): Boolean =
        (element["bind"] as? JsonArray).orEmpty().any { (it as? JsonObject)?.string("to") == "rows" }

    private fun isHttps(value: JsonElement?): Boolean =
        (value as? JsonPrimitive)?.takeIf { it.isString }?.content?.lowercase()?.startsWith("https://") == true

    private fun fieldRules(raw: JsonObject, controls: Controls): JsonObject? {
        val id = raw.string("id") ?: return null
        val input = raw.string("input") ?: return null
        val named = listOf(id) + listOfNotNull(raw.string("label"), raw.string("placeholder"))
        if (named.any(::namesSecret)) return null
        if (id in controls.fields || controls.fields.size == MaxFields) return null
        val field = raw.toMutableMap()
        for ((key, fits) in fieldExtras) if (input !in fits) field.remove(key)
        if (field["step"]?.let { (it as? JsonPrimitive)?.content?.toDoubleOrNull() } == 0.0) field.remove("step")
        if (input == "choice" || input == "segmented") {
            // One of each, compared without regard to case: the picker names its rows by their text.
            val options = mutableListOf<String>()
            for (option in (field["options"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }) {
                if (options.none { it.lowercase() == option.lowercase() }) options += option
            }
            if (options.size < 2) return null
            field["options"] = JsonArray(options.map(::JsonPrimitive))
        }
        val low = (field["min"] as? JsonPrimitive)?.content?.toDoubleOrNull()
        val high = (field["max"] as? JsonPrimitive)?.content?.toDoubleOrNull()
        if (low != null && high != null && low > high) field.remove("min")
        val value = (field["value"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (value != null) {
            val kept = fieldValue(value, JsonObject(field))
            if (kept == null) field.remove("value") else field["value"] = JsonPrimitive(kept)
        }
        controls.fields += id
        return JsonObject(field)
    }

    private fun fieldValue(value: String, field: JsonObject): String? = when (field.string("input")) {
        "choice", "segmented" -> (field["options"] as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.content }
            .firstOrNull { it.lowercase() == value.lowercase() }
        "toggle" -> value.lowercase().takeIf { it == "on" || it == "off" }
        "date" -> value.takeIf(::isRealDate)
        "number", "slider", "stepper" -> {
            val number = value.takeIf { numberPattern.matches(it) }?.toDoubleOrNull()
            val low = field.number("min")
            val high = field.number("max")
            when {
                number == null -> null
                low != null && number < low -> null
                high != null && number > high -> null
                else -> value
            }
        }
        else -> value
    }

    /**
     * The foot of a card that isn't composed, or null when no button survives.
     * Such a card has no state or code, so nothing on it runs or binds.
     */
    internal fun foot(raw: JsonObject, card: RichCard): CardFoot? {
        val controls = Controls()
        val actions = schemaList(raw["actions"], MaxActions) { buttonSchema(it, 40) }.orEmpty()
            .mapNotNull { buttonRules(it, controls) }
            .map { JsonObject(it - setOf("on", "bind")) }
        if (actions.isEmpty()) return null
        // As the chat holds it, less a live name another card has; the host cleans it again.
        val dropped = setOfNotNull("frames", "live".takeIf { card.live == null })
        val json = JsonObject(raw - dropped + ("actions" to JsonArray(actions)))
        return CardFoot(card.title, json, actions(json))
    }

    internal fun buttonRules(raw: JsonObject, controls: Controls): JsonObject? {
        val action = raw.string("action") ?: return null
        val button = raw.toMutableMap()
        if (action != "run") button.remove("on")
        if (action == "run") {
            // Before the primary is counted, so a run button that goes never makes a later one plain.
            if (!controls.hasCode || !isJsName(raw.string("on"))) return null
            button.keys.removeAll(setOf("target", "id", "confirm"))
        } else if (action == "tap") {
            val id = raw.string("id") ?: return null
            if (!isPlainMessage(raw.string("label").orEmpty())) return null
            button.remove("target")
            if (id in controls.taps) return null
            controls.taps += id
        } else {
            val target = raw.string("target") ?: return null
            button.remove("id")
            if (action == "open" && !isOpenable(target)) return null
            if (action == "send" && !isPlainMessage(target)) return null
        }
        if (raw.string("style") == "primary") {
            if (controls.primary) button["style"] = JsonPrimitive("plain")
            controls.primary = true
        }
        val targets = if (action == "send" || action == "copy") setOf("label", "target") else setOf("label")
        return bindRules(JsonObject(button), targets, controls)
    }

    /** Whether an open button's target is a link it may open (`RichCardSchema.swift:603-607`). */
    fun isOpenable(target: String): Boolean {
        val lowered = target.lowercase()
        return openSchemes.any { lowered.startsWith(it) } &&
            target.none { it.isWhitespace() || it in OpenBanned }
    }

    /**
     * Whether a date value with the shape names a real day and time, so the
     * picker shows what a tap sends (`RichCardSchema.swift:578-593`).
     */
    fun isRealDate(value: String): Boolean {
        if (!datePattern.matches(value)) return false
        val year = value.substring(0, 4).toInt()
        val month = value.substring(5, 7).toInt()
        val day = value.substring(8, 10).toInt()
        if (year < 1 || month !in 1..12) return false
        val leap = year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)
        val days = intArrayOf(31, if (leap) 29 else 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31)[month - 1]
        if (day !in 1..days) return false
        return value.length == 10 || (value.substring(11, 13).toInt() <= 23 && value.substring(14, 16).toInt() <= 59)
    }

    private val secretParts = listOf(
        "password", "passcode", "secret", "token", "apikey", "onetime", "privatekey",
        "recoverykey", "licensekey", "seedphrase", "verificationcode", "securitycode",
        "authcode", "backupcode", "passphrase", "totp", "masterkey", "credential",
        "2fa", "twofactor", "logincode", "accesscode", "unlockcode", "securitykey",
        "resetcode", "recoverycode", "activationcode", "authkey", "verificationkey",
        "backupkey",
        // The same in the languages Conduit ships, as a model writes labels in the user's.
        "passwort", "kennwort", "contraseña", "motdepasse", "senha", "пароль",
        "hasło", "şifre", "katasandi", "パスワード", "暗証番号", "認証コード",
        "密码", "密碼", "验证码", "驗證碼", "비밀번호", "인증번호", "인증코드",
        "bestätigungscode", "verifizierungscode", "zugangscode",
        "códigodeverificación", "codigodeverificacion", "códigodeverificação",
        "codedevérification", "codedeverification", "codicediverifica",
        "kodeverifikasi", "doğrulamakodu", "kodweryfikacyjny", "кодподтверждения",
        "clavedeacceso", "contrasena",
    )
    private val secretWords = setOf("pin", "otp", "cvv", "cvc", "mfa", "pincode", "mfacode")

    /**
     * Whether a field's id, label or placeholder asks for a secret (the
     * plugin's names_secret): read after NFKC, so full-width ＰＩＮ reads as
     * pin, in lower case with everything but letters of any script and
     * digits as spaces (`RichCardSchema.swift:553-565`).
     */
    fun namesSecret(text: String): Boolean {
        val folded = Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase()
        val spaced = folded.map { if (it.isLetterOrDigit()) it else ' ' }.joinToString("")
        val words = spaced.split(' ').filter { it.isNotEmpty() }
        val joined = words.joinToString("")
        return secretParts.any { joined.contains(it) } ||
            words.flatMap(::scriptPieces).any { it in secretWords }
    }

    /** A word split where ASCII letters and digits meet another script's letters, so "pin码" reads as pin and 码. */
    private fun scriptPieces(word: String): List<String> {
        val pieces = mutableListOf<String>()
        val piece = StringBuilder()
        var pieceIsAscii: Boolean? = null
        for (c in word) {
            val ascii = c.code < 128
            if (pieceIsAscii != null && pieceIsAscii != ascii) {
                pieces += piece.toString()
                piece.clear()
            }
            piece.append(c)
            pieceIsAscii = ascii
        }
        if (piece.isNotEmpty()) pieces += piece.toString()
        return pieces
    }

    // MARK: Models (`RichComposedCard.swift` `init?(json:)`)

    /** The sections of a card already normalized, each at its place. */
    internal fun sections(card: JsonObject): List<CardSection> =
        (card["sections"] as? JsonArray).orEmpty().mapIndexedNotNull { place, json -> (json as? JsonObject)?.let { section(it, place) } }

    internal fun actions(card: JsonObject): List<CardButton> =
        (card["actions"] as? JsonArray).orEmpty().mapIndexedNotNull { place, json -> (json as? JsonObject)?.let { button(it, place) } }

    private fun section(json: JsonObject, place: Int): CardSection? {
        val elements = items(json).mapIndexedNotNull { item, element -> element(element, item) }
        val id = json.string("id")
        // One with nothing of its own may still hold others.
        if (elements.isEmpty() && id == null) return null
        return CardSection(
            layout = CardLayout.entries.firstOrNull { it.wire == json.string("layout") } ?: CardLayout.Column,
            more = json.boolean("more") ?: false,
            elements = elements,
            id = id,
            parent = json.string("in"),
            columns = json.integer("columns") ?: 2,
            label = json.string("label"),
            place = place,
        )
    }

    /** The sections as they nest, in order (`RichSection.tree`). */
    fun tree(sections: List<CardSection>): List<CardSectionNode> {
        val named = mutableMapOf<String, Int>()
        val owners = sections.mapIndexed { index, section ->
            val owner = section.parent?.let(named::get)
            section.id?.let { named.putIfAbsent(it, index) }
            owner
        }
        fun inside(owner: Int?): List<CardSectionNode> =
            sections.indices.filter { owners[it] == owner }.map { CardSectionNode(sections[it], inside(it)) }
        return inside(null)
    }

    private fun element(json: JsonObject, place: Int): CardElement? {
        val kind = CardElementKind.entries.firstOrNull { it.wire == json.string("kind") } ?: return null
        val text = json.string("text")
        val value = json.string("value")
        val symbol = json.string("symbol")
        val url = json.string("url")?.takeIf { it.lowercase().startsWith("https://") }
        val progress = json.number("progress")
        val field = if (kind == CardElementKind.Field) field(json) else null
        val button = if (kind == CardElementKind.Button) button(json, place) else null
        val chart = if (kind == CardElementKind.Chart) json.obj("chart")?.let(CardCharts::model) else null
        val table = if (kind == CardElementKind.Table) json.obj("table")?.let(CardTable::model) else null
        val needed = when (kind) {
            CardElementKind.Text, CardElementKind.Badge -> text != null
            CardElementKind.Metric -> value != null
            CardElementKind.Icon -> symbol != null
            CardElementKind.Image -> url != null
            CardElementKind.Progress -> progress != null
            CardElementKind.Divider -> true
            CardElementKind.Field -> field != null
            CardElementKind.Button -> button != null
            CardElementKind.Chart -> chart != null
            CardElementKind.Table -> table != null
        }
        if (!needed) return null
        return CardElement(
            kind = kind,
            text = text,
            role = CardTextRole.entries.firstOrNull { it.wire == json.string("role") } ?: CardTextRole.Body,
            tone = CardTone.of(json.string("tone")),
            value = value,
            label = json.string("label"),
            change = json.string("change"),
            symbol = symbol,
            url = url,
            progress = progress,
            field = field,
            button = button,
            chart = chart,
            table = table,
            place = place,
        )
    }

    private fun field(json: JsonObject): CardField? {
        val id = json.string("id") ?: return null
        val input = CardFieldInput.entries.firstOrNull { it.wire == json.string("input") } ?: return null
        return CardField(
            id = id,
            input = input,
            label = json.string("label"),
            value = json.string("value"),
            lines = json.integer("lines") ?: 1,
            options = (json["options"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content },
            min = json.number("min"),
            max = json.number("max"),
            placeholder = json.string("placeholder"),
            step = json.number("step") ?: 1.0,
        )
    }

    private fun button(json: JsonObject, place: Int): CardButton? {
        val label = json.string("label") ?: return null
        val action = CardButtonAction.entries.firstOrNull { it.wire == json.string("action") } ?: return null
        val id = json.string("id")
        val target = json.string("target")
        when (action) {
            CardButtonAction.Tap -> if (id == null) return null
            CardButtonAction.Run -> if (json.string("on") == null) return null
            else -> if (target == null) return null
        }
        return CardButton(
            label = label,
            action = action,
            id = id,
            target = target,
            symbol = json.string("symbol"),
            style = CardButtonStyle.entries.firstOrNull { it.wire == json.string("style") } ?: CardButtonStyle.Plain,
            confirm = json.string("confirm"),
            place = place,
        )
    }

    // MARK: Taps (`RichComposedCardViews.swift:547-574`)

    /**
     * The card's fields as the user left them, each from its starting value;
     * a number as the schema writes it (`RichComposedCardViews.swift:577-587`).
     */
    fun fieldValues(card: ButtonCard, values: Map<String, String>): Map<String, String> =
        card.fields.associate { field ->
            val value = values[field.id] ?: field.startingValue
            field.id to if (field.input == CardFieldInput.Number) field.numberText(value) ?: value else value
        }

    /** Whether every number field holds a number the host would keep: a tap waits for it (`:513-520`). */
    fun numbersFit(card: ButtonCard, values: Map<String, String>): Boolean =
        card.fields.all { field ->
            field.input != CardFieldInput.Number || field.numberText(values[field.id] ?: field.startingValue) != null
        }

    /** The body of a tap: the card, what was tapped and the fields (`POST /boards/taps`). */
    fun tapBody(card: ButtonCard, button: String, values: Map<String, String>): JsonObject =
        buildJsonObject {
            put("card", card.json)
            put("action", button)
            put(
                "values",
                buildJsonObject { fieldValues(card, values).forEach { (key, value) -> put(key, value) } },
            )
        }

    /** The user's message about a tap: the label, and the card's title while that stays a plain message. */
    fun tapMessage(button: CardButton, card: ButtonCard): String = cardActionMessage(button.label, card.title)

    /** A field's text kept to what the host keeps of it, counted in code points. */
    fun clampText(text: String): String = cut(text, CardField.MaxTextCharacters).let {
        // `cut` also trims the end, which a user typing a space must not lose.
        if (text.codePointCount(0, text.length) <= CardField.MaxTextCharacters) text else it
    }
}
