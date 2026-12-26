package app.conduit.android.ui

import android.graphics.BitmapFactory
import android.util.Log
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import app.conduit.android.data.BotPictureStore
import app.conduit.android.proto.BotProfile
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.botFaceShape
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Bot pictures outside Bots Home: the profile picker, New Group Chat's bot
 * picker, a group chat's rows and header, and the chat's top bar read each
 * bot's picture the same way Bots Home does (`profiles.get_asset` through
 * [ConduitConnection.botAvatar]; `BotsViewModel.fetchPicture`), keep it while
 * the screen is composed, and draw it over [BotFace]'s starter face / initials.
 *
 * When a [store] is given the read goes through it (the same store Bots
 * Home uses): a picture kept on disk shows at once on a cold launch, a
 * stale one while the host is re-asked behind it, and a changed one
 * replaces the bitmap shown here when the re-read lands.
 */
@Stable
class BotPictureCache internal constructor(
    private val read: suspend (String) -> ByteArray?,
    private val store: BotPictureStore? = null,
) {
    /** Pictures by profile name; one with no picture, or not read yet, has no entry. */
    var pictures by mutableStateOf<Map<String, ImageBitmap>>(emptyMap())
        private set

    // Reads run in the cache's own scope, not the caller's effect: a row that
    // is disposed mid-read (the profile picker's NamedFace rows are replaced
    // by BotPictureFace rows when the roster lands) must not cancel the read
    // it started, or the replacement row's load() would find the name still
    // marked reading and never re-issue it — the face stayed a starter face
    // until the sheet reopened.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val lock = Any()
    /** The reads under way, each with the revision it was asked for. */
    private val inFlight = mutableMapOf<String, Pair<String?, Job>>()

    /** The revision each picture shown was read at, null when that wasn't known. */
    private val done = mutableMapOf<String, String?>()

    /** Shows the picture [bot] wears now: read again when it changed, dropped when the bot has none any more. */
    fun load(bot: BotProfile) = if (bot.hasAvatar) load(bot.name, bot.pictureRevision) else forget(bot.name)

    /**
     * Reads [name]'s picture once per [revision] (sharing an in-flight read); a host without the
     * asset route leaves the face's fallback showing.
     */
    fun load(name: String, revision: String? = null) {
        if (name.isBlank()) return
        synchronized(lock) {
            val reading = inFlight[name]
            if (reading != null && (revision == null || reading.first == revision)) return
            if (name in done && (revision == null || done[name] == revision)) return
            // An older picture must not arrive after the newer one.
            reading?.second?.cancel()
            // Lazy, so the read finds its own entry here when it is done.
            val job = scope.launch(start = CoroutineStart.LAZY) { readWithRetry(name, revision) }
            inFlight[name] = revision to job
            job.start()
        }
    }

    private fun forget(name: String) {
        synchronized(lock) {
            done -= name
            inFlight.remove(name)
        }?.second?.cancel()
        if (pictures.containsKey(name)) pictures = pictures - name
    }

    private suspend fun readWithRetry(name: String, revision: String?) {
        try {
            var lastError: Throwable? = null
            repeat(MAX_ATTEMPTS) { attempt ->
                try {
                    val bytes = store?.resolve(
                        name,
                        fetch = { read(name) },
                        scope = scope,
                        revision = revision,
                        onRefreshed = { fresh -> publishRefreshed(name, fresh) },
                    ) ?: read(name)
                    val bitmap = bytes?.let { decode(it) }
                    if (bitmap != null) {
                        pictures = pictures + (name to bitmap)
                        // The store answers with the old picture when the new one can't be read: show it, and try again.
                        if (withContext(Dispatchers.IO) { store?.isOutdated(name, revision) } != true) {
                            synchronized(lock) { done[name] = revision }
                            return
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    lastError = e
                }
                if (attempt + 1 < MAX_ATTEMPTS) delay(RETRY_DELAY_MS * (attempt + 1))
            }
            Log.w(TAG, "No picture for $name after $MAX_ATTEMPTS attempts", lastError)
        } finally {
            // A newer read may have taken its place.
            val job = currentCoroutineContext()[Job]
            synchronized(lock) { if (inFlight[name]?.second == job) inFlight -= name }
        }
    }

    /** A stale copy's background re-read landed with new bytes: draw them. */
    private suspend fun publishRefreshed(name: String, bytes: ByteArray) {
        val bitmap = decode(bytes) ?: return
        pictures = pictures + (name to bitmap)
    }

    private suspend fun decode(bytes: ByteArray): ImageBitmap? = withContext(Dispatchers.IO) {
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
    }

    /** Cancels every read still running; the screen that remembered this cache calls it on dispose. */
    fun close() = scope.cancel()

    private companion object {
        const val TAG = "BotPictures"
        const val MAX_ATTEMPTS = 3
        const val RETRY_DELAY_MS = 300L
    }
}

/** A [BotPictureCache] over [read] (through [store] when given), kept while this screen is composed. */
@Composable
internal fun rememberBotPictures(
    read: suspend (String) -> ByteArray?,
    store: BotPictureStore? = null,
): BotPictureCache {
    val latest = rememberUpdatedState(read)
    // The saved pictures are the dashboard on screen's, by bot name alone.
    val saved = store.takeIf { LocalFarDashboard.current == null }
    val cache = remember(saved) { BotPictureCache({ name -> latest.value(name) }, saved) }
    DisposableEffect(cache) { onDispose { cache.close() } }
    return cache
}

/** A roster bot's face where the roster is known: its picture when read, else [BotFace]'s starter face or initials. */
@Composable
internal fun BotPictureFace(bot: BotProfile, size: Dp, pictures: BotPictureCache) {
    LaunchedEffect(pictures, bot.name, bot.hasAvatar, bot.pictureRevision) { pictures.load(bot) }
    BotFace(bot, size = size, picture = pictures.pictures[bot.name].takeIf { bot.hasAvatar })
}

/** [name]'s face when no [BotProfile] is known (the profile picker): its picture, else [label]'s initial. */
@Composable
internal fun NamedFace(name: String, label: String, size: Dp, pictures: BotPictureCache, fillInitialWidth: Boolean = false) {
    LaunchedEffect(pictures, name) { pictures.load(name) }
    val picture = pictures.pictures[name]
    if (picture != null) {
        Image(
            bitmap = picture,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.size(size).clip(botFaceShape()),
        )
    } else {
        InitialFace(label, size, fillInitialWidth)
    }
}

/** The gold monogram the profile picker draws before a picture is known. */
@Composable
internal fun InitialFace(label: String, size: Dp, fillInitialWidth: Boolean = false) {
    Box(
        modifier = Modifier.size(size).clip(botFaceShape()).background(ConduitColors.Accent),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label.take(1).uppercase(),
            modifier = if (fillInitialWidth) Modifier.fillMaxWidth() else Modifier,
            color = ConduitColors.Background,
            fontWeight = FontWeight.Bold,
            fontSize = (size.value * 0.42f).sp,
        )
    }
}
