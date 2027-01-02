package app.conduit.android.voice

import android.app.Application
import android.os.Bundle
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import app.conduit.android.data.VoiceBackend
import java.time.Duration
import java.util.concurrent.Semaphore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAudioRecord
import org.robolectric.shadows.ShadowSpeechRecognizer
import org.robolectric.util.ReflectionHelpers

/** When a hands-free turn ends, with each [TurnPause] and either engine. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class VoiceListenerTest {
    private var backend: VoiceBackend? = null
    private val listener = VoiceListener(RuntimeEnvironment.getApplication(), { backend })
    private var result: VoiceListener.Result? = null

    @Before fun offerARecognizer() = ShadowSpeechRecognizer.setIsOnDeviceRecognitionAvailable(true)

    @After fun close() = listener.destroy()

    private val recognizer get() = shadowOf(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
    private val callbacks: RecognitionListener
        get() = ReflectionHelpers.getField(ReflectionHelpers.callInstanceMethod(recognizer, "getState"), "recognitionListener")

    private fun pass(millis: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis))

    private fun heard(text: String) =
        Bundle().apply { putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(text)) }

    private fun listen(pause: TurnPause, manual: Boolean = false) {
        listener.listen(DictationEngine.Android, emptyList(), manual, pause) { result = it }
        pass(200) // The wait after an earlier recognizer.
        callbacks.onReadyForSpeech(Bundle())
        pass(1_000)
    }

    private fun silenceAskedFor() =
        recognizer.lastRecognizerIntent.getIntExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 0)

    @Test fun `ready without words or an end times out even after a false beginning`() {
        val hearing = mutableListOf<Boolean>()
        listener.onHearing = { hearing += it }
        listen(TurnPause.Standard)
        pass(12_000)
        assertEquals(VoiceListener.Result.Silence, result)

        result = null
        listen(TurnPause.Longer)
        callbacks.onBeginningOfSpeech()
        repeat(10) { callbacks.onRmsChanged(5f); pass(1_000) }
        assertEquals(listOf(true, false), hearing)
        pass(3_000)
        assertEquals(VoiceListener.Result.Silence, result)
    }

    @Test fun `a long final-only turn can finish during the stop grace period`() {
        listen(TurnPause.Standard)
        callbacks.onBeginningOfSpeech()
        pass(4_000) // A pause can outlast the hearing indicator.
        repeat(100) {
            callbacks.onRmsChanged(0f)
            callbacks.onRmsChanged(6f)
            pass(1_000)
        }
        assertNull(result)
        pass(11_100)
        callbacks.onResults(heard("a long answer"))
        assertEquals(VoiceListener.Result.Words("A long answer."), result)
    }

    @Test fun `late callbacks cannot end the replacement recognizer or the next turn`() {
        listen(TurnPause.Standard)
        val old = callbacks
        old.onError(SpeechRecognizer.ERROR_RECOGNIZER_BUSY)
        pass(300)
        val replacement = callbacks
        assertNotSame(old, replacement)
        replacement.onReadyForSpeech(Bundle())
        old.onResults(heard("late"))
        assertNull(result)
        listener.cancel()
        listen(TurnPause.Standard)
        replacement.onError(SpeechRecognizer.ERROR_AUDIO)
        replacement.onResults(heard("late"))
        assertNull(result)
        callbacks.onResults(heard("here"))
        assertEquals(VoiceListener.Result.Words("Here."), result)
    }

    /** Feed one complete slice at a time and keep the next read blocked. */
    @Suppress("DEPRECATION")
    private fun withMic(signal: ByteArray? = null, test: (feed: (Byte) -> Unit) -> Unit) {
        val slices = Semaphore(0)
        val read = Semaphore(0)
        var sample: Byte = 0
        ShadowAudioRecord.setSource(object : ShadowAudioRecord.AudioRecordSource {
            override fun readInByteArray(audioData: ByteArray, offsetInBytes: Int, sizeInBytes: Int, isBlocking: Boolean): Int {
                read.release()
                slices.acquire()
                if (sample != 0.toByte() && signal != null) signal.copyInto(audioData) else audioData.fill(sample)
                return sizeInBytes
            }
        })
        try {
            fun awaitRead() = assertTrue(read.tryAcquire(5, java.util.concurrent.TimeUnit.SECONDS))
            var first = true
            test { value ->
                if (first) { awaitRead(); first = false }
                sample = value
                slices.release()
                awaitRead()
                pass(100)
            }
        } finally {
            listener.cancel()
            slices.release()
            ShadowAudioRecord.clearSource()
        }
    }

    private fun awaitResult() {
        val deadline = System.nanoTime() + 2_000_000_000L
        while (result == null && System.nanoTime() < deadline) { Thread.sleep(10); pass(10) }
    }

    @Test fun `a stuck Hermes read ends without reporting a ready microphone`() = withMic {
        backend = object : VoiceBackend {
            override suspend fun transcribe(dataUrl: String) = error("No audio to upload")
            override suspend fun speak(text: String) = byteArrayOf()
        }
        val ready = mutableListOf<Boolean>()
        listener.onReadyChanged = { ready += it }
        listener.listen(DictationEngine.Hermes, emptyList()) { result = it }
        pass(12_000)
        assertTrue(result is VoiceListener.Result.Failed)
        assertTrue(ready.isEmpty())
    }

    @Test fun `repeated live words cannot hold a Hermes turn and survive an empty upload`() {
        checkLiveTimeout { "" }
    }

    @Test fun `live words survive a timeout followed by an upload failure`() {
        checkLiveTimeout { error("Upload failed") }
    }

    private fun checkLiveTimeout(upload: () -> String) = withMic { feed ->
        lateinit var live: HermesLiveTranscription
        backend = object : VoiceBackend {
            override suspend fun openLiveTranscription(sampleRate: Int, onPartial: (String) -> Unit): HermesLiveTranscription {
                val socket = object : SpeechSocket {
                    override fun send(text: String) = true
                    override fun send(bytes: ByteArray) = true
                    override fun close() = Unit
                }
                live = HermesLiveTranscription(socket, sampleRate, 10, onPartial) {}
                return live
            }
            override suspend fun transcribe(dataUrl: String) = upload()
            override suspend fun speak(text: String) = byteArrayOf()
        }
        var transcribing = false
        listener.onTranscribing = { transcribing = true }
        listener.listen(DictationEngine.Hermes, emptyList()) { result = it }
        repeat(3) {
            live.onText("""{"type":"partial","text":"hello"}""")
            feed(0x20)
            pass(3_900)
        }
        assertTrue(transcribing)
        awaitResult()
        assertEquals(VoiceListener.Result.Words("hello"), result)
    }

    @Test fun `a listening tap sends the Android partial even during a longer pause`() {
        listen(TurnPause.Longest)
        callbacks.onPartialResults(heard("last words"))
        listener.finishTurn()
        pass(3_000)
        assertEquals(VoiceListener.Result.Words("Last words."), result)
    }

    private fun faintSpeech(): ByteArray {
        val pcm = java.nio.ByteBuffer.allocate(3_200).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        repeat(1_600) { i ->
            val hz = 130 + i / 400 * 47
            pcm.putShort((80 * kotlin.math.sin(2 * Math.PI * hz * i / 16_000)).toInt().toShort())
        }
        return pcm.array()
    }

    @Test fun `a blocked microphone during the release tail still sends accepted faint speech`() = withMic(faintSpeech()) { feed ->
        backend = object : VoiceBackend {
            override suspend fun transcribe(dataUrl: String) = "quiet words"
            override suspend fun speak(text: String) = byteArrayOf()
        }
        listener.listen(DictationEngine.Hermes, emptyList()) { result = it }
        repeat(3) { feed(0); feed(1) }
        // The last slice was delivered 100 ms ago. The blocked read expires 100 ms after Send.
        pass(11_800)
        assertNull(result)
        listener.finishTurn()
        pass(100)
        awaitResult()
        assertEquals(VoiceListener.Result.Words("quiet words"), result)
    }

    @Suppress("DEPRECATION")
    @Test fun `push to talk still uploads when the microphone breaks after letting go`() {
        val reading = Semaphore(0)
        val breaks = Semaphore(0)
        ShadowAudioRecord.setSource(object : ShadowAudioRecord.AudioRecordSource {
            override fun readInByteArray(audioData: ByteArray, offsetInBytes: Int, sizeInBytes: Int, isBlocking: Boolean): Int {
                reading.release()
                breaks.acquire()
                breaks.release()
                return 0
            }
        })
        try {
            backend = object : VoiceBackend {
                override suspend fun transcribe(dataUrl: String) = "quiet words"
                override suspend fun speak(text: String) = byteArrayOf()
            }
            listener.listen(DictationEngine.Hermes, emptyList(), manual = true) { result = it }
            assertTrue(reading.tryAcquire(5, java.util.concurrent.TimeUnit.SECONDS))
            listener.finishManual()
            breaks.release()
            // Less than the 300 ms release tail, so the broken microphone is what ends it.
            val deadline = System.nanoTime() + 2_000_000_000L
            while (result == null && System.nanoTime() < deadline) { Thread.sleep(10); pass(0) }
            assertEquals(VoiceListener.Result.Words("quiet words"), result)
        } finally {
            listener.cancel()
            breaks.release()
            ShadowAudioRecord.clearSource()
        }
    }

    @Test fun `a failed upload without live words still reports failure`() = withMic { feed ->
        backend = object : VoiceBackend {
            override suspend fun transcribe(dataUrl: String) = error("Upload failed")
            override suspend fun speak(text: String) = byteArrayOf()
        }
        listener.listen(DictationEngine.Hermes, emptyList()) { result = it }
        feed(0x20)
        listener.finishTurn()
        pass(300)
        awaitResult()
        assertTrue(result is VoiceListener.Result.Failed)
    }

    @Test fun `a tap rescues faint speech even as the no-speech timeout expires`() {
        var uploads = 0
        backend = object : VoiceBackend {
            override suspend fun transcribe(dataUrl: String): String { uploads++; return "quiet words" }
            override suspend fun speak(text: String) = byteArrayOf()
        }
        for (tap in listOf(false, true)) withMic(faintSpeech()) { feed ->
            result = null
            listener.listen(DictationEngine.Hermes, emptyList()) { result = it }
            repeat(119) { feed(if (it == 2 || it == 6 || it == 10) 1 else 0) }
            assertNull(result)
            if (tap) listener.finishTurn()
            repeat(2) { if (result == null) feed(0) }
            if (tap) { pass(300); awaitResult() }
            assertEquals(if (tap) VoiceListener.Result.Words("quiet words") else VoiceListener.Result.Silence, result)
            assertEquals(if (tap) 1 else 0, uploads)
        }
    }

    @Test fun `a listening tap uploads speech without live words but skips a quiet room`() {
        var uploads = 0
        backend = object : VoiceBackend {
            override suspend fun transcribe(dataUrl: String): String {
                uploads++
                return "from the recording"
            }
            override suspend fun speak(text: String) = byteArrayOf()
        }
        for (speech in listOf(false, true)) withMic { feed ->
            result = null
            listener.listen(DictationEngine.Hermes, emptyList()) { result = it }
            repeat(6) { feed(if (speech) 0x20 else 0x01) }
            listener.finishTurn()
            listener.finishTurn()
            if (speech) { pass(300); awaitResult() }
            assertEquals(if (speech) VoiceListener.Result.Words("from the recording") else VoiceListener.Result.Silence, result)
            assertEquals(if (speech) 1 else 0, uploads)
        }
    }

    @Test fun `standard ends the turn with the recognizer or 1,8 s after the last words`() {
        listen(TurnPause.Standard)
        assertEquals(1_200, silenceAskedFor())
        callbacks.onPartialResults(heard("I was thinking"))
        callbacks.onResults(heard("I was thinking"))
        assertEquals(VoiceListener.Result.Words("I was thinking."), result)

        result = null
        listen(TurnPause.Standard)
        callbacks.onPartialResults(heard("I was thinking"))
        pass(1_800 + 649)
        assertNull(result)
        pass(1)
        assertEquals(VoiceListener.Result.Words("I was thinking."), result)
    }

    @Test fun `hearing follows the voice, not the open microphone`() {
        val hearing = mutableListOf<Boolean>()
        listener.onHearing = { hearing += it }
        listen(TurnPause.Longer)
        callbacks.onRmsChanged(4f)
        assertEquals(emptyList<Boolean>(), hearing)
        callbacks.onBeginningOfSpeech()
        callbacks.onRmsChanged(6f)
        assertEquals(listOf(true), hearing)
        callbacks.onEndOfSpeech()
        assertEquals(listOf(true, false), hearing)
        callbacks.onPartialResults(heard("about dinner"))
        pass(1_000)
        callbacks.onRmsChanged(0f)
        assertEquals(listOf(true, false, true, false), hearing)
        listener.onHearing = null
    }

    @Test fun `hearing ends after late words even without another level`() {
        val hearing = mutableListOf<Boolean>()
        listener.onHearing = { hearing += it }
        listen(TurnPause.Longer)
        callbacks.onBeginningOfSpeech()
        callbacks.onEndOfSpeech()
        callbacks.onPartialResults(heard("about dinner"))
        assertEquals(listOf(true, false, true), hearing)
        pass(1_000)
        assertEquals(listOf(true, false, true, false), hearing)
        listener.onHearing = null
    }

    @Test fun `hearing lasts until speech ends even without partial results`() {
        val hearing = mutableListOf<Boolean>()
        listener.onHearing = { hearing += it }
        listen(TurnPause.Standard)
        callbacks.onBeginningOfSpeech()
        repeat(3) {
            pass(1_000)
            callbacks.onRmsChanged(6f)
        }
        assertEquals(listOf(true), hearing)
        callbacks.onEndOfSpeech()
        assertEquals(listOf(true, false), hearing)
        listener.onHearing = null
    }

    @Test fun `hearing ends when the recognizer stops, is replaced or is cancelled`() {
        val hearing = mutableListOf<Boolean>()
        listener.onHearing = { hearing += it }
        fun endsHearing(stop: () -> Unit) {
            hearing.clear()
            listen(TurnPause.Longer)
            callbacks.onBeginningOfSpeech()
            stop()
            assertEquals(listOf(true, false), hearing)
        }
        endsHearing { listener.cancel() }
        endsHearing { callbacks.onError(SpeechRecognizer.ERROR_RECOGNIZER_BUSY) }
        endsHearing {
            // The longer pause keeps this turn going, but the recognizer has stopped.
            callbacks.onPartialResults(heard("I was thinking"))
            callbacks.onResults(heard("I was thinking"))
        }
        listener.onHearing = null
    }

    @Test fun `a longer pause outlasts a recognizer that stops early and keeps every word`() {
        listen(TurnPause.Longer)
        assertEquals(4_500, silenceAskedFor())
        val firstStart = recognizer.lastRecognizerIntent
        callbacks.onPartialResults(heard("I was thinking"))
        callbacks.onEndOfSpeech()
        pass(1_200)
        callbacks.onResults(heard("I was thinking"))
        pass(200)
        assertNull(result)
        assertNotSame(firstStart, recognizer.lastRecognizerIntent)

        // Speaking again starts the pause again.
        pass(2_000)
        callbacks.onPartialResults(heard("about dinner"))
        pass(3_499)
        assertNull(result)
        pass(1)
        callbacks.onResults(heard("about dinner"))
        assertEquals(VoiceListener.Result.Words("I was thinking. About dinner."), result)
    }

    @Test fun `errors during a longer pause do not lose the words or make it longer`() {
        listen(TurnPause.Longer)
        callbacks.onPartialResults(heard("I was thinking"))
        repeat(3) {
            pass(1_000)
            callbacks.onError(if (it == 0) SpeechRecognizer.ERROR_NO_MATCH else SpeechRecognizer.ERROR_RECOGNIZER_BUSY)
        }
        pass(499)
        assertNull(result)
        pass(1)
        callbacks.onError(SpeechRecognizer.ERROR_RECOGNIZER_BUSY)
        assertEquals(VoiceListener.Result.Words("I was thinking."), result)
    }

    @Test fun `a second error does not start the recognizer twice`() {
        listen(TurnPause.Longer)
        val firstStart = recognizer.lastRecognizerIntent
        callbacks.onPartialResults(heard("I was thinking"))
        callbacks.onResults(heard("I was thinking"))
        pass(100)
        callbacks.onError(SpeechRecognizer.ERROR_CLIENT)
        pass(199)
        assertSame(firstStart, recognizer.lastRecognizerIntent)
        pass(1)
        assertNotSame(firstStart, recognizer.lastRecognizerIntent)
    }

    @Test fun `a recognizer without partial results ends its own turn`() {
        listen(TurnPause.Longer)
        callbacks.onResults(heard("I was thinking"))
        assertEquals(VoiceListener.Result.Words("I was thinking."), result)
    }

    @Test fun `segments do not end a longer pause`() {
        listen(TurnPause.Longer)
        val onlyStart = recognizer.lastRecognizerIntent
        callbacks.onSegmentResults(heard("I was thinking"))
        pass(3_000)
        callbacks.onPartialResults(heard("about dinner"))
        pass(3_499)
        assertNull(result)
        assertSame(onlyStart, recognizer.lastRecognizerIntent)
        pass(1 + 650)
        assertEquals(VoiceListener.Result.Words("I was thinking. About dinner."), result)
    }

    @Test fun `a longer pause changes neither silence nor push to talk`() {
        listen(TurnPause.Longest)
        assertEquals(6_000, silenceAskedFor())
        callbacks.onError(SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
        assertEquals(VoiceListener.Result.Silence, result)

        listen(TurnPause.Longest, manual = true)
        assertEquals(60_000, silenceAskedFor())
    }

    @Test
    @Suppress("DEPRECATION")
    fun `Hermes cuts the recording after the chosen pause`() {
        backend = object : VoiceBackend {
            override suspend fun transcribe(dataUrl: String) = "hello"
            override suspend fun speak(text: String) = byteArrayOf()
        }
        val slices = Semaphore(0)
        val read = Semaphore(0)
        var loud = true
        ShadowAudioRecord.setSource(object : ShadowAudioRecord.AudioRecordSource {
            override fun readInByteArray(audioData: ByteArray, offsetInBytes: Int, sizeInBytes: Int, isBlocking: Boolean): Int {
                read.release()
                slices.acquire()
                audioData.fill(if (loud) 0x20 else 0, offsetInBytes, offsetInBytes + sizeInBytes)
                return sizeInBytes
            }
        })
        fun hear(speech: Boolean, millis: Int) {
            loud = speech
            repeat(millis / 50) {
                slices.release()
                read.acquire()
                pass(50)
            }
        }
        try {
            for ((pause, millis) in listOf(TurnPause.Standard to 1_250, TurnPause.Longer to 3_500, TurnPause.Longest to 5_000)) {
                var ended = false
                val hearing = mutableListOf<Boolean>()
                listener.onHearing = { hearing += it }
                listener.onTranscribing = { ended = true }
                listener.listen(DictationEngine.Hermes, emptyList(), pause = pause) {}
                read.acquire()
                assertEquals(emptyList<Boolean>(), hearing)
                hear(speech = true, millis = 500)
                assertEquals(listOf(true), hearing)
                hear(speech = false, millis = millis - 50)
                assertEquals(listOf(true, false), hearing)
                assertFalse("$pause ended early", ended)
                hear(speech = false, millis = 50)
                assertTrue("$pause did not end", ended)
                listener.cancel()
                slices.release()
                read.drainPermits()
            }

            // Push to talk can be let go while the voice is still heard.
            val hearing = mutableListOf<Boolean>()
            listener.onHearing = { hearing += it }
            listener.listen(DictationEngine.Hermes, emptyList(), manual = true) {}
            read.acquire()
            hear(speech = true, millis = 500)
            assertEquals(listOf(true), hearing)
            listener.finishManual()
            pass(300)
            assertEquals(listOf(true, false), hearing)
        } finally {
            slices.release(100)
            ShadowAudioRecord.clearSource()
        }
    }
}
