package app.conduit.android.ui

import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role
import app.conduit.android.voice.history.VoiceCallLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class VoiceCallCardsTest {
    private fun message(id: String, at: Double?) = ChatMessage(id, Role.User, "text", timestamp = at)
    private fun link(id: String, startedAt: Long, endedAt: Long = startedAt) =
        VoiceCallLink(id, "home", "default", listOf("chat"), startedAt, endedAt)

    @Test fun `a call's card sits where the call started`() {
        val rows = listOf(message("a", 10.0), message("b", 20.0), message("live", null))
        val merged = VoiceCallCards.merge(rows, listOf(link("late", 30_000), link("mid", 15_000), link("tie", 20_000)))
        assertEquals(
            listOf("a", "voice-call-mid", "b", "live", "voice-call-tie", "voice-call-late"),
            merged.map { it.id },
        )
    }

    @Test fun `a chat without calls keeps its rows`() {
        val rows = listOf(message("a", 10.0))
        assertSame(rows, VoiceCallCards.merge(rows, emptyList()))
    }

    @Test fun `a chat whose only content is a call shows its card`() {
        assertEquals(1, VoiceCallCards.merge(emptyList(), listOf(link("c", 1_000))).size)
    }

    @Test fun `a card says how long the call was`() {
        assertEquals("4:05", VoiceCallCards.duration(link("c", 1_000, 246_000)))
        assertEquals("0:00", VoiceCallCards.duration(link("c", 5_000, 1_000)))
    }
}
