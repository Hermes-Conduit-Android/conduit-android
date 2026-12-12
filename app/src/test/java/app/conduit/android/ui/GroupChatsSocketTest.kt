package app.conduit.android.ui

import app.conduit.android.data.GroupsApi
import app.conduit.android.data.GroupsRpc
import app.conduit.android.net.RpcSocketClosedException
import app.conduit.android.net.SocketState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Group Chats list load (`RoomsController.load`): it waits for the
 * socket like the sessions list does, retries once when the socket dies
 * mid-read, and otherwise shows the friendly localized banner — never the
 * raw "socket is not open" exception text.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GroupChatsSocketTest {

    private class ScriptedRpc(
        private val socket: MutableStateFlow<SocketState>,
        var failuresBeforeSuccess: Int = 0,
        var alwaysFail: Throwable? = null,
        var roomsJson: String = """[{"room_id":"r1","name":"Crew","updated_at":2.0}]""",
    ) : GroupsRpc {
        val calls = mutableListOf<String>()

        override suspend fun call(method: String, params: JsonObject?): JsonElement {
            calls += method
            alwaysFail?.let { throw it }
            if (failuresBeforeSuccess > 0) {
                failuresBeforeSuccess--
                // The socket died with the frame, as RpcSocket reports it.
                socket.value = SocketState.Closed
                throw RpcSocketClosedException("socket is not open")
            }
            return Json.parseToJsonElement(
                when (method) {
                    "groups.capabilities" ->
                        """{"protocol_version":2,"methods":["groups.list","groups.create","groups.state","groups.send","groups.log","groups.disband","groups.stop"],"driver":true}"""
                    "groups.list" -> """{"rooms":$roomsJson}"""
                    else -> throw AssertionError("unexpected method $method")
                },
            )
        }
    }

    private fun controller(
        rpc: ScriptedRpc,
        socket: MutableStateFlow<SocketState>,
    ) = RoomsController(GroupsApi(rpc), socketState = socket)

    @Test
    fun `load waits for an open socket before any groups call`() = runTest {
        val socket = MutableStateFlow(SocketState.Closed)
        val rpc = ScriptedRpc(socket)
        val controller = controller(rpc, socket)

        val job = async { controller.load() }
        advanceUntilIdle()

        // Still connecting: no listing attempted, no error, still loading.
        assertEquals(emptyList<String>(), rpc.calls)
        assertNull(controller.error)
        assertTrue(controller.loading)

        socket.value = SocketState.Open
        advanceUntilIdle()
        job.await()

        assertEquals(listOf("groups.capabilities", "groups.list"), rpc.calls)
        assertEquals(listOf("r1"), controller.rooms.map { it.roomId })
        assertNull(controller.error)
        assertFalse(controller.loading)
    }

    @Test
    fun `socket closed on the first attempt retries once after reopen and succeeds`() = runTest {
        val socket = MutableStateFlow(SocketState.Open)
        val rpc = ScriptedRpc(socket, failuresBeforeSuccess = 1)
        val controller = controller(rpc, socket)

        val job = async { controller.load() }
        advanceUntilIdle()

        // The first read died with the socket: parked in the await-open,
        // no error surfaced yet.
        assertEquals(listOf("groups.capabilities"), rpc.calls)
        assertNull(controller.error)
        assertTrue(controller.loading)

        socket.value = SocketState.Open
        advanceUntilIdle()
        job.await()

        assertEquals(
            listOf("groups.capabilities", "groups.capabilities", "groups.list"),
            rpc.calls,
        )
        assertEquals(listOf("r1"), controller.rooms.map { it.roomId })
        assertNull(controller.error)
        assertFalse(controller.loading)
    }

    @Test
    fun `socket closed twice shows the friendly banner, never the raw exception`() = runTest {
        val socket = MutableStateFlow(SocketState.Open)
        val rpc = ScriptedRpc(socket, alwaysFail = RpcSocketClosedException("socket is not open"))
        val controller = controller(rpc, socket)

        controller.load()

        // One attempt, one retry, then the localized load-failure copy.
        assertEquals(listOf("groups.capabilities", "groups.capabilities"), rpc.calls)
        assertEquals("Couldn't load your group chats.", controller.error)
        assertFalse(controller.error!!.contains("socket"))
        assertFalse(controller.loading)
    }

    @Test
    fun `a manual retry after the banner loads again`() = runTest {
        val socket = MutableStateFlow(SocketState.Open)
        val rpc = ScriptedRpc(socket, alwaysFail = RpcSocketClosedException("socket is not open"))
        val controller = controller(rpc, socket)
        controller.load()
        assertEquals("Couldn't load your group chats.", controller.error)

        rpc.alwaysFail = null
        controller.load()

        assertEquals(listOf("r1"), controller.rooms.map { it.roomId })
        assertNull(controller.error)
        assertFalse(controller.loading)
    }

    @Test
    fun `an open socket loads as before and a genuine empty list is not an error`() = runTest {
        val socket = MutableStateFlow(SocketState.Open)
        val rpc = ScriptedRpc(socket, roomsJson = "[]")
        val controller = controller(rpc, socket)

        controller.load()

        assertEquals(listOf("groups.capabilities", "groups.list"), rpc.calls)
        assertEquals(emptyList<String>(), controller.rooms.map { it.roomId })
        assertFalse(controller.unsupported)
        assertNull(controller.error)
        assertFalse(controller.loading)
    }

    @Test
    fun `a non-socket failure also shows the friendly banner without the raw message`() = runTest {
        val socket = MutableStateFlow(SocketState.Open)
        val rpc = ScriptedRpc(socket, alwaysFail = RuntimeException("weird gateway boom"))
        val controller = controller(rpc, socket)

        controller.load()

        assertEquals("Couldn't load your group chats.", controller.error)
        assertFalse(controller.error!!.contains("boom"))
        assertFalse(controller.loading)
    }
}
