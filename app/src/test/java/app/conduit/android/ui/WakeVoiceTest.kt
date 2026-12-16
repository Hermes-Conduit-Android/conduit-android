package app.conduit.android.ui

import android.app.Application
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import app.conduit.android.voice.SpeechRecognizerProfile
import app.conduit.android.voice.SpeechRecognizers
import app.conduit.android.voice.VoicePrefs
import app.conduit.android.voice.wakeCandidates
import app.conduit.android.voice.wakeErrorIsFailure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Where a wake phrase opens the voice, and when its recognizer counts as broken (issue #229). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class WakeVoiceTest {
    private val last = "s1" to "mira"

    @Test
    fun `the chat on screen, else the last chat, else the Bot Chat`() {
        assertEquals(WakeVoiceTarget.OnScreen, wakeVoiceTarget(ChatStoredRoute.PATTERN, false, last))
        assertEquals(WakeVoiceTarget.OnScreen, wakeVoiceTarget("project-chat?cwd={cwd}", false, last))
        assertEquals(WakeVoiceTarget.Chat("s1", "mira"), wakeVoiceTarget("sessions", false, last))
        assertEquals(WakeVoiceTarget.BotChat, wakeVoiceTarget("sessions", false, null))
    }

    @Test
    fun `starting fresh opens a new chat unless on the new-chat route`() {
        assertEquals(WakeVoiceTarget.NewChat, wakeVoiceTarget(ChatStoredRoute.PATTERN, true, last))
        assertEquals(WakeVoiceTarget.OnScreen, wakeVoiceTarget("chat/new", true, last))
    }

    @Test
    fun `sign-in opens nothing`() {
        assertEquals(WakeVoiceTarget.Ignore, wakeVoiceTarget("signin", false, null))
        assertEquals(WakeVoiceTarget.Ignore, wakeVoiceTarget("", true, last))
    }

    @Test
    fun `the last chat belongs to its dashboard and blanks never match`() {
        val prefs = VoicePrefs(RuntimeEnvironment.getApplication())
        listOf(null, "", " ").forEach { prefs.setLastChat(it, "s1", null); assertNull(prefs.lastChat(it)) }
        prefs.setLastChat("https://a", "s1", "mira")
        prefs.setLastChat("https://b", " ", null)
        assertEquals(last, prefs.lastChat("https://a"))
        assertNull(prefs.lastChat("https://b"))
    }

    @Test
    fun `wake candidates combine stable and unstable partial text`() {
        assertEquals(listOf("hey", "hey hermes", "hermes"), wakeCandidates(listOf("hey"), listOf("hermes")))
        assertEquals(listOf("hey hermes"), wakeCandidates(emptyList(), listOf("hey hermes")))
        assertEquals(listOf("hey hermes"), wakeCandidates(listOf("hey hermes"), emptyList()))
        assertEquals(listOf("ok hermes"), wakeCandidates(listOf(""), listOf("ok hermes")))
    }

    @Test
    fun `buildIntent stores silence and minimum-length extras as Int for RecognitionService`() {
        val app = RuntimeEnvironment.getApplication()
        for (profile in SpeechRecognizerProfile.entries) {
            val intent = SpeechRecognizers.buildIntent(app, profile, listOf("Hey Hermes"))
            assertEquals(profile.completeSilenceMillis.toInt(), intent.getIntExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, -1))
            assertEquals(profile.possiblyCompleteSilenceMillis.toInt(), intent.getIntExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, -1))
            assertEquals(profile.minimumLengthMillis.toInt(), intent.getIntExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, -1))
        }
    }

    @Test
    fun `only silence well after ready is not a recognizer failure`() {
        assertTrue(wakeErrorIsFailure(SpeechRecognizer.ERROR_NO_MATCH, sinceReadyMs = 499))
        assertTrue(wakeErrorIsFailure(SpeechRecognizer.ERROR_SPEECH_TIMEOUT, sinceReadyMs = null))
        assertFalse(wakeErrorIsFailure(SpeechRecognizer.ERROR_NO_MATCH, sinceReadyMs = 3_000))
        assertTrue(wakeErrorIsFailure(SpeechRecognizer.ERROR_RECOGNIZER_BUSY, sinceReadyMs = 3_000))
        assertTrue(wakeErrorIsFailure(SpeechRecognizer.ERROR_CLIENT, sinceReadyMs = 3_000))
    }
}
