package app.conduit.android.voice

import android.app.Application
import app.conduit.android.data.VoiceBackend
import app.conduit.android.voice.ReplySpeaker.Outcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaPlayer

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ReplySpeakerTest {
    @Test fun `deletes speech temp files on stop, takeover, completion, error, and setup failure`() {
        val app = RuntimeEnvironment.getApplication()
        fun files() = app.cacheDir.listFiles { _, n -> n.startsWith("conduit-speech") && n.endsWith(".audio") }.orEmpty()
        var outcome: Outcome? = null
        lateinit var shadow: ShadowMediaPlayer
        ShadowMediaPlayer.setMediaInfoProvider { ShadowMediaPlayer.MediaInfo(10_000, 100) }
        ShadowMediaPlayer.setCreateListener { _, s -> shadow = s }
        val speaker = ReplySpeaker(app) {
            object : VoiceBackend {
                override suspend fun transcribe(dataUrl: String) = ""
                override suspend fun speak(text: String) = byteArrayOf(1, 2, 3, 4)
            }
        }
        fun speak(text: String = "Hi.") {
            outcome = null
            speaker.speak(text, useHermes = true, rate = 1f) { outcome = it }
        }
        try {
            speak("First.")
            val first = files().single()
            speaker.pause()
            speak("Second.")
            assertEquals(Outcome.Stopped, outcome)
            assertTrue(!first.exists() && files().size == 1)

            speaker.stop()
            assertEquals(Outcome.Stopped, outcome)
            assertTrue(files().isEmpty())

            speak()
            assertEquals(1, files().size)
            shadow.invokeCompletionListener()
            assertEquals(Outcome.Finished, outcome)
            assertTrue(files().isEmpty())

            speak()
            assertEquals(1, files().size)
            shadow.invokeErrorListener(1, 0)
            assertTrue(outcome is Outcome.Failed && files().isEmpty())

            ShadowMediaPlayer.setMediaInfoProvider { assertEquals(1, files().size); throw RuntimeException("bad audio") }
            speak()
            assertTrue(outcome is Outcome.Failed && files().isEmpty())
        } finally {
            speaker.shutdown()
            ShadowMediaPlayer.resetStaticState()
            files().forEach { it.delete() }
        }
    }
}
