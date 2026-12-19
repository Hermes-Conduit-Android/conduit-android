package app.conduit.android.voice

import android.media.AudioManager
import android.speech.RecognizerIntent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechRecognizersTest {
    private class FakeAudioController(
        private val volumes: MutableMap<Int, Int>,
        private val muted: MutableSet<Int> = mutableSetOf(),
        private val securityDeniedStreams: Set<Int> = emptySet(),
        private val failUnmuteStreams: Set<Int> = emptySet(),
    ) : AudioStreamController {
        val muteCalls = mutableListOf<Int>()
        val unmuteCalls = mutableListOf<Int>()

        override fun isStreamMuted(stream: Int): Boolean = stream in muted
        override fun streamVolume(stream: Int): Int = volumes[stream] ?: 0
        override fun muteStream(stream: Int) {
            if (stream in securityDeniedStreams) throw SecurityException("DND blocks stream $stream")
            muteCalls += stream
            muted += stream
        }
        override fun unmuteStream(stream: Int) {
            unmuteCalls += stream
            if (stream in failUnmuteStreams) throw SecurityException("unmute blocked $stream")
            muted -= stream
        }
    }

    @Test fun theNextRecognizerIsTriedOnlyBeforeAnyWords() {
        assertTrue(SpeechRecognizers.canTryNext(makerIndex = 0, makerCount = 3, heardWords = false))
        // The chain is done (or there was only one).
        assertFalse(SpeechRecognizers.canTryNext(makerIndex = 2, makerCount = 3, heardWords = false))
        assertFalse(SpeechRecognizers.canTryNext(makerIndex = 0, makerCount = 1, heardWords = false))
        // Words already came: the error is the person's, not the recognizer's.
        assertFalse(SpeechRecognizers.canTryNext(makerIndex = 0, makerCount = 3, heardWords = true))
    }

    @Test fun recognizerProfilesConfigureGenerousSilenceAndPartials() {
        val dictation = SpeechRecognizerProfile.Dictation
        assertTrue(dictation.partialResults)
        assertTrue(dictation.completeSilenceMillis >= 10_000L)
        assertTrue(dictation.possiblyCompleteSilenceMillis >= 5_000L)
        assertTrue(dictation.minimumLengthMillis >= 10_000L)
        assertTrue(dictation.enableFormatting)
        assertEquals(RecognizerIntent.FORMATTING_OPTIMIZE_LATENCY, dictation.formattingStrategy)
        assertEquals(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, dictation.segmentedSessionExtra)

        val voiceTurn = SpeechRecognizerProfile.VoiceTurn
        assertTrue(voiceTurn.partialResults)
        assertEquals(1_200L, voiceTurn.completeSilenceMillis)
        assertEquals(900L, voiceTurn.possiblyCompleteSilenceMillis)
        assertEquals(1_500L, voiceTurn.minimumLengthMillis)
        assertTrue(voiceTurn.enableFormatting)
        assertEquals(RecognizerIntent.FORMATTING_OPTIMIZE_LATENCY, voiceTurn.formattingStrategy)
        assertEquals(null, voiceTurn.segmentedSessionExtra)

        val manual = SpeechRecognizerProfile.VoiceTurnManual
        assertTrue(manual.partialResults)
        assertEquals(60_000L, manual.completeSilenceMillis)
        assertEquals(60_000L, manual.possiblyCompleteSilenceMillis)
        assertEquals(60_000L, manual.minimumLengthMillis)
        assertTrue(manual.enableFormatting)
        assertEquals(RecognizerIntent.FORMATTING_OPTIMIZE_LATENCY, manual.formattingStrategy)
        assertEquals(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, manual.segmentedSessionExtra)

        val wake = SpeechRecognizerProfile.Wake
        assertTrue(wake.partialResults)
        assertEquals(25_000L, wake.completeSilenceMillis)
        assertEquals(25_000L, wake.possiblyCompleteSilenceMillis)
        assertEquals(25_000L, wake.minimumLengthMillis)
        assertFalse(wake.enableFormatting)
        assertEquals(null, wake.formattingStrategy)
        assertEquals(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, wake.segmentedSessionExtra)
    }

    @Test fun mergePartialTextCombinesStableAndUnstableWithoutDuplicating() {
        assertEquals("", SpeechRecognizers.mergePartialText("", ""))
        assertEquals("hello", SpeechRecognizers.mergePartialText("", " hello "))
        assertEquals("hello", SpeechRecognizers.mergePartialText(" hello ", ""))
        assertEquals("What time is it", SpeechRecognizers.mergePartialText("What time", "is it"))
        assertEquals("Hello, world", SpeechRecognizers.mergePartialText("Hello", ", world"))
        assertEquals("can't", SpeechRecognizers.mergePartialText("can", "'t"))
        assertEquals("Hello world today", SpeechRecognizers.mergePartialText("Hello world", "Hello world today"))
        assertEquals("Hello world", SpeechRecognizers.mergePartialText("Hello world", "world"))
        assertEquals("going in", SpeechRecognizers.mergePartialText("going", "in"))
        assertEquals("你好世界", SpeechRecognizers.mergePartialText("你好", "世界"))
    }

    @Test fun pickFormattedHypothesisPrefersSameWordPunctuatedTwin() {
        assertEquals(
            "Hello, are you there?",
            SpeechRecognizers.pickFormattedHypothesis(listOf("hello are you there", "Hello, are you there?")),
        )
        // Never swap to a lower-ranked candidate whose words differ.
        assertEquals(
            "check my calendar",
            SpeechRecognizers.pickFormattedHypothesis(listOf("check my calendar", "Check, my colander!")),
        )
    }

    @Test fun cueSuppressorMutesActiveStreamsAndRestoresIdempotently() {
        val fake = FakeAudioController(
            volumes = mutableMapOf(
                AudioManager.STREAM_MUSIC to 8,
                AudioManager.STREAM_NOTIFICATION to 5,
                AudioManager.STREAM_SYSTEM to 4,
                AudioManager.STREAM_DTMF to 3,
            ),
        )
        val suppressor = SpeechCueSuppressor(fake)

        suppressor.suppress()
        assertTrue(suppressor.isSuppressed)
        assertEquals(SpeechCueSuppressor.DEFAULT_STREAMS, fake.muteCalls)
        // Notification earcon stream must be muted before STREAM_MUSIC's slower multi-device update.
        assertTrue(
            fake.muteCalls.indexOf(AudioManager.STREAM_NOTIFICATION) <
                fake.muteCalls.indexOf(AudioManager.STREAM_MUSIC),
        )

        // Second suppress while active is a no-op.
        suppressor.suppress()
        assertEquals(SpeechCueSuppressor.DEFAULT_STREAMS.size, fake.muteCalls.size)

        suppressor.restore()
        assertFalse(suppressor.isSuppressed)
        assertEquals(SpeechCueSuppressor.DEFAULT_STREAMS, fake.unmuteCalls)
        assertFalse(fake.isStreamMuted(AudioManager.STREAM_MUSIC))
        assertFalse(fake.isStreamMuted(AudioManager.STREAM_NOTIFICATION))
        assertFalse(fake.isStreamMuted(AudioManager.STREAM_SYSTEM))
        assertFalse(fake.isStreamMuted(AudioManager.STREAM_DTMF))

        // Second restore is a no-op.
        suppressor.restore()
        assertEquals(SpeechCueSuppressor.DEFAULT_STREAMS.size, fake.unmuteCalls.size)
    }

    @Test fun cueSuppressorNeverUnmutesAlreadyMutedOrZeroVolumeStreams() {
        val fake = FakeAudioController(
            volumes = mutableMapOf(
                AudioManager.STREAM_MUSIC to 7,
                AudioManager.STREAM_NOTIFICATION to 0,
                AudioManager.STREAM_SYSTEM to 5,
            ),
            muted = mutableSetOf(AudioManager.STREAM_SYSTEM),
        )
        val suppressor = SpeechCueSuppressor(fake)

        suppressor.suppress()
        assertEquals(listOf(AudioManager.STREAM_MUSIC), fake.muteCalls)

        suppressor.restore()
        assertEquals(listOf(AudioManager.STREAM_MUSIC), fake.unmuteCalls)
        // User's already-muted STREAM_SYSTEM stays muted.
        assertTrue(fake.isStreamMuted(AudioManager.STREAM_SYSTEM))
        assertFalse(fake.isStreamMuted(AudioManager.STREAM_MUSIC))
    }

    @Test fun cueSuppressorSurvivesDoNotDisturbSecurityExceptionPerStream() {
        val fake = FakeAudioController(
            volumes = mutableMapOf(
                AudioManager.STREAM_MUSIC to 9,
                AudioManager.STREAM_NOTIFICATION to 6,
                AudioManager.STREAM_SYSTEM to 6,
            ),
            securityDeniedStreams = setOf(AudioManager.STREAM_NOTIFICATION, AudioManager.STREAM_SYSTEM),
        )
        val suppressor = SpeechCueSuppressor(fake)

        suppressor.suppress()
        assertTrue(suppressor.isSuppressed)
        assertEquals(listOf(AudioManager.STREAM_MUSIC), fake.muteCalls)

        suppressor.restore()
        assertFalse(suppressor.isSuppressed)
        assertEquals(listOf(AudioManager.STREAM_MUSIC), fake.unmuteCalls)
    }

    @Test fun cueSuppressorRestoresRemainingStreamsEvenIfOneUnmuteThrows() {
        val fake = FakeAudioController(
            volumes = mutableMapOf(
                AudioManager.STREAM_MUSIC to 9,
                AudioManager.STREAM_NOTIFICATION to 6,
                AudioManager.STREAM_SYSTEM to 6,
            ),
            failUnmuteStreams = setOf(AudioManager.STREAM_NOTIFICATION),
        )
        val suppressor = SpeechCueSuppressor(fake)

        suppressor.suppress()
        suppressor.restore()
        assertFalse(suppressor.isSuppressed)
        assertFalse(fake.isStreamMuted(AudioManager.STREAM_MUSIC))
        assertFalse(fake.isStreamMuted(AudioManager.STREAM_SYSTEM))
    }

    @Test fun cueSuppressorSupportsMultipleTurnsCleanly() {
        val fake = FakeAudioController(
            volumes = mutableMapOf(AudioManager.STREAM_MUSIC to 10),
        )
        val suppressor = SpeechCueSuppressor(fake, listOf(AudioManager.STREAM_MUSIC))

        repeat(3) {
            suppressor.suppress()
            assertTrue(fake.isStreamMuted(AudioManager.STREAM_MUSIC))
            suppressor.restore()
            assertFalse(fake.isStreamMuted(AudioManager.STREAM_MUSIC))
        }
        assertEquals(3, fake.muteCalls.size)
        assertEquals(3, fake.unmuteCalls.size)
    }

    @Test fun sharedCueGateKeepsStreamsMutedUntilAllOverlappingSuppressorsRestore() {
        val fake = FakeAudioController(
            volumes = mutableMapOf(
                AudioManager.STREAM_MUSIC to 8,
                AudioManager.STREAM_NOTIFICATION to 5,
                AudioManager.STREAM_SYSTEM to 4,
                AudioManager.STREAM_DTMF to 3,
            ),
        )
        val gate = SpeechCueGate(fake)
        val wake = SpeechCueSuppressor(gate)
        val voice = SpeechCueSuppressor(gate)

        // Wake acquires the gate and mutes all audible streams once.
        wake.suppress()
        assertEquals(SpeechCueSuppressor.DEFAULT_STREAMS, fake.muteCalls)

        // Voice overlaps before Wake's chime tail finishes — must NOT re-mute.
        voice.suppress()
        assertEquals(SpeechCueSuppressor.DEFAULT_STREAMS.size, fake.muteCalls.size)

        // Wake's chime tail expires while Voice is still listening — streams must STAY muted.
        wake.restore()
        assertTrue(fake.unmuteCalls.isEmpty())
        assertTrue(fake.isStreamMuted(AudioManager.STREAM_MUSIC))
        assertTrue(fake.isStreamMuted(AudioManager.STREAM_DTMF))

        // Only when Voice also finishes do the streams unmute.
        voice.restore()
        assertEquals(SpeechCueSuppressor.DEFAULT_STREAMS, fake.unmuteCalls)
        assertFalse(fake.isStreamMuted(AudioManager.STREAM_MUSIC))
        assertFalse(fake.isStreamMuted(AudioManager.STREAM_DTMF))
    }
}
