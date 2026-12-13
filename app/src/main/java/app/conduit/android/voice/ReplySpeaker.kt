package app.conduit.android.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import app.conduit.android.data.VoiceBackend
import app.conduit.android.data.tr
import app.conduit.android.net.dashboardErrorMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

/**
 * Speaks text, in Hermes' voice or this phone's: the playback side of iOS'
 * `MessageReadAloudController` and `VoiceConversationController`, which both
 * open `HermesVoiceGateway.openSpeechStream` (HermesVoiceGateway.swift:104-160).
 *
 * Port notes: iOS streams Hermes' audio over a socket and falls back to its
 * own voices when Hermes fails before any audio; this does the same with the
 * request/response route (`/api/audio/speak`), one piece of the reply at a
 * time, the next fetched while the last plays. Pause stops the phone's voice
 * at the sentence it is on and carries on from it; Hermes' audio pauses
 * where it is. A change of speed takes effect on the next sentence or piece
 * (the phone's voice) or at once (Hermes' audio).
 *
 * Main thread only. **Not built or run:** written without an Android SDK.
 */
class ReplySpeaker(context: Context, private val backend: () -> VoiceBackend?) {
    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** What happened to one [speak]. */
    sealed class Outcome {
        data object Finished : Outcome()
        data object Stopped : Outcome()
        data class Failed(val message: String) : Outcome()
    }

    var rate: Float = 1f
        private set
    var isPaused = false
        private set
    var isSpeaking = false
        private set

    private var generation = 0L
    private var onStart: (() -> Unit)? = null
    private var onEnd: ((Outcome) -> Unit)? = null
    private var job: Job? = null

    // The phone's voice.
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private val ttsWaiting = ArrayList<() -> Unit>()
    private var sentences: List<String> = emptyList()
    private var sentenceIndex = 0
    private var startedSpeaking = false

    // Hermes' voice.
    private var player: MediaPlayer? = null
    private var playerFile: File? = null
    private var pieces: List<String> = emptyList()
    private var pieceIndex = 0
    private var fetched = HashMap<Int, ByteArray>()
    private var usingHermes = false

    /**
     * Speaks [text] ([SpokenText.filter]ed by the caller as it wishes).
     * [onStart] runs when sound begins; [onEnd] once, when it finishes, is
     * stopped, or fails. A speak while one runs ends that one first.
     */
    fun speak(
        text: String,
        useHermes: Boolean,
        rate: Float,
        onStart: () -> Unit = {},
        onEnd: (Outcome) -> Unit,
    ) {
        stop()
        this.rate = rate
        this.onStart = onStart
        this.onEnd = onEnd
        isSpeaking = true
        isPaused = false
        startedSpeaking = false
        val gen = ++generation
        val hermes = if (useHermes) backend() else null
        if (hermes != null) {
            usingHermes = true
            pieces = SpokenText.chunks(SpokenText.filter(text).ifBlank { text })
            pieceIndex = 0
            fetched = HashMap()
            if (pieces.isEmpty()) { end(gen, Outcome.Finished); return }
            fetch(gen, hermes, 0) { ok ->
                if (!ok) fallBackToDevice(gen, text) else playPiece(gen, hermes)
            }
        } else {
            startDevice(gen, text)
        }
    }

    fun setRate(rate: Float) {
        this.rate = rate
        if (usingHermes) runCatching {
            player?.let { p ->
                val params = p.playbackParams.setSpeed(rate)
                if (p.isPlaying) p.playbackParams = params else {
                    // A paused MediaPlayer starts if given a speed on some releases: keep it paused.
                    p.playbackParams = params
                    if (isPaused) p.pause()
                }
            }
        }
    }

    fun pause() {
        if (!isSpeaking || isPaused) return
        isPaused = true
        if (usingHermes) runCatching { player?.pause() } else {
            // The phone's voice has no pause: stop at this sentence, keep the place.
            generation++
            tts?.stop()
        }
    }

    fun resume() {
        if (!isSpeaking || !isPaused) return
        isPaused = false
        if (usingHermes) runCatching { player?.start() } else {
            val gen = ++generation
            speakSentences(gen)
        }
    }

    fun stop() {
        if (!isSpeaking && job == null && player == null) return
        generation++
        job?.cancel(); job = null
        tts?.stop()
        releasePlayer()
        val done = onEnd
        clear()
        done?.invoke(Outcome.Stopped)
    }

    fun shutdown() {
        stop()
        tts?.shutdown(); tts = null; ttsReady = false
        scope.cancel()
    }

    private fun clear() {
        onStart = null; onEnd = null
        isSpeaking = false; isPaused = false
        sentences = emptyList(); pieces = emptyList(); fetched = HashMap()
    }

    private fun end(gen: Long, outcome: Outcome) {
        if (gen != generation) return
        releasePlayer()
        val done = onEnd
        clear()
        done?.invoke(outcome)
    }

    private fun started(gen: Long) {
        if (gen != generation || startedSpeaking) return
        startedSpeaking = true
        onStart?.invoke()
    }

    // --- the phone's voice ---

    private fun startDevice(gen: Long, text: String) {
        usingHermes = false
        val spoken = SpokenText.forDevice(text).ifBlank { SpokenText.plainMarkdown(text) }
        val taken = SpokenText.sentences(spoken)
        sentences = taken.finished + listOfNotNull(taken.rest.trim().ifEmpty { null })
        sentenceIndex = 0
        if (sentences.isEmpty()) { end(gen, Outcome.Finished); return }
        withTts(gen) { speakSentences(gen) }
    }

    private fun withTts(gen: Long, then: () -> Unit) {
        if (ttsReady) { then(); return }
        ttsWaiting.add { if (gen == generation) then() }
        if (tts != null) return
        tts = TextToSpeech(appContext) { status ->
            handler.post {
                if (status == TextToSpeech.SUCCESS) {
                    ttsReady = true
                    tts?.setOnUtteranceProgressListener(utteranceListener)
                    val waiting = ArrayList(ttsWaiting); ttsWaiting.clear()
                    waiting.forEach { it() }
                } else {
                    ttsWaiting.clear()
                    tts?.shutdown(); tts = null
                    end(generation, Outcome.Failed(tr("This phone has no voice to read with. Install a text to speech engine in Android's settings.")))
                }
            }
        }
    }

    private fun speakSentences(gen: Long) {
        val engine = tts ?: return
        if (gen != generation) return
        if (sentenceIndex >= sentences.size) { end(gen, Outcome.Finished); return }
        engine.setSpeechRate(rate)
        // The reply's own language when the voice has it; else the phone's.
        engine.language = Locale.getDefault()
        engine.speak(sentences[sentenceIndex], TextToSpeech.QUEUE_FLUSH, null, "$gen:$sentenceIndex")
    }

    private val utteranceListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {
            val gen = utteranceId?.substringBefore(':')?.toLongOrNull() ?: return
            handler.post { started(gen) }
        }

        override fun onDone(utteranceId: String?) {
            val gen = utteranceId?.substringBefore(':')?.toLongOrNull() ?: return
            handler.post {
                if (gen != generation || isPaused) return@post
                sentenceIndex++
                speakSentences(gen)
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) {
            val gen = utteranceId?.substringBefore(':')?.toLongOrNull() ?: return
            handler.post { end(gen, Outcome.Failed(tr("This phone's voice couldn't read that."))) }
        }
    }

    // --- Hermes' voice ---

    private fun fetch(gen: Long, hermes: VoiceBackend, index: Int, done: (Boolean) -> Unit = {}) {
        if (index >= pieces.size || fetched.containsKey(index)) { done(true); return }
        job = scope.launch {
            val audio = try {
                hermes.speak(pieces[index])
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (gen == generation) {
                    if (startedSpeaking) end(gen, Outcome.Failed(dashboardErrorMessage(e))) else done(false)
                }
                return@launch
            }
            if (gen != generation) return@launch
            fetched[index] = audio
            done(true)
        }
    }

    private fun playPiece(gen: Long, hermes: VoiceBackend) {
        if (gen != generation) return
        if (pieceIndex >= pieces.size) { end(gen, Outcome.Finished); return }
        val audio = fetched.remove(pieceIndex) ?: return
        // The next piece is fetched while this one plays.
        fetch(gen, hermes, pieceIndex + 1)
        releasePlayer()
        try {
            val file = File.createTempFile("conduit-speech", ".audio", appContext.cacheDir)
            playerFile = file
            file.writeBytes(audio)
            val p = MediaPlayer()
            player = p
            p.setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .build(),
            )
            p.setDataSource(file.absolutePath)
            p.setOnPreparedListener { mp ->
                if (gen != generation) return@setOnPreparedListener
                runCatching { mp.playbackParams = mp.playbackParams.setSpeed(rate) }
                started(gen)
                if (isPaused) return@setOnPreparedListener
                mp.start()
            }
            p.setOnCompletionListener {
                file.delete()
                if (gen != generation) return@setOnCompletionListener
                pieceIndex++
                if (pieceIndex >= pieces.size) { end(gen, Outcome.Finished); return@setOnCompletionListener }
                if (fetched.containsKey(pieceIndex)) playPiece(gen, hermes) else {
                    job?.invokeOnCompletion { handler.post { if (gen == generation) playPiece(gen, hermes) } }
                }
            }
            p.setOnErrorListener { _, _, _ ->
                file.delete()
                end(gen, Outcome.Failed(tr("Hermes returned invalid fallback audio.")))
                true
            }
            p.prepareAsync()
        } catch (e: Exception) {
            end(gen, Outcome.Failed(tr("Hermes returned invalid fallback audio.")))
        }
    }

    /** Hermes could not speak this reply before any audio: the phone does, reply by reply. */
    private fun fallBackToDevice(gen: Long, text: String) {
        if (gen != generation) return
        startDevice(gen, text)
    }

    private fun releasePlayer() {
        player?.let {
            runCatching { it.setOnPreparedListener(null); it.setOnCompletionListener(null); it.setOnErrorListener(null); it.stop() }
            runCatching { it.release() }
        }
        player = null
        playerFile?.delete(); playerFile = null
    }
}
