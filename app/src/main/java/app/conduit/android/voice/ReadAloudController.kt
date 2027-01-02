package app.conduit.android.voice

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewModelScope
import app.conduit.android.MainActivity
import app.conduit.android.data.DiagTraces
import app.conduit.android.data.VoiceBackend
import app.conduit.android.data.tr
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role
import app.conduit.android.ui.ChatViewModel
import app.conduit.android.ui.InlineAudio
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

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
 * Playback is a plain [ReplySpeaker], asked to keep the audio so the reading
 * can be sought (not on iOS); one [adopt]ed from the assistant wasn't kept.
 * [ReplyPlayback] gives it the audio
 * focus and the media controls that keep it going with the screen off (iOS'
 * Now Playing).
 */
class ReadAloudController(
    private val context: Context,
    private val prefs: VoicePrefs,
    private val backend: () -> VoiceBackend?,
) : ReplyPlayback.Source {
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
    /** The voice chosen, while this phone's reads in its place. */
    var fallbackFor: VoiceSpeechOutput? by mutableStateOf(null)
        private set
    var nowReading: NowReading? by mutableStateOf(null)
        private set
    var speed: ReadAloudSpeed by mutableStateOf(prefs.readAloudSpeed)
        private set

    /** As of the last [report]: a clock runs on from it. There from the first moment to the last of a reading that isn't [adopt]ed. */
    var progress: ReplyProgress? by mutableStateOf(null)
        private set
    /** [progress] until the speaker has begun, which waits for [pauseWake]. */
    private var before: ReplyProgress? = null
    val positionMs: Long get() = speaker.progress?.positionMs ?: 0L
    val reachMs: Long get() = speaker.progress?.reachMs ?: 0L

    /** The Hermes speaking the current reading, for a chat of another combined dashboard; null is [backend]'s. */
    private var source: VoiceBackend? = null
    private val voice = { source ?: backend() }
    private var speaker = ReplySpeaker(context, voice)
    private var activeStream: ReplySpeaker.Stream? = null
    private var activeSerial = 0L
    private var adoptedSerial = -1L
    /** What the current reading began with: message IDs repeat from chat to chat. */
    private var firstWords = ""

    // The reply followed automatically as it streams (Read replies aloud).
    private var autoId: String? = null
    private var autoForwarded = ""
    private var autoDone = false
    private var autoStoppedId: String? = null
    /** The words of a reply [adopt]ed half written. The chat goes on with that reply, which must not start again from the top. */
    private var adoptedPart = ""

    /** Another voice holds the audio (a voice call, dictation): reading yields. */
    var microphoneIsHeld: () -> Boolean = { false }

    /** Pauses wake listening before requesting speech; invokes its callback once any stop-chime tail ends. */
    var pauseWake: (onReady: () -> Unit) -> Unit = { it() }

    /** Releases the wake-listening pause once reading stops, finishes, or fails. */
    var resumeWake: () -> Unit = {}

    /** Told what this is reading; null only in tests. */
    var replies: ReplyPlayback? = null

    override val opens: Intent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    override fun pause() { if (!isPaused) togglePause() }
    override fun resume(byPerson: Boolean) { if (isPaused) togglePause() }

    /** The media controls say "Read Aloud", never the chat's title or words. */
    private fun report() {
        val now = when (state) {
            is State.Preparing -> ReplyState.Preparing
            is State.Playing -> if (isPaused) ReplyState.Paused else ReplyState.Playing
            else -> ReplyState.None
        }
        fallbackFor = if (now.isHeld) speaker.fallbackFor else null
        progress = if (now.isHeld) speaker.progress ?: before else null
        replies?.report(this, tr("Read Aloud"), now, progress)
    }

    fun isActive(messageId: String): Boolean = when (val s = state) {
        is State.Preparing -> s.messageId == messageId
        is State.Playing -> s.messageId == messageId
        else -> false
    }

    /**
     * The speaker button: stops this message when it owns the playback, else
     * takes over from whatever plays. A reply with nothing to say (blank, or
     * only `MEDIA:` tags) does nothing, so tapping it never kills a reading
     * in progress. [from] is the Hermes of a chat that isn't on the dashboard on screen: its words go nowhere else.
     */
    fun toggle(messageId: String, content: String, from: VoiceBackend? = null) =
        toggle(messageId, content, from, retryHermes = true)

    private fun toggle(messageId: String, content: String, from: VoiceBackend?, retryHermes: Boolean) {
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
            clearAuto()
        }
        if (retryHermes) (from ?: backend())?.resetSpeechFallback()
        start(messageId, readable, from)
    }

    /** A reply that finished in the open chat, read when Read replies aloud is on. */
    fun readFinishedReply(messageId: String, content: String, from: VoiceBackend? = null) {
        if (!prefs.readRepliesAloud || isActive(messageId) || state is State.Preparing || state is State.Playing) return
        toggle(messageId, content, from, retryHermes = false)
    }

    /**
     * One update of a reply as it streams (Read replies aloud): first words
     * open the stream, later words are appended, and [complete] finishes it.
     */
    fun readReplyUpdate(messageId: String, content: String, complete: Boolean, from: VoiceBackend? = null) {
        if (!prefs.readRepliesAloud) return
        if (autoStoppedId != null && autoStoppedId != messageId) autoStoppedId = null
        if (autoStoppedId == messageId) return
        if (autoId != null && autoId != messageId) {
            if (state is State.Preparing || state is State.Playing) return
            clearAuto()
        }
        if (adoptedPart.isNotEmpty()) {
            val same = content.startsWith(adoptedPart)
            if (!same || complete) adoptedPart = ""
            if (same) return
        }
        val readable = SpokenText.dropMediaTags(content)
        if (autoId == null) {
            if (state is State.Preparing || state is State.Playing) return
            if (readable.isBlank()) return
            if (microphoneIsHeld()) return
            if (complete) {
                readFinishedReply(messageId, content, from)
                return
            }
            autoId = messageId
            autoForwarded = content
            autoDone = false
            start(messageId, content, from, finish = false)
            return
        }
        if (content.startsWith(autoForwarded)) {
            val delta = content.substring(autoForwarded.length)
            if (delta.isNotEmpty()) {
                autoForwarded = content
                activeStream?.append(delta)
            }
        } else if (autoForwarded.isEmpty() && content.isNotEmpty()) {
            autoForwarded = content
            activeStream?.append(content)
        }
        if (complete && !autoDone) {
            autoDone = true
            activeStream?.finish()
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
        clearAuto()
        activeSerial++
        speaker.stop()
        finishReading(if (nowReading?.messageId == messageId) State.Idle else null)
    }

    private fun clearAuto() {
        autoId = null; autoForwarded = ""; autoDone = false
    }

    private fun finishReading(nextState: State? = null) {
        activeStream = null; before = null
        if (nextState != null) {
            nowReading = null
            isPaused = false
            state = nextState
        }
        resumeWake()
        report()
    }

    private fun start(messageId: String, content: String, from: VoiceBackend?, finish: Boolean = true) {
        // Before [pauseWake]: the clip releases the same hold on wake listening.
        InlineAudio.pause()
        speaker.stop()
        source = from
        firstWords = SpokenText.dropMediaTags(content)
        activeStream = null
        isPaused = false
        speed = ReadAloudSpeed.closest(prefs.readAloudSpeed.rate)
        state = State.Preparing(messageId)
        nowReading = NowReading(messageId, SpokenText.title(content))
        before = speaker.progressBefore(content, prefs.speechOutput)
        val serial = ++activeSerial
        report() // Also before [pauseWake]: a reply this replaces releases that hold too.
        pauseWake { beginPlayback(serial, messageId, content, finish) }
    }

    /** Adopts an already-playing [incoming] speaker without interrupting audio; returns false if idle. */
    fun adopt(messageId: String, content: String, incoming: ReplySpeaker, from: VoiceBackend? = null): Boolean {
        val serial = activeSerial + 1
        val started = incoming.transferCallbacks(
            onStart = { if (activeSerial == serial) soundStarted(messageId) },
            onEnd = { outcome ->
                if (activeSerial != serial) return@transferCallbacks
                val endId = nowReading?.messageId ?: messageId
                finishReading(if (outcome is ReplySpeaker.Outcome.Failed) State.Failed(endId, outcome.message) else State.Idle)
            },
        ) ?: return false
        InlineAudio.pause()
        if (autoId != null) { autoStoppedId = autoId; clearAuto() }
        adoptedPart = if (incoming.takesWords || incoming.isPart) content else ""
        activeSerial = serial; adoptedSerial = serial; activeStream = null; before = null
        if (speaker !== incoming) { val prev = speaker; speaker = incoming; prev.shutdown() }
        // It reads later replies too, each through its own chat's Hermes.
        source = from
        incoming.backend = voice
        isPaused = incoming.isPaused
        speed = ReadAloudSpeed.closest(incoming.rate)
        nowReading = NowReading(messageId, SpokenText.title(content))
        // Paused before its first sound, it must still be resumable from the player.
        state = if (started || isPaused) State.Playing(messageId) else State.Preparing(messageId)
        report()
        pauseWake {}
        return true
    }

    /** Still on the reply it [adopt]ed: playing or paused, with nothing else read since. */
    val holdsAdopted: Boolean get() = nowReading != null && adoptedSerial == activeSerial

    internal fun canHandBack(chat: ChatViewModel?, from: VoiceBackend?) =
        source === from && (holdsAdopted || chat != null && speaker.isSpeaking && isReading(chat.state.value.messages))

    private fun isReading(messages: List<ChatMessage>): Boolean {
        val message = messages.firstOrNull { isActive(it.id) } ?: return false
        // An automatic reading has the whole turn's words, not one message's.
        val turn = VoiceTurnWatcher.replyAfter(messages, messages.indexOfLast { it.role == Role.User } + 1)
        return listOf(message.text, turn).any { SpokenText.dropMediaTags(it).startsWith(firstWords) }
    }

    /** Gives the adopted reply, or a reading in [chat], to the assistant without interrupting it. */
    fun handBack(chat: ChatViewModel? = null, from: VoiceBackend? = null, take: (messageId: String, text: String, speaker: ReplySpeaker) -> Boolean): Boolean {
        val reading = nowReading ?: return false
        if (!canHandBack(chat, from)) return false
        val stream = activeStream
        if (chat != null && stream != null && autoId != null) {
            // The full chat stops collecting while away. Finish the same stream, including words still to come.
            var sent = autoForwarded
            autoStoppedId = autoId
            clearAuto()
            chat.viewModelScope.launch {
                try {
                    chat.state.first { state ->
                        val text = VoiceTurnWatcher.replyAfter(state.messages, state.messages.indexOfLast { it.role == Role.User } + 1)
                        if (text.startsWith(sent) && text.length > sent.length) {
                            stream.append(text.substring(sent.length))
                            sent = text
                        }
                        !state.busy && !state.streaming
                    }
                } finally {
                    stream.finish() // Also when the chat closes first, or the reading would never end.
                }
            }
        }
        val given = speaker
        // First, as the new owner ends the old one, and that is now the same reply.
        speaker = ReplySpeaker(context, voice); activeSerial++
        given.backend = backend // The assistant's own again, whatever is read here next.
        val taken = take(reading.messageId, reading.title, given)
        if (!taken) given.shutdown()
        finishReading(State.Idle)
        return taken
    }

    private fun beginPlayback(serial: Long, messageId: String, content: String, finish: Boolean) {
        if (activeSerial != serial) return
        val id = nowReading?.messageId ?: messageId
        val isAuto = autoId == id
        if (microphoneIsHeld()) {
            if (isAuto) clearAuto()
            finishReading(
                if (isAuto) State.Idle
                else State.Failed(id, tr("Dictation or a call is using the microphone. Read Aloud will work once it ends.")),
            )
            return
        }
        val initialText = if (isAuto) autoForwarded else content
        val shouldFinish = if (isAuto) autoDone else finish
        DiagTraces.readAloud.begin("Read Aloud")
        DiagTraces.readAloud.note("Voice: ${prefs.speechOutput.key}, speed ${speed.rate}")
        val stream = speaker.beginStream(
            output = prefs.speechOutput,
            rate = speed.rate,
            onStart = {
                if (activeSerial == serial) {
                    val preparing = state is State.Preparing
                    soundStarted(messageId)
                    if (preparing) DiagTraces.readAloud.note("Playing")
                }
            },
            onSeekable = { if (activeSerial == serial) report() },
            onEnd = { outcome ->
                // A reading taken over by another has already moved on.
                if (activeSerial != serial) return@beginStream
                DiagTraces.readAloud.end(outcome.javaClass.simpleName)
                val endId = nowReading?.messageId ?: messageId
                if (autoId == endId) {
                    if (outcome is ReplySpeaker.Outcome.Failed) autoStoppedId = endId
                    clearAuto()
                }
                finishReading(if (outcome is ReplySpeaker.Outcome.Failed) State.Failed(endId, outcome.message) else State.Idle)
            },
        )
        if (activeSerial == serial && nowReading != null) {
            activeStream = stream
            stream.append(initialText)
            if (shouldFinish) stream.finish()
            if (isPaused) speaker.pause()
        }
    }

    private fun soundStarted(messageId: String) {
        // Paused and resumed before it, the reading counts as playing already, but its clock starts now.
        if (state is State.Preparing) state = State.Playing(nowReading?.messageId ?: messageId)
        report()
    }

    /** Also what a voice conversation or the assistant calls before it sounds, so an audio clip pauses too. */
    override fun stop() {
        InlineAudio.pause()
        if (autoId != null) autoStoppedId = autoId
        clearAuto()
        DiagTraces.readAloud.end("Stopped")
        activeSerial++
        speaker.stop()
        finishReading(if (nowReading != null) State.Idle else null)
    }

    fun togglePause() {
        // Paused before its first sound, it counts as playing, so the player can resume it.
        (state as? State.Preparing)?.let { state = State.Playing(it.messageId) }
        if (state !is State.Playing) return
        if (isPaused) { speaker.resume(); isPaused = false } else { speaker.pause(); isPaused = true }
        DiagTraces.readAloud.note(if (isPaused) "Paused" else "Resumed")
        report()
    }

    override fun seekTo(ms: Long) { speaker.seekTo(ms); report() }
    override fun skip(forward: Boolean) { speaker.skip(forward); report() }

    /** The player's speed: retimes the reply playing and becomes the setting for later ones (iOS `setSpeed`). */
    fun changeSpeed(value: ReadAloudSpeed) {
        speed = value
        prefs.readAloudSpeed = value
        speaker.setRate(value.rate)
        report()
    }

    fun release() {
        clearAuto()
        activeSerial++
        finishReading()
        speaker.shutdown()
    }
}

/** What a reply's speaker button shows for this controller's state. */
fun ReadAloudController.faceOf(messageId: String): app.conduit.android.ui.ReadAloudFace = when (val s = state) {
    is ReadAloudController.State.Preparing -> if (s.messageId == messageId) app.conduit.android.ui.ReadAloudFace.Preparing else app.conduit.android.ui.ReadAloudFace.Idle
    is ReadAloudController.State.Playing ->
        if (s.messageId != messageId) app.conduit.android.ui.ReadAloudFace.Idle
        else if (isPaused) app.conduit.android.ui.ReadAloudFace.Paused else app.conduit.android.ui.ReadAloudFace.Playing
    else -> app.conduit.android.ui.ReadAloudFace.Idle
}
