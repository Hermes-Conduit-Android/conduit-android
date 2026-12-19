package app.conduit.android.assistant

import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.speech.*
import app.conduit.android.voice.SpeechRecognizers

/** Delegating proxy required by `voice_interaction_service.xml`; forwards to the highest-priority other recognizer. */
class ConduitRecognitionService : RecognitionService() {
    private var recognizer: SpeechRecognizer? = null
    private var activeCallback: Callback? = null

    override fun onStartListening(recognizerIntent: Intent, listener: Callback) {
        releaseRecognizer(); activeCallback = listener
        val engine = SpeechRecognizers.delegateTarget(applicationContext)?.let { svc ->
            runCatching { SpeechRecognizer.createSpeechRecognizer(applicationContext, ComponentName(svc.packageName, svc.className)) }.getOrNull()
        } ?: return fail(listener)
        recognizer = engine
        engine.setRecognitionListener(createForwardingListener(listener))
        runCatching { engine.startListening(recognizerIntent) }.onFailure { fail(listener) }
    }

    internal fun createForwardingListener(listener: Callback): RecognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) = forward(listener) { listener.readyForSpeech(params) }
        override fun onBeginningOfSpeech() = forward(listener) { listener.beginningOfSpeech() }
        override fun onRmsChanged(rmsdB: Float) = forward(listener) { listener.rmsChanged(rmsdB) }
        override fun onBufferReceived(buffer: ByteArray?) = buffer?.let { b -> forward(listener) { listener.bufferReceived(b) } } ?: Unit
        override fun onEndOfSpeech() = forward(listener) { listener.endOfSpeech() }
        override fun onError(error: Int) = forward(listener) { listener.error(error) }
        override fun onResults(results: Bundle?) = forward(listener) { listener.results(results ?: Bundle()) }
        override fun onPartialResults(partialResults: Bundle?) = partialResults?.let { p -> forward(listener) { listener.partialResults(p) } } ?: Unit
        override fun onSegmentResults(segmentResults: Bundle) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                forward(listener) { listener.segmentResults(segmentResults) }
            }
        }
        override fun onEndOfSegmentedSession() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                forward(listener) { listener.endOfSegmentedSession() }
            }
        }
        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    internal fun setActiveCallbackForTest(listener: Callback?) { activeCallback = listener }

    override fun onStopListening(listener: Callback) { if (listener === activeCallback) runCatching { recognizer?.stopListening() } }
    override fun onCancel(listener: Callback) { if (listener === activeCallback) releaseRecognizer() }
    override fun onDestroy() { releaseRecognizer(); super.onDestroy() }

    private fun forward(listener: Callback, block: () -> Unit) { if (listener === activeCallback) runCatching(block) }
    private fun fail(listener: Callback) { releaseRecognizer(); runCatching { listener.error(SpeechRecognizer.ERROR_CLIENT) } }
    private fun releaseRecognizer() {
        activeCallback = null
        recognizer?.let { runCatching { it.setRecognitionListener(null); it.cancel(); it.destroy() } }
        recognizer = null
    }
}
