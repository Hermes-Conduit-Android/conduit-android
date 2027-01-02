package app.conduit.android.ui

import android.content.Context
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.ExoPlayer
import app.conduit.android.data.tr
import app.conduit.android.ui.cards.mediaClock
import app.conduit.android.ui.theme.ConduitColors
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** What iOS plays in the chat (`GatewayMediaKind.audioExtensions`); a playlist or MIDI file is only a file. */
internal val audioExtensions =
    setOf("mp3", "m2a", "m4a", "wav", "aac", "ogg", "oga", "opus", "flac", "caf", "aiff", "aif")

/**
 * The one clip that plays, or will once it is loaded. Voice and dictation take no audio focus, so
 * they pause it here, and so does Read Aloud. Wake listening mutes media, so it is held off while a clip plays; it
 * shares that hold with Read Aloud, so only the [current] clip may release it.
 */
internal object InlineAudio {
    var stopReading: () -> Unit = {}
    var pauseWake: (onReady: () -> Unit) -> Unit = { it() }
    var resumeWake: () -> Unit = {}
    var microphoneHeld: () -> Boolean = { false }
    var dictating by mutableStateOf(false)
    var current by mutableStateOf<AudioClip?>(null)
        private set

    fun claim(clip: AudioClip) {
        // A replaced clip that is still downloading would finish for nothing.
        current?.let { if (it.loading != null) it.release() else pause(it) }
        // Before the claim: stopping Read Aloud pauses the current clip.
        stopReading()
        current = clip
    }

    /** Plays [clip] unless something paused it since its [claim], also while wake listening was letting go. */
    fun play(clip: AudioClip) {
        if (current !== clip) return
        pauseWake { if (current === clip) clip.player?.play() }
    }

    fun pause(clip: AudioClip? = current) {
        if (clip == null || clip !== current) return
        current = null
        clip.player?.pause()
        resumeWake()
    }
}

/** One card's audio: downloaded on the first Play, deleted with the card (iOS `ChatAudioClipPlayer`). */
internal class AudioClip(
    private val scope: CoroutineScope,
    private val download: suspend () -> File?,
    private val newPlayer: () -> Player,
    private val report: (problem: String?) -> Unit,
) : Player.Listener {
    var player by mutableStateOf<Player?>(null)
        private set
    var loading by mutableStateOf<Job?>(null)
        private set
    /** In milliseconds; 0 while unknown. */
    var duration by mutableLongStateOf(0L)
        private set
    private var file: File? = null
    val playing get() = InlineAudio.current === this && loading == null
    /** What [toggle] does now. */
    val action get() = tr(if (loading != null) "Cancel" else if (playing) "Pause" else "Play")

    fun toggle() {
        when {
            loading != null -> release()
            playing -> InlineAudio.pause(this)
            InlineAudio.dictating || InlineAudio.microphoneHeld() -> Unit
            else -> {
                report(null)
                InlineAudio.claim(this)
                if (player == null) load() else InlineAudio.play(this)
            }
        }
    }

    private fun load() {
        loading = scope.launch {
            val loaded = download()
            loading = null
            if (loaded == null) return@launch fail(tr("Couldn't open this file"))
            file = loaded
            player = newPlayer().apply {
                addListener(this@AudioClip)
                setMediaItem(MediaItem.fromUri(Uri.fromFile(loaded)))
                prepare()
            }
            InlineAudio.play(this@AudioClip)
        }
    }

    fun release() {
        InlineAudio.pause(this)
        loading?.cancel()
        loading = null
        player?.release()
        player = null
        duration = 0
        file?.parentFile?.deleteRecursively()
        file = null
    }

    private fun fail(problem: String) {
        release()
        report(problem)
    }

    private fun unsupported() = fail(tr("Can't play this format here. Open it full screen instead."))

    override fun onPlayerError(error: PlaybackException) = unsupported()

    // Without a decoder for its only track, ExoPlayer runs through the file in silence.
    override fun onTracksChanged(tracks: Tracks) {
        if (!tracks.isEmpty && !tracks.isTypeSelected(C.TRACK_TYPE_AUDIO)) unsupported()
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        if (playbackState != Player.STATE_ENDED) return
        InlineAudio.pause(this)
        player?.seekTo(0)
    }

    // Also how the system refuses the audio focus, during a call.
    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        if (!playWhenReady) InlineAudio.pause(this)
    }

    // A call: stay paused after it, as iOS does, where ExoPlayer would resume.
    override fun onPlaybackSuppressionReasonChanged(reason: Int) {
        if (reason != Player.PLAYBACK_SUPPRESSION_REASON_NONE) InlineAudio.pause(this)
    }

    override fun onEvents(player: Player, events: Player.Events) {
        if (this.player === player) duration = player.duration.coerceAtLeast(0)
    }
}

internal fun newAudioPlayer(context: Context): Player = ExoPlayer.Builder(context)
    .setAudioAttributes(AudioAttributes.DEFAULT, true)
    .setHandleAudioBecomingNoisy(true)
    .build()

@Composable
internal fun AudioButton(clip: AudioClip, name: String) {
    val loading = clip.loading != null
    val off = InlineAudio.dictating && !loading
    IconButton(
        onClick = clip::toggle,
        enabled = !off,
        colors = IconButtonDefaults.iconButtonColors(
            containerColor = ConduitColors.Accent.copy(alpha = 0.14f),
            contentColor = ConduitColors.Accent,
        ),
        modifier = Modifier.semantics {
            contentDescription = clip.action
            stateDescription = name
        },
    ) {
        if (loading) CircularProgressIndicator(Modifier.size(18.dp), ConduitColors.Accent, strokeWidth = 2.dp)
        else Icon(if (clip.playing) ConduitIcons.Pause else ConduitIcons.Play, contentDescription = null)
    }
}

/** The only reader of the position, so its ticks redraw nothing else. */
@Composable
internal fun AudioPosition(clip: AudioClip) {
    val player = clip.player ?: return
    var position by remember(player) { mutableLongStateOf(player.currentPosition) }
    var dragging by remember(player) { mutableStateOf(false) }
    LaunchedEffect(player, clip.playing, dragging) {
        while (!dragging) {
            delay(250)
            position = player.currentPosition
            // One more read once paused: a clip that ended goes back to its start.
            if (!clip.playing) break
        }
    }
    SeekBar(
        position, clip.duration,
        onDrag = {
            dragging = true
            position = it
        },
        onDrop = {
            player.seekTo(position)
            dragging = false
        },
        // A tap that just misses the slider must not reach the card, which would pause.
        modifier = Modifier.pointerInput(Unit) { detectTapGestures {} },
    )
}

/** A slider with the time beside it, in milliseconds, for a clip and for Read Aloud, whose length may still be [estimated]. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SeekBar(
    position: Long,
    duration: Long,
    onDrag: (Long) -> Unit,
    onDrop: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    estimated: Boolean = false,
) {
    val label = tr("Playback position")
    val time = "${mediaClock((position / 1000).toInt())} / ${if (estimated) "~" else ""}${mediaClock((duration / 1000).toInt())}"
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = modifier) {
        Slider(
            value = position.toFloat(),
            onValueChange = { onDrag(it.toLong()) },
            onValueChangeFinished = onDrop,
            enabled = enabled,
            valueRange = 0f..duration.toFloat(),
            // Thin, like iOS' mini slider; the thumb's box keeps the touch area 48 dp tall.
            thumb = {
                Box(Modifier.size(12.dp, 48.dp), contentAlignment = Alignment.Center) {
                    Box(Modifier.size(12.dp).background(ConduitColors.Accent, CircleShape))
                }
            },
            track = {
                Box(Modifier.fillMaxWidth().height(4.dp).background(ConduitColors.overlay(0.2f), CircleShape)) {
                    Box(
                        Modifier.fillMaxWidth(it.coercedValueAsFraction).fillMaxHeight()
                            .background(ConduitColors.Accent, CircleShape),
                    )
                }
            },
            // With large text the time goes under the slider instead of squeezing it.
            modifier = Modifier.widthIn(min = 120.dp).weight(1f).semantics {
                contentDescription = label
                stateDescription = time
            },
        )
        Row(Modifier.align(Alignment.CenterVertically), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
            Text(
                text = time,
                color = ConduitColors.TextSecondary,
                style = MaterialTheme.typography.labelSmall.tabularNumbers().copy(textDirection = TextDirection.Ltr),
            )
            // The rest of the audio is still on its way.
            if (estimated) {
                CircularProgressIndicator(Modifier.size(12.dp).semantics { contentDescription = tr("Loading…") }, color = ConduitColors.Accent, strokeWidth = 1.5.dp)
            }
        }
    }
}
