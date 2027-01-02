package app.conduit.android.voice

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What a spoken reply is doing. The assistant reports [Thinking] and [NeedsYou] only while it is out of sight. */
enum class ReplyState {
    None, Thinking, NeedsYou, Preparing, Playing, Paused;

    /** Being read aloud, also before its first sound. */
    val sounds: Boolean get() = this == Preparing || this == Playing
    val isHeld: Boolean get() = sounds || this == Paused
    /** Waiting for the person has nothing to pause or stop: the chat's own notification asks them. */
    val hasControls: Boolean get() = this != None && this != NeedsYou
}

/**
 * Whichever reply Conduit is speaking, the assistant's or Read Aloud's: what [ReplyMediaService]
 * shows and controls. It owns the audio focus, and starting one voice ends the other.
 * Main thread only.
 */
class ReplyPlayback(
    context: Context,
    private val startControls: () -> Unit = { ReplyMediaService.start(context) },
) {
    interface Source {
        /** What a tap on the media controls opens. */
        val opens: Intent
        fun pause()
        /** [byPerson] is false when sound may simply go on after an interruption. */
        fun resume(byPerson: Boolean)
        fun stop()
        /** Only asked of a source that reports its progress. */
        fun seekTo(ms: Long) {}
        /** Back or forward 15 seconds, or a sentence. */
        fun skip(forward: Boolean) {}
    }

    /** [name] is all the media controls say about a reply: never its words. Without [progress] it can't be moved about. */
    data class Now(val name: String = "", val state: ReplyState = ReplyState.None, val progress: ReplyProgress? = null)

    private val _now = MutableStateFlow(Now())
    val now: StateFlow<Now> = _now.asStateFlow()

    private val reports = LinkedHashMap<Source, Now>()
    private var source: Source? = null
    val opens: Intent? get() = source?.opens

    private val audio = context.getSystemService(AudioManager::class.java)
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build(),
        )
        .setAcceptsDelayedFocusGain(true)
        .setWillPauseWhenDucked(true)
        .setOnAudioFocusChangeListener(::onFocusChange, Handler(Looper.getMainLooper()))
        .build()
    private var hasFocus = false
    /** Android still has the request, though a call or a prompt may have the focus for now. */
    private var asksForFocus = false
    /** Paused by a call or a prompt, not by the person: it goes on when that ends. */
    private var resumeOnGain = false

    private var handoffTo: Source? = null

    /** Only the same reply changing hands can take a pending resume with it. */
    fun handoff(from: Source, to: Source, take: () -> Boolean): Boolean {
        if (source !== from || !resumeOnGain) return take()
        handoffTo = to
        return try { take() } finally { handoffTo = null }
    }

    fun report(from: Source, name: String, state: ReplyState, progress: ReplyProgress? = null) {
        if (state == ReplyState.None) reports.remove(from) ?: return else reports[from] = Now(name, state, progress)
        // One voice at a time. A reply still being thought about isn't one yet, so it waits its turn.
        val replaced = if (state.isHeld) reports.filter { it.key !== from && it.value.state.isHeld }.keys else emptySet()
        reports.keys.removeAll(replaced)
        val shown = reports.entries.lastOrNull { it.value.state.isHeld } ?: reports.entries.lastOrNull()
        if (shown?.key !== source && !(from === handoffTo && state == ReplyState.Paused)) resumeOnGain = false
        source = shown?.key
        val before = _now.value.state
        _now.value = shown?.value ?: Now()
        replaced.forEach(Source::stop)
        if (_now.value.state.hasControls && !before.hasControls) startControls()
        syncFocus()
    }

    fun pause() { resumeOnGain = false; source?.pause(); syncFocus() }
    fun resume() { source?.resume(byPerson = true) }
    fun stop() { source?.stop() }
    fun seekTo(ms: Long) { source?.seekTo(ms) }
    fun skip(forward: Boolean) { source?.skip(forward) }

    /** Ends a reply being read aloud; one still being thought about goes on. */
    fun stopSpeaking() { if (_now.value.state.isHeld) stop() }

    private fun syncFocus() {
        val state = _now.value.state
        when {
            state.sounds -> if (!hasFocus) requestFocus()
            state == ReplyState.Paused && resumeOnGain -> Unit
            else -> abandonFocus()
        }
    }

    private fun requestFocus() {
        resumeOnGain = false
        val answer = audio.requestAudioFocus(focus)
        asksForFocus = answer != AudioManager.AUDIOFOCUS_REQUEST_FAILED
        when (answer) {
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> hasFocus = true
            // A phone call has it: the reply starts when that ends.
            AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> { resumeOnGain = true; source?.pause() }
            // Refused outright, it is still what the person asked to hear.
            else -> Unit
        }
    }

    private fun abandonFocus() {
        resumeOnGain = false
        hasFocus = false
        if (!asksForFocus) return
        asksForFocus = false
        audio.abandonAudioFocusRequest(focus)
    }

    private fun onFocusChange(change: Int) {
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasFocus = true
                val resumes = resumeOnGain
                resumeOnGain = false
                if (resumes) source?.resume(byPerson = false)
                syncFocus()
            }
            AudioManager.AUDIOFOCUS_LOSS -> { abandonFocus(); source?.pause() }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                hasFocus = false
                if (_now.value.state.sounds) { resumeOnGain = true; source?.pause() }
            }
        }
    }
}
