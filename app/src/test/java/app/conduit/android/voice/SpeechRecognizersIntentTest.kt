package app.conduit.android.voice

import android.app.Application
import android.os.Bundle
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SpeechRecognizersIntentTest {
    private val app: Application
        get() = ApplicationProvider.getApplicationContext()

    @Test fun dictationAndVoiceTurnIntentsOptimizeLatencyAndScopeSegmentedSessions() {
        val dictation = SpeechRecognizers.buildIntent(
            context = app,
            profile = SpeechRecognizerProfile.Dictation,
            words = listOf("Hermes", "Conduit"),
            languageTag = "en-US",
        )
        assertEquals(
            RecognizerIntent.FORMATTING_OPTIMIZE_LATENCY,
            dictation.getStringExtra(RecognizerIntent.EXTRA_ENABLE_FORMATTING),
        )
        assertEquals(
            RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS,
            dictation.getStringExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION),
        )
        assertEquals(
            SpeechRecognizerProfile.Dictation.completeSilenceMillis.toInt(),
            dictation.getIntExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, -1),
        )
        assertEquals(
            listOf("Hermes", "Conduit"),
            dictation.getStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS),
        )

        val voiceTurn = SpeechRecognizers.buildIntent(app, SpeechRecognizerProfile.VoiceTurn, emptyList(), "en-US")
        assertEquals(
            RecognizerIntent.FORMATTING_OPTIMIZE_LATENCY,
            voiceTurn.getStringExtra(RecognizerIntent.EXTRA_ENABLE_FORMATTING),
        )
        assertNull(voiceTurn.getStringExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION))
        assertEquals(
            SpeechRecognizerProfile.VoiceTurn.completeSilenceMillis.toInt(),
            voiceTurn.getIntExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, -1),
        )
        assertEquals(
            SpeechRecognizerProfile.VoiceTurn.minimumLengthMillis.toInt(),
            voiceTurn.getIntExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, -1),
        )

        val wake = SpeechRecognizers.buildIntent(app, SpeechRecognizerProfile.Wake, emptyList(), "en-US")
        assertNull(wake.getStringExtra(RecognizerIntent.EXTRA_ENABLE_FORMATTING))
        assertEquals(
            RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS,
            wake.getStringExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION),
        )
    }

    @Test fun extractPartialTextIncludesUnstableTail() {
        val bundle = Bundle().apply {
            putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("Check my"))
            putStringArrayList(SpeechRecognizers.EXTRA_UNSTABLE_TEXT, arrayListOf("calendar tomorrow"))
        }
        assertEquals("Check my calendar tomorrow", SpeechRecognizers.extractPartialText(bundle))
        assertEquals("Check my", SpeechRecognizers.extractFinalText(bundle))

        val formattedBundle = Bundle().apply {
            putStringArrayList(
                SpeechRecognizer.RESULTS_RECOGNITION,
                arrayListOf("check my calendar", "Check my calendar."),
            )
        }
        assertEquals("Check my calendar.", SpeechRecognizers.extractFinalText(formattedBundle))
    }

    @Test
    @Config(sdk = [31])
    fun api33ExtrasAreOmittedBelowApi33() {
        val intent = SpeechRecognizers.buildIntent(app, SpeechRecognizerProfile.Dictation, listOf("Hermes"), "en-US")
        assertNull(intent.getStringExtra(RecognizerIntent.EXTRA_ENABLE_FORMATTING))
        assertNull(intent.getStringExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION))
        assertNull(intent.getStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS))
    }
}
