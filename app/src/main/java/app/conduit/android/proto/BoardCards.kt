package app.conduit.android.proto

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.text.Collator
import kotlin.math.abs

/*
 * The board kinds: a table, a timeline, a checklist, a list and progress
 * (iOS `Cards/RichBoardCard.swift`, drawn by `RichBoardCardViews.swift`;
 * checklist keys follow `RichChecklistMemory.swift:145-156`).
 *
 * The table reads its cells the way the schema prepares them before
 * normalizing (`RichCardSchema.swift:177-208`): a blank or non-text cell
 * becomes U+2013, a number its digits, so every row keeps its columns.
 */

// MARK: - Table (`RichBoardCard.swift:13-138`)

/** Data in rows and columns, sorted by any column (`RichCard.swift:126`). */
data class TableCard(
    override val id: Int,
    override val title: String?,
    override val live: String?,
    override val source: CardSource?,
    val table: CardTable,
) : RichCard {
    override fun withLive(live: String?) = copy(live = live)
}

data class CardTable(
    val columns: List<String>,
    /** Each row has one cell per column (the schema's rules). */
    val rows: List<List<String>>,
) {
    /** Whether a column reads as numbers: every cell that isn't blank does. */
    fun isNumeric(column: Int): Boolean {
        if (column !in columns.indices) return false
        val cells = rows.map { it[column] }.filter { it != blankCell }
        return cells.isNotEmpty() && cells.all { sortNumber(it) != null }
    }

    /**
     * The rows sorted by a column: numbers by value in a numeric column,
     * text by the user's language otherwise, blanks last either way
     * (`RichBoardCard.swift:118-137`).
     */
    fun sorted(by: Int, ascending: Boolean): List<List<String>> {
        // A sort kept from another table can name a column this one lacks.
        if (by !in columns.indices) return rows
        val numeric = isNumeric(by)
        val blanks = rows.filter { it[by] == blankCell }
        val filled = rows.filter { it[by] != blankCell }
        val collator = Collator.getInstance()
        val ordered = filled.withIndex().sortedWith { left, right ->
            val a = left.value[by]
            val b = right.value[by]
            val order = if (numeric) {
                val x = sortNumber(a)
                val y = sortNumber(b)
                if (x != null && y != null) x.compareTo(y) else collator.compare(a, b)
            } else {
                collator.compare(a, b)
            }
            // Equal cells keep the order Hermes gave.
            when {
                order == 0 -> left.index.compareTo(right.index)
                ascending -> order
                else -> -order
            }
        }.map { it.value }
        return ordered + blanks
    }

    companion object {
        /** What a table cell with nothing in it reads as (`RichCardSchema.swift:177-178`). */
        const val blankCell = "\u2013"

        /**
         * A cell read as a number to sort by: one that starts the cell (after
         * a sign or a currency) and is the cell's only number, whatever unit
         * is after it ("$1.2M" reads as 1.2 million, "4.5%" as 4.5, "1,250 kg"
         * as 1250). A letter before it ("Nov 3") or another number after it
         * ("2026-11-03") makes the cell text. Null for text.
         */
        fun sortNumber(cell: String): Double? {
            val first = cell.indexOfFirst { it in '0'..'9' }
            if (first < 0) return null
            val before = cell.substring(0, first)
            if (before.any { it.isLetter() }) return null
            var token = ""
            var index = first
            while (index < cell.length) {
                val c = cell[index]
                if (c !in '0'..'9' && c != '.' && c != ',') break
                token += c
                index += 1
            }
            // A sign or accounting brackets anywhere before it: "-4.5", "-$4.5M", "($4.5M)".
            val sign = if (before.any { it == '-' || it == '\u2212' || it == '(' }) "-" else ""
            val digits = plainDigits(token) ?: return null
            var value = (sign + digits).toDoubleOrNull() ?: return null
            val rest = cell.substring(index)
            if (rest.any { it in '0'..'9' }) return null
            // A multiplier only right after the number, as a word of its own
            // ("1.2M", "950K", never "5 m" or "3 kg"), or as a size's prefix
            // ("900KB", "2MB", "512GB", "3TB").
            if (rest.isNotEmpty()) {
                val letter = rest.first().uppercase()
                val alone = rest.length == 1 || !rest[1].isLetter()
                val size = rest.length >= 2 && (rest[1] == 'B' || rest[1] == 'b') &&
                    (rest.length == 2 || !rest[2].isLetter())
                when (letter) {
                    "K" -> if (alone || size) value *= 1e3
                    "M" -> if (alone || size) value *= 1e6
                    "B" -> if (alone) value *= 1e9
                    "G" -> if (size) value *= 1e9
                    "T" -> if (alone || size) value *= 1e12
                }
            }
            return value
        }

        /**
         * A number's digits with "." as its decimal point, either way it was
         * written: "1,250.5" and "1.250,5" are both 1250.5, "980,00" is 980,
         * "1.250.000" is a million and a quarter. A lone "." stays a decimal
         * point ("1.250" is 1.25).
         */
        fun plainDigits(token: String): String? {
            var text = token
            // A sentence's full stop or comma after it isn't part of it.
            while (text.isNotEmpty() && (text.last() == '.' || text.last() == ',')) text = text.dropLast(1)
            if (text.isEmpty()) return null
            val dots = text.count { it == '.' }
            val commas = text.count { it == ',' }
            val decimal: Char? = if (text.contains('.') && text.contains(',')) {
                if (text.lastIndexOf('.') > text.lastIndexOf(',')) '.' else ','
            } else if (commas == 1) {
                // "1,250" groups thousands; "980,00" and "4,5" have a decimal comma.
                if (text.substringAfterLast(',').length == 3) null else ','
            } else if (dots == 1) {
                '.'
            } else {
                null
            }
            val digits = StringBuilder()
            for (c in text) {
                if (c == decimal) digits.append('.') else if (c in '0'..'9') digits.append(c)
            }
            return digits.toString().ifEmpty { null }
        }

        /** A cell as the schema prepares it: text, a number's digits, or a blank (`RichCardSchema.swift:197-208`). */
        private fun cell(value: JsonElement?, max: Int): String {
            val primitive = value as? JsonPrimitive ?: return blankCell
            if (primitive.isString) {
                val text = cleanText(primitive.content)
                return if (text.isEmpty()) blankCell else cut(text, max)
            }
            val number = primitive.content.toDoubleOrNull() ?: return blankCell
            if (!number.isFinite() || abs(number) >= 1e15) return blankCell
            val text = if (number == kotlin.math.floor(number)) {
                number.toLong().toString()
            } else {
                number.toString()
            }
            return cut(text, max)
        }

        internal const val MaxRows = 50
        internal const val MaxCell = 80
        private const val MaxColumns = 6

        /** The table as card-schema.json cleans it, its cells made text; null without columns or a list of rows. */
        internal fun schema(raw: JsonElement?): JsonObject? {
            val table = raw as? JsonObject ?: return null
            val columns = (table["columns"] as? JsonArray).orEmpty().take(MaxColumns).map { cell(it, 40) }
            val rows = (table["rows"] as? JsonArray ?: return null)
                .filterIsInstance<JsonArray>().filter { it.isNotEmpty() }.take(MaxRows)
                .map { row -> row.take(MaxColumns).map { cell(it, MaxCell) } }
            return if (columns.isEmpty()) null else json(columns, rows)
        }

        /** The rows with one cell per column; null with none, unless [allowsNone] (the plugin's `_table_rules`). */
        internal fun rules(table: JsonObject, allowsNone: Boolean = false): JsonObject? {
            val width = (table["columns"] as? JsonArray)?.size ?: return null
            val rows = (table["rows"] as? JsonArray).orEmpty().filter { (it as? JsonArray)?.size == width }
            return if (rows.isEmpty() && !allowsNone) null else JsonObject(table + ("rows" to JsonArray(rows)))
        }

        /** A table already cleaned, as it's drawn. One its card's code left no rows keeps its columns. */
        internal fun model(table: JsonObject): CardTable? {
            val columns = texts(table["columns"])
            val rows = (table["rows"] as? JsonArray).orEmpty().map(::texts)
            return CardTable(columns, rows).takeIf { columns.isNotEmpty() && rows.all { it.size == columns.size } }
        }

        private fun json(columns: List<String>, rows: List<List<String>>): JsonObject = buildJsonObject {
            put("columns", JsonArray(columns.map(::JsonPrimitive)))
            put("rows", JsonArray(rows.map { row -> JsonArray(row.map(::JsonPrimitive)) }))
        }

        private fun texts(list: JsonElement?): List<String> =
            (list as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }
    }
}

// MARK: - Timeline (`RichBoardCard.swift:140-165`)

/** The days or phases in order, each with its stops (`RichCard.swift:127`). */
data class TimelineCard(
    override val id: Int,
    override val title: String?,
    override val live: String?,
    override val source: CardSource?,
    val timeline: List<CardTimelineDay>,
) : RichCard {
    override fun withLive(live: String?) = copy(live = live)
}

data class CardTimelineDay(val label: String, val title: String?, val stops: List<CardTimelineStop>)

data class CardTimelineStop(
    val time: String?,
    val text: String,
    /** A name and area a map can find. */
    val place: String?,
    val note: String?,
)

// MARK: - Checklist (`RichBoardCard.swift:167-176`, `RichChecklistMemory.swift:145-156`)

/** Things to tick off (`RichCard.swift:128`). */
data class ChecklistCard(
    override val id: Int,
    override val title: String?,
    override val live: String?,
    override val source: CardSource?,
    val checklist: List<CardChecklistItem>,
) : RichCard {
    override fun withLive(live: String?) = copy(live = live)
}

data class CardChecklistItem(val text: String, val group: String?)

/** The key a checklist's ticks are kept under (`RichChecklistMemory.swift:145-156`). */
object ChecklistKey {
    /** Its live name, else its title, else "checklist", lowercased. */
    fun of(card: RichCard): String {
        for (name in listOf(card.live, card.title)) {
            if (name != null) {
                val clean = cleanText(name)
                if (clean.isNotEmpty()) return cut(clean, 80).lowercase()
            }
        }
        return "checklist"
    }
}

// MARK: - List (`RichBoardCard.swift:178-203`)

/** The things, best or first first (`RichCard.swift:129-130`). */
data class ListCard(
    override val id: Int,
    override val title: String?,
    override val live: String?,
    override val source: CardSource?,
    val list: List<CardListItem>,
    /** True to number the items as a ranking (`RichCard.swift:130`). */
    val ranked: Boolean,
) : RichCard {
    override fun withLive(live: String?) = copy(live = live)
}

data class CardListItem(
    val title: String,
    val detail: String?,
    val value: String?,
    val url: String?,
    val photo: CardListPhoto?,
)

data class CardListPhoto(val url: String, val source: String)

// MARK: - Progress (`RichBoardCard.swift:205-222`)

/** Goals and how far along each is (`RichCard.swift:131`). */
data class ProgressCard(
    override val id: Int,
    override val title: String?,
    override val live: String?,
    override val source: CardSource?,
    val progress: List<CardProgress>,
) : RichCard {
    override fun withLive(live: String?) = copy(live = live)
}

data class CardProgress(val label: String, val value: Double, val goal: Double, val unit: String?) {
    /** How far along, from 0 to 1 (a goal passed is full). */
    val fraction: Double get() = minOf(value / goal, 1.0)
}

// MARK: - Parsing

internal fun tableCard(
    obj: JsonObject,
    id: Int,
    title: String?,
    live: String?,
    source: CardSource?,
): TableCard? {
    val table = CardTable.schema(obj["table"])?.let { CardTable.rules(it) }?.let(CardTable::model) ?: return null
    return TableCard(id = id, title = title, live = live, source = source, table = table)
}

internal fun timelineCard(
    obj: JsonObject,
    id: Int,
    title: String?,
    live: String?,
    source: CardSource?,
): TimelineCard? {
    val timeline = (obj["timeline"] as? JsonArray)
        ?.take(14)
        ?.mapNotNull { element ->
            val day = element as? JsonObject ?: return@mapNotNull null
            val label = day.text("label", 40) ?: return@mapNotNull null
            val stops = (day["stops"] as? JsonArray)
                ?.take(12)
                ?.mapNotNull { stopElement ->
                    val stop = stopElement as? JsonObject ?: return@mapNotNull null
                    val text = stop.text("text", 200) ?: return@mapNotNull null
                    CardTimelineStop(
                        time = stop.text("time", 16),
                        text = text,
                        place = stop.text("place", 120),
                        note = stop.text("note", 200),
                    )
                }
                ?: emptyList()
            if (stops.isEmpty()) return@mapNotNull null
            CardTimelineDay(label = label, title = day.text("title", 80), stops = stops)
        }
        ?: return null
    if (timeline.isEmpty()) return null
    return TimelineCard(id = id, title = title, live = live, source = source, timeline = timeline)
}

internal fun checklistCard(
    obj: JsonObject,
    id: Int,
    title: String?,
    live: String?,
    source: CardSource?,
): ChecklistCard? {
    val seen = mutableSetOf<String>()
    val checklist = (obj["checklist"] as? JsonArray)
        ?.take(40)
        ?.mapNotNull { element ->
            val item = element as? JsonObject ?: return@mapNotNull null
            val text = item.text("text", 120) ?: return@mapNotNull null
            // One item per text, the first kept (`RichCardSchema.swift:471-475`).
            if (!seen.add(text.lowercase())) return@mapNotNull null
            CardChecklistItem(text = text, group = item.text("group", 40))
        }
        ?: return null
    if (checklist.isEmpty()) return null
    return ChecklistCard(id = id, title = title, live = live, source = source, checklist = checklist)
}

internal fun listCard(
    obj: JsonObject,
    id: Int,
    title: String?,
    live: String?,
    source: CardSource?,
): ListCard? {
    val list = (obj["list"] as? JsonArray)
        ?.take(20)
        ?.mapNotNull { element ->
            val item = element as? JsonObject ?: return@mapNotNull null
            val itemTitle = item.text("title", 80) ?: return@mapNotNull null
            CardListItem(
                title = itemTitle,
                detail = item.text("detail", 160),
                value = item.text("value", 24),
                url = item.webUrl("url"),
                photo = listPhoto(item.obj("photo")),
            )
        }
        ?: return null
    if (list.isEmpty()) return null
    return ListCard(
        id = id,
        title = title,
        live = live,
        source = source,
        list = list,
        ranked = obj.boolean("ranked") ?: false,
    )
}

/** A list item's photo needs an https url and a source (`RichBoardCard.swift:196-201`). */
private fun listPhoto(obj: JsonObject?): CardListPhoto? {
    obj ?: return null
    val url = obj.webUrl("url") ?: return null
    if (!url.lowercase().startsWith("https://")) return null
    val source = obj.text("source", 40) ?: return null
    return CardListPhoto(url = url, source = source)
}

internal fun progressCard(
    obj: JsonObject,
    id: Int,
    title: String?,
    live: String?,
    source: CardSource?,
): ProgressCard? {
    val progress = (obj["progress"] as? JsonArray)
        ?.take(6)
        ?.mapNotNull { element ->
            val item = element as? JsonObject ?: return@mapNotNull null
            val label = item.text("label", 40) ?: return@mapNotNull null
            val value = item.number("value")?.takeIf { it in 0.0..1e12 } ?: return@mapNotNull null
            val goal = item.number("goal")?.takeIf { it > 0 && it <= 1e12 } ?: return@mapNotNull null
            CardProgress(label = label, value = value, goal = goal, unit = item.text("unit", 16))
        }
        ?: return null
    if (progress.isEmpty()) return null
    return ProgressCard(id = id, title = title, live = live, source = source, progress = progress)
}
