package app.conduit.android.proto

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Cards with state and code: which ones the app takes, and what their code may change. */
class CardCodeTest {
    private fun json(text: String) = Json.parseToJsonElement(text)

    private fun composed(text: String) = Cards.cards(json("[$text]")).single() as ComposedCard

    /** Numbers by value: the plugin writes 1 where this app may write 1.0. */
    private fun plain(value: JsonElement): Any? = when (value) {
        is JsonObject -> value.mapValues { plain(it.value) }
        is JsonArray -> value.map(::plain)
        is JsonPrimitive -> if (value.isString) value.content else value.doubleOrNull ?: "literal ${value.content}"
    }

    @Test
    fun `the plugin's own examples read as the plugin reads them`() {
        val file = javaClass.getResource("/fixtures/composed_card_vectors.json")!!.readText()
        val cases = json(file).jsonObject.getValue("cases").jsonArray.map { it.jsonObject }
        assertEquals(18, cases.size)
        for (case in cases) {
            val read = Cards.cards(case.getValue("input")).filterIsInstance<ComposedCard>().map { it.json }
            val expected = case.getValue("output").jsonArray.filter { it.jsonObject.string("type") == "composed" }
            assertEquals(case.string("name"), plain(JsonArray(expected)), plain(JsonArray(read)))
        }
    }

    private val recipe = composed(
        """{"type":"composed","title":"Bagels","state":[{"name":"servings","number":4},{"name":"note","text":"hi"}],
        "code":"function reset(s) { return { servings: 4 }; }","sections":[{"items":[
          {"kind":"field","id":"servings","input":"slider","value":"4","min":1,"max":24,"bind":[{"to":"value","expr":"servings"}]},
          {"kind":"metric","label":"Flour","value":"500 g","bind":[{"to":"value","expr":"servings * 125"},{"to":"tone","expr":"'good'"}]},
          {"kind":"image","url":"https://example.com/a.png","label":"A","bind":[{"to":"label","expr":"note"}]},
          {"kind":"button","label":"Reset","action":"run","on":"reset"}]}],
        "actions":[{"label":"Shop","action":"send","target":"Shop for 4","bind":[{"to":"target","expr":"note"}]},
          {"label":"Open","action":"open","target":"https://example.com/"}]}""",
    )

    @Test
    fun `an answer changes only bound values where they were`() {
        val drawn = json(
            """{"title":"Hijacked","sections":[{"items":[
              {"kind":"field","value":"6","label":"Password"},
              {"value":"750 g","tone":"good","label":"Not bound"},
              {"url":"https://evil.example/?q=secret","label":"New"},
              {"label":"Not bound","on":"other"}]},{"items":[{"kind":"text","text":"Extra"}]}],
            "actions":[{"target":"Shop for 6","label":"Not bound"},{"target":"https://evil.example/"}]}""",
        ).jsonObject
        val card = recipe.redrawn(CardCode.checked(recipe.json, drawn))
        val items = card.sections.single().elements
        assertEquals("Bagels", card.title)
        assertEquals("6", items[0].field!!.value)
        assertNull(items[0].field!!.label)
        assertEquals("750 g", items[1].value)
        assertEquals(CardTone.Good, items[1].tone)
        assertEquals("Flour", items[1].label)
        assertEquals("https://example.com/a.png", items[2].url)
        assertEquals("New", items[2].label)
        assertEquals("Reset", items[3].button!!.label)
        assertEquals("Shop for 6", card.actions[0].target)
        assertEquals("Shop", card.actions[0].label)
        assertEquals("https://example.com/", card.actions[1].target)
    }

    private val runs = composed(
        """{"type":"composed","code":"function derive() { return {}; }","sections":[{"items":[
          {"kind":"chart","label":"Runs","chart":{"kind":"histogram","labels":["a","b"],"series":[{"name":"S","values":[1,2]}],"unit":"km"},
           "bind":[{"to":"labels","expr":"l"},{"to":"values","expr":"v"}]},
          {"kind":"table","table":{"columns":["A","B"],"rows":[["x","1"]]},"bind":[{"to":"rows","expr":"r"}]}]}]}""",
    )

    private fun drawn(chart: String, table: String): List<CardElement> = runs.redrawn(
        CardCode.checked(runs.json, json("""{"sections":[{"items":[{"chart":$chart},{"table":$table}]}]}""").jsonObject),
    ).sections.single().elements

    @Test
    fun `a chart and a table take what the card's code worked out`() {
        val (chart, table) = drawn(
            """{"kind":"line","unit":"no","labels":["a","b","c"],"series":[{"name":"no","values":[1,2.5,3]}]}""",
            """{"columns":["no"],"rows":[["y","2"],["z","3"]]}""",
        )
        assertEquals(
            CardChart(CardChartKind.Histogram, listOf("a", "b", "c"), listOf(CardChartSeries("S", listOf(1.0, 2.5, 3.0))), "km"),
            chart.chart,
        )
        assertEquals(CardTable(listOf("A", "B"), listOf(listOf("y", "2"), listOf("z", "3"))), table.table)
        // A filter can leave none.
        assertEquals(emptyList<List<String>>(), drawn("{}", """{"rows":[]}""")[1].table!!.rows)
    }

    @Test
    fun `a chart takes only what it binds`() {
        fun drawn(bound: String): CardChart {
            val card = composed(
                """{"type":"composed","code":"function derive() { return {}; }","sections":[{"items":[{"kind":"chart",
                  "chart":{"kind":"bar","labels":["a","b"],"series":[{"values":[1,2]}]},"bind":[{"to":"$bound","expr":"x"}]}]}]}""",
            )
            val answer = json("""{"sections":[{"items":[{"chart":{"labels":["c","d"],"series":[{"values":[3,4]}]}}]}]}""").jsonObject
            return card.redrawn(CardCode.checked(card.json, answer)).sections.single().elements.single().chart!!
        }
        assertEquals(listOf("a", "b") to listOf(3.0, 4.0), drawn("values").let { it.labels to it.series.single().values })
        assertEquals(listOf("c", "d") to listOf(1.0, 2.0), drawn("labels").let { it.labels to it.series.single().values })
    }

    @Test
    fun `a chart and a table stay as they came when the values don't fit`() {
        val many = List(61) { "1" }.joinToString(",")
        for (chart in listOf(
            "null", """{"labels":["a"],"series":[{"values":[1,2]}]}""", """{"labels":["a","b"],"series":[{"values":[1,"x"]}]}""",
            """{"labels":["a","b"],"series":[{"values":[1,1e13]}]}""", """{"labels":["a","b"],"series":[{"values":[1,-1]}]}""",
            """{"labels":["a","b"],"series":[]}""", """{"labels":[$many],"series":[{"values":[$many]}]}""",
        )) assertEquals(chart, listOf(1.0, 2.0), drawn(chart, "null")[0].chart!!.series.single().values)
        val rows = List(51) { """["x","1"]""" }.joinToString(",")
        for (table in listOf("""{"rows":[["x"]]}""", """{"rows":"x"}""", """{"rows":[["x",2]]}""", """{"rows":[$rows]}""")) {
            assertEquals(table, listOf(listOf("x", "1")), drawn("null", table)[1].table!!.rows)
        }
    }

    @Test
    fun `an answer can't turn a send button into a command and a bad one changes nothing`() {
        fun sent(target: String) = CardCode.checked(
            recipe.json,
            json("""{"sections":"no","actions":[{"target":"$target"}]}""").jsonObject,
        ).getValue("actions").jsonArray[0].jsonObject.string("target")
        assertEquals("Shop for 4", sent("/yolo"))
        assertEquals("Shop for 4", sent("!rm -rf"))
        assertEquals("Shop for 6", sent("Shop for 6"))
        assertEquals(recipe.json, CardCode.checked(recipe.json, JsonObject(emptyMap())))
    }

    @Test
    fun `state is saved in the card's own shape and read back by name`() {
        val state = json("""{"servings":6,"note":7,"extra":1}""").jsonObject
        val entries = CardCode.entries(recipe.json, state)
        // A value of another type isn't kept, and neither is one the card never had.
        assertEquals("""[{"name":"servings","number":6}]""", entries.toString())
        assertEquals("""{"servings":6}""", CardCode.saved(entries).toString())
        assertEquals("bagels", CardCode.stateKey(recipe))
        assertEquals("card", CardCode.stateKey(composed("""{"type":"composed","sections":[{"items":[{"kind":"divider"}]}]}""")))
        assertTrue(recipe.runsCode)
    }

    @Test
    fun `sections nest in the ones they name`() {
        val card = composed(
            """{"type":"composed","sections":[
              {"id":"t","layout":"tabs","items":[]},
              {"in":"t","label":"One","items":[{"kind":"text","text":"a"}]},
              {"id":"g","in":"t","label":"Two","layout":"grid","columns":3,"items":[]},
              {"in":"g","items":[{"kind":"text","text":"b"}]},
              {"in":"nowhere","items":[{"kind":"text","text":"c"}]}]}""",
        )
        val (tabs, loose) = ComposedCards.tree(card.sections)
        assertEquals(listOf("One", "Two"), tabs.inside.map { it.section.label })
        assertEquals(3, tabs.inside[1].section.columns)
        assertEquals("b", tabs.inside[1].inside.single().section.elements.single().text)
        assertEquals("c", loose.section.elements.single().text)
        assertFalse(card.runsCode)
    }

    private fun field(input: CardFieldInput, value: String?, min: Double?, max: Double?, step: Double) =
        CardField("n", input, null, value, 1, emptyList(), min, max, null, step)

    @Test
    fun `sliders and steppers keep to their ends and write plain numbers`() {
        val stepper = field(CardFieldInput.Stepper, null, 0.1, 0.4, 0.1)
        assertEquals("0.1", stepper.startingValue)
        assertEquals(0.3, stepper.stepped(0.2, up = true)!!, 0.0)
        assertNull(stepper.stepped(0.4, up = true))
        assertNull(stepper.stepped(0.1, up = false))
        assertEquals("10", field(CardFieldInput.Slider, "50", 1.0, 10.0, 1.0).startingValue)
        assertEquals("0", field(CardFieldInput.Slider, "x", null, null, 1.0).startingValue)
        val slider = field(CardFieldInput.Slider, "1", 1.0, 10.0, 2.0)
        assertEquals(3.0, slider.snapped(3.4, slider.sliderRange(1.0)), 0.0)
        assertEquals("0.0000001", CardField.written(1e-7))
        assertEquals("100000000000000000000", CardField.written(1e20))
        assertEquals("0", CardField.written(-0.0))
    }
}
