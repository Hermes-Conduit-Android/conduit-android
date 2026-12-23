package app.conduit.android.proto

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The composed card (iOS `Cards/RichComposedCard.swift`, rules in
 * `RichCardSchema.swift:500-690` and card-schema.json's `sections`/`actions`).
 */
class ComposedCardsTest {

    private fun parse(vararg cards: String): List<RichCard> =
        Cards.cards(Json.parseToJsonElement("[${cards.joinToString(",")}]"))

    private fun composed(json: String): ComposedCard? = parse(json).singleOrNull() as? ComposedCard

    private fun withItems(vararg items: String, extra: String = "") =
        """{"type":"composed","title":"Plan",$extra"sections":[{"items":[${items.joinToString(",")}]}]}"""

    private fun elements(card: ComposedCard) = card.sections.flatMap { it.elements }

    // --- the card ---

    @Test
    fun `a composed card reads its sections and elements`() {
        val card = composed(
            """{"type":"composed","title":"Trip","live":"trip",
               "source":{"name":"Hermes notes"},
               "sections":[
                 {"items":[{"kind":"text","text":"Lisbon","role":"heading"},
                           {"kind":"badge","text":"Booked","tone":"good"}]},
                 {"layout":"row","more":true,"items":[{"kind":"metric","value":"72%","label":"Packed","change":"+4%"},
                           {"kind":"progress","progress":0.72,"label":"Packed"},
                           {"kind":"icon","symbol":"star.fill","tone":"accent"},
                           {"kind":"divider"}]}],
               "actions":[{"label":"Copy code","action":"copy","target":"ABC123"}]}""",
        )!!
        assertEquals("Trip", card.title)
        assertEquals("trip", card.live)
        assertEquals("Hermes notes", card.source?.name)
        assertEquals(2, card.sections.size)
        assertFalse(card.sections[0].row)
        assertTrue(card.sections[1].row)
        assertTrue(card.sections[1].more)
        val heading = card.sections[0].elements[0]
        assertEquals(CardTextRole.Heading, heading.role)
        assertEquals(CardTone.Neutral, heading.tone)
        assertEquals(CardTone.Good, card.sections[0].elements[1].tone)
        val metric = card.sections[1].elements[0]
        assertEquals("72%", metric.value)
        assertEquals("+4%", metric.change)
        assertEquals(0.72, card.sections[1].elements[1].progress!!, 0.0)
        assertEquals(CardElementKind.Divider, card.sections[1].elements[3].kind)
        assertEquals("Copy code", card.actions.single().label)
        assertEquals(CardButtonStyle.Plain, card.actions.single().style)
    }

    @Test
    fun `text defaults to body and neutral and a bad role or tone falls back`() {
        val card = composed(withItems("""{"kind":"text","text":"Hi","role":"huge","tone":"purple"}"""))!!
        val text = elements(card).single()
        assertEquals(CardTextRole.Body, text.role)
        assertEquals(CardTone.Neutral, text.tone)
    }

    @Test
    fun `an element missing what it needs is dropped and a card with none is dropped`() {
        val card = composed(
            withItems(
                """{"kind":"text"}""",
                """{"kind":"metric"}""",
                """{"kind":"icon"}""",
                """{"kind":"progress","progress":1.5}""",
                """{"kind":"image","url":"http://example.com/a.png"}""",
                """{"kind":"badge","text":"OK"}""",
            ),
        )!!
        assertEquals(listOf(CardElementKind.Badge), elements(card).map { it.kind })
        assertNull(composed(withItems("""{"kind":"text"}""")))
        assertNull(composed("""{"type":"composed","sections":[]}"""))
        assertNull(composed("""{"type":"composed"}"""))
    }

    @Test
    fun `an unknown element kind is dropped and unknown keys are ignored`() {
        val card = composed(withItems("""{"kind":"banner","text":"x"}""", """{"kind":"text","text":"y","color":"red"}"""))!!
        assertEquals("y", elements(card).single().text)
        assertFalse(card.json.toString().contains("color"))
    }

    @Test
    fun `keys another kind owns are dropped from an element`() {
        val card = composed(withItems("""{"kind":"badge","text":"Hi","value":"nope","url":"https://x.com/a.png"}"""))!!
        val badge = elements(card).single()
        assertNull(badge.value)
        assertNull(badge.url)
    }

    @Test
    fun `an image keeps only an https url`() {
        val card = composed(
            withItems(
                """{"kind":"image","url":"https://example.com/a.png","label":"A cat"}""",
                """{"kind":"image","url":"http://example.com/b.png"}""",
            ),
        )!!
        val image = elements(card).single()
        assertEquals("https://example.com/a.png", image.url)
        assertEquals("A cat", image.label)
    }

    @Test
    fun `limits are the schema's - sixteen sections of six elements and long text is cut`() {
        val long = "a".repeat(600)
        val items = (1..8).joinToString(",") { """{"kind":"text","text":"$it"}""" }
        val sections = (1..20).joinToString(",") { """{"items":[$items]}""" }
        val card = composed("""{"type":"composed","sections":[$sections]}""")!!
        assertEquals(16, card.sections.size)
        assertEquals(6, card.sections[0].elements.size)
        val cut = composed(withItems("""{"kind":"text","text":"$long"}"""))!!
        assertEquals(500, elements(cut).single().text!!.length)
    }

    @Test
    fun `a composed card is one of a set of cards`() {
        val cards = parse(
            """{"type":"callout","callout":{"text":"Hi"}}""",
            withItems("""{"kind":"text","text":"Hi"}"""),
        )
        assertTrue(cards[0] is CalloutCard)
        assertTrue(cards[1] is ComposedCard)
        assertEquals(1, cards[1].id)
    }

    @Test
    fun `a composed card arrives in a finished conduit_show row`() {
        val output = """{"ok":true,"cards":[${withItems("""{"kind":"text","text":"Hi"}""")}]}"""
        val board = Cards.boardFor(
            ToolStep(id = "t", name = "conduit_show", input = null, output = output, done = true),
        )!!
        assertTrue(board.cards.single() is ComposedCard)
    }

    @Test
    fun `a later card with the same live name takes it over`() {
        val one = withItems("""{"kind":"text","text":"a"}""", extra = """"live":"x",""")
        val cards = parse(one, one)
        assertEquals("x", cards[0].live)
        assertNull(cards[1].live)
        assertNull((cards[1] as ComposedCard).json["live"])
    }

    // --- buttons ---

    @Test
    fun `buttons need what their action needs`() {
        val card = composed(
            withItems(
                """{"kind":"button","label":"Go","action":"tap"}""",
                """{"kind":"button","label":"Go","action":"open"}""",
                """{"kind":"button","label":"Go","action":"copy"}""",
                """{"kind":"button","label":"Go","action":"send"}""",
                """{"kind":"button","label":"Go","action":"tap","id":"go"}""",
                """{"kind":"button","label":"Snooze","action":"send","target":"Snooze it"}""",
            ),
        )!!
        val buttons = elements(card).mapNotNull { it.button }
        assertEquals(listOf("go", null), buttons.map { it.id })
        assertEquals(CardButtonAction.Tap, buttons[0].action)
        assertNull(buttons[0].target)
        assertEquals("Snooze it", buttons[1].target)
    }

    @Test
    fun `a tap button's id is used once and its label is a plain message`() {
        val card = composed(
            withItems(
                """{"kind":"button","label":"Go","action":"tap","id":"go"}""",
                """{"kind":"button","label":"Go again","action":"tap","id":"go"}""",
                """{"kind":"button","label":"/stop","action":"tap","id":"stop"}""",
                """{"kind":"button","label":"Edit @file.txt","action":"tap","id":"edit"}""",
            ),
        )!!
        assertEquals(listOf("go"), elements(card).mapNotNull { it.button?.id })
    }

    @Test
    fun `a send message is never a command, a file reference or a shell line`() {
        val card = composed(
            withItems(
                """{"kind":"button","label":"A","action":"send","target":"/new"}""",
                """{"kind":"button","label":"B","action":"send","target":"!ls"}""",
                """{"kind":"button","label":"C","action":"send","target":"run `ls`"}""",
                """{"kind":"button","label":"D","action":"send","target":"see @notes.md"}""",
                """{"kind":"button","label":"E","action":"send","target":"Remind me tomorrow"}""",
            ),
        )!!
        assertEquals(listOf("E"), elements(card).mapNotNull { it.button?.label })
    }

    @Test
    fun `an open button needs a link the schema allows`() {
        val card = composed(
            withItems(
                """{"kind":"button","label":"A","action":"open","target":"https://example.com/a"}""",
                """{"kind":"button","label":"B","action":"open","target":"javascript:alert(1)"}""",
                """{"kind":"button","label":"C","action":"open","target":"https://exa mple.com"}""",
                """{"kind":"button","label":"D","action":"open","target":"tel:+15551234"}""",
                """{"kind":"button","label":"E","action":"open","target":"calshow:1"}""",
                """{"kind":"button","label":"F","action":"open","target":"http://example.com"}""",
            ),
        )!!
        val buttons = elements(card).mapNotNull { it.button }
        assertEquals(listOf("A", "D", "E"), buttons.map { it.label })
        // This phone opens the web, the dialer, Messages and Mail only.
        assertEquals(listOf(true, true, false), buttons.map { it.opensOnThisPhone })
    }

    @Test
    fun `only the first primary button stays primary`() {
        val card = composed(
            withItems(
                """{"kind":"button","label":"A","action":"copy","target":"a","style":"primary"}""",
                """{"kind":"button","label":"B","action":"copy","target":"b","style":"primary"}""",
                """{"kind":"button","label":"C","action":"copy","target":"c","style":"destructive"}""",
                extra = """"actions":[{"label":"D","action":"copy","target":"d","style":"primary"}],""",
            ),
        )!!
        val styles = elements(card).mapNotNull { it.button?.style } + card.actions.map { it.style }
        assertEquals(
            listOf(CardButtonStyle.Primary, CardButtonStyle.Plain, CardButtonStyle.Destructive, CardButtonStyle.Plain),
            styles,
        )
    }

    @Test
    fun `foot actions keep three buttons and share the card's tap ids`() {
        val card = composed(
            withItems(
                """{"kind":"button","label":"Go","action":"tap","id":"go"}""",
                extra = """"actions":[
                    {"label":"Go too","action":"tap","id":"go"},
                    {"label":"Copy","action":"copy","target":"x"},
                    {"label":"Two","action":"copy","target":"y"},
                    {"label":"Three","action":"copy","target":"z"},
                    {"label":"Four","action":"copy","target":"w"}],""",
            ),
        )!!
        // The schema keeps the first three; the duplicate tap id then goes.
        assertEquals(listOf("Copy", "Two"), card.actions.map { it.label })
    }

    @Test
    fun `a button keeps its symbol and its confirmation`() {
        val card = composed(
            withItems(
                """{"kind":"button","label":"Send","action":"tap","id":"send","symbol":"paperplane.fill",
                    "confirm":"Send to Mei?","style":"primary"}""",
            ),
        )!!
        val button = elements(card).single().button!!
        assertEquals("paperplane.fill", button.symbol)
        assertEquals("Send to Mei?", button.confirm)
    }

    // --- fields ---

    private fun field(json: String): CardField? =
        elements(composed(withItems(json)) ?: return null).singleOrNull()?.field

    @Test
    fun `each input reads its own keys`() {
        val text = field("""{"kind":"field","id":"note","input":"text","label":"Note","lines":3,"placeholder":"Why?","value":"hi","min":1,"options":["a","b"]}""")!!
        assertEquals(3, text.lines)
        assertEquals("Why?", text.placeholder)
        assertEquals("hi", text.value)
        assertNull(text.min)
        assertTrue(text.options.isEmpty())
        val number = field("""{"kind":"field","id":"n","input":"number","min":1,"max":5,"lines":4,"placeholder":"p"}""")!!
        assertEquals(1.0, number.min!!, 0.0)
        assertEquals(5.0, number.max!!, 0.0)
        assertEquals(1, number.lines)
        assertNull(number.placeholder)
    }

    @Test
    fun `a choice needs two different options and its value is one of them`() {
        assertNull(field("""{"kind":"field","id":"c","input":"choice","options":["A","a"]}"""))
        assertNull(field("""{"kind":"field","id":"c","input":"choice","options":["Only"]}"""))
        assertNull(field("""{"kind":"field","id":"c","input":"choice"}"""))
        val choice = field("""{"kind":"field","id":"c","input":"choice","options":["Red","Green","red"],"value":"GREEN"}""")!!
        assertEquals(listOf("Red", "Green"), choice.options)
        assertEquals("Green", choice.value)
        val loose = field("""{"kind":"field","id":"c","input":"choice","options":["Red","Green"],"value":"Blue"}""")!!
        assertNull(loose.value)
    }

    @Test
    fun `a toggle starts off and a bad value is dropped`() {
        val plain = field("""{"kind":"field","id":"t","input":"toggle"}""")!!
        assertEquals("off", plain.startingValue)
        assertEquals("on", field("""{"kind":"field","id":"t","input":"toggle","value":"ON"}""")!!.value)
        assertNull(field("""{"kind":"field","id":"t","input":"toggle","value":"yes"}""")!!.value)
    }

    @Test
    fun `a date holds a real day or none`() {
        assertEquals("2028-02-29", field("""{"kind":"field","id":"d","input":"date","value":"2028-02-29"}""")!!.value)
        assertEquals("2026-12-08T17:30", field("""{"kind":"field","id":"d","input":"date","value":"2026-12-08T17:30"}""")!!.value)
        assertNull(field("""{"kind":"field","id":"d","input":"date","value":"2027-02-29"}""")!!.value)
        assertNull(field("""{"kind":"field","id":"d","input":"date","value":"2026-12-08T25:00"}""")!!.value)
        assertEquals("", field("""{"kind":"field","id":"d","input":"date"}""")!!.startingValue)
        assertTrue(ComposedCards.isRealDate("2000-02-29"))
        assertFalse(ComposedCards.isRealDate("1900-02-29"))
        assertFalse(ComposedCards.isRealDate("2026-13-01"))
    }

    @Test
    fun `a number value must fit its bounds and min above max is dropped`() {
        assertEquals("3", field("""{"kind":"field","id":"n","input":"number","min":1,"max":5,"value":"3"}""")!!.value)
        assertNull(field("""{"kind":"field","id":"n","input":"number","min":1,"max":5,"value":"9"}""")!!.value)
        assertNull(field("""{"kind":"field","id":"n","input":"number","value":"abc"}""")!!.value)
        val swapped = field("""{"kind":"field","id":"n","input":"number","min":9,"max":2}""")!!
        assertNull(swapped.min)
        assertEquals(2.0, swapped.max!!, 0.0)
    }

    @Test
    fun `a number field's text reads a comma as the point and checks its range`() {
        val number = field("""{"kind":"field","id":"n","input":"number","min":0,"max":10}""")!!
        assertEquals("2.5", number.numberText(" 2,5 "))
        assertEquals("", number.numberText(""))
        assertNull(number.numberText("11"))
        assertNull(number.numberText("-1"))
        assertNull(number.numberText("1e3"))
        assertEquals("0 – 10", number.numberRange)
        assertEquals("≥ 2", CardField("n", CardFieldInput.Number, null, null, 1, emptyList(), 2.0, null, null).numberRange)
        assertEquals("≤ 2.5", CardField("n", CardFieldInput.Number, null, null, 1, emptyList(), null, 2.5, null).numberRange)
        assertEquals("123", CardField("n", CardFieldInput.Number, null, null, 1, emptyList(), null, null, null).numberRange)
    }

    @Test
    fun `a field is dropped when it asks for a secret`() {
        assertNull(field("""{"kind":"field","id":"pw","input":"text","label":"Password"}"""))
        assertNull(field("""{"kind":"field","id":"x","input":"text","label":"Your PIN"}"""))
        assertNull(field("""{"kind":"field","id":"x","input":"text","label":"ＰＩＮ"}"""))
        assertNull(field("""{"kind":"field","id":"x","input":"text","label":"pin码"}"""))
        assertNull(field("""{"kind":"field","id":"x","input":"text","placeholder":"API key"}"""))
        assertNull(field("""{"kind":"field","id":"api_token","input":"text"}"""))
        assertNull(field("""{"kind":"field","id":"x","input":"text","label":"验证码"}"""))
        assertTrue(ComposedCards.namesSecret("Recovery code"))
        assertFalse(ComposedCards.namesSecret("Pinterest board"))
        assertFalse(ComposedCards.namesSecret("Shipping note"))
        assertNotNullField("""{"kind":"field","id":"note","input":"text","label":"Spinning plan"}""")
    }

    private fun assertNotNullField(json: String) = assertTrue(field(json) != null)

    @Test
    fun `a card holds six fields with their own ids`() {
        val fields = (1..8).joinToString(",") { """{"kind":"field","id":"f$it","input":"text"}""" }
        val card = composed(
            """{"type":"composed","sections":[{"items":[$fields]}]}""",
        )!!
        // The schema keeps six elements to a section; two sections can't push past six fields.
        assertEquals(6, card.fields.size)
        val more = (1..6).joinToString(",") { """{"kind":"field","id":"g$it","input":"text"}""" }
        val two = composed(
            """{"type":"composed","sections":[{"items":[$more]},{"items":[{"kind":"field","id":"g7","input":"text"},{"kind":"field","id":"g1","input":"text"}]}]}""",
        )!!
        assertEquals(6, two.fields.size)
        assertEquals(listOf("g1", "g2", "g3", "g4", "g5", "g6"), two.fields.map { it.id })
    }

    // --- taps ---

    private val order = composed(
        """{"type":"composed","title":"Order","sections":[{"items":[
            {"kind":"field","id":"qty","input":"number","min":1,"max":9,"value":"2"},
            {"kind":"field","id":"gift","input":"toggle"},
            {"kind":"field","id":"note","input":"text"},
            {"kind":"button","label":"Order","action":"tap","id":"order"}]}]}""",
    )!!

    @Test
    fun `a tap carries the card, the button's id and the fields as the user left them`() {
        val body = ComposedCards.tapBody(order, "order", mapOf("qty" to "3,5", "note" to "Leave it"))
        assertEquals("order", (body["action"] as JsonPrimitive).content)
        val values = body["values"] as JsonObject
        assertEquals("3.5", (values["qty"] as JsonPrimitive).content)
        assertEquals("off", (values["gift"] as JsonPrimitive).content)
        assertEquals("Leave it", (values["note"] as JsonPrimitive).content)
        val card = body["card"] as JsonObject
        assertEquals("composed", (card["type"] as JsonPrimitive).content)
        assertEquals("Order", (card["title"] as JsonPrimitive).content)
    }

    @Test
    fun `fields not touched start from their starting values`() {
        val values = ComposedCards.fieldValues(order, emptyMap())
        assertEquals(mapOf("qty" to "2", "gift" to "off", "note" to ""), values)
    }

    @Test
    fun `a tap waits while a number is out of range`() {
        assertTrue(ComposedCards.numbersFit(order, emptyMap()))
        assertFalse(ComposedCards.numbersFit(order, mapOf("qty" to "10")))
        assertFalse(ComposedCards.numbersFit(order, mapOf("qty" to "x")))
        assertTrue(ComposedCards.numbersFit(order, mapOf("qty" to "")))
    }

    @Test
    fun `the message about a tap is the label and the title while that stays plain`() {
        val button = order.sections[0].elements.last().button!!
        assertEquals("Order · Order", ComposedCards.tapMessage(button, order))
        val file = composed(
            """{"type":"composed","title":"@notes.md","sections":[{"items":[{"kind":"button","label":"Go","action":"tap","id":"go"}]}]}""",
        )!!
        assertEquals("Go", ComposedCards.tapMessage(file.sections[0].elements[0].button!!, file))
    }

    @Test
    fun `a text field holds no more than the host keeps`() {
        val long = "x".repeat(2500)
        assertEquals(2000, ComposedCards.clampText(long).length)
        assertEquals("a ", ComposedCards.clampText("a "))
    }

    @Test
    fun `the card as the host hears it holds only what was kept`() {
        val card = composed(
            withItems(
                """{"kind":"button","label":"Go","action":"tap","id":"go","target":"x"}""",
                """{"kind":"text","text":"Hi","junk":1}""",
            ),
        )!!
        val written = card.json.toString()
        assertFalse(written.contains("junk"))
        assertFalse(written.contains("\"target\""))
        val again = composed(written)!!
        assertEquals(written, again.json.toString())
    }
}
