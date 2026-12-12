package app.conduit.android.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import app.conduit.android.data.VoicePreviewer
import app.conduit.android.data.tr
import app.conduit.android.push.DashboardRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The speaking-voice picker's sample player: synthesizes [text] with
 * [profile]'s saved Hermes voice (`POST /api/audio/speak` under that
 * profile, via [app.conduit.android.data.HermesVoiceApi]) and plays the
 * returned audio to completion, suspending until it ends. Cancelling
 * the coroutine releases the player at once — no orphan audio.
 *
 * No device-TTS fallback (unlike [ReplySpeaker]): a preview that fell
 * back to this phone's voice would audition the wrong voice, so a
 * synthesis failure surfaces to the caller instead.
 */
class HermesVoicePreviewer(
    context: Context,
    private val request: DashboardRequest,
) : VoicePreviewer {

    private val appContext = context.applicationContext

    override suspend fun preview(profile: String, text: String) {
        val audio = app.conduit.android.data.HermesVoiceApi(request, profile = { profile }).speak(text)
        play(audio)
    }

    /** Plays [audio] (WAV/MP3 bytes) on the main thread until it finishes or is cancelled. */
    private suspend fun play(audio: ByteArray): Unit = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine<Unit> { cont ->
            val file = File.createTempFile("conduit-preview", ".audio", appContext.cacheDir)
            file.writeBytes(audio)
            val player = MediaPlayer()
            var released = false
            fun cleanup() {
                if (released) return
                released = true
                runCatching { player.release() }
                file.delete()
            }
            cont.invokeOnCancellation { cleanup() }
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .build(),
            )
            player.setDataSource(file.absolutePath)
            player.setOnPreparedListener { mp ->
                if (cont.isActive) mp.start()
            }
            player.setOnCompletionListener {
                cleanup()
                if (cont.isActive) cont.resume(Unit)
            }
            player.setOnErrorListener { _, _, _ ->
                cleanup()
                if (cont.isActive) {
                    cont.resumeWithException(IOException(tr("Hermes returned invalid fallback audio.")))
                }
                true
            }
            try {
                player.prepareAsync()
            } catch (e: Exception) {
                cleanup()
                throw e
            }
        }
    }
}
