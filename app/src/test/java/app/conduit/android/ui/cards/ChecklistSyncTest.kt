package app.conduit.android.ui.cards

import app.conduit.android.net.DashboardHttpException
import app.conduit.android.proto.CardChecklistItem
import app.conduit.android.proto.ChecklistCard
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChecklistSyncTest {
    private val card = ChecklistCard(
        0, "Packing", null, null,
        listOf(CardChecklistItem("Socks", null), CardChecklistItem("Passport", null)),
    )
    private val bodies = mutableListOf<JsonObject?>()
    private val failures = mutableListOf<Throwable>()

    @After fun reset() = CardTicks.checklists.clear()

    private fun ticks(json: String) = Json.parseToJsonElement("""{"ticks":$json}""").jsonObject

    private fun TestScope.sync(
        chat: String = "c1",
        scope: CoroutineScope = CoroutineScope(UnconfinedTestDispatcher(testScheduler)),
        answer: suspend (JsonObject?) -> JsonObject?,
    ) = ChecklistSync({ chat }, scope, { bodies += it; answer(it) }, { failures += it })

    private fun ChecklistSync.shown() = CardTicks.checklists[key(card)].orEmpty()

    @Test fun `the host's ticks are drawn, each chat with its own`() = runTest {
        val one = sync { ticks("""{"packing":["Socks"]}""") }
        one.read()
        assertEquals(setOf("socks"), one.shown())
        assertEquals(emptySet<String>(), sync(chat = "c2") { null }.shown())
    }

    @Test fun `a tick is sent as one change`() = runTest {
        sync { ticks("""{"packing":["Socks","Passport"]}""") }.run {
            toggle(card, "Socks")
            assertEquals(setOf("socks", "passport"), shown())
        }
        assertEquals(
            """{"key":"packing","title":"Packing","items":["Socks","Passport"],"change":{"item":"Socks","ticked":true}}""",
            bodies.single().toString(),
        )
    }

    @Test fun `an answer never undoes a newer tap still on its way`() = runTest {
        val first = CompletableDeferred<JsonObject>()
        val second = CompletableDeferred<JsonObject>()
        val answers = ArrayDeque(listOf(first, second))
        val sync = sync { answers.removeFirst().await() }
        sync.toggle(card, "Socks")
        sync.toggle(card, "Passport")
        first.complete(ticks("""{"packing":["Socks"]}"""))
        assertEquals(setOf("socks", "passport"), sync.shown())
        second.complete(ticks("""{"packing":["Socks","Passport"]}"""))
        assertEquals(setOf("socks", "passport"), sync.shown())
    }

    @Test fun `a refused save puts the item back and says so`() = runTest {
        val sync = sync { throw DashboardHttpException(503, "") }
        sync.toggle(card, "Socks")
        assertEquals(emptySet<String>(), sync.shown())
        assertEquals(1, failures.size)
    }

    @Test fun `a plugin without the route keeps ticks on this phone`() = runTest {
        val sync = sync { throw DashboardHttpException(404, "") }
        sync.toggle(card, "Socks")
        assertEquals(setOf("socks"), sync.shown())
        assertEquals(0, failures.size)
    }

    @Test fun `a tick made just before leaving the chat is still saved`() = runTest {
        val gate = CompletableDeferred<Unit>()
        var saved = 0
        val scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler))
        val sync = sync(scope = scope) { gate.await(); saved++; null }
        sync.toggle(card, "Socks")
        sync.toggle(card, "Passport")
        scope.cancel()
        gate.complete(Unit)
        assertEquals(2, saved)
    }
}
