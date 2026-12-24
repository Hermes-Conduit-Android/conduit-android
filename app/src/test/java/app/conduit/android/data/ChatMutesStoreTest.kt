package app.conduit.android.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class ChatMutesStoreTest {
    private var dashboard = "d1"

    private fun answer(vararg rows: String) =
        Json.parseToJsonElement("""{"chats":[${rows.joinToString()}]}""") as JsonObject

    private fun muted(id: String, remaining: Int? = null) = """{"session_ids":["$id"],"remaining_s":$remaining}"""

    private fun TestScope.store(request: suspend (method: String, profile: String, body: JsonObject?) -> JsonObject) =
        ChatMutesStore(
            CoroutineScope(StandardTestDispatcher(testScheduler)),
            dashboardId = { dashboard },
            nowMs = { currentTime },
        ) { method, _, profile, body -> request(method, profile, body) }

    private fun TestScope.mute(store: ChatMutesStore, id: String, profile: String = "default") =
        store.mutes.value.muteFor(listOf(id), profile, currentTime)

    @Test
    fun `timed mutes leave one by one as they end`() = runTest {
        val store = store { _, _, _ -> answer(muted("a", 60), muted("b", 90), muted("c")) }
        store.read("default")
        runCurrent()
        fun ids() = store.mutes.value.mutesByProfile["default"].orEmpty().flatMap { it.ids }
        assertEquals(listOf("a", "b", "c"), ids())

        advanceTimeBy(60_051)
        assertEquals(listOf("b", "c"), ids())
        advanceTimeBy(30_000)
        assertEquals(listOf("c"), ids())
    }

    @Test
    fun `a mute shows at once and is sent in the chat's profile`() = runTest {
        val sent = mutableListOf<String>()
        val store = store { method, profile, body ->
            sent += "$method $profile $body"
            answer(muted("a", 900))
        }
        store.set(listOf("a"), ChatMutes.Duration.FIFTEEN_MINUTES, "work")
        assertNotNull(mute(store, "a", "work"))
        runCurrent()
        assertNotNull(mute(store, "a", "work"))
        assertEquals(listOf("""PUT work {"session_ids":["a"],"mute_s":900}"""), sent)

        store.set(listOf("a"), null, "work")
        assertNull(mute(store, "a", "work"))
        runCurrent()
        assertEquals("""PUT work {"session_ids":["a"],"mute_s":0}""", sent.last())
    }

    @Test
    fun `two chats muted in a row both stay muted`() = runTest {
        val first = CompletableDeferred<Unit>()
        var writes = 0
        val store = store { _, _, _ ->
            if (++writes == 1) { first.await(); answer(muted("a")) } else answer(muted("a"), muted("b"))
        }
        store.set(listOf("a"), ChatMutes.Duration.UNTIL_UNMUTED, "default")
        store.set(listOf("b"), ChatMutes.Duration.UNTIL_UNMUTED, "default")
        runCurrent()
        assertEquals("the second waits for the first", 1, writes)
        first.complete(Unit)
        advanceUntilIdle()

        assertEquals(2, writes)
        assertNotNull(mute(store, "a"))
        assertNotNull(mute(store, "b"))
    }

    @Test
    fun `a mute the host never hears of is put back`() = runTest {
        var offline = false
        val store = store { _, _, _ -> if (offline) throw IOException("offline") else answer(muted("a")) }
        store.read("default")
        runCurrent()
        offline = true
        store.set(listOf("b"), ChatMutes.Duration.UNTIL_UNMUTED, "default")
        store.set(listOf("a"), null, "default")
        advanceUntilIdle()

        assertNotNull(mute(store, "a"))
        assertNull(mute(store, "b"))
    }

    @Test
    fun `an answer from a dashboard no longer open is dropped`() = runTest {
        val release = CompletableDeferred<Unit>()
        val store = store { _, _, _ -> release.await(); answer(muted("a")) }
        store.read("default")
        runCurrent()
        dashboard = "d2"
        release.complete(Unit)
        advanceUntilIdle()

        assertNull(mute(store, "a"))
    }
}
