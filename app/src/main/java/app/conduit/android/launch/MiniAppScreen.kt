package app.conduit.android.launch

import android.app.Activity
import android.content.Intent
import androidx.core.content.ContextCompat
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * One picture of the phone's screen for a mini app the user allowed to take
 * one, through Android's `MediaProjection`. Android asks its own question
 * before every picture (the grant is single-use), and the frame is read in
 * [MiniAppScreenService], a foreground service of type `mediaProjection`,
 * which Android 14 and newer require before a projection is given.
 */
internal object MiniAppScreen {
    /** A captured frame: its size in pixels and its PNG bytes. */
    class Shot(val width: Int, val height: Int, val png: ByteArray)

    private var waiting: CancellableContinuation<Shot?>? = null

    /** Captures one frame with Android's grant, or gives null when it couldn't be read. Main thread. */
    suspend fun capture(activity: Activity, resultCode: Int, data: Intent): Shot? =
        suspendCancellableCoroutine { answer ->
            if (waiting != null) {
                answer.resume(null)
                return@suspendCancellableCoroutine
            }
            waiting = answer
            answer.invokeOnCancellation { if (waiting === answer) waiting = null }
            val started = runCatching {
                ContextCompat.startForegroundService(activity, MiniAppScreenService.intent(activity, resultCode, data))
            }.isSuccess
            if (!started) delivered(null)
        }

    /** [MiniAppScreenService] has finished: the frame it read, or null. */
    @Synchronized
    fun delivered(shot: Shot?) {
        val answer = waiting
        waiting = null
        if (answer != null && answer.isActive) answer.resume(shot)
    }

    /** A loaded page or a closed app forgets the picture it was waiting for. */
    @Synchronized
    fun reset() {
        waiting = null
    }
}
