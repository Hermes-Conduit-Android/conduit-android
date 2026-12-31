package app.conduit.android.launch

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState

/** One media session another app has open, as a mini app may see and control it. */
data class MiniAppMedia(
    val app: String,
    val packageName: String,
    val title: String,
    val artist: String,
    val playing: Boolean,
    val positionMs: Long,
    val durationMs: Long,
)

/**
 * What other apps are playing, and the controls on it. Android gives this only
 * to an app with notification access turned on ([MiniAppAccess.listenerEnabled]),
 * the same switch [MiniAppNotificationListener] needs. Nothing is kept here:
 * each call reads the sessions open now.
 */
object MiniAppOtherMedia {
    /** The sessions other apps have open now, or null when Android refuses them. Replaceable in tests. */
    @Volatile
    var active: (Context) -> List<MiniAppMedia>? = ::readNow

    /** Presses `op` on the session of `packageName` (or the first one when null). Replaceable in tests. */
    @Volatile
    var control: (Context, String?, String, Long?) -> Boolean = ::press

    private fun controllers(context: Context): List<MediaController>? {
        val manager = context.getSystemService(MediaSessionManager::class.java) ?: return null
        val listener = ComponentName(context, MiniAppNotificationListener::class.java)
        return runCatching { manager.getActiveSessions(listener) }.getOrNull()
    }

    private fun readNow(context: Context): List<MiniAppMedia>? = controllers(context)?.map { describe(context, it) }

    private fun describe(context: Context, controller: MediaController): MiniAppMedia {
        val metadata = controller.metadata
        val playback = controller.playbackState
        val packageName = controller.packageName
        val app = runCatching {
            context.packageManager.getApplicationLabel(context.packageManager.getApplicationInfo(packageName, 0)).toString()
        }.getOrDefault(packageName)
        val position = playback?.position ?: 0L
        return MiniAppMedia(
            app = app,
            packageName = packageName,
            title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty(),
            artist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty(),
            playing = playback?.state == PlaybackState.STATE_PLAYING,
            positionMs = if (position < 0) 0L else position,
            durationMs = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.coerceAtLeast(0L) ?: 0L,
        )
    }

    private fun press(context: Context, packageName: String?, op: String, positionMs: Long?): Boolean {
        val target = controllers(context)?.firstOrNull { packageName == null || it.packageName == packageName } ?: return false
        val controls = target.transportControls
        return runCatching {
            when (op) {
                "play" -> controls.play()
                "pause" -> controls.pause()
                "next" -> controls.skipToNext()
                "previous" -> controls.skipToPrevious()
                "seek" -> if (positionMs != null) controls.seekTo(positionMs) else return false
                else -> return false
            }
        }.isSuccess
    }
}
