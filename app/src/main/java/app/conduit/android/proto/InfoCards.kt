package app.conduit.android.proto

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.math.abs
import kotlin.math.roundToInt

/*
 * The information cards: stats, a chart, a forecast, a comparison and steps
 * (iOS `Cards/RichInfoCard.swift`, drawn by `RichInfoCardViews.swift`). Each
 * parser takes a card's raw JSON and keeps what the schema keeps: unknown
 * keys and invalid optional values are dropped, an invalid item of a list is
 * dropped, the list is cut to its schema length, and a card that loses what
 * it needs is dropped by the validity rule in `RichCard.swift:140-157`.
 *
 * Parsing lives here rather than in `proto/Cards.kt`; only [CardKind] and
 * the branch in `Cards.parseCard` name a new kind there.
 */

// MARK: - Stats (`RichInfoCard.swift:27-56`)

/** Big numbers with labels, most important first (`RichCard.swift:117`). */
data class StatsCard(
    override val id: Int,
    override val title: String?,
    override val live: String?,
    override val source: CardSource?,
    val stats: List<CardStat>,
) : RichCard {
    override fun withLive(live: String?) = copy(live = live)
}

data class CardStat(
    val label: String,
    val value: String,
    val detail: String?,
    val change: String?,
    val trend: CardStatTrend?,
    val tone: CardStatTone,
    /** Recent values, oldest first; fewer than two is no line. */
    val spark: List<Double>,
)

enum class CardStatTrend(val wire: String) {
    Up("up"),
    Down("down"),
    Flat("flat"),
}

enum class CardStatTone(val wire: String) {
    Good("good"),
    Bad("bad"),
    Neutral("neutral"),
}

// MARK: - Chart (`RichInfoCard.swift:58-88`)

/** The data, drawn as a native chart (`RichCard.swift:118`). */
data class ChartCard(
    override val id: Int,
    override val title: String?,
    override val live: String?,
    override val source: CardSource?,
    val chart: CardChart,
) : RichCard {
    override fun withLive(live: String?) = copy(live = live)
}

data class CardChart(
    val kind: CardChartKind,
    val labels: List<String>,
    val series: List<CardChartSeries>,
    val unit: String?,
) {
    /** A waterfall's changes, each from where the ones before it left off, to where it leaves off. */
    val runningTotals: List<Pair<Double, Double>>
        get() {
            var total = 0.0
            return series.firstOrNull()?.values.orEmpty().map { change -> total to (total + change).also { total = it } }
        }
}

enum class CardChartKind(val wire: String) {
    Line("line"),
    Bar("bar"),
    Area("area"),
    Pie("pie"),
    Stacked("stacked"),
    Donut("donut"),
    Scatter("scatter"),
    Range("range"),
    Waterfall("waterfall"),
    Histogram("histogram"),
    Combo("combo"),
    Heatmap("heatmap"),
    ;

    /** Draws one series (the plugin's `_ONE_SERIES`). */
    val isSingle: Boolean get() = this == Pie || this == Donut || this == Waterfall || this == Histogram
}

data class CardChartSeries(val name: String?, val values: List<Double>)

// MARK: - Weather (`RichInfoCard.swift:90-151`)

/** A forecast Hermes got from somewhere, never guessed (`RichCard.swift:119`). */
data class WeatherCard(
    override val id: Int,
    override val title: String?,
    override val live: String?,
    override val source: CardSource?,
    val weather: CardWeather,
) : RichCard {
    override fun withLive(live: String?) = copy(live = live)
}

data class CardWeather(
    val place: String?,
    /** C or F. */
    val unit: String,
    val now: CardWeatherNow?,
    val hours: List<CardWeatherHour>,
    val days: List<CardWeatherDay>,
)

enum class CardWeatherCondition(val wire: String) {
    Clear("clear"),
    PartlyCloudy("partly_cloudy"),
    Cloudy("cloudy"),
    Fog("fog"),
    Drizzle("drizzle"),
    Rain("rain"),
    HeavyRain("heavy_rain"),
    Thunderstorm("thunderstorm"),
    Snow("snow"),
    Sleet("sleet"),
    Wind("wind"),
}

data class CardWeatherNow(val temp: Double, val condition: CardWeatherCondition, val text: String?)

data class CardWeatherHour(
    val time: String,
    val temp: Double,
    val condition: CardWeatherCondition?,
    /** Chance of rain or snow, in percent. */
    val precip: Int?,
)

data class CardWeatherDay(
    val day: String,
    val low: Double,
    val high: Double,
    val condition: CardWeatherCondition?,
    val precip: Int?,
)

// MARK: - Comparison (`RichInfoCard.swift:153-178`)

/** Options side by side (`RichCard.swift:120`). */
data class ComparisonCard(
    override val id: Int,
    override val title: String?,
    override val live: String?,
    override val source: CardSource?,
    val options: List<CardOption>,
) : RichCard {
    override fun withLive(live: String?) = copy(live = live)
}

data class CardOption(
    val name: String,
    val summary: String?,
    val facts: List<CardOptionFact>,
    val pros: List<String>,
    val cons: List<String>,
    val recommended: Boolean,
)

data class CardOptionFact(val label: String, val value: String)

// MARK: - Steps (`RichInfoCard.swift:180-191`)

/** The steps in order, with what to have ready first (`RichCard.swift:121-122`). */
data class StepsCard(
    override val id: Int,
    override val title: String?,
    override val live: String?,
    override val source: CardSource?,
    val needs: List<String>,
    val steps: List<CardStep>,
) : RichCard {
    override fun withLive(live: String?) = copy(live = live)
}

data class CardStep(
    val text: String,
    /** Seconds, when the step waits a set time. */
    val timer: Int?,
)

// MARK: - Parsing

internal fun statsCard(
    obj: JsonObject,
    id: Int,
    title: String?,
    live: String?,
    source: CardSource?,
): StatsCard? {
    val stats = (obj["stats"] as? JsonArray)
        ?.take(6)
        ?.mapNotNull { (it as? JsonObject)?.let(::stat) }
        ?: return null
    if (stats.isEmpty()) return null
    return StatsCard(id = id, title = title, live = live, source = source, stats = stats)
}

private fun stat(obj: JsonObject): CardStat? {
    val label = obj.text("label", 40) ?: return null
    val value = obj.text("value", 24) ?: return null
    val spark = (obj["spark"] as? JsonArray)?.take(30)?.mapNotNull { element ->
        ((element as? JsonPrimitive)?.takeIf { !it.isString })
            ?.content?.toDoubleOrNull()?.takeIf { it.isFinite() }
    } ?: emptyList()
    return CardStat(
        label = label,
        value = value,
        detail = obj.text("detail", 60),
        change = obj.text("change", 16),
        trend = obj.text("trend")?.lowercase()
            ?.let { wire -> CardStatTrend.entries.firstOrNull { it.wire == wire } },
        tone = obj.text("tone")?.lowercase()
            ?.let { wire -> CardStatTone.entries.firstOrNull { it.wire == wire } }
            ?: CardStatTone.Neutral,
        // A lone value isn't a line (`RichInfoCard.swift:53-54`).
        spark = if (spark.size >= 2) spark else emptyList(),
    )
}

internal fun chartCard(
    obj: JsonObject,
    id: Int,
    title: String?,
    live: String?,
    source: CardSource?,
): ChartCard? {
    val chart = CardCharts.schema(obj["chart"])?.let(CardCharts::rules)?.let(CardCharts::model) ?: return null
    return ChartCard(id = id, title = title, live = live, source = source, chart = chart)
}

/** A chart's data, a chart card's or one inside a composed card: cleaned to the schema's sizes, then its kind's rules. */
internal object CardCharts {
    const val MaxPoints = 60
    const val MaxLabel = 24
    const val MaxValue = 1e12
    private const val MaxLines = 12

    /** Four series at most, but a heatmap's twelve rows (the plugin's `MAX_CHART_SERIES`). */
    private const val MaxSeries = 4

    /** The chart as card-schema.json cleans it; null without a kind, a label and a series. */
    fun schema(raw: JsonElement?): JsonObject? {
        val chart = raw as? JsonObject ?: return null
        val kind = chart.text("kind")?.lowercase()?.takeIf { wire -> CardChartKind.entries.any { it.wire == wire } } ?: return null
        val labels = valid(chart["labels"], MaxPoints) { element ->
            (element as? JsonPrimitive)?.takeIf { it.isString }?.content?.let(::cleanText)
                ?.takeIf { it.isNotEmpty() }?.let { JsonPrimitive(cut(it, MaxLabel)) }
        }
        val series = valid(chart["series"], MaxLines) { element ->
            val line = element as? JsonObject ?: return@valid null
            val values = valid(line["values"], MaxPoints) { value -> value.takeIf(::isValue) }
            if (values.isEmpty()) return@valid null
            buildJsonObject {
                line.text("name", 40)?.let { put("name", it) }
                put("values", JsonArray(values))
            }
        }
        if (labels.isEmpty() || series.isEmpty()) return null
        return buildJsonObject {
            put("kind", kind)
            put("labels", JsonArray(labels))
            put("series", JsonArray(series))
            chart.text("unit", 16)?.let { put("unit", it) }
        }
    }

    /** Whether [value] is a number a chart may hold. */
    fun isValue(value: JsonElement): Boolean =
        value is JsonPrimitive && !value.isString && value.content.toDoubleOrNull()?.let { abs(it) <= MaxValue } == true

    private fun valid(list: JsonElement?, max: Int, item: (JsonElement) -> JsonElement?): List<JsonElement> =
        (list as? JsonArray).orEmpty().asSequence().mapNotNull(item).take(max).toList()

    /**
     * The series that fit the labels, as many as the kind draws: one for a
     * pie, a donut, a waterfall and a histogram, never negative but for a
     * waterfall's changes; two at least for scatter and range (the plugin's
     * `_chart_rules`).
     */
    fun rules(chart: JsonObject): JsonObject? {
        val kind = kind(chart) ?: return null
        val count = (chart["labels"] as? JsonArray)?.size ?: return null
        val fitting = (chart["series"] as? JsonArray).orEmpty()
            .filter { ((it as? JsonObject)?.get("values") as? JsonArray)?.size == count }
        val series = when {
            kind == CardChartKind.Heatmap -> fitting
            kind == CardChartKind.Range -> fitting.take(2).takeIf { it.size == 2 }
            kind == CardChartKind.Scatter -> fitting.take(MaxSeries).takeIf { it.size >= 2 }
            kind == CardChartKind.Waterfall -> fitting.take(1)
            kind.isSingle -> fitting.take(1).takeIf { lines -> lines.none { line -> values(line).any { it < 0 } } }
            else -> fitting.take(MaxSeries)
        }
        if (series.isNullOrEmpty()) return null
        return JsonObject(chart + ("series" to JsonArray(series)))
    }

    /** A chart already cleaned, as it's drawn. */
    fun model(chart: JsonObject): CardChart? {
        return CardChart(
            kind = kind(chart) ?: return null,
            labels = (chart["labels"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content },
            series = (chart["series"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
                .map { CardChartSeries(name = it.string("name"), values = values(it)) },
            unit = chart.string("unit"),
        ).takeIf { drawn -> drawn.labels.isNotEmpty() && drawn.series.isNotEmpty() && drawn.series.all { it.values.size == drawn.labels.size } }
    }

    private fun kind(chart: JsonObject): CardChartKind? =
        CardChartKind.entries.firstOrNull { it.wire == chart.string("kind") }

    private fun values(line: JsonElement): List<Double> =
        ((line as? JsonObject)?.get("values") as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content?.toDoubleOrNull() }
}

internal fun weatherCard(
    obj: JsonObject,
    id: Int,
    title: String?,
    live: String?,
    source: CardSource?,
): WeatherCard? {
    // A forecast always says where it's from (`RichCard.swift:143`).
    source ?: return null
    val weather = obj.obj("weather") ?: return null
    val unit = weather.text("unit")?.uppercase()?.takeIf { it == "C" || it == "F" } ?: return null
    val now = weather.obj("now")?.let { raw ->
        val temp = raw.number("temp")?.takeIf { it in -100.0..150.0 } ?: return@let null
        val condition = condition(raw.text("condition")) ?: return@let null
        CardWeatherNow(temp = temp, condition = condition, text = raw.text("text", 60))
    }
    val hours = (weather["hours"] as? JsonArray)
        ?.take(12)
        ?.mapNotNull { element ->
            val hour = element as? JsonObject ?: return@mapNotNull null
            val time = hour.text("time", 12) ?: return@mapNotNull null
            val temp = hour.number("temp")?.takeIf { it in -100.0..150.0 } ?: return@mapNotNull null
            CardWeatherHour(
                time = time,
                temp = temp,
                condition = condition(hour.text("condition")),
                precip = percent(hour),
            )
        }
        ?: emptyList()
    val days = (weather["days"] as? JsonArray)
        ?.take(10)
        ?.mapNotNull { element ->
            val day = element as? JsonObject ?: return@mapNotNull null
            val name = day.text("day", 12) ?: return@mapNotNull null
            val low = day.number("low")?.takeIf { it in -100.0..150.0 } ?: return@mapNotNull null
            val high = day.number("high")?.takeIf { it in -100.0..150.0 } ?: return@mapNotNull null
            if (low > high) return@mapNotNull null
            CardWeatherDay(
                day = name,
                low = low,
                high = high,
                condition = condition(day.text("condition")),
                precip = percent(day),
            )
        }
        ?: emptyList()
    if (now == null && hours.isEmpty() && days.isEmpty()) return null
    return WeatherCard(
        id = id,
        title = title,
        live = live,
        source = source,
        weather = CardWeather(place = weather.text("place", 80), unit = unit, now = now, hours = hours, days = days),
    )
}

private fun condition(wire: String?): CardWeatherCondition? =
    wire?.lowercase()?.let { value -> CardWeatherCondition.entries.firstOrNull { it.wire == value } }

/** A whole percent from 0 to 100 (`RichInfoCard.swift:201-204`). */
private fun percent(obj: JsonObject): Int? =
    obj.integer("precip")?.takeIf { it in 0..100 }

internal fun comparisonCard(
    obj: JsonObject,
    id: Int,
    title: String?,
    live: String?,
    source: CardSource?,
): ComparisonCard? {
    val options = (obj["options"] as? JsonArray)
        ?.take(4)
        ?.mapNotNull { (it as? JsonObject)?.let(::option) }
        ?: return null
    if (options.size < 2) return null
    // A comparison recommends one option at most (`RichCardSchema.swift:430-438`).
    var seen = false
    val kept = options.map { option ->
        if (!option.recommended) return@map option
        if (seen) option.copy(recommended = false) else { seen = true; option }
    }
    return ComparisonCard(id = id, title = title, live = live, source = source, options = kept)
}

private fun option(obj: JsonObject): CardOption? {
    val name = obj.text("name", 60) ?: return null
    val facts = (obj["facts"] as? JsonArray)
        ?.take(6)
        ?.mapNotNull { element ->
            val fact = element as? JsonObject ?: return@mapNotNull null
            val label = fact.text("label", 30) ?: return@mapNotNull null
            val value = fact.text("value", 60) ?: return@mapNotNull null
            CardOptionFact(label = label, value = value)
        }
        ?: emptyList()
    return CardOption(
        name = name,
        summary = obj.text("summary", 160),
        facts = facts,
        pros = strings(obj["pros"], max = 80, limit = 4),
        cons = strings(obj["cons"], max = 80, limit = 4),
        recommended = obj.boolean("recommended") ?: false,
    )
}

internal fun stepsCard(
    obj: JsonObject,
    id: Int,
    title: String?,
    live: String?,
    source: CardSource?,
): StepsCard? {
    val steps = (obj["steps"] as? JsonArray)
        ?.take(20)
        ?.mapNotNull { element ->
            val step = element as? JsonObject ?: return@mapNotNull null
            val text = step.text("text", 300) ?: return@mapNotNull null
            // The schema's bounds: a second to a day.
            val timer = step.number("timer")?.roundToInt()?.takeIf { it in 1..86_400 }
            CardStep(text = text, timer = timer)
        }
        ?: return null
    if (steps.isEmpty()) return null
    return StepsCard(
        id = id,
        title = title,
        live = live,
        source = source,
        needs = strings(obj["needs"], max = 120, limit = 30),
        steps = steps,
    )
}

/** A list of clean strings, its invalid items dropped and its length cut (`RichCardSchema.swift:18-24`). */
internal fun strings(value: JsonElement?, max: Int, limit: Int): List<String> {
    val list = value as? JsonArray ?: return emptyList()
    val out = mutableListOf<String>()
    for (element in list) {
        if (out.size == limit) break
        val text = ((element as? JsonPrimitive)?.takeIf { it.isString })
            ?.content?.let(::cleanText)?.takeIf { it.isNotEmpty() } ?: continue
        out += cut(text, max)
    }
    return out
}
