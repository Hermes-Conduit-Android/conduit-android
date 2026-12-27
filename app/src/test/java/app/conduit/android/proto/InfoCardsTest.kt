package app.conduit.android.proto

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Plan 2 Task 2.6 slice B: the information cards (iOS
 * `Cards/RichInfoCard.swift`, the rules in `RichCardSchema.swift` and the
 * validity in `RichCard.swift:140-157`).
 */
class InfoCardsTest {

    private fun parse(vararg cards: String): List<RichCard> =
        Cards.cards(Json.parseToJsonElement("[${cards.joinToString(",")}]"))

    private fun card(json: String): RichCard = parse(json).single()

    // --- stats ---

    @Test
    fun `stats card reads its numbers trends and spark`() {
        val card = card(
            """
            {"type":"stats","title":"Today","source":{"name":"Health","url":"https://example.test/health"},
             "stats":[
              {"label":"Steps","value":"8,412","detail":"of 10,000","change":"+3.2%","trend":"UP",
               "tone":"good","spark":[-1,2,4.5]},
              {"label":"Water","value":"1.2 L"},
              {"label":"Bad"}]}
            """.trimIndent(),
        ) as StatsCard
        assertEquals("Today", card.title)
        assertEquals("Health", card.source!!.name)
        assertEquals(2, card.stats.size)
        val steps = card.stats[0]
        assertEquals("Steps", steps.label)
        assertEquals("8,412", steps.value)
        assertEquals("of 10,000", steps.detail)
        assertEquals("+3.2%", steps.change)
        assertEquals(CardStatTrend.Up, steps.trend)
        assertEquals(CardStatTone.Good, steps.tone)
        assertEquals(listOf(-1.0, 2.0, 4.5), steps.spark)
        // A tone or trend left out reads neutral, and a lone spark isn't a line.
        assertEquals(CardStatTone.Neutral, card.stats[1].tone)
        assertNull(card.stats[1].trend)
        assertEquals(emptyList<Double>(), card.stats[1].spark)
    }

    @Test
    fun `a stats card with no usable stat is dropped and keeps six`() {
        assertNull(Cards.boardFor(tool("""{"ok":true,"cards":[{"type":"stats","stats":[{"label":"No value"}]}]}""")))
        val stats = card(
            """{"type":"stats","stats":[
              {"label":"1","value":"a"},{"label":"2","value":"b"},{"label":"3","value":"c"},
              {"label":"4","value":"d"},{"label":"5","value":"e"},{"label":"6","value":"f"},
              {"label":"7","value":"g"}]}""",
        ) as StatsCard
        assertEquals(6, stats.stats.size)
        assertEquals("6", stats.stats.last().label)
        // A number where a string belongs isn't a value.
        assertNull(Cards.boardFor(tool("""{"ok":true,"cards":[{"type":"stats","stats":[{"label":1,"value":"x"}]}]}""")))
    }

    // --- chart ---

    @Test
    fun `chart card keeps the series that fit its labels`() {
        val card = card(
            """
            {"type":"chart","title":"Sales","chart":{"kind":"bar","labels":["Q1","Q2"],
             "series":[{"name":"2025","values":[1,2]},{"name":"2024","values":[3]},{"values":[4,5]}],
             "unit":"%"}}
            """.trimIndent(),
        ) as ChartCard
        assertEquals(CardChartKind.Bar, card.chart.kind)
        assertEquals(listOf("Q1", "Q2"), card.chart.labels)
        assertEquals(2, card.chart.series.size)
        assertEquals("2025", card.chart.series[0].name)
        assertNull(card.chart.series[1].name)
        assertEquals(listOf(4.0, 5.0), card.chart.series[1].values)
        assertEquals("%", card.chart.unit)
    }

    @Test
    fun `a pie keeps one series and refuses a negative one`() {
        val pie = card(
            """{"type":"chart","chart":{"kind":"PIE","labels":["A","B"],
             "series":[{"values":[1,2]},{"values":[3,4]}]}}""",
        ) as ChartCard
        assertEquals(CardChartKind.Pie, pie.chart.kind)
        assertEquals(1, pie.chart.series.size)
        assertEquals(listOf(1.0, 2.0), pie.chart.series.single().values)
        assertNull(
            Cards.boardFor(
                tool("""{"ok":true,"cards":[{"type":"chart","chart":{"kind":"pie","labels":["A"],"series":[{"values":[-1]}]}}]}"""),
            ),
        )
    }

    @Test
    fun `a chart needs a known kind labels and a series`() {
        assertNull(Cards.boardFor(tool("""{"ok":true,"cards":[{"type":"chart","chart":{"kind":"gauge","labels":["A"],"series":[{"values":[1]}]}}]}""")))
        assertNull(Cards.boardFor(tool("""{"ok":true,"cards":[{"type":"chart","chart":{"kind":"line","labels":[],"series":[{"values":[1]}]}}]}""")))
        assertNull(Cards.boardFor(tool("""{"ok":true,"cards":[{"type":"chart","chart":{"kind":"line","labels":["A"],"series":[]}}]}""")))
    }

    @Test
    fun `each chart kind keeps the series it draws`() {
        fun series(kind: String, vararg lines: String): Int? = parse(
            """{"type":"chart","chart":{"kind":"$kind","labels":["a","b"],"series":[${lines.joinToString(",") { """{"values":$it}""" }}]}}""",
        ).firstOrNull()?.let { (it as ChartCard).chart.series.size }
        val five = Array(5) { "[1,2]" }
        for (kind in listOf("line", "bar", "area", "stacked", "combo", "scatter")) assertEquals(kind, 4, series(kind, *five))
        for (kind in listOf("pie", "donut", "waterfall", "histogram")) assertEquals(kind, 1, series(kind, *five))
        assertEquals(2, series("range", *five))
        assertEquals(5, series("heatmap", *five))
        // Two measures, or a low and a high, need two series that fit the labels.
        assertNull(series("scatter", "[1,2]"))
        assertNull(series("range", "[1,2]", "[3]"))
        // Only a waterfall's changes and a plot's values go below zero.
        for (kind in listOf("pie", "donut", "histogram")) assertNull(kind, series(kind, "[1,-2]"))
        assertEquals(1, series("waterfall", "[5,-2]"))
    }

    @Test
    fun `a chart holds sixty labels`() {
        val labels = List(61) { "\"$it\"" }.joinToString(",")
        val values = List(61) { "$it" }.joinToString(",")
        val chart = (card("""{"type":"chart","chart":{"kind":"line","labels":[$labels],"series":[{"values":[$values]}]}}""") as ChartCard).chart
        assertEquals(60, chart.labels.size)
        assertEquals(59.0, chart.series.single().values.last(), 0.0)
    }

    @Test
    fun `a waterfall goes on from each change`() {
        val chart = CardChart(CardChartKind.Waterfall, listOf("a", "b", "c"), listOf(CardChartSeries(null, listOf(5.0, -2.0, 4.0))), null)
        assertEquals(listOf(0.0 to 5.0, 5.0 to 3.0, 3.0 to 7.0), chart.runningTotals)
    }

    // --- weather ---

    @Test
    fun `weather card reads now hours and days`() {
        val card = card(
            """
            {"type":"weather","title":"London","source":{"name":"Open-Meteo"},
             "weather":{"place":"London","unit":"C",
              "now":{"temp":18.6,"condition":"partly_cloudy","text":"Feels like 17"},
              "hours":[{"time":"15:00","temp":19,"condition":"rain","precip":40},{"time":"16:00","temp":18}],
              "days":[{"day":"Today","low":12,"high":20,"condition":"clear","precip":0},
                      {"day":"Tomorrow","low":21,"high":15}]}}
            """.trimIndent(),
        ) as WeatherCard
        assertEquals("London", card.weather.place)
        assertEquals("C", card.weather.unit)
        val now = card.weather.now!!
        assertEquals(18.6, now.temp, 0.0)
        assertEquals(CardWeatherCondition.PartlyCloudy, now.condition)
        assertEquals("Feels like 17", now.text)
        assertEquals(2, card.weather.hours.size)
        assertEquals(CardWeatherCondition.Rain, card.weather.hours[0].condition)
        assertEquals(40, card.weather.hours[0].precip)
        assertNull(card.weather.hours[1].condition)
        // A day whose low is above its high is dropped.
        assertEquals(1, card.weather.days.size)
        assertEquals("Today", card.weather.days.single().day)
    }

    @Test
    fun `weather needs a source and something to show`() {
        assertNull(
            Cards.boardFor(tool("""{"ok":true,"cards":[{"type":"weather","weather":{"unit":"C","now":{"temp":3,"condition":"clear"}}}]}""")),
        )
        assertNull(
            Cards.boardFor(
                tool("""{"ok":true,"cards":[{"type":"weather","source":{"name":"Site"},"weather":{"unit":"C"}}]}"""),
            ),
        )
        // An unusable condition isn't a forecast now; an hour is still one.
        val card = card(
            """{"type":"weather","source":{"name":"Site"},"weather":{"unit":"F",
             "now":{"temp":3,"condition":"hail"},"hours":[{"time":"9","temp":4}]}}""",
        ) as WeatherCard
        assertNull(card.weather.now)
        assertEquals(1, card.weather.hours.size)
    }

    // --- comparison ---

    @Test
    fun `comparison card reads options and recommends one`() {
        val card = card(
            """
            {"type":"comparison","source":{"name":"Reviews"},"options":[
             {"name":"A","summary":"The quiet one","facts":[{"label":"Price","value":"$10"}],
              "pros":["Quiet"],"cons":["Heavy"],"recommended":true},
             {"name":"B","recommended":true},
             {"summary":"No name"}]}
            """.trimIndent(),
        ) as ComparisonCard
        assertEquals(2, card.options.size)
        val first = card.options[0]
        assertEquals("A", first.name)
        assertEquals("The quiet one", first.summary)
        assertEquals("$10", first.facts.single().value)
        assertEquals(listOf("Quiet"), first.pros)
        assertEquals(listOf("Heavy"), first.cons)
        // Only the first recommended option keeps its badge.
        assertFalse(card.options[1].recommended)
        assertTrue(first.recommended)
    }

    @Test
    fun `a comparison needs two options`() {
        assertNull(Cards.boardFor(tool("""{"ok":true,"cards":[{"type":"comparison","options":[{"name":"Only"}]}]}""")))
    }

    // --- steps ---

    @Test
    fun `steps card reads needs and timers`() {
        val card = card(
            """
            {"type":"steps","title":"Risotto","needs":["Rice","Stock"],
             "steps":[{"text":"Toast the rice"},{"text":"Simmer","timer":600.4},
                      {"text":"Too long","timer":86401},{"text":"Zero","timer":0}]}
            """.trimIndent(),
        ) as StepsCard
        assertEquals(listOf("Rice", "Stock"), card.needs)
        assertEquals(4, card.steps.size)
        assertNull(card.steps[0].timer)
        assertEquals(600, card.steps[1].timer)
        assertNull(card.steps[2].timer)
        assertNull(card.steps[3].timer)
    }

    @Test
    fun `a steps card needs a step with text`() {
        assertNull(Cards.boardFor(tool("""{"ok":true,"cards":[{"type":"steps","steps":[]}]}""")))
        assertNull(Cards.boardFor(tool("""{"ok":true,"cards":[{"type":"steps","steps":[{"timer":60}]}]}""")))
    }

    private fun tool(output: String) =
        ToolStep(id = "tool-1", name = "conduit_show", input = null, output = output, done = true)
}
