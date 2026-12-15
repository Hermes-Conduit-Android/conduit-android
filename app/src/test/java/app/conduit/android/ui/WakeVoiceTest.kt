package app.conduit.android.ui

import android.speech.SpeechRecognizer
import app.conduit.android.voice.wakeErrorIsFailure
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** When a wake phrase's recognizer counts as broken (issue #229). */
class WakeVoiceTest {
    @Test
    fun `only silence well after ready is not a recognizer failure`() {
        assertTrue(wakeErrorIsFailure(SpeechRecognizer.ERROR_NO_MATCH, sinceReadyMs = 499))
        assertTrue(wakeErrorIsFailure(SpeechRecognizer.ERROR_SPEECH_TIMEOUT, sinceReadyMs = null))
        assertFalse(wakeErrorIsFailure(SpeechRecognizer.ERROR_NO_MATCH, sinceReadyMs = 3_000))
        assertTrue(wakeErrorIsFailure(SpeechRecognizer.ERROR_RECOGNIZER_BUSY, sinceReadyMs = 3_000))
        assertTrue(wakeErrorIsFailure(SpeechRecognizer.ERROR_CLIENT, sinceReadyMs = 3_000))
    }
}
