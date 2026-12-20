package app.conduit.android.assistant

import androidx.compose.ui.graphics.Color
import org.junit.Assert.*
import org.junit.Test

class LiveTranscriptTextTest {
    @Test fun `newly added words start hidden and ease smoothly to full opacity`() {
        val tracker = WordFadeTracker(fadeDurationMs = 200L, wordStaggerMs = 30L, maxBurstStaggerMs = 90L)
        tracker.update("Hello")
        assertEquals(1, tracker.tokens.size)
        assertEquals(0f, tracker.alphaAt(tracker.tokens[0], 0L), 0.001f)
        assertTrue(tracker.hasPendingFade(0L))

        tracker.stampPending(1_000L)
        assertEquals(0f, tracker.alphaAt(tracker.tokens[0], 1_000L), 0.001f)
        val midAlpha = tracker.alphaAt(tracker.tokens[0], 1_100L)
        assertTrue("expected cubic ease-out mid alpha > 0.7, got $midAlpha", midAlpha in 0.80f..0.95f)
        assertTrue(tracker.hasPendingFade(1_100L))

        assertEquals(1f, tracker.alphaAt(tracker.tokens[0], 1_200L), 0.001f)
        assertFalse(tracker.hasPendingFade(1_200L))
    }

    @Test fun `appending words preserves settled words and staggers multi-word bursts`() {
        val tracker = WordFadeTracker(fadeDurationMs = 200L, wordStaggerMs = 30L, maxBurstStaggerMs = 90L)
        tracker.update("Check my")
        tracker.stampPending(1_000L)
        assertEquals(1_000L, tracker.tokens[0].appearedAtMs)
        assertEquals(1_030L, tracker.tokens[1].appearedAtMs)

        // After settling, append a burst of five words; stagger caps at maxBurstStaggerMs.
        tracker.update("Check my calendar for tomorrow afternoon please")
        tracker.stampPending(2_000L)
        assertEquals(1f, tracker.alphaAt(tracker.tokens[0], 2_000L), 0.001f)
        assertEquals(1f, tracker.alphaAt(tracker.tokens[1], 2_000L), 0.001f)
        assertEquals(2_000L, tracker.tokens[2].appearedAtMs)
        assertEquals(2_030L, tracker.tokens[3].appearedAtMs)
        assertEquals(2_060L, tracker.tokens[4].appearedAtMs)
        assertEquals(2_090L, tracker.tokens[5].appearedAtMs)
        assertEquals(2_090L, tracker.tokens[6].appearedAtMs)
        assertEquals(0f, tracker.alphaAt(tracker.tokens[4], 2_040L), 0.001f)
        assertTrue(tracker.alphaAt(tracker.tokens[2], 2_040L) > 0.3f)
    }

    @Test fun `tail prefix completion and punctuation updates do not flicker existing words`() {
        val tracker = WordFadeTracker(fadeDurationMs = 200L)
        tracker.update("what is cal")
        tracker.stampPending(1_000L)
        val firstStart = tracker.tokens[0].appearedAtMs
        val tailStart = tracker.tokens[2].appearedAtMs

        // Capitalization, punctuation, and prefix growth on the tail keep original timestamps.
        tracker.update("What is calendar?")
        tracker.stampPending(1_500L)
        assertEquals(firstStart, tracker.tokens[0].appearedAtMs)
        assertEquals(tailStart, tracker.tokens[2].appearedAtMs)
        assertFalse(tracker.hasPendingFade(1_500L))
    }

    @Test fun `replacing an earlier word fades the revised suffix without breaking text spans`() {
        val tracker = WordFadeTracker(fadeDurationMs = 200L)
        tracker.update("Check whether tomorrow")
        tracker.stampPending(1_000L)

        tracker.update("Check weather tomorrow")
        tracker.stampPending(2_000L)
        assertEquals(1_000L, tracker.tokens[0].appearedAtMs)
        assertEquals(2_000L, tracker.tokens[1].appearedAtMs)
        assertEquals(1f, tracker.alphaAt(tracker.tokens[0], 2_000L), 0.001f)
        assertEquals(0f, tracker.alphaAt(tracker.tokens[1], 2_000L), 0.001f)

        val annotated = buildLiveTranscriptAnnotatedString("Check weather tomorrow", Color.White, tracker, 2_000L)
        assertEquals("Check weather tomorrow", annotated.text)
        assertTrue(annotated.spanStyles.any { it.start == 6 && it.end == 13 && it.item.color.alpha == 0f })
        assertTrue(annotated.spanStyles.none { it.start == 0 && it.end == 5 })
    }

    @Test fun `unspaced scripts tokenize per character and clearing resets tracker`() {
        val tracker = WordFadeTracker(fadeDurationMs = 200L, wordStaggerMs = 20L)
        tracker.update("今天天")
        tracker.stampPending(1_000L)
        assertEquals(3, tracker.tokens.size)
        assertEquals(1_000L, tracker.tokens[0].appearedAtMs)
        assertEquals(1_020L, tracker.tokens[1].appearedAtMs)
        assertEquals(1_040L, tracker.tokens[2].appearedAtMs)

        tracker.update("今天天气")
        tracker.stampPending(1_500L)
        assertEquals(4, tracker.tokens.size)
        assertEquals(1_000L, tracker.tokens[0].appearedAtMs)
        assertEquals(1_500L, tracker.tokens[3].appearedAtMs)

        tracker.update("")
        assertTrue(tracker.tokens.isEmpty())
        assertFalse(tracker.hasPendingFade(1_500L))
    }
}
