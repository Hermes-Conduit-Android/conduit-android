package app.conduit.android.proto

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Buttons under cards that aren't composed, and where a chat's follow-ups go. */
class CardFootTest {

    private fun board(cards: String, next: String = "[]") =
        Cards.boardFor(ToolStep("t", "conduit_show", null, """{"ok":true,"cards":[$cards],"next":$next}""", true))!!

    private val callout = """{"type":"callout","title":"Day out","callout":{"text":"Sunny"}"""

    @Test fun `a card keeps the buttons the host would, under the composed rules`() {
        val foot = board(
            """$callout,"actions":[
            {"label":"Tickets","action":"open","target":"https://example.org","style":"primary","on":"go","bind":[{"to":"label","expr":"x"}]},
            {"label":"Book","action":"tap","id":"book","style":"primary"},
            {"label":"Run","action":"run","on":"go"}]}""",
        ).feet.getValue(0)
        assertEquals(listOf("Tickets", "Book"), foot.actions.map { it.label })
        assertEquals(listOf(CardButtonStyle.Primary, CardButtonStyle.Plain), foot.actions.map { it.style })
        val first = foot.json.getValue("actions").jsonArray.first().jsonObject
        assertFalse("on" in first || "bind" in first)
    }

    @Test fun `a button that can't be trusted is dropped`() {
        val board = board(
            """$callout,"actions":[
            {"label":"Page","action":"open","target":"http://example.org"},
            {"label":"Script","action":"open","target":"javascript:alert(1)"},
            {"label":"Run it","action":"send","target":"/reset"},
            {"label":"Odd","action":"delete","target":"x"}]}""",
        )
        assertTrue(board.feet.isEmpty())
    }

    @Test fun `a tap carries the whole card as the chat holds it`() {
        val foot = board("""$callout,"actions":[{"label":"Book","action":"tap","id":"book"}]}""").feet.getValue(0)
        val body = ComposedCards.tapBody(foot, "book", emptyMap())
        val card = body.getValue("card").jsonObject
        assertEquals("callout", card.getValue("type").jsonPrimitive.content)
        assertEquals("Sunny", card.getValue("callout").jsonObject.getValue("text").jsonPrimitive.content)
        assertEquals("book", body.getValue("action").jsonPrimitive.content)
        assertEquals(JsonObject(emptyMap()), body.getValue("values"))
        assertEquals("Book · Day out", ComposedCards.tapMessage(foot.actions.single(), foot))
    }

    @Test fun `a live name another card has is left off the card sent, and composed cards keep their own buttons`() {
        val button = """"actions":[{"label":"Book","action":"tap","id":"book"}]"""
        val board = board(
            """$callout,"live":"day",$button},$callout,"live":"day",$button},
            {"type":"composed",$button,"sections":[{"items":[{"kind":"text","text":"Hi"}]}]}""",
        )
        assertEquals(setOf(0, 1), board.feet.keys)
        assertTrue("live" in board.feet.getValue(0).json)
        assertFalse("live" in board.feet.getValue(1).json)
    }

    private fun message(id: String, role: Role, vararg tools: ToolStep, displayKind: String? = null) =
        ChatMessage(id = id, role = role, text = "", tools = tools.toList(), displayKind = displayKind)

    private fun show(next: String) = ToolStep(
        "t", "conduit_show", null, """{"ok":true,"cards":[$callout}],"next":$next}""", true,
    )

    @Test fun `follow-ups go under the last turn's last board until something is sent`() {
        val asked = message("u", Role.User)
        val shown = message("a", Role.Assistant, show("""["More"]"""))
        val later = message("b", Role.Assistant)
        assertEquals("a", Cards.followUpRow(listOf(asked, shown, later)))
        // A steer is part of the turn; anything else sent ends the offer.
        assertEquals("a", Cards.followUpRow(listOf(asked, shown, message("s", Role.User, displayKind = "steer"))))
        assertNull(Cards.followUpRow(listOf(asked, shown, message("n", Role.User))))
        // A later board without follow-ups means there are none to offer.
        assertNull(Cards.followUpRow(listOf(asked, shown, message("c", Role.Assistant, show("[]")))))
        assertNull(Cards.followUpRow(listOf(asked, message("a2", Role.Assistant, show("""["More"]"""), show("[]")))))
    }
}
