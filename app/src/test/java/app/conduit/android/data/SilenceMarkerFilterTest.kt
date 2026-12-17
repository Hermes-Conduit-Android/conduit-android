package app.conduit.android.data

import app.conduit.android.proto.StreamEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ports iOS `StreamEventParserTests` coverage for `SilenceMarkerStreamFilter` and `SilenceMarkers`. */
class SilenceMarkerFilterTest {

    private fun shown(events: List<StreamEvent>): String {
        val filter = SilenceMarkerStreamFilter()
        return events.flatMap { filter.filter(it) }.joinToString("") { event ->
            when (event) {
                is StreamEvent.MessageDelta -> event.text
                is StreamEvent.MessageComplete -> "|complete:${event.content ?: "nil"}"
                is StreamEvent.ToolStart -> "|tool:${event.name}"
                is StreamEvent.Error -> "|error:${event.message}"
                is StreamEvent.Interrupted -> "|interrupted"
                else -> "|other"
            }
        }
    }

    private fun deltas(vararg pieces: String, sessionId: String = "s", turnId: String? = null): List<StreamEvent> =
        pieces.map { StreamEvent.MessageDelta(sessionId = sessionId, text = it, turnId = turnId) }

    @Test
    fun streamedSilenceMarkerNeverReachesTheChat() {
        assertEquals(
            "|complete:",
            shown(
                deltas("[SIL", "ENT]") +
                    StreamEvent.MessageComplete(sessionId = "s", messageId = null, content = ""),
            ),
        )
        assertEquals(
            "|complete:nil",
            shown(
                deltas("NO_", "REPLY") +
                    StreamEvent.MessageComplete(sessionId = "s", messageId = null, content = null),
            ),
        )
        assertEquals(
            "|complete:",
            shown(
                listOf(StreamEvent.MessageComplete(sessionId = "s", messageId = null, content = "*[silent]*")),
            ),
        )
        // A closing marker on its own line is held, then dropped.
        assertEquals(
            "Done.|complete:Done.",
            shown(
                deltas("Done.\n\n[SIL", "ENT]") +
                    StreamEvent.MessageComplete(sessionId = "s", messageId = null, content = "Done.\n\n[SILENT]"),
            ),
        )
    }

    @Test
    fun textThatOnlyStartsLikeAMarkerArrivesInFull() {
        assertEquals("Sure, done.", shown(deltas("S", "ure, done.")))
        // Held to the end of the turn, then released before it ends.
        assertEquals(
            "NO|complete:",
            shown(
                deltas("NO") +
                    StreamEvent.MessageComplete(sessionId = "s", messageId = null, content = ""),
            ),
        )
        assertEquals(
            "[SILENT] is what I answer when nothing changed.",
            shown(deltas("[SILENT] is what I answer when nothing changed.")),
        )
        // A tool call ends the segment: held text that isn't a marker goes first.
        assertEquals(
            "Let me check.\nNO|tool:web",
            shown(
                deltas("Let me check.\nNO") +
                    StreamEvent.ToolStart(sessionId = "s", name = "web", input = null, toolId = null),
            ),
        )
    }

    @Test
    fun commentaryThatIsAMarkerLeavesNoRow() {
        val filter = SilenceMarkerStreamFilter()
        assertEquals(emptyList<StreamEvent>(), filter.filter(StreamEvent.MessageDelta("s", "[SILENT]")))
        assertNull(filter.filterInterim("s", "[SILENT]"))
        assertEquals(
            listOf(StreamEvent.ToolStart("s", "work_status", null, null)),
            filter.filter(StreamEvent.ToolStart("s", "work_status", null, null)),
        )

        val cleaned = filter.filterInterim("s", "Checking W2.\n[SILENT]")
        assertNotNull(cleaned)
        assertNull(cleaned!!.releasedDelta)
        assertEquals("Checking W2.", cleaned.interimText)
    }

    @Test
    fun heldTailStreamsBeforeItsInterim() {
        val filter = SilenceMarkerStreamFilter()
        val first = filter.filter(StreamEvent.MessageDelta("s", "Checking W2.\nNO"))
        assertEquals(listOf(StreamEvent.MessageDelta("s", "Checking W2.")), first)

        val interim = filter.filterInterim("s", "Checking W2.\nNO")
        assertNotNull(interim)
        assertEquals("\nNO", interim!!.releasedDelta)
        assertEquals("Checking W2.\nNO", interim.interimText)
    }

    @Test
    fun strayPunctuationAheadOfAMarkerIsHeldToo() {
        assertEquals(
            "|complete:",
            shown(
                deltas("*", "[SILENT]*") +
                    StreamEvent.MessageComplete(sessionId = "s", messageId = null, content = ""),
            ),
        )
        assertEquals(
            "Done.|complete:",
            shown(
                deltas("Done.\n\n*", "[SILENT]*") +
                    StreamEvent.MessageComplete(sessionId = "s", messageId = null, content = ""),
            ),
        )
        assertEquals("**Note**: done.", shown(deltas("**", "Note**: done.")))

        // Unicode initial/final quote punctuation (Pi/Pf) matches iOS CharacterSet.punctuationCharacters.
        assertEquals(
            "|complete:",
            shown(
                deltas("“", "[SILENT]”") +
                    StreamEvent.MessageComplete(sessionId = "s", messageId = null, content = ""),
            ),
        )
    }

    @Test
    fun longReplyStillHoldsItsClosingMarker() {
        val long = "A long line of a long reply. ".repeat(40)
        assertEquals(
            long + "\nSecond line, also long enough to pass a marker's length.|complete:",
            shown(
                deltas(
                    long,
                    "\n",
                    "Second line, also long enough to pass a marker's length.",
                    "\n[SIL",
                    "ENT]",
                ) + StreamEvent.MessageComplete(sessionId = "s", messageId = null, content = ""),
            ),
        )
    }

    @Test
    fun eachChatHoldsItsOwnStreamAndPreservesTurnId() {
        val events = listOf(
            StreamEvent.MessageDelta(sessionId = "a", text = "[SILENT"),
            StreamEvent.MessageDelta(sessionId = "b", text = "Hello"),
            StreamEvent.MessageDelta(sessionId = "a", text = "]"),
            StreamEvent.MessageComplete(sessionId = "a", messageId = null, content = ""),
        )
        assertEquals("Hello|complete:", shown(events))

        // Preserves turnId when releasing held non-marker text on segment end.
        val filter = SilenceMarkerStreamFilter()
        assertEquals(emptyList<StreamEvent>(), filter.filter(StreamEvent.MessageDelta("s", "NO", turnId = "t-42")))
        val released = filter.filter(StreamEvent.Interrupted("s"))
        assertEquals(
            listOf(
                StreamEvent.MessageDelta("s", "NO", turnId = "t-42"),
                StreamEvent.Interrupted("s"),
            ),
            released,
        )
    }

    @Test
    fun messageStartAndResetClearHeldState() {
        val filter = SilenceMarkerStreamFilter()
        assertEquals(emptyList<StreamEvent>(), filter.filter(StreamEvent.MessageDelta("s", "[SIL")))
        assertEquals(listOf(StreamEvent.MessageStart("s")), filter.filter(StreamEvent.MessageStart("s")))
        // Previous partial buffer was dropped by MessageStart.
        assertEquals(
            listOf(StreamEvent.MessageDelta("s", "Hi")),
            filter.filter(StreamEvent.MessageDelta("s", "Hi")),
        )

        assertEquals("", filter.feed("s2", "NO"))
        filter.reset()
        assertEquals("", filter.finish("s2"))
    }

    @Test
    fun couldBecomeMarkerAndUnicodePunctuationParity() {
        assertTrue(SilenceMarkerStreamFilter.couldBecomeMarker("[SIL"))
        assertTrue(SilenceMarkerStreamFilter.couldBecomeMarker("no_"))
        assertFalse(SilenceMarkerStreamFilter.couldBecomeMarker("*", holdingPunctuation = false))
        assertTrue(SilenceMarkerStreamFilter.couldBecomeMarker("*", holdingPunctuation = true))
        assertTrue(SilenceMarkerStreamFilter.isMarker("“[SILENT]”"))
        assertTrue(SilenceMarkerStreamFilter.isMarker("«静默»"))
        assertFalse(SilenceMarkerStreamFilter.isMarker("[SILENT"))
        assertFalse(SilenceMarkerStreamFilter.isMarker("SILENT]"))
    }

    @Test
    fun busyFalseAndRunningFalseFlushHeldTailWithoutLeaking() {
        for (endEvent in listOf(StreamEvent.Busy("s", busy = false), StreamEvent.Running("s", running = false))) {
            val filter = SilenceMarkerStreamFilter()
            assertEquals(emptyList<StreamEvent>(), filter.filter(StreamEvent.MessageDelta("s", "NO", turnId = "t-7")))
            assertEquals(
                listOf(StreamEvent.MessageDelta("s", "NO", turnId = "t-7"), endEvent),
                filter.filter(endEvent),
            )
            // Buffer was cleared, so a later turn does not inherit held text.
            assertEquals(
                listOf(StreamEvent.MessageDelta("s", "Next")),
                filter.filter(StreamEvent.MessageDelta("s", "Next")),
            )
        }
    }
}
