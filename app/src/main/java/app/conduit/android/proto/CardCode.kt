package app.conduit.android.proto

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put

/**
 * What an interactive card's code may change, and its state as the host keeps
 * it (iOS `CardCode`, `CardProgram.swift:56-265`). The runtime's answer comes
 * from the card's own code, so it's untrusted: only the values the card's
 * binds may set are taken, at the places they were, checked as any card is.
 */
object CardCode {
    private val limits = mapOf("text" to 500, "value" to 2000, "change" to 40, "label" to 80, "target" to 1000)

    /** The card as its code drew it: the card as it came, with each element's bound values from [drawn]. */
    fun checked(card: JsonObject, drawn: JsonObject): JsonObject {
        val sections = drawn["sections"] as? JsonArray
        val out = card.toMutableMap()
        (card["sections"] as? JsonArray)?.let { given ->
            out["sections"] = JsonArray(
                given.mapIndexed { place, section ->
                    val items = ((sections?.getOrNull(place) as? JsonObject)?.get("items") as? JsonArray)
                    JsonObject(section as JsonObject + ("items" to elements(section["items"], items)))
                },
            )
        }
        if ("actions" in card) out["actions"] = elements(card["actions"], drawn["actions"] as? JsonArray)
        return JsonObject(out)
    }

    private fun elements(given: JsonElement?, drawn: JsonArray?): JsonArray =
        JsonArray((given as JsonArray).mapIndexed { index, item -> element(item as JsonObject, drawn?.getOrNull(index) as? JsonObject) })

    private fun element(original: JsonObject, drawn: JsonObject?): JsonObject {
        if (drawn == null) return original
        val bound = (original["bind"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.string("to") }.toMutableSet()
        if (original.string("kind") == "field") bound += "value"
        val out = original.toMutableMap()
        for (key in bound) {
            if (key == "labels" || key == "values") {
                original.obj("chart")?.let { out["chart"] = chart(it, drawn.obj("chart"), bound) }
            } else if (key == "rows") {
                original.obj("table")?.let { out["table"] = table(it, drawn.obj("table")) }
            } else if (key == "progress") {
                drawn.number(key)?.let { out[key] = JsonPrimitive(it.coerceIn(0.0, 1.0)) }
            } else if (key == "tone") {
                drawn.string(key)?.takeIf { tone -> CardTone.entries.any { it.wire == tone } }?.let { out[key] = JsonPrimitive(it) }
            } else {
                val words = cut(cleanText(drawn.string(key) ?: continue), limits[key] ?: continue)
                if (words.isEmpty() && key != "value") continue
                // A send's message and a tap's label are the user's own words: never a command.
                val action = original.string("action")
                val spoken = key == "target" && action == "send" || key == "label" && action == "tap"
                if (spoken && !isPlainMessage(words)) continue
                out[key] = JsonPrimitive(words)
            }
        }
        return JsonObject(out)
    }

    /**
     * A chart's labels and values as the runtime worked them out, each only
     * where it's [bound]: one value for each label, or the chart as it came.
     */
    private fun chart(original: JsonObject, drawn: JsonObject?, bound: Set<String>): JsonObject {
        val labels = ((if ("labels" in bound) drawn else original)?.get("labels") as? JsonArray)
            ?.takeIf { it.size in 1..CardCharts.MaxPoints }
            ?.map { words(it, CardCharts.MaxLabel) ?: return original } ?: return original
        val lines = (if ("values" in bound) drawn else original)?.get("series") as? JsonArray ?: return original
        val series = original["series"] as? JsonArray ?: return original
        if (lines.size != series.size) return original
        val redrawn = series.mapIndexed { place, line ->
            val values = (lines[place] as? JsonObject)?.get("values") as? JsonArray
            if (values == null || values.size != labels.size || !values.all(CardCharts::isValue)) return original
            JsonObject(line as JsonObject + ("values" to values))
        }
        // The kind's own rules again: a pie takes no negative slice from its code either.
        return CardCharts.rules(JsonObject(original + mapOf("labels" to JsonArray(labels), "series" to JsonArray(redrawn)))) ?: original
    }

    /** A bound table's rows as the runtime worked them out, each as wide as the table, or the table as it came. */
    private fun table(original: JsonObject, drawn: JsonObject?): JsonObject {
        val given = (drawn?.get("rows") as? JsonArray)?.takeIf { it.size <= CardTable.MaxRows } ?: return original
        val width = (original["columns"] as? JsonArray)?.size
        val rows = given.map { row ->
            if (row !is JsonArray || row.size != width) return original
            JsonArray(row.map { words(it, CardTable.MaxCell) ?: return original })
        }
        return JsonObject(original + ("rows" to JsonArray(rows)))
    }

    private fun words(value: JsonElement, max: Int): JsonPrimitive? =
        (value as? JsonPrimitive)?.takeIf { it.isString }?.let { JsonPrimitive(cut(cleanText(it.content), max)) }

    /** What the host keeps the card's state under: its live name, else its title, else "card" (`card_state_store.card_key`). */
    fun stateKey(card: ComposedCard): String =
        listOfNotNull(card.live, card.title).firstOrNull { it.isNotBlank() }?.let { cut(cleanText(it), 80).lowercase() } ?: "card"

    /** The state the runtime answered with, in the card's own shape: `[{name, number|text|on|numbers|texts}]`. */
    fun entries(card: JsonObject, state: JsonObject): JsonArray =
        JsonArray(
            (card["state"] as? JsonArray).orEmpty().mapNotNull { raw ->
                val (name, type) = named(raw) ?: return@mapNotNull null
                val value = coerced(type, state[name]) ?: return@mapNotNull null
                buildJsonObject {
                    put("name", name)
                    put(type, value)
                }
            },
        )

    /** A state the host kept, as the runtime takes it: by name. */
    fun saved(entries: JsonElement?): JsonObject =
        JsonObject((entries as? JsonArray).orEmpty().mapNotNull { raw -> named(raw)?.let { (name, type) -> name to (raw as JsonObject).getValue(type) } }.toMap())

    /** [card] with its fields holding what the user typed in them, by field id. */
    fun withFields(card: JsonObject, values: Map<String, String>): JsonObject {
        val sections = card["sections"] as? JsonArray
        if (values.isEmpty() || sections == null) return card
        return JsonObject(
            card + ("sections" to JsonArray(
                sections.map { section ->
                    val items = ((section as JsonObject)["items"] as? JsonArray).orEmpty().map { item ->
                        val typed = (item as JsonObject).takeIf { it.string("kind") == "field" }?.string("id")?.let(values::get)
                        if (typed == null) item else JsonObject(item + ("value" to JsonPrimitive(typed)))
                    }
                    JsonObject(section + ("items" to JsonArray(items)))
                },
            )),
        )
    }

    private fun named(raw: JsonElement): Pair<String, String>? {
        val entry = raw as? JsonObject ?: return null
        return (entry.string("name") ?: return null) to (ComposedCards.stateTypes.firstOrNull { it in entry } ?: return null)
    }

    /** The runtime's own `coerce`: a value of its declared type within its limits, or null. */
    private fun coerced(type: String, value: JsonElement?): JsonElement? = when (type) {
        "number" -> value?.takeIf(::isNumber)
        "text" -> (value as? JsonPrimitive)?.takeIf { it.isString }?.let { JsonPrimitive(taken(it.content, 500)) }
        "on" -> (value as? JsonPrimitive)?.takeIf { !it.isString && it.booleanOrNull != null }
        "numbers" -> (value as? JsonArray)?.take(200)?.takeIf { it.all(::isNumber) }?.let(::JsonArray)
        "texts" -> (value as? JsonArray)?.take(100)
            ?.takeIf { list -> list.all { it is JsonPrimitive && it.isString } }
            ?.let { list -> JsonArray(list.map { JsonPrimitive(taken((it as JsonPrimitive).content, 200)) }) }
        else -> null
    }

    private fun isNumber(value: JsonElement): Boolean =
        value is JsonPrimitive && !value.isString && value.doubleOrNull?.isFinite() == true

    /** As JavaScript's slice counts, but never half a character. */
    private fun taken(text: String, max: Int): String =
        text.take(max).let { if (it.length < text.length && it.last().isHighSurrogate()) it.dropLast(1) else it }
}
