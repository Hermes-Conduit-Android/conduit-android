package app.conduit.android.ui.cards

import app.conduit.android.proto.Cards
import app.conduit.android.proto.ComposedCard
import app.conduit.android.proto.string
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A counter card's code, played by the test: a field sets the count and a run button adds one. */
internal class FakeRuntime : CardRuntimeHost {
    val posted = mutableListOf<JsonObject>()
    private val listeners = mutableMapOf<String, (CardReply) -> Unit>()
    private val counts = mutableMapOf<String, Int>()
    var silent = false

    override suspend fun prepare() = true

    override fun listen(card: String, reply: (CardReply) -> Unit) {
        listeners[card] = reply
    }

    override fun forget(card: String) {
        listeners.remove(card)
    }

    override fun post(card: String, message: JsonObject) {
        posted += message
        if (silent) return
        val event = message["event"]?.jsonObject
        val count = when {
            event == null -> (message["saved"]?.jsonObject?.get("count") ?: Json.parseToJsonElement("1")).toString().toInt()
            "value" in event -> event.string("value")!!.toInt()
            else -> counts.getValue(card) + 1
        }
        counts[card] = count
        val answer = """{"id":${message["id"]},"errors":[],"state":{"count":$count},
            "card":{"sections":[{"items":[{"value":"$count"},{"text":"Count $count"},{}]}]}}"""
        listeners[card]?.invoke(CardReply.Answer(Json.parseToJsonElement(answer).jsonObject))
    }

    fun losePage() {
        val heard = listeners.values.toList()
        listeners.clear()
        heard.forEach { it(CardReply.PageLost) }
    }
}

internal val counterCard = Cards.cards(
    Json.parseToJsonElement(
        """[{"type":"composed","title":"Counter","state":[{"name":"count","number":1}],
        "code":"function add(s) { return { count: s.count + 1 }; }","sections":[{"items":[
          {"kind":"field","id":"n","input":"stepper","value":"1","bind":[{"to":"value","expr":"count"}]},
          {"kind":"text","text":"Count 1","bind":[{"to":"text","expr":"`Count ${'$'}{count}`"}]},
          {"kind":"button","label":"Add","action":"run","on":"add"}]}]}]""",
    ),
).single() as ComposedCard

@OptIn(ExperimentalCoroutinesApi::class)
class CardProgramTest {
    private val runtime = FakeRuntime()
    private val saves = mutableListOf<JsonObject>()
    private var states: String? = """{"states":{}}"""

    private val access = CardStateAccess { body ->
        if (body == null) {
            Json.parseToJsonElement(states ?: throw IOException("offline")).jsonObject
        } else {
            saves += body
            buildJsonObject { put("ok", true) }
        }
    }

    /** Starts at once, as the app's main dispatcher does. */
    private fun TestScope.now() = this + UnconfinedTestDispatcher(testScheduler)

    private fun TestScope.program(access: CardStateAccess? = this@CardProgramTest.access) =
        CardProgram(counterCard, access, runtime, now()).also {
            it.start()
            advanceUntilIdle()
        }

    private fun CardProgram.text() = drawn?.sections?.single()?.elements?.get(1)?.text

    private fun saved(body: JsonElement) = body.jsonObject["state"].toString()

    @Test
    fun `it starts from the host's state and saves only the user's changes, once they settle`() = runTest {
        states = """{"states":{"counter":[{"name":"count","number":5}]}}"""
        val program = program()
        assertEquals("Count 5", program.text())
        assertTrue(program.running)
        assertEquals(emptyList<JsonObject>(), saves)

        program.run("sections.0.items.2")
        program.change("sections.0.items.0", "n", "8")
        assertEquals("Count 8", program.text())
        assertFalse(program.isPending("n"))
        advanceTimeBy(900)
        assertEquals(0, saves.size)
        advanceUntilIdle()
        assertEquals("""[{"name":"count","number":8}]""", saved(saves.single()))
        assertEquals("counter", saves.single().string("key"))
    }

    @Test
    fun `a state the host couldn't give is never written over`() = runTest {
        states = null
        val program = program()
        program.run("sections.0.items.2")
        advanceUntilIdle()
        program.end()
        advanceUntilIdle()
        assertEquals("Count 2", program.text())
        assertEquals(0, saves.size)
    }

    @Test
    fun `leaving saves at once, and coming back reads after that save`() = runTest {
        val hold = CompletableDeferred<Unit>()
        val order = mutableListOf<String>()
        val slow = CardStateAccess { body ->
            order += if (body == null) "read" else "save"
            if (body != null) hold.await()
            Json.parseToJsonElement("""{"states":{}}""").jsonObject
        }
        val first = program(slow)
        first.run("sections.0.items.2")
        first.end()
        val second = CardProgram(counterCard, slow, runtime, now()).also { it.start() }
        advanceUntilIdle()
        assertEquals(listOf("read", "save"), order)
        hold.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("read", "save", "read"), order)
        assertTrue(second.running)
    }

    @Test
    fun `code that takes too long stops and the card shows as it came`() = runTest {
        val program = program()
        program.run("sections.0.items.2")
        runtime.silent = true
        program.run("sections.0.items.2")
        advanceTimeBy(400)
        assertFalse(program.stopped)
        advanceUntilIdle()
        assertTrue(program.stopped)
        assertFalse(program.running)
        assertEquals("Count 1", program.text())
    }

    @Test
    fun `a lost page starts the card again where it was, but not without end`() = runTest {
        val program = program(access = null)
        program.run("sections.0.items.2")
        repeat(6) {
            runtime.losePage()
            advanceUntilIdle()
            assertEquals("Count 2", program.text())
        }
        runtime.losePage()
        advanceUntilIdle()
        assertTrue(program.stopped)
    }

    @Test
    fun `an answer without a card draws nothing`() = runTest {
        runtime.silent = true
        val program = CardProgram(counterCard, null, runtime, now())
        program.start()
        advanceTimeBy(100)
        assertNull(program.drawn)
        program.end()
        advanceUntilIdle()
        assertFalse(program.stopped)
        assertEquals(1, runtime.posted.size)
    }
}
