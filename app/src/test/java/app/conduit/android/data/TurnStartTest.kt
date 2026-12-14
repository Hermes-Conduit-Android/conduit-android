package app.conduit.android.data

import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The working line's timer counts from the turn's start, not from when it's drawn. */
class TurnStartTest {

    private fun user(id: String, ts: Double?, kind: String? = null, pending: Boolean = false) =
        ChatMessage(id = id, role = Role.User, text = id, timestamp = ts, displayKind = kind, pending = pending)

    private fun assistant(id: String, ts: Double?) =
        ChatMessage(id = id, role = Role.Assistant, text = "", timestamp = ts)

    @Test
    fun `the last user message starts the turn, in millis`() {
        val messages = listOf(
            user("u1", 1_765_000_000.0),
            assistant("a1", 1_765_000_010.0),
            user("u2", 1_765_000_100.5),
            assistant("a2", 1_765_000_101.0),
        )
        assertEquals(1_765_000_100_500L, ChatReducer.turnStartMillis(messages))
    }

    @Test
    fun `a steer joins the running turn`() {
        val messages = listOf(
            user("u1", 1_765_000_000.0),
            assistant("a1", 1_765_000_010.0),
            user("s1", 1_765_000_050.0, kind = "steer"),
        )
        assertEquals(1_765_000_000_000L, ChatReducer.turnStartMillis(messages))
    }

    @Test
    fun `a held send has not started a turn`() {
        val messages = listOf(
            user("u1", 1_765_000_000.0),
            user("p1", 1_765_000_900.0, pending = true),
        )
        assertEquals(1_765_000_000_000L, ChatReducer.turnStartMillis(messages))
    }

    @Test
    fun `millisecond timestamps are kept`() {
        assertEquals(1_765_000_000_123L, ChatReducer.turnStartMillis(listOf(user("u1", 1_765_000_000_123.0))))
    }

    @Test
    fun `no time means count from now`() {
        assertNull(ChatReducer.turnStartMillis(emptyList()))
        assertNull(ChatReducer.turnStartMillis(listOf(assistant("a1", 1_765_000_000.0))))
        assertNull(ChatReducer.turnStartMillis(listOf(user("u1", null))))
    }
}
