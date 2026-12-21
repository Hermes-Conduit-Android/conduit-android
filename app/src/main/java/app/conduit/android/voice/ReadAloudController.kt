package app.conduit.android.voice

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.conduit.android.data.VoiceBackend
import app.conduit.android.data.tr

/**
 * Manual per-message Read Aloud, ported from iOS `MessageReadAloudController`
 * (`Conduit/Voice/MessageReadAloudController.swift`): a single-message
 * playback that never touches the microphone, so it works on a profile that
 * has speech output without transcription. Tapping the speaker under the
 * reply being read stops it; tapping another reply takes over.
 *
 * With Read replies aloud on (iOS notifier issue 674) replies in the open
 * chat are read as they stream ([readReplyUpdate]), and a finished reply can
 * be read from its button or [readFinishedReply]; a group room's queue of new
 * messages is not ported.
 *
 * Playback is a plain [ReplySpeaker]: it carries on with the screen off for
 * as long as the process lives, but there is no media-session or lock-screen
 * control yet (iOS' Now Playing). **Not built or run:** see the PR.
 */
class ReadAloudController(
    context: Context,
    private val prefs: VoicePrefs,
    private val backend: () -> VoiceBackend?,
) {
    sealed class State {
        data object Idle : State()
        data class Preparing(val messageId: String) : State()
        data class Playing(val messageId: String) : State()
        data class Failed(val messageId: String, val message: String) : State()
    }

    /** The reply being read, for the player (iOS `NowReading`). */
    data class NowReading(val messageId: String, val title: String)

    var state: State by mutableStateOf(State.Idle)
        private set
    var isPaused by mutableStateOf(false)
        private set
    var nowReading: NowReading? by mutableStateOf(null)
        private set
    var speed: ReadAloudSpeed by mutableStateOf(prefs.readAloudSpeed)
        private set

    private val speaker = ReplySpeaker(context, backend)
    private var activeStream: ReplySpeaker.Stream? = null
    private var activeSerial = 0L

    // The reply followed automatically as it streams (Read replies aloud).
    private var autoId: String? = null
    private var autoForwarded = ""
    private var autoDone = false
    private var autoStoppedId: String? = null

    /** Another voice holds the audio (a voice call, dictation): reading yields. */
    var microphoneIsHeld: () -> Boolean = { false }

    fun isActive(messageId: String): Boolean = when (val s = state) {
        is State.Preparing -> s.messageId == messageId
        is State.Playing -> s.messageId == messageId
        else -> false
    }

    /**
     * The speaker button: stops this message when it owns the playback, else
     * takes over from whatever plays. A reply with nothing to say (blank, or
     * only `MEDIA:` tags) does nothing, so tapping it never kills a reading
     * in progress.
     */
    fun toggle(messageId: String, content: String) = toggle(messageId, content, retryHermes = true)

    private fun toggle(messageId: String, content: String, retryHermes: Boolean) {
        if (isActive(messageId)) {
            stop()
            return
        }
        val readable = SpokenText.dropMediaTags(content)
        if (readable.isBlank()) return
        if (microphoneIsHeld()) {
            state = State.Failed(messageId, tr("Dictation or a call is using the microphone. Read Aloud will work once it ends."))
            return
        }
        if (autoId != null && autoId != messageId) {
            autoStoppedId = autoId
            autoId = null; autoForwarded = ""; autoDone = false
        }
        if (retryHermes) backend()?.resetSpeechFallback()
        start(messageId, readable)
    }

    /** A reply that finished in the open chat, read when Read replies aloud is on. */
    fun readFinishedReply(messageId: String, content: String) {
        if (!prefs.readRepliesAloud || isActive(messageId) || state is State.Preparing || state is State.Playing) return
        toggle(messageId, content, retryHermes = false)
    }

    /**
     * One update of a reply as it streams (Read replies aloud): first words
     * open the stream, later words are appended, and [complete] finishes it.
     */
    fun readReplyUpdate(messageId: String, content: String, complete: Boolean) {
        if (!prefs.readRepliesAloud) return
        if (autoStoppedId != null && autoStoppedId != messageId) autoStoppedId = null
        if (autoStoppedId == messageId) return
        if (autoId != null && autoId != messageId) {
            if (state is State.Preparing || state is State.Playing) return
            autoId = null; autoForwarded = ""; autoDone = false
        }
        val readable = SpokenText.dropMediaTags(content)
        if (autoId == null) {
            if (state is State.Preparing || state is State.Playing) return
            if (readable.isBlank()) return
            if (microphoneIsHeld()) return
            if (complete) {
                readFinishedReply(messageId, content)
                return
            }
            autoId = messageId
            autoForwarded = content
            autoDone = false
            start(messageId, content, finish = false)
            return
        }
        activeStream?.let { stream ->
            if (content.startsWith(autoForwarded)) {
                val delta = content.substring(autoForwarded.length)
                if (delta.isNotEmpty()) {
                    autoForwarded = content
                    stream.append(delta)
                }
            } else if (autoForwarded.isEmpty() && content.isNotEmpty()) {
                autoForwarded = content
                stream.append(content)
            }
            if (complete && !autoDone) {
                autoDone = true
                stream.finish()
            }
        }
    }

    /**
     * Reassigns the tracked message ID when a live placeholder ID is replaced
     * by the server's final ID on completion, without restarting playback.
     */
    fun rebindMessageId(from: String, to: String) {
        if (from == to || to.isBlank()) return
        if (autoId == from) autoId = to
        if (autoStoppedId == from) autoStoppedId = to
        nowReading?.let { if (it.messageId == from) nowReading = it.copy(messageId = to) }
        state = when (val s = state) {
            is State.Preparing -> if (s.messageId == from) s.copy(messageId = to) else s
            is State.Playing -> if (s.messageId == from) s.copy(messageId = to) else s
            is State.Failed -> if (s.messageId == from) s.copy(messageId = to) else s
            State.Idle -> State.Idle
        }
    }

    /** Stops an unfinished automatic reading only if [messageId] still owns it. */
    fun cancelAutoRead(messageId: String) {
        if (autoId != messageId) return
        autoId = null; autoForwarded = ""; autoDone = false
        activeStream = null
        activeSerial++
        speaker.stop()
        if (nowReading?.messageId == messageId) {
            nowReading = null
            isPaused = false
            state = State.Idle
        }
    }

    private fun start(messageId: String, content: String, finish: Boolean = true) {
        speaker.stop()
        isPaused = false
        speed = ReadAloudSpeed.closest(prefs.readAloudSpeed.rate)
        state = State.Preparing(messageId)
        nowReading = NowReading(messageId, SpokenText.title(content))
        val serial = ++activeSerial
        val stream = speaker.beginStream(
            output = prefs.speechOutput,
            rate = speed.rate,
            onStart = {
                if (activeSerial == serial && state is State.Preparing) {
                    val id = nowReading?.messageId ?: messageId
                    state = State.Playing(id)
                }
            },
            onEnd = { outcome ->
                // A reading taken over by another has already moved on.
                if (activeSerial == serial) {
                    val id = nowReading?.messageId ?: messageId
                    activeStream = null
                    if (autoId == id) {
                        if (outcome is ReplySpeaker.Outcome.Failed) autoStoppedId = id
                        autoId = null; autoForwarded = ""; autoDone = false
                    }
                    nowReading = null
                    isPaused = false
                    state = when (outcome) {
                        is ReplySpeaker.Outcome.Failed -> State.Failed(id, outcome.message)
                        else -> State.Idle
                    }
                }
            },
        )
        activeStream = stream
        stream.append(content)
        if (finish) stream.finish()
    }

    fun stop() {
        if (autoId != null) autoStoppedId = autoId
        autoId = null; autoForwarded = ""; autoDone = false
        activeStream = null
        activeSerial++
        speaker.stop()
        if (nowReading != null) {
            nowReading = null
            isPaused = false
            state = State.Idle
        }
    }

    fun togglePause() {
        if (state !is State.Playing) return
        if (isPaused) { speaker.resume(); isPaused = false } else { speaker.pause(); isPaused = true }
    }

    /** The player's speed: retimes the reply playing and becomes the setting for later ones (iOS `setSpeed`). */
    fun changeSpeed(value: ReadAloudSpeed) {
        speed = value
        prefs.readAloudSpeed = value
        speaker.setRate(value.rate)
    }

    fun release() = speaker.shutdown()
}

/** What a reply's speaker button shows for this controller's state. */
fun ReadAloudController.faceOf(messageId: String): app.conduit.android.ui.ReadAloudFace = when (val s = state) {
    is ReadAloudController.State.Preparing -> if (s.messageId == messageId) app.conduit.android.ui.ReadAloudFace.Preparing else app.conduit.android.ui.ReadAloudFace.Idle
    is ReadAloudController.State.Playing ->
        if (s.messageId != messageId) app.conduit.android.ui.ReadAloudFace.Idle
        else if (isPaused) app.conduit.android.ui.ReadAloudFace.Paused else app.conduit.android.ui.ReadAloudFace.Playing
    else -> app.conduit.android.ui.ReadAloudFace.Idle
}
