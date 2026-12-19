package app.conduit.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class ChatComposerHandoffTest {

    @Before
    fun reset() = ChatComposerHandoff.clear()

    @Test
    fun takenOnceByItsOwnChatOnly() {
        ChatComposerHandoff.put("d1", "s1", "Call Ana", nowMs = 0)
        assertNull(ChatComposerHandoff.take("d1", "s2", nowMs = 1))
        assertNull(ChatComposerHandoff.take("d2", "s1", nowMs = 1))
        assertNull(ChatComposerHandoff.take(null, "s1", nowMs = 1))
        assertEquals("Call Ana", ChatComposerHandoff.take("d1", "s1", nowMs = 2))
        assertNull(ChatComposerHandoff.take("d1", "s1", nowMs = 3))
    }

    @Test
    fun nullDashboardMatchesOnlyNull() {
        ChatComposerHandoff.put(null, "s1", "Call Ana", nowMs = 0)
        assertNull(ChatComposerHandoff.take("d1", "s1", nowMs = 1))
        assertEquals("Call Ana", ChatComposerHandoff.take(null, "s1", nowMs = 1))
    }

    @Test
    fun staleEntryIsDropped() {
        ChatComposerHandoff.put("d1", "s1", "Call Ana", nowMs = 0)
        assertNull(ChatComposerHandoff.take("d1", "s1", nowMs = ChatComposerHandoff.LIFETIME_MS + 1))
        assertNull(ChatComposerHandoff.pending.value)
    }

    @Test
    fun newerHandoffReplacesOlder() {
        ChatComposerHandoff.put("d1", "s1", "Call Ana", nowMs = 0)
        ChatComposerHandoff.put("d1", "s2", "Pay rent", nowMs = 1)
        assertNull(ChatComposerHandoff.take("d1", "s1", nowMs = 2))
        assertNotNull(ChatComposerHandoff.pending.value)
        assertEquals("Pay rent", ChatComposerHandoff.take("d1", "s2", nowMs = 2))
    }

    @Test
    fun mergeKeepsTheDraft() {
        assertEquals("Call Ana", mergeComposerDraft("", "Call Ana"))
        assertEquals("Call Ana", mergeComposerDraft("  \n", "Call Ana"))
        assertEquals("Hi\n\nCall Ana", mergeComposerDraft("Hi\n\nCall Ana", "Call Ana"))
        assertEquals("Hi\n\nCall Ana", mergeComposerDraft("Hi", "Call Ana"))
    }
}
