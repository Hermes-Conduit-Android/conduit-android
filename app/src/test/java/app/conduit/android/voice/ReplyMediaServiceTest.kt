package app.conduit.android.voice

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.media.MediaMetadata
import android.media.session.PlaybackState
import android.os.Looper
import app.conduit.android.ConduitApp
import app.conduit.android.FakeAesSpi
import app.conduit.android.FakeKeyStoreSpi
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.security.Provider
import java.security.Security

/** A package name no other test shares gives it a sandbox of its own, as [ConduitApp] sets hooks in many objects. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ConduitApp::class, instrumentedPackages = ["app.conduit.android.replymediaservicetest"])
class ReplyMediaServiceTest {
    private val app = RuntimeEnvironment.getApplication() as ConduitApp
    private val asked = mutableListOf<String>()
    private val voice = object : ReplyPlayback.Source {
        override val opens = Intent("read")
        override fun pause() { asked += "pause" }
        override fun resume(byPerson: Boolean) { asked += "resume" }
        override fun stop() { app.replies.report(this, "Read Aloud", ReplyState.None) }
        override fun seekTo(ms: Long) { asked += "to $ms" }
        override fun skip(forward: Boolean) { asked += if (forward) "forward" else "back" }
    }
    private val service by lazy { Robolectric.buildService(ReplyMediaService::class.java).create().startCommand(0, 1) }

    private fun report(state: ReplyState, progress: ReplyProgress?) { app.replies.report(voice, "Read Aloud", state, progress); shadowOf(Looper.getMainLooper()).idle() }
    private fun buttons(): List<String> {
        val shown = app.getSystemService(NotificationManager::class.java).activeNotifications.single { it.id == ReplyMediaService.NOTIFICATION_ID }.notification
        assertTrue(shown.extras.getIntArray(Notification.EXTRA_COMPACT_ACTIONS)!!.size <= 3)
        return shown.actions.map { it.title.toString() }
    }
    private fun state() = app.replies.now.value.let { service.get().playbackState(it.state, it.progress) }
    private fun length() = service.get().metadata(app.replies.now.value).getLong(MediaMetadata.METADATA_KEY_DURATION)
    private infix fun PlaybackState.offers(action: Long) = actions and action != 0L

    @After fun tearDown() { voice.stop(); shadowOf(Looper.getMainLooper()).idle(); service.destroy(); app.appScope.cancel() }

    @Test fun `the media controls have the position, length and buttons of a reading that can be moved`() {
        report(ReplyState.Playing, ReplyProgress(12_000, 90_000, speed = 1.5f, atMs = 777)); service
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("Back 15 seconds", "Pause", "Forward 15 seconds", "Stop"), buttons())
        assertEquals(12_000L, state().position); assertEquals(1.5f, state().playbackSpeed); assertEquals(777L, state().lastPositionUpdateTime)
        assertEquals(90_000L, length()); assertTrue(state() offers PlaybackState.ACTION_SEEK_TO)
        assertTrue(state() offers PlaybackState.ACTION_REWIND); assertTrue(state() offers PlaybackState.ACTION_FAST_FORWARD)
        assertEquals(listOf("Back 15 seconds", "Forward 15 seconds", "Stop"), state().customActions.map { it.name.toString() })

        report(ReplyState.Paused, ReplyProgress(30_000, 90_000, speed = 1.5f))
        assertEquals(30_000L, state().position); assertEquals(0f, state().playbackSpeed); assertEquals(PlaybackState.STATE_PAUSED, state().state)
        assertEquals("Resume", buttons()[1])

        // Before its first sound: the length already, and a clock that stands still.
        report(ReplyState.Preparing, ReplyProgress(0, 90_000, speed = 0f, estimated = true, reachMs = 0))
        assertFalse(state() offers PlaybackState.ACTION_SEEK_TO); assertEquals(90_000L, length()); assertEquals(4, buttons().size)
        assertEquals(0L, state().position); assertEquals(0f, state().playbackSpeed)
        // And while the rest still arrives.
        report(ReplyState.Playing, ReplyProgress(1_000, 90_000, estimated = true, reachMs = 5_000))
        assertTrue(state() offers PlaybackState.ACTION_SEEK_TO); assertEquals(90_000L, length())

        report(ReplyState.Playing, ReplyProgress(null))
        assertEquals(listOf("Back one sentence", "Pause", "Forward one sentence", "Stop"), buttons())
        assertEquals(PlaybackState.PLAYBACK_POSITION_UNKNOWN, state().position)
    }

    @Test fun `without progress they are as they were`() {
        report(ReplyState.Playing, null); service; shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("Pause", "Stop"), buttons()); assertEquals(listOf("Stop"), state().customActions.map { it.name.toString() })
        assertEquals(PlaybackState.PLAYBACK_POSITION_UNKNOWN, state().position); assertEquals(1f, state().playbackSpeed)
        assertEquals(
            PlaybackState.ACTION_STOP or PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE, state().actions,
        )
        assertEquals(0L, length())
    }

    @Test fun `each control moves the reading`() {
        report(ReplyState.Playing, ReplyProgress(12_000, 90_000))
        val controls = service.get().controls
        controls.onSeekTo(45_000); controls.onRewind(); controls.onFastForward()
        state().customActions.dropLast(1).forEach { controls.onCustomAction(it.action, null) }
        assertEquals(listOf("to 45000", "back", "forward", "back", "forward"), asked)
        asked.clear()
        for (action in listOf(ReplyMediaService.ACTION_BACK, ReplyMediaService.ACTION_FORWARD)) service.get().onStartCommand(Intent(action), 0, 2)
        assertEquals(listOf("back", "forward"), asked)
    }

    companion object {
        @JvmStatic @BeforeClass fun addKeystore() {
            Security.addProvider(object : Provider("AndroidKeyStore", 1.0, "Keys in memory") {
                init { put("KeyStore.AndroidKeyStore", FakeKeyStoreSpi::class.java.name); put("KeyGenerator.AES", FakeAesSpi::class.java.name) }
            })
        }
        @JvmStatic @AfterClass fun removeKeystore() { Security.removeProvider("AndroidKeyStore") }
    }
}
