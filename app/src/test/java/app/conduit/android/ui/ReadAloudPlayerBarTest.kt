package app.conduit.android.ui

import android.app.Application
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.conduit.android.voice.HeldAudioTrack
import app.conduit.android.voice.PcmHermes
import app.conduit.android.voice.ReadAloudController
import app.conduit.android.voice.SpeechLength
import app.conduit.android.voice.VoicePrefs
import app.conduit.android.voice.VoiceSpeechOutput
import app.conduit.android.voice.startPhoneVoice
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowTextToSpeech

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [HeldAudioTrack::class], qualifiers = "w800dp-h800dp")
class ReadAloudPlayerBarTest {
    @get:Rule val rule = createComposeRule()
    private val app = RuntimeEnvironment.getApplication()
    private val hermes = PcmHermes()
    private val prefs = VoicePrefs(app).apply { speechOutput = VoiceSpeechOutput.Hermes }
    private val controller = ReadAloudController(app, prefs) { hermes }

    @After fun tearDown() { controller.release(); HeldAudioTrack.reset(); ShadowTextToSpeech.reset(); SpeechLength.forget() }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun show(width: Int = 360, fontScale: Float = 1f) = rule.setContent {
        CompositionLocalProvider(LocalDensity provides Density(1f, fontScale)) { Box(Modifier.width(width.dp)) { ReadAloudPlayerBar(controller) } }
    }
    private fun button(label: String) = rule.onNodeWithContentDescription(label)
    /** Paused five seconds into forty. */
    private fun readTo5Of40() {
        controller.toggle("m1", "A long answer with a title that doesn't fit on one line."); idle()
        hermes.arrive(40); HeldAudioTrack.play(5_000); controller.togglePause()
    }
    private fun allArrived() { hermes.whole.complete(true); HeldAudioTrack.waitUntil("the length") { controller.progress?.estimated == false }; rule.waitForIdle() }

    @Test fun `the bar comes with the card, which keeps its height, and can be dragged as far as the audio has arrived`() {
        show(); button("Back 15 seconds").assertDoesNotExist()
        // 1,000 letters are likely to take 65 seconds.
        controller.toggle("m1", "All of it. ".repeat(100).take(1_000)); rule.waitForIdle()
        button("Playback position").assert(hasStateDescription("0:00 / ~1:05")).assertIsNotEnabled()
        button("Loading…").assertIsDisplayed()
        button("Back 15 seconds").assertIsNotEnabled(); button("Forward 15 seconds").assertIsNotEnabled()
        val height = rule.onRoot().fetchSemanticsNode().size.height
        button("Playback position").performTouchInput { swipeRight() }; rule.waitForIdle(); assertEquals(0L, controller.positionMs)

        idle(); hermes.arrive(20); HeldAudioTrack.play(5_000); controller.togglePause(); rule.waitForIdle()
        button("Playback position").assert(hasStateDescription("0:05 / ~1:05")).assertIsEnabled()
        button("Playback position").performTouchInput { down(center); moveTo(centerRight) }; rule.waitForIdle()
        button("Playback position").assert(hasStateDescription("0:20 / ~1:05")); assertEquals(5_000L, controller.positionMs)
        button("Playback position").performTouchInput { up() }; rule.waitForIdle(); assertEquals(20_000L, controller.positionMs)
        button("Loading…").assertIsDisplayed(); assertEquals(height, rule.onRoot().fetchSemanticsNode().size.height)
        allArrived(); button("Playback position").assert(hasStateDescription("0:20 / 0:20")); button("Loading…").assertDoesNotExist()
        assertEquals(height, rule.onRoot().fetchSemanticsNode().size.height)
    }

    @Test fun `the buttons move it and the bar follows`() {
        show(); readTo5Of40(); rule.waitForIdle()
        button("Forward 15 seconds").performClick(); assertEquals(20_000L, controller.positionMs)
        button("Back 15 seconds").performClick(); assertEquals(5_000L, controller.positionMs)
        allArrived(); button("Playback position").assert(hasStateDescription("0:05 / 0:40"))
        button("Forward 15 seconds").performClick(); rule.mainClock.advanceTimeBy(300)
        button("Playback position").assert(hasStateDescription("0:20 / 0:40"))
        button("Playback position").performTouchInput { swipeRight(startX = centerX) }; rule.waitForIdle()
        assertTrue(controller.positionMs > 30_000); assertTrue(controller.isPaused)
    }

    private fun fits(width: Int, fontScale: Float) {
        show(width, fontScale); readTo5Of40(); rule.waitForIdle()
        button("Loading…").assertIsDisplayed(); assertTrue(button("Loading…").fetchSemanticsNode().boundsInRoot.right <= width)
        allArrived()
        for (label in listOf("Back 15 seconds", "Forward 15 seconds", "Resume reading response", "Stop reading response")) {
            button(label).assertIsDisplayed().assertHeightIsAtLeast(40.dp).assertWidthIsAtLeast(40.dp)
        }
        button("Playback position").assertIsDisplayed().assertWidthIsAtLeast(120.dp)
        val row = listOf("Back 15 seconds", "Playback position", "Forward 15 seconds").map { button(it).fetchSemanticsNode().boundsInRoot }
        assertTrue(row[0].right <= row[1].left + 10 && row[1].right <= row[2].left + 10); assertTrue(row[2].right <= width)
    }
    @Test fun `it fits a narrow phone`() = fits(320, 1f)
    @Test fun `it fits a narrow phone with the largest text`() = fits(320, 2f)
    @Test fun `it fits a folded phone with the largest text`() = fits(280, 2f)

    @Test fun `with the phone's voice there is no bar, and the buttons say what they do`() {
        prefs.speechOutput = VoiceSpeechOutput.OnDevice
        show(); controller.toggle("m1", "One here. Two here."); idle()
        val voice = controller.startPhoneVoice(); rule.waitForIdle()
        button("Playback position").assertDoesNotExist(); button("Back 15 seconds").assertDoesNotExist()
        button("Forward one sentence").performClick(); assertEquals("Two here.", voice.lastSpokenText)
        button("Back one sentence").performClick(); assertEquals("One here.", voice.lastSpokenText)
    }
}
