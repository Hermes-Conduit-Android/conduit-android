package app.conduit.android.voice

import app.conduit.android.voice.RecognizerFallback.Action
import app.conduit.android.voice.RecognizerFallback.Kind
import org.junit.Assert.assertEquals
import org.junit.Test

class RecognizerFallbackTest {
    @Test fun noMatchOrTimeoutFallsThroughOnlyWhenBroken() {
        // Never ready, or failed inside the immediate window after ready -> broken recognizer (#229).
        assertEquals(Action.TryNextMaker, RecognizerFallback.action(Kind.NoMatchOrTimeout, sinceReadyMs = null, heardWords = false))
        assertEquals(Action.TryNextMaker, RecognizerFallback.action(Kind.NoMatchOrTimeout, sinceReadyMs = 499L, heardWords = false))
        // Past the immediate window, heard words, or PTT already released -> genuine silence / keep partial.
        assertEquals(Action.PartialOrSilence, RecognizerFallback.action(Kind.NoMatchOrTimeout, sinceReadyMs = 500L, heardWords = false))
        assertEquals(Action.PartialOrSilence, RecognizerFallback.action(Kind.NoMatchOrTimeout, sinceReadyMs = null, heardWords = true))
        assertEquals(Action.PartialOrSilence, RecognizerFallback.action(Kind.NoMatchOrTimeout, sinceReadyMs = null, heardWords = false, turnReleased = true))
        assertEquals(Action.PartialOrSilence, RecognizerFallback.action(Kind.NoMatchOrTimeout, sinceReadyMs = 100L, heardWords = false, turnReleased = true))
    }

    @Test fun audioAndBusyFallThroughBeforeFailing() {
        assertEquals(Action.TryNextMaker, RecognizerFallback.action(Kind.Audio, sinceReadyMs = null, heardWords = false))
        assertEquals(Action.FailMicrophone, RecognizerFallback.action(Kind.Audio, sinceReadyMs = 10L, heardWords = true))
        assertEquals(Action.PartialOrSilence, RecognizerFallback.action(Kind.Audio, sinceReadyMs = null, heardWords = false, turnReleased = true))

        assertEquals(Action.RetrySameMaker, RecognizerFallback.action(Kind.Busy, sinceReadyMs = null, heardWords = false, busyRetried = false))
        assertEquals(Action.TryNextMaker, RecognizerFallback.action(Kind.Busy, sinceReadyMs = null, heardWords = false, busyRetried = true))
        assertEquals(Action.FailMicrophone, RecognizerFallback.action(Kind.Busy, sinceReadyMs = 10L, heardWords = true, busyRetried = false))
        assertEquals(Action.PartialOrSilence, RecognizerFallback.action(Kind.Busy, sinceReadyMs = null, heardWords = false, busyRetried = false, turnReleased = true))
    }

    @Test fun otherErrorsOnlyFallbackWhileFresh() {
        assertEquals(Action.TryNextMaker, RecognizerFallback.action(Kind.Other, sinceReadyMs = null, heardWords = false))
        assertEquals(Action.PartialOrSilence, RecognizerFallback.action(Kind.Other, sinceReadyMs = 10L, heardWords = true))
        assertEquals(Action.PartialOrSilence, RecognizerFallback.action(Kind.Other, sinceReadyMs = null, heardWords = false, turnReleased = true))
    }
}
