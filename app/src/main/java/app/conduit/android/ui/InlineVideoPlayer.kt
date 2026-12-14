package app.conduit.android.ui

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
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
@OptIn(UnstableApi::class)
@Composable
fun InlineVideoPlayer(
    url: String,
    modifier: Modifier = Modifier,
    httpClient: OkHttpClient? = null,
    loadBytes: (suspend (String) -> ByteArray?)? = null,
    posterUrl: String? = null,
    label: String? = null,
) {
    val context = LocalContext.current
    var started by remember(url) { mutableStateOf(false) }
    var loading by remember(url) { mutableStateOf(false) }
    var failed by remember(url) { mutableStateOf(false) }
    var sourceUri by remember(url) { mutableStateOf<String?>(null) }

    LaunchedEffect(started, url) {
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
            .build()
            .apply {
                setMediaItem(MediaItem.fromUri(Uri.parse(source)))
                prepare()
                playWhenReady = true
            }
    }
    DisposableEffect(player) {
        player?.addListener(object : Player.Listener {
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
            failed -> FailedVideoTile(url = url.trim(), label = label)
            player != null -> AndroidView(
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        this.player = player
                        useController = true
                        setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
                    }
                },
                update = { view -> view.player = player },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(210.dp)
                    .clip(shape),
            )
            loading -> Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .background(ConduitColors.TextSecondary.copy(alpha = 0.12f))
                    .padding(vertical = 36.dp),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp))
                    Text(tr("Loading…"), color = ConduitColors.TextSecondary, fontSize = 13.sp)
                }
            }
            else -> VideoPosterTile(
                posterUrl = posterUrl,
                label = label,
                onPlay = { started = true },
            )
        }
        if (failed && url.trim().startsWith("https://", ignoreCase = true)) {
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
private fun VideoPosterTile(posterUrl: String?, label: String?, onPlay: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(210.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Color.Black.copy(alpha = 0.82f))
            .semantics(mergeDescendants = true) {
                contentDescription = label ?: tr("Video")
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
                .size(56.dp)
                .clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.55f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                ConduitIcons.Play,
                contentDescription = null,
                modifier = Modifier.size(30.dp),
                tint = Color.White,
            )
        }
        label?.let { name ->
            Text(
                text = name,
                color = Color.White,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(10.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.45f))
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            )
        }
    }
}

/** What an unplayable video leaves behind: its name and why, never a dead tap. */
@Composable
private fun FailedVideoTile(url: String, label: String?) {
    val name = label ?: url.substringAfterLast('/').substringBefore('?').ifBlank { tr("Video") }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(ConduitColors.TextSecondary.copy(alpha = 0.12f))
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = name,
            color = ConduitColors.TextPrimary,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
        Text(
            text = tr("Couldn't play this video."),
            color = ConduitColors.TextSecondary,
            fontSize = 13.sp,
        )
    }
}
