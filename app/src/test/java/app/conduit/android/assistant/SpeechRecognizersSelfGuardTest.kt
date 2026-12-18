package app.conduit.android.assistant

import app.conduit.android.voice.SpeechRecognizers
import app.conduit.android.voice.SpeechRecognizers.RecognizerService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechRecognizersSelfGuardTest {
    private val own = "app.conduit.android"
    private val ownService = RecognizerService(own, "app.conduit.android.assistant.ConduitRecognitionService")
    private val google = RecognizerService("com.google.android.googlequicksearchbox", "com.google.android.voicesearch.serviceapi.GoogleRecognitionService")
    private val other = RecognizerService("com.example.recognizer", "com.example.recognizer.Service")
    private val system = RecognizerService("com.google.android.as", "com.google.android.as.Service")
    private val tts = RecognizerService("com.google.android.tts", "com.google.android.tts.Service")

    @Test
    fun `detects when the system default recognizer is Conduit itself`() {
        assertTrue(SpeechRecognizers.isOwnRecognitionSetting("$own/.assistant.ConduitRecognitionService", own))
        assertTrue(SpeechRecognizers.isOwnRecognitionSetting(" $own/app.conduit.android.assistant.ConduitRecognitionService ", own))
        assertFalse(SpeechRecognizers.isOwnRecognitionSetting("$own.other/.Service", own))
        assertFalse(SpeechRecognizers.isOwnRecognitionSetting(null, own))
        assertFalse(SpeechRecognizers.isOwnRecognitionSetting("", own))
    }

    @Test
    fun `system default is skipped when Conduit is the configured service`() {
        assertFalse(SpeechRecognizers.shouldOfferSystemDefault("$own/.assistant.ConduitRecognitionService", own))
        assertTrue(SpeechRecognizers.shouldOfferSystemDefault("$other/.Service", own))
        assertTrue(SpeechRecognizers.shouldOfferSystemDefault(null, own))
    }

    @Test
    fun `other recognizers never include Conduit and keep priority order`() {
        val candidates = SpeechRecognizers.otherRecognitionServices(
            listOf(ownService, tts, system, other, google), own, "$own/.assistant.ConduitRecognitionService",
        )
        assertEquals(listOf(google, other, system, tts), candidates)
        assertFalse(candidates.any { it.packageName == own })
    }

    @Test
    fun `a non-self configured default is preferred first`() {
        val candidates = SpeechRecognizers.otherRecognitionServices(
            listOf(ownService, tts, google, other), own, "com.example.recognizer/com.example.recognizer.Service",
        )
        assertEquals(other, candidates.first())
        assertFalse(candidates.any { it.packageName == own })
    }

    @Test
    fun `no other recognizer leaves nothing to proxy`() {
        assertTrue(
            SpeechRecognizers.otherRecognitionServices(
                listOf(ownService), own, "$own/.assistant.ConduitRecognitionService",
            ).isEmpty(),
        )
    }
}
