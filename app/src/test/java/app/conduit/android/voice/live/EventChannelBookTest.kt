package app.conduit.android.voice.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EventChannelBookTest {
    @Test fun qwenUsesTheClientChannelOnlyUntilAServerChannelIsActive() {
        val book = EventChannelBook<String>(serverChannels = true)
        assertTrue(book.add("oai", isClient = true))
        assertFalse(book.add("oai", isClient = true))
        assertEquals("oai", book.sendTarget { true })
        book.add("txt")
        book.activate("txt")
        assertEquals("txt", book.sendTarget { true })
        // Closing the passive client channel does not end the call.
        assertFalse(book.closed("oai") { true })
        assertEquals("txt", book.sendTarget { true })
    }

    @Test fun closingTheActiveServerEventChannelReportsDisconnectEvenWhileClientChannelIsOpen() {
        val book = EventChannelBook<String>(serverChannels = true)
        book.add("oai", isClient = true)
        book.add("txt")
        book.activate("txt")
        val open = setOf("oai", "txt")
        assertTrue(book.closed("txt") { it in open })
        // After the server channel is gone, sending must not silently use the passive channel.
        assertNull(book.sendTarget { it in open })
        assertEquals(listOf("oai"), book.snapshot())
    }

    @Test fun qwenRemembersExtraServerChannelsAndForgetsClosedOnes() {
        val book = EventChannelBook<String>(serverChannels = true)
        book.add("oai", isClient = true)
        book.add("txt")
        book.add("extra")
        book.activate("txt")
        assertFalse(book.closed("extra") { it != "extra" })
        assertEquals(listOf("oai", "txt"), book.snapshot())
        book.clear()
        assertTrue(book.snapshot().isEmpty())
    }

    @Test fun clientChannelClosingWithNoActiveServerChannelReportsDisconnect() {
        val book = EventChannelBook<String>(serverChannels = true)
        book.add("oai", isClient = true)
        assertTrue(book.closed("oai") { false })
        assertNull(book.sendTarget { true })
    }

    @Test fun gptLiveUsesOnlyItsClientChannel() {
        val book = EventChannelBook<String>(serverChannels = false)
        book.add("oai-events", isClient = true)
        book.add("server")
        book.activate("server")
        assertEquals("oai-events", book.sendTarget { true })
        assertFalse(book.closed("server") { true })
        assertTrue(book.closed("oai-events") { true })
    }
}
