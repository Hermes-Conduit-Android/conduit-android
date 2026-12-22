package app.conduit.android.ui

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import app.conduit.android.data.tr
import app.conduit.android.ui.cards.openUrl
import app.conduit.android.ui.theme.ConduitColors
import coil3.compose.AsyncImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.File

/**
 * A video played where it sits in the chat (iOS' AVPlayer behind the media
 * tile), instead of handed to whichever app takes an `ACTION_VIEW` intent.
 *
 * Tapping the still starts playback in place. An http(s) [url] streams
 * directly — through [httpClient] when the caller has the dashboard's
 * origin-signed one (its interceptor leaves other hosts alone, so a public
 * video never sees the sign-in). A bare host path (`/home/…/clip.mp4`, a
 * `MEDIA:` tag) has no URL to stream from: its bytes come through
 * [loadBytes] (the same bounded gateway read a picture uses, so a clip past
 * the bound fails honestly instead of loading forever) and play from a
 * cache file. A video the player can't decode falls back to naming the file
 * and, for a link, opening it outside.
 */
@Composable
fun InlineVideoPlayer(
    url: String,
    modifier: Modifier = Modifier,
    httpClient: OkHttpClient? = null,
    loadBytes: (suspend (String) -> ByteArray?)? = null,
    downloadToFile: (suspend (String, File) -> Boolean)? = null,
    posterUrl: String? = null,
    label: String? = null,
    durationLabel: String? = null,
    usesAccentSurface: Boolean = false,
) {
    val context = LocalContext.current
    var started by remember(url) { mutableStateOf(false) }
    var loading by remember(url) { mutableStateOf(false) }
    // Keyed by client too: the signed client arrives a beat after first
    // composition, and a failure under the plain client must not stick once
    // the signed one lands (the builder below already rebuilds on it).
    var failed by remember(url, httpClient) { mutableStateOf(false) }
    var sourceUri by remember(url) { mutableStateOf<String?>(null) }
    var downloading by remember(url) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val trimmedUrl = url.trim()
    // A bare host path past the data-URL bound (loadBytes' 16 MB) can still
    // arrive whole: the failed tile's Download streams it to a cache file
    // through the dashboard's download route, then plays from there.
    val canDownload = downloadToFile != null &&
        !trimmedUrl.startsWith("https://", ignoreCase = true) &&
        !trimmedUrl.startsWith("http://", ignoreCase = true) &&
        !trimmedUrl.startsWith("file://", ignoreCase = true)
    val startDownload: () -> Unit = {
        val download = downloadToFile
        if (download != null && !downloading) {
            downloading = true
            scope.launch {
                val ext = trimmedUrl.substringAfterLast('.', "mp4").substringBefore('?')
                    .lowercase().takeIf { it.length in 2..4 } ?: "mp4"
                val dir = File(context.cacheDir, "inline-video").apply { mkdirs() }
                val file = File(dir, "${trimmedUrl.hashCode().toUInt()}-dl.$ext")
                val ok = try {
                    download(trimmedUrl, file)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    false
                }
                downloading = false
                if (ok && file.length() > 0) {
                    failed = false
                    sourceUri = Uri.fromFile(file).toString()
                }
            }
        }
    }

    LaunchedEffect(started, url, httpClient) {
        if (!started || sourceUri != null || failed) return@LaunchedEffect
        val trimmed = url.trim()
        when {
            trimmed.startsWith("https://", ignoreCase = true) ||
                trimmed.startsWith("http://", ignoreCase = true) -> sourceUri = trimmed
            trimmed.startsWith("file://", ignoreCase = true) -> sourceUri = trimmed
            loadBytes != null -> {
                loading = true
                val fetched: ByteArray? = try {
                    loadBytes(trimmed)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
                loading = false
                val bytes = fetched?.takeIf { it.isNotEmpty() }
                if (bytes == null) {
                    failed = true
                } else {
                    // Play from a cache file the player can seek in; the name
                    // carries the source's ending so the container sniff sees
                    // the same type the tag promised.
                    val ext = trimmed.substringAfterLast('.', "mp4").substringBefore('?')
                        .lowercase().takeIf { it.length in 2..4 } ?: "mp4"
                    val dir = File(context.cacheDir, "inline-video").apply { mkdirs() }
                    val file = File(dir, "${trimmed.hashCode().toUInt()}-${bytes.size}.$ext")
                    val played = withContext(Dispatchers.IO) {
                        try {
                            if (!file.exists() || file.length() != bytes.size.toLong()) {
                                file.writeBytes(bytes)
                            }
                            true
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Throwable) {
                            false
                        }
                    }
                    if (played) sourceUri = Uri.fromFile(file).toString() else failed = true
                }
            }
            else -> failed = true
        }
    }

    val player = remember(sourceUri, httpClient) {
        val source = sourceUri ?: return@remember null
        val httpFactory = OkHttpDataSource.Factory(httpClient ?: OkHttpClient())
        ExoPlayer.Builder(context)
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(context)
                    .setDataSourceFactory(DefaultDataSource.Factory(context, httpFactory)),
            )
            // The system's audio focus keeps a video, an audio clip and a call from sounding together.
            .setAudioAttributes(AudioAttributes.DEFAULT, true)
            .build()
            .apply {
                setMediaItem(MediaItem.fromUri(Uri.parse(source)))
                prepare()
                playWhenReady = true
            }
    }
    DisposableEffect(player) {
        // A clip still downloading holds no audio focus yet, and would cut in once loaded.
        if (player != null) InlineAudio.pause()
        player?.addListener(object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (playWhenReady) InlineAudio.pause()
            }

            override fun onPlayerError(error: PlaybackException) {
                failed = true
            }
        })
        onDispose { player?.release() }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, player) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) player?.pause()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val shape = RoundedCornerShape(14.dp)
        when {
            failed -> FailedVideoTile(
                url = url.trim(),
                label = label,
                usesAccentSurface = usesAccentSurface,
                onDownload = if (canDownload) startDownload else null,
                downloading = downloading,
            )
            player != null -> AndroidView(
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        this.player = player
                        useController = true
                        // Buffering shows while playing by default; the
                        // explicit setter is @UnstableApi and trips lint.
                    }
                },
                update = { view -> view.player = player },
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f)
                    .clip(shape),
            )
            loading -> Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f)
                    .clip(shape)
                    .background(
                        if (usesAccentSurface) Color.Black.copy(alpha = 0.22f)
                        else ConduitColors.TextSecondary.copy(alpha = 0.12f),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(24.dp),
                        color = if (usesAccentSurface) Color.White else ConduitColors.Accent,
                    )
                    Text(
                        tr("Loading…"),
                        color = if (usesAccentSurface) Color.White.copy(alpha = 0.80f)
                        else ConduitColors.TextSecondary,
                        fontSize = 13.sp,
                    )
                }
            }
            else -> VideoPosterTile(
                posterUrl = posterUrl,
                label = label,
                durationLabel = durationLabel,
                onPlay = { started = true },
            )
        }
        if (failed && (url.trim().startsWith("https://", ignoreCase = true) ||
                url.trim().startsWith("http://", ignoreCase = true))) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { openUrl(context, url.trim()) }) {
                    Text(tr("Open"))
                }
            }
        }
    }
}

/** The still a video tap replaces: its cover if it has one, over a play badge. */
@Composable
private fun VideoPosterTile(
    posterUrl: String?,
    label: String?,
    durationLabel: String?,
    onPlay: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(16f / 9f)
            .clip(RoundedCornerShape(14.dp))
            // Without a cover this is quiet-card placeholder, not a black
            // slab (sibling `MediaTile` fill); the badge/chips carry scrims.
            .background(
                if (posterUrl == null) ConduitColors.TextSecondary.copy(alpha = 0.12f)
                else Color.Black.copy(alpha = 0.82f),
            )
            .semantics(mergeDescendants = true) {
                contentDescription = label?.takeIf { it.isNotBlank() } ?: tr("Video")
            }
            .clickable(role = Role.Button, onClickLabel = tr("Play video")) { onPlay() },
        contentAlignment = Alignment.Center,
    ) {
        posterUrl?.let { poster ->
            AsyncImage(
                model = poster,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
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
        label?.takeIf { it.isNotBlank() }?.let { name ->
            Text(
                text = name,
                color = Color.White,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(10.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.45f))
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            )
        }
        durationLabel?.let { clock ->
            Text(
                text = clock,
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
}

/** What an unplayable video leaves behind: its name and why, never a dead tap. */
@Composable
private fun FailedVideoTile(
    url: String,
    label: String?,
    usesAccentSurface: Boolean,
    onDownload: (() -> Unit)? = null,
    downloading: Boolean = false,
) {
    val name = label?.takeIf { it.isNotBlank() }
        ?: url.substringAfterLast('/').substringBefore('?').ifBlank { tr("Video") }
    // On a sent bubble the code-block recipe (black fill, white text) holds
    // AA where theme secondary on the accent shade does not (STYLE.md §Color).
    val fill = if (usesAccentSurface) Color.Black.copy(alpha = 0.22f)
    else ConduitColors.TextSecondary.copy(alpha = 0.12f)
    val primary = if (usesAccentSurface) Color.White else ConduitColors.TextPrimary
    val secondary = if (usesAccentSurface) Color.White.copy(alpha = 0.80f)
    else ConduitColors.TextSecondary
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(fill)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(
                    if (usesAccentSurface) Color.White.copy(alpha = 0.12f)
                    else ConduitColors.TextSecondary.copy(alpha = 0.12f),
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                ConduitIcons.WarningTriangle,
                contentDescription = null,
                tint = secondary,
                modifier = Modifier.size(22.dp),
            )
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = name,
                color = primary,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = tr("Couldn't play this video."),
                color = secondary,
                fontSize = 13.sp,
            )
        }
        if (downloading) {
            CircularProgressIndicator(
                modifier = Modifier.size(20.dp),
                color = secondary,
            )
        } else if (onDownload != null) {
            TextButton(
                onClick = onDownload,
                modifier = Modifier.heightIn(min = 44.dp),
            ) {
                Text(
                    text = tr("Download"),
                    color = if (usesAccentSurface) Color.White else ConduitColors.Accent,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}
