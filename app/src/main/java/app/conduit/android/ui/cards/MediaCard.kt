package app.conduit.android.ui.cards

import app.conduit.android.data.tr
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.conduit.android.proto.CardMedia
import app.conduit.android.proto.CardMediaKind
import app.conduit.android.proto.MediaCard
import app.conduit.android.ui.ConduitIcons
import app.conduit.android.ui.InlineVideoPlayer
import app.conduit.android.ui.theme.ConduitColors
import coil3.compose.AsyncImage
import java.util.Locale

/*
 * How a media card looks (iOS `RichMediaCard` and its parts,
 * `RichMediaCardViews.swift:50-188, 387-443`): a lone photo or video's still
 * fills the card, several scroll sideways, and audio sits in rows under them.
 *
 * iOS plays in Conduit itself, with AVPlayer behind a sheet and an audio row
 * with its own controls. Android now does the same with Media3: a photo
 * opens full screen in the app, a video plays inline where its tile was
 * (`InlineVideoPlayer`), and an audio file still opens in whichever app
 * takes its ACTION_VIEW intent (`openUrl`).
 */

/** Photos, videos and audio (`RichMediaCard`, `RichMediaCardViews.swift:52-83`). */
@Composable
fun MediaCardView(card: MediaCard) {
    val context = LocalContext.current
    var opened by remember(card) { mutableStateOf<CardMedia?>(null) }
    var playing by remember(card) { mutableStateOf<CardMedia?>(null) }
    // A photo opens the viewer; a video plays inline where its tile was.
    val open: (CardMedia) -> Unit = { item ->
        when (item.kind) {
            CardMediaKind.Image -> opened = item
            CardMediaKind.Video -> playing = item
            CardMediaKind.Audio -> openUrl(context, item.url)
        }
    }
    val visual = card.media.filter { it.kind != CardMediaKind.Audio }
    val shownVisual = visual.filter { it.url != playing?.url }
    val audio = card.media.filter { it.kind == CardMediaKind.Audio }
    CardFrame(title = card.title, source = card.source) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            playing?.let { item ->
                // No label chip here: MediaText below already carries the
                // title (the failed tile derives the filename itself).
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    InlineVideoPlayer(
                        url = item.url,
                        posterUrl = item.artwork,
                        durationLabel = item.duration?.let { mediaClock(it) },
                    )
                    if (item.title != null || item.by != null || item.caption != null) {
                        MediaText(item)
                    }
                }
            }
            if (shownVisual.size == 1) {
                MediaTile(item = shownVisual[0], wide = true) { open(shownVisual[0]) }
            } else if (shownVisual.isNotEmpty()) {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(shownVisual, key = { it.url }) { item ->
                        MediaTile(item = item, wide = false) { open(item) }
                    }
                }
            }
            audio.forEach { MediaAudioRow(it) }
        }
    }
    opened?.let { item ->
        MediaViewer(item = item, onClose = { opened = null })
    }
}

/** A photo or a video's still; a tap opens it (`RichMediaTile`, `RichMediaCardViews.swift:90-148`). */
@Composable
private fun MediaTile(item: CardMedia, wide: Boolean, open: () -> Unit) {
    Column(
        modifier = Modifier
            .then(if (wide) Modifier.fillMaxWidth() else Modifier.width(220.dp))
            .semantics(mergeDescendants = true) { contentDescription = mediaSpoken(item) }
            .clickable(onClick = open),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(190.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(ConduitColors.TextSecondary.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center,
        ) {
            item.picture?.let { picture ->
                AsyncImage(
                    model = picture,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            if (item.kind == CardMediaKind.Video) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.45f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        ConduitIcons.Play,
                        contentDescription = null,
                        modifier = Modifier.size(26.dp),
                        tint = Color.White,
                    )
                }
            }
            item.duration?.let { duration ->
                Text(
                    text = mediaClock(duration),
                    color = Color.White,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(8.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.45f))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
        }
        if (item.title != null || item.by != null || item.caption != null) {
            MediaText(item)
        }
    }
}

/** An item's title, who made it and its caption (`RichMediaText`, `RichMediaCardViews.swift:151-179`). */
@Composable
private fun MediaText(item: CardMedia) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        item.title?.let { title ->
            Text(
                text = tr(title),
                color = ConduitColors.TextPrimary,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        item.by?.let { by ->
            Text(
                text = by,
                color = ConduitColors.TextSecondary,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        item.caption?.let { caption ->
            Text(
                text = tr(caption),
                color = ConduitColors.TextSecondary,
                fontSize = 12.sp,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** An audio item: its cover, title and length, and a play button (`RichAudioRow`, `RichMediaCardViews.swift:387-443`). */
@Composable
private fun MediaAudioRow(item: CardMedia) {
    val context = LocalContext.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { openUrl(context, item.url) },
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(ConduitColors.Accent.copy(alpha = 0.14f)),
            contentAlignment = Alignment.Center,
        ) {
            val artwork = item.artwork
            if (artwork != null) {
                AsyncImage(
                    model = artwork,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Icon(
                    ConduitIcons.Waveform,
                    contentDescription = null,
                    modifier = Modifier.size(24.dp),
                    tint = ConduitColors.Accent,
                )
            }
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            MediaText(item)
            item.duration?.let { duration ->
                Text(
                    text = mediaClock(duration),
                    color = ConduitColors.TextSecondary,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
        Icon(
            ConduitIcons.PlayCircleFill,
            contentDescription = null,
            modifier = Modifier.size(26.dp),
            tint = ConduitColors.Accent,
        )
    }
}

/**
 * A photo full screen, with its text and a Website link, closed with Close
 * (iOS `RichMediaViewer`, `RichMediaCardViews.swift:191-291`).
 */
@Composable
private fun MediaViewer(item: CardMedia, onClose: () -> Unit) {
    val context = LocalContext.current
    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Column(modifier = Modifier.fillMaxSize().background(Color.Black)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ViewerTextButton(text = tr("Close"), onClick = onClose)
                Spacer(Modifier.weight(1f))
                item.page?.let { page ->
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clickable { openUrl(context, page) }
                            .padding(8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            ConduitIcons.Globe,
                            contentDescription = tr("Website"),
                            modifier = Modifier.size(22.dp),
                            tint = Color.White,
                        )
                    }
                }
            }
            AsyncImage(
                model = item.url,
                contentDescription = mediaSpoken(item),
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxWidth().weight(1f),
            )
            Column(modifier = Modifier.padding(horizontal = 16.dp)) {
                MediaText(item)
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

/** A Black-surface text button on the photo viewer. */
@Composable
private fun ViewerTextButton(text: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(width = 64.dp, height = 40.dp)
            .clip(CircleShape)
            .background(Color.White.copy(alpha = 0.08f))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = text, color = Color.White, fontSize = 14.sp)
    }
}

/**
 * The length a tile reads: 3:05, or 1:02:09 (iOS `RichMediaClock.text`,
 * `RichMediaCardViews.swift:181-188`).
 */
internal fun mediaClock(seconds: Int): String {
    val total = if (seconds > 0) seconds else 0
    val hours = total / 3600
    val minutes = total / 60 % 60
    val rest = total % 60
    return if (hours > 0) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, rest)
    } else {
        String.format(Locale.US, "%d:%02d", minutes, rest)
    }
}

/**
 * What an item reads as to a screen reader: its title, or the file's name,
 * then who made it and its caption (iOS `RichMediaText.spoken`,
 * `RichMediaCardViews.swift:176-178`).
 */
internal fun mediaSpoken(item: CardMedia): String =
    listOfNotNull(item.title ?: fileName(item.url), item.by, item.caption).joinToString(", ")

/** A URL's last path component, as iOS reads it (`URL.lastPathComponent`). */
private fun fileName(url: String): String =
    url.substringAfterLast('/').substringBefore('?')
