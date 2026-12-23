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

    @After fun reset() {
        CardTicks.checklists.clear()
        ChecklistSync.forgetChats()
    }

    private fun ticks(json: String) = Json.parseToJsonElement("""{"ticks":$json}""").jsonObject

    private fun TestScope.sync(
        chat: String = "c1",
        scope: CoroutineScope = CoroutineScope(UnconfinedTestDispatcher(testScheduler)),
        answer: suspend (JsonObject?) -> JsonObject?,
    ) = ChecklistSync({ chat }, scope, { { bodies += it; answer(it) } }, { failures += it })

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

    @Test fun `two refused saves of one item leave it as the host has it`() = runTest {
        val gates = ArrayDeque(List(2) { CompletableDeferred<JsonObject>() })
        val waiting = gates.toList()
        val sync = sync { gates.removeFirst().await() }
        repeat(2) { sync.toggle(card, "Socks") }
        waiting.forEach { it.completeExceptionally(DashboardHttpException(503, "")) }
        assertEquals(emptySet<String>(), sync.shown())
        assertEquals(2, failures.size)
    }

    @Test fun `a queued tick stays with the dashboard it was made on`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val sent = mutableListOf<String>()
        var dashboard = "a"
        val sync = ChecklistSync(
            { "c1" }, CoroutineScope(UnconfinedTestDispatcher(testScheduler)),
            { val to = dashboard; { gate.await(); sent += to; null } }, { failures += it },
        )
        repeat(2) { sync.toggle(card, "Socks") }
        dashboard = "b"
        gate.complete(Unit)
        assertEquals(listOf("a", "a"), sent)
    }

    @Test fun `a failed read is asked again once the connection is back`() = runTest {
        var online = false
        val sync = sync { if (online) ticks("""{"packing":["Socks"]}""") else throw java.io.IOException() }
        sync.read()
        online = true
        sync.readAgain()
        assertEquals(setOf("socks"), sync.shown())
        sync.readAgain()
        assertEquals(2, bodies.size)
    }

    @Test fun `a connection that returns before the read fails still asks again`() = runTest {
        val first = CompletableDeferred<JsonObject>()
        val answers = ArrayDeque(listOf(first, CompletableDeferred(ticks("""{"packing":["Socks"]}"""))))
        val sync = sync { answers.removeFirst().await() }
        sync.read()
        sync.readAgain()
        first.completeExceptionally(java.io.IOException())
        assertEquals(setOf("socks"), sync.shown())
    }

    @Test fun `ticks read during a save that then fails are read again`() = runTest {
        val read = CompletableDeferred<JsonObject>()
        val save = CompletableDeferred<JsonObject>()
        val answers = ArrayDeque(listOf(read, save, CompletableDeferred(ticks("""{"packing":["Socks"]}"""))))
        val sync = sync { answers.removeFirst().await() }
        sync.read()
        sync.toggle(card, "Passport")
        read.complete(ticks("""{"packing":["Socks"]}"""))
        assertEquals(setOf("passport"), sync.shown())
        save.completeExceptionally(DashboardHttpException(503, ""))
        assertEquals(setOf("socks"), sync.shown())
    }

    @Test fun `a chat reopened during a save reads its ticks after it`() = runTest {
        val gate = CompletableDeferred<Unit>()
        var saved = false
        val scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler))
        val left = sync(scope = scope) { gate.await(); saved = true; null }
        left.toggle(card, "Socks")
        scope.cancel()
        val reopened = sync { ticks(if (saved) """{"packing":["Socks"]}""" else """{"packing":[]}""") }
        reopened.read()
        assertEquals(setOf("socks"), reopened.shown())
        gate.complete(Unit)
        assertEquals(setOf("socks"), reopened.shown())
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
