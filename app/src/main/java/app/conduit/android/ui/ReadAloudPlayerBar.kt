package app.conduit.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.conduit.android.data.tr
import app.conduit.android.ui.cards.mediaClock
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitDropdownMenu
import app.conduit.android.voice.ReadAloudController
import app.conduit.android.voice.ReadAloudSpeed
import app.conduit.android.voice.ReplyProgress
import app.conduit.android.voice.ReplySkip
import kotlinx.coroutines.delay

/**
 * While a reply is read aloud, a small player sits above the composer
 * (iOS `ReadAloudPlayerBar`, #759): the reply's first line and what it is
 * doing, the Read Aloud speed (changeable while it plays), pause and resume,
 * and stop. Under them, not on iOS, a seek bar and buttons that move the
 * reading. A reading that failed shows why until it is dismissed.
 */
@Composable
fun ReadAloudPlayerBar(controller: ReadAloudController, modifier: Modifier = Modifier) {
    val reading = controller.nowReading
    val failed = controller.state as? ReadAloudController.State.Failed
    if (reading == null && failed == null) return
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = ConduitColors.Surface.copy(alpha = 0.78f),
        border = BorderStroke(1.dp, ConduitColors.Accent.copy(alpha = 0.25f)),
        modifier = modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Column(Modifier.padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(ConduitIcons.SpeakerWave, contentDescription = null, tint = ConduitColors.Accent, modifier = Modifier.size(18.dp))
                Spacer(Modifier.size(10.dp))
                Column(modifier = Modifier.weight(1f).heightIn(min = 44.dp), verticalArrangement = Arrangement.Center) {
                    Text(
                        reading?.title ?: tr("Read Aloud"),
                        color = ConduitColors.TextPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        when {
                            failed != null -> failed.message
                            controller.state is ReadAloudController.State.Preparing -> tr("Preparing…")
                            controller.isPaused -> tr("Paused")
                            else -> tr("Reading aloud")
                        },
                        color = ConduitColors.TextSecondary,
                        fontSize = 12.sp,
                        maxLines = if (failed != null) 3 else 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (failed != null) {
                    IconButton(onClick = controller::stop) {
                        Icon(ConduitIcons.Xmark, contentDescription = tr("Close"), tint = ConduitColors.Accent, modifier = Modifier.size(16.dp))
                    }
                } else {
                    ReadAloudControls(controller)
                }
            }
            controller.progress?.let { ReadAloudSeek(controller, it) }
        }
    }
}

/**
 * Back and forward, with the seek bar between them once all of the audio has arrived. Until then the
 * time so far is there. The phone's voice has neither, and moves by the sentence.
 */
@Composable
private fun ReadAloudSeek(controller: ReadAloudController, progress: ReplyProgress) {
    var position by remember { mutableLongStateOf(progress.positionMs ?: 0L) }
    var dragging by remember { mutableStateOf(false) }
    LaunchedEffect(progress, controller.isPaused, dragging) {
        while (!dragging && !progress.bySentence) {
            position = controller.positionMs
            if (controller.isPaused) break
            delay(250)
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center, modifier = Modifier.fillMaxWidth()) {
        SkipButton(progress.skips.first(), controller)
        val duration = progress.durationMs
        if (duration != null) {
            SeekBar(
                position, duration,
                onDrag = { dragging = true; position = it },
                onDrop = { controller.seekTo(position); dragging = false },
                modifier = Modifier.weight(1f),
            )
        } else if (!progress.bySentence) {
            Text(
                mediaClock((position / 1000).toInt()),
                color = ConduitColors.TextSecondary,
                style = MaterialTheme.typography.labelSmall.tabularNumbers(),
                textAlign = TextAlign.Center,
                modifier = Modifier.weight(1f),
            )
        }
        SkipButton(progress.skips.last(), controller)
    }
}

@Composable
private fun SkipButton(skip: ReplySkip, controller: ReadAloudController) {
    IconButton(onClick = { controller.skip(skip.forward) }) {
        Icon(painterResource(skip.icon), contentDescription = skip.label, tint = ConduitColors.Accent, modifier = Modifier.size(24.dp))
    }
}

/** Speed, pause or resume, and stop (iOS `ReadAloudControls`). */
@Composable
fun ReadAloudControls(controller: ReadAloudController) {
    var speedOpen by remember { mutableStateOf(false) }
    val playing = controller.state is ReadAloudController.State.Playing
    Row(verticalAlignment = Alignment.CenterVertically) {
        Surface(
            color = androidx.compose.ui.graphics.Color.Transparent,
            modifier = Modifier.widthIn(min = 44.dp).heightIn(min = 44.dp).clickable { speedOpen = true },
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                Text(controller.speed.label, color = ConduitColors.Accent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
            ConduitDropdownMenu(expanded = speedOpen, onDismissRequest = { speedOpen = false }) {
                ReadAloudSpeed.entries.forEach { option ->
                    DropdownMenuItem(
                        text = { Text(option.label) },
                        onClick = {
                            speedOpen = false
                            controller.changeSpeed(option)
                        },
                    )
                }
            }
        }
        IconButton(onClick = controller::togglePause, enabled = playing) {
            Icon(
                if (controller.isPaused) ConduitIcons.Play else ConduitIcons.Pause,
                contentDescription = if (controller.isPaused) tr("Resume reading response") else tr("Pause reading response"),
                tint = ConduitColors.Accent,
                modifier = Modifier.size(18.dp),
            )
        }
        IconButton(onClick = controller::stop) {
            Icon(ConduitIcons.Stop, contentDescription = tr("Stop reading response"), tint = ConduitColors.Accent, modifier = Modifier.size(18.dp))
        }
    }
}
