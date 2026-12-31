package app.conduit.android.launch

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import app.conduit.android.data.tr
import app.conduit.android.voice.SpeechRecognizers
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject

/**
 * Reading text aloud and turning speech into text for one open mini app, each
 * with its own yes from the user ([app.conduit.android.data.MiniAppFeature.SPEAK],
 * [app.conduit.android.data.MiniAppFeature.LISTEN]). Both report how they go as
 * events, since neither has a result to hand back at once.
 */
internal class MiniAppSpeech(private val activity: Activity) {
    private var tts: TextToSpeech? = null
    private var recognizer: SpeechRecognizer? = null

    /**
     * Reads the page's [options] text (up to Android's longest utterance) aloud
     * at `rate` and `pitch`, then sends `{ done }`. A phone without a speech
     * engine, or an utterance the engine won't start, sends `{ error }`.
     */
    fun speak(options: JSONObject, send: (JSONObject) -> Unit, finished: () -> Unit = {}): () -> Unit {
        val text = options.optString("text").trim()
        if (text.isEmpty()) throw MiniAppRefusal(tr("There's nothing to say"))
        if (text.length > TextToSpeech.getMaxSpeechInputLength()) throw MiniAppRefusal(tr("That's too long to say at once"))
        val rate = number(options, "rate")
        val pitch = number(options, "pitch")
        var ended = false
        var told = false
        var engine: TextToSpeech? = null
        // How the engine finished on its own (empty = done, text = the error), set before the main thread hears of it.
        val ownEnd = AtomicReference<String?>(null)
        fun release() {
            if (tts === engine) tts = null
            runCatching { engine?.stop() }
            runCatching { engine?.shutdown() }
        }
        // Tells the page once how the utterance ended and lets the call leave the running list.
        fun tell(error: String?) {
            if (told) return
            told = true
            if (error != null) send(JSONObject().put("error", error)) else send(JSONObject().put("done", true))
            finished()
        }
        fun end(error: String? = null) {
            if (ended) return
            ended = true
            release()
            tell(error)
        }
        engine = TextToSpeech(activity) { status ->
            val mine = engine
            when {
                ended -> runCatching { mine?.shutdown() }
                status != TextToSpeech.SUCCESS -> end(tr("This phone can't speak text"))
                else -> {
                    val started = mine
                    if (started == null) {
                        end(tr("This phone can't speak text"))
                        return@TextToSpeech
                    }
                    started.setSpeechRate(rate)
                    started.setPitch(pitch)
                    started.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        // These may arrive on another thread; the call's list of running streams is main-thread only.
                        override fun onStart(utteranceId: String?) = Unit
                        override fun onDone(utteranceId: String?) {
                            ownEnd.set("")
                            activity.runOnUiThread { end() }
                        }
                        override fun onError(utteranceId: String?) {
                            val error = tr("This phone couldn't say that")
                            ownEnd.set(error)
                            activity.runOnUiThread { end(error) }
                        }
                        override fun onError(utteranceId: String?, errorCode: Int) = onError(utteranceId)
                    })
                    if (started.speak(text, TextToSpeech.QUEUE_FLUSH, null, UTTERANCE) != TextToSpeech.SUCCESS) {
                        end(tr("This phone couldn't say that"))
                    }
                }
            }
        }
        tts = engine
        return {
            // Stopped for good (the page called stop(), or the permission was taken back). If the engine had
            // already finished on its own, say so now: the app may leave before that notice reaches this thread.
            if (!ended) {
                ended = true
                release()
                ownEnd.get()?.let { tell(it.ifEmpty { null }) }
            }
        }
    }

    /**
     * Listens to the user as they speak and sends `{ partial }` while they talk
     * and `{ text }` for each finished sentence, going on until the page stops
     * it. A failure, such as hearing nothing, sends `{ error }` and ends it.
     */
    fun listen(options: JSONObject, send: (JSONObject) -> Unit, finished: () -> Unit = {}): () -> Unit {
        if (recognizer != null) throw MiniAppRefusal(tr("Already listening"))
        if (!available(activity)) throw MiniAppRefusal(tr("This phone can't turn speech into text"))
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, options.optBoolean("partial", true))
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        language(options.optString("language"))?.let { intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, it) }
        var ended = false
        lateinit var made: SpeechRecognizer
        fun end(error: String? = null, terminal: Boolean = false) {
            if (ended) return
            ended = true
            if (recognizer === made) recognizer = null
            runCatching { made.cancel() }
            runCatching { made.destroy() }
            if (error != null) send(JSONObject().put("error", error))
            // A finished or failed call is over: coming back to the app must not start it again.
            if (terminal) finished()
        }
        fun heard(results: Bundle?): String =
            results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty().trim()
        val listener = object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = Unit
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
            override fun onError(error: Int) {
                end(errorText(error), terminal = true)
            }
            override fun onPartialResults(partialResults: Bundle?) {
                if (ended) return
                heard(partialResults).takeIf { it.isNotEmpty() }?.let { send(JSONObject().put("partial", it)) }
            }
            override fun onResults(results: Bundle?) {
                if (ended) return
                heard(results).takeIf { it.isNotEmpty() }?.let { send(JSONObject().put("text", it)) }
                // Go on listening until the page stops it, as the call's stop function promises.
                runCatching { made.startListening(intent) }
            }
        }
        made = SpeechRecognizer.createSpeechRecognizer(activity)
        recognizer = made
        made.setRecognitionListener(listener)
        made.startListening(intent)
        return { end() }
    }

    /** Stops whatever is going on; the app is closing or its page loads again. */
    fun release() {
        runCatching { tts?.stop() }
        runCatching { tts?.shutdown() }
        tts = null
        recognizer?.let { made ->
            runCatching { made.cancel() }
            runCatching { made.destroy() }
        }
        recognizer = null
    }

    /** A speed or pitch, from 0.5 to 2, defaulting to 1 for anything else. */
    private fun number(options: JSONObject, key: String): Float {
        val raw = options.optDouble(key, 1.0)
        return (if (raw.isNaN()) 1.0 else raw).coerceIn(MIN_RATE, MAX_RATE).toFloat()
    }

    /** A language tag such as `en-GB`, or null when the page gave something else. */
    private fun language(raw: String): String? = raw.trim().takeIf { LANGUAGE.matches(it) }

    private fun errorText(code: Int): String = when (code) {
        SpeechRecognizer.ERROR_NO_MATCH -> tr("Didn't catch that")
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> tr("Didn't hear anything")
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
            tr("Conduit needs microphone access for this. You can allow it in Settings.")
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> tr("Speech recognition needs a connection")
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> tr("Speech recognition is busy. Try again.")
        else -> tr("Speech recognition didn't work. Try again.")
    }

    companion object {
        /** Whether this phone has a speech recognition service; replaceable in tests. */
        @Volatile
        internal var available: (Context) -> Boolean = { SpeechRecognizers.hasOtherService(it) }

        private const val UTTERANCE = "mini-app"
        private const val MIN_RATE = 0.5
        private const val MAX_RATE = 2.0
        private val LANGUAGE = Regex("[A-Za-z]{2,3}(-[A-Za-z0-9]{2,8})*")
    }
}
