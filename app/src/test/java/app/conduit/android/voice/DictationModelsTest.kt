package app.conduit.android.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DictationModelsTest {
    @Test fun customWordsCollapseSpacesDropRepeatsAndCap() {
        assertEquals("Open AI", DictationCustomWords.canonicalized("Open  AI\n"))
        assertEquals(listOf("Acme", "Zed"), DictationCustomWords.canonicalized(listOf(" Acme ", "", "acme", "Zed")))
        assertEquals(100, DictationCustomWords.canonicalized("x".repeat(120)).length)
        val many = (1..550).map { "w$it" }
        assertEquals(500, DictationCustomWords.canonicalized(many).size)
    }

    @Test fun draftGoesAfterThePrefix() {
        assertEquals("hello", ComposerDictation.draft("", " hello "))
        assertEquals("hi there", ComposerDictation.draft("hi", "there"))
        assertEquals("hi there", ComposerDictation.draft("hi ", "there"))
        assertEquals("hi", ComposerDictation.draft("hi", "  "))
    }

    @Test fun tapAndSlotRules() {
        assertEquals(ComposerDictation.Tap.Start, ComposerDictation.tap(false, false, true))
        assertEquals(ComposerDictation.Tap.Stop, ComposerDictation.tap(true, false, true))
        assertEquals(ComposerDictation.Tap.CancelStart, ComposerDictation.tap(false, true, true))
        assertEquals(ComposerDictation.Tap.Nothing, ComposerDictation.tap(false, false, true, isTranscribing = true))
        assertEquals(ComposerDictation.SlotFace.Stop, ComposerDictation.slotFace(true, false, false, false))
        assertEquals(ComposerDictation.SlotFace.Transcribing, ComposerDictation.slotFace(false, false, false, false))
        assertEquals(ComposerDictation.SlotFace.Finishing, ComposerDictation.slotFace(false, false, false, true))
        assertEquals(ComposerDictation.Tap.CancelStart, ComposerDictation.slotTap(ComposerDictation.SlotFace.Finishing))
        assertTrue(ComposerDictation.holdsSendSlot(true, false))
        assertFalse(ComposerDictation.holdsSendSlot(false, false))
    }

    @Test fun transcriptGrowsThenKeepsFinishedUtterances() {
        val t = DictationTranscript()
        t.receive("hello", false)
        t.receive("hello there", true)
        assertEquals("hello there", t.text)
        t.receive("how are", false)
        t.receive("how are you", true)
        assertEquals("hello there how are you", t.text)
    }

    @Test fun transcriptRepeatOfWholeTextDoesNotDuplicate() {
        val t = DictationTranscript()
        t.receive("one two three", true)
        t.receive("four five", false)
        t.receive("one two three four five", true)
        assertEquals("one two three four five", t.text)
    }

    @Test fun transcriptBoundaryPreservesShortPartialAcrossRestart() {
        val t = DictationTranscript()
        // Partial arrives, then recognizer ends with no-match/timeout before a final.
        t.receive("What time", false)
        t.markUtteranceBoundary()
        t.receive("is it", false)
        t.receive("is it?", true)
        assertEquals("What time is it?", t.text)
    }

    @Test fun transcriptReceiveSegmentCommitsPunctuatedSentencesAndRepeatedShortWords() {
        val t = DictationTranscript()
        t.receive("hello how are", false)
        t.receiveSegment("Hello, how are you?")
        assertEquals("Hello, how are you?", t.text)

        t.receive("I am", false)
        assertEquals("Hello, how are you? I am", t.text)
        t.receiveSegment("I am good.")
        assertEquals("Hello, how are you? I am good.", t.text)

        // Repeated opening word in a new segment must not overwrite the prior short segment.
        val repeated = DictationTranscript()
        repeated.receiveSegment("Yes.")
        repeated.receive("Yes I agree", false)
        assertEquals("Yes. Yes I agree", repeated.text)
        repeated.receiveSegment("Yes, I agree.")
        assertEquals("Yes. Yes, I agree.", repeated.text)

        // Same-word unpunctuated update must not erase existing punctuation; formatCurrent cleans trailing partials.
        val preserved = DictationTranscript()
        preserved.receive("Hello, world?", false)
        preserved.receive("hello world", true)
        assertEquals("Hello, world?", preserved.text)

        val unpunctuated = DictationTranscript()
        unpunctuated.receive("check my email", false)
        assertTrue(unpunctuated.formatCurrent { "$it." })
        assertEquals("check my email.", unpunctuated.text)

        // Revised shorter segment supersedes noisy partial without duplicating.
        val revised = DictationTranscript()
        revised.receive("um uh like go now", false)
        revised.receiveSegment("Go now.")
        assertEquals("Go now.", revised.text)

        // Cumulative segment does not duplicate already-committed prefix.
        val cumulative = DictationTranscript()
        cumulative.receiveSegment("Hello there.")
        cumulative.receiveSegment("Hello there. How are you?")
        assertEquals("Hello there. How are you?", cumulative.text)

        // Revising a partial in segment 2 to the same 1-word opener does not wipe segment 1.
        val shortCommitted = DictationTranscript()
        shortCommitted.receiveSegment("Okay.")
        shortCommitted.receive("Um", false)
        shortCommitted.receive("Okay", false)
        assertEquals("Okay. Okay", shortCommitted.text)
    }

    @Test fun draftSessionSurvivesRapidPartialsBeforeRecomposition() {
        val session = DictationDraftSession(prefix = "")
        // Simulates Android SpeechRecognizer firing partials faster than Compose recomposes:
        // Compose's observed text stays "" while partials advance word-by-word.
        assertEquals("What", session.nextDraft(currentDraft = "", transcript = "What"))
        assertEquals("What time", session.nextDraft(currentDraft = "", transcript = "What time"))
        assertEquals("What time is", session.nextDraft(currentDraft = "", transcript = "What time is"))
        assertEquals("What time is it?", session.nextDraft(currentDraft = "", transcript = "What time is it?"))

        // StateFlow conflates intermediate values and Compose jumps straight to the latest draft.
        assertTrue(session.observeDraft("What time is it?"))
        assertEquals("What time is it?", session.lastWritten)
    }

    @Test fun draftSessionHandlesIntermediateRecompositionAndPrefix() {
        val session = DictationDraftSession(prefix = "Hey Hermes")
        assertEquals("Hey Hermes What", session.nextDraft("Hey Hermes", "What"))
        assertEquals("Hey Hermes What time", session.nextDraft("Hey Hermes", "What time"))
        // Compose catches up to the intermediate value while a newer write is still in flight.
        assertTrue(session.observeDraft("Hey Hermes What"))
        assertEquals("Hey Hermes What time is it", session.nextDraft("Hey Hermes What", "What time is it"))
        assertTrue(session.observeDraft("Hey Hermes What time is it"))
    }

    @Test fun draftSessionCancelsOnGenuineExternalDraftChange() {
        val session = DictationDraftSession(prefix = "")
        assertEquals("What", session.nextDraft("", "What"))
        assertTrue(session.observeDraft("What"))
        // Once Compose has settled on "What", clearing the field or picking a slash command is external.
        assertFalse(session.observeDraft(""))
        assertNull(session.nextDraft("/help ", "What time"))
    }

    @Test fun dictationErrorPolicyAutoStopsOnFinalResultsAndSilenceWithoutLooping() {
        // Any non-empty final result or captured partial auto-stops cleanly.
        assertEquals(
            DictationErrorPolicy.Action.FinishCleanly,
            DictationErrorPolicy.decideOnFinalResult(
                stopped = false,
                hasResultText = true,
                producedText = true,
            ),
        )
        assertEquals(
            DictationErrorPolicy.Action.FinishCleanly,
            DictationErrorPolicy.decideOnFinalResult(
                stopped = false,
                hasResultText = false,
                producedText = true,
            ),
        )
        // Settling after user tapped Stop never shows a spurious error.
        assertEquals(
            DictationErrorPolicy.Action.FinishCleanly,
            DictationErrorPolicy.decide(error = 7, stopped = true, producedText = true, transientRetries = 0),
        )
        assertEquals(
            DictationErrorPolicy.Action.FinishCleanly,
            DictationErrorPolicy.decide(error = 8, stopped = true, producedText = true, transientRetries = 0),
        )
        assertEquals(
            DictationErrorPolicy.Action.FinishCleanly,
            DictationErrorPolicy.decide(error = 5, stopped = true, producedText = true, transientRetries = 0),
        )
        // Silence / no-match after partial words or normal idle wait auto-stops cleanly (never loops).
        assertEquals(
            DictationErrorPolicy.Action.FinishCleanly,
            DictationErrorPolicy.decide(error = 6, stopped = false, producedText = true, transientRetries = 0),
        )
        assertEquals(
            DictationErrorPolicy.Action.FinishCleanly,
            DictationErrorPolicy.decide(
                error = 7,
                stopped = false,
                producedText = false,
                transientRetries = 0,
                withinInitialGraceWindow = false,
                graceRetries = 0,
            ),
        )
        // Immediate zero-speech timeout in the opening grace window gets at most one grace retry.
        assertEquals(
            DictationErrorPolicy.Action.GraceRetry,
            DictationErrorPolicy.decide(
                error = 7,
                stopped = false,
                producedText = false,
                transientRetries = 0,
                beganSpeech = false,
                withinInitialGraceWindow = true,
                graceRetries = 0,
            ),
        )
        assertEquals(
            DictationErrorPolicy.Action.FinishCleanly,
            DictationErrorPolicy.decide(
                error = 7,
                stopped = false,
                producedText = false,
                transientRetries = 0,
                beganSpeech = false,
                withinInitialGraceWindow = true,
                graceRetries = DictationErrorPolicy.MAX_GRACE_RETRIES,
            ),
        )
        // Transient recognizer busy retries before speech up to MAX_TRANSIENT_RETRIES, then fails microphone.
        assertEquals(
            DictationErrorPolicy.Action.RetryAfterBackoff,
            DictationErrorPolicy.decide(error = 8, stopped = false, producedText = false, transientRetries = 0),
        )
        assertEquals(
            DictationErrorPolicy.Action.FailMicrophone,
            DictationErrorPolicy.decide(
                error = 8,
                stopped = false,
                producedText = false,
                transientRetries = DictationErrorPolicy.MAX_TRANSIENT_RETRIES,
            ),
        )
        // ERROR_CLIENT / ERROR_RECOGNIZER_BUSY after words finishes cleanly preserving captured words.
        assertEquals(
            DictationErrorPolicy.Action.FinishCleanly,
            DictationErrorPolicy.decide(error = 5, stopped = false, producedText = true, transientRetries = 0),
        )
        assertEquals(
            DictationErrorPolicy.Action.FinishCleanly,
            DictationErrorPolicy.decide(error = 8, stopped = false, producedText = true, transientRetries = 0),
        )
        // ERROR_CLIENT before any words falls back through the recognizer chain.
        assertEquals(
            DictationErrorPolicy.Action.FallbackOrFail,
            DictationErrorPolicy.decide(error = 5, stopped = false, producedText = false, transientRetries = 0),
        )
    }
}
