package app.conduit.android.ui

import android.app.Application
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.C
import androidx.media3.common.FlagSet
import androidx.media3.common.Format
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import androidx.test.core.app.ApplicationProvider
import app.conduit.android.data.AttachmentStaging
import app.conduit.android.voice.ComposerDictationService
import app.conduit.android.voice.ReadAloudController
import app.conduit.android.voice.VoicePrefs
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The card's rules, over a fake player: decoding and the system's audio focus need a device. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h640dp")
class ReplyAudioTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val folder = AttachmentStaging.replyFilesDirectory(app)
    private var downloads = 0
    private var gate = CompletableDeferred(true)
    private val players = mutableListOf<FakePlayer>()
    private val newPlayer: (Context) -> Player = { FakePlayer().also { players += it }.player }
    private val files = ReplyFiles(
        download = { _, destination ->
            downloads++
            destination.parentFile!!.mkdirs()
            destination.writeText("partial")
            gate.await()
        },
        save = {},
    )
    private val owner = object : LifecycleOwner {
        override val lifecycle = LifecycleRegistry.createUnsafe(this)
    }
    private var shown by mutableStateOf(setOf("/a.mp3"))

    /** Wake listening's single hold, as [app.conduit.android.voice.WakeController] keeps it. */
    private var wakeHeld = false
    private var wakeReady: (() -> Unit)? = null

    private fun pauseWake(ready: () -> Unit) {
        wakeHeld = true
        wakeReady = ready
    }

    private fun resumeWake() {
        wakeHeld = false
        wakeReady = null
    }

    /** Has wake listening let go after a moment, as it does while its stop chime is muted. */
    private fun slowWake() {
        InlineAudio.pauseWake = ::pauseWake
        InlineAudio.resumeWake = ::resumeWake
    }

    @Before
    fun clean() {
        folder.deleteRecursively()
        // FileProvider remembers its folders for the process, but each Robolectric test has its own cache folder.
        val roots = FileProvider::class.java.getDeclaredField("sCache").apply { isAccessible = true }
        (roots.get(null) as MutableMap<*, *>).clear()
        owner.lifecycle.currentState = Lifecycle.State.RESUMED
    }

    @After
    fun reset() {
        InlineAudio.pause()
        InlineAudio.stopReading = {}
        InlineAudio.pauseWake = { it() }
        InlineAudio.resumeWake = {}
        InlineAudio.microphoneHeld = { false }
        InlineAudio.dictating = false
    }

    private fun show(vararg paths: String) {
        shown = paths.toSet()
        composeRule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                Column {
                    for (path in listOf("/a.mp3", "/b.mp3", "/list.m3u", "/a.pdf")) {
                        if (path in shown) ReplyFileCard(path, files, newPlayer = newPlayer)
                    }
                }
            }
        }
    }

    private fun button(label: String) = composeRule.onNodeWithContentDescription(label)

    private fun tap(label: String) {
        button(label).performClick()
        composeRule.waitForIdle()
    }

    private fun tapName() {
        composeRule.onNodeWithText("a.mp3", useUnmergedTree = true).performClick()
        composeRule.waitForIdle()
    }

    private fun onMain(action: () -> Unit) {
        composeRule.runOnIdle(action)
        composeRule.waitForIdle()
    }

    private fun opened() = shadowOf(app).nextStartedActivity
    private fun copies() = folder.listFiles().orEmpty().size

    private fun assertFailed(problem: String) {
        composeRule.onNodeWithText(problem).assertIsDisplayed()
        assertTrue(players.all { it.released })
        assertEquals(0, copies())
        button("Play").assertIsDisplayed()
    }

    // --- loading ---

    @Test
    fun nothingIsFetchedBeforePlayWhichDownloadsOnce() {
        show("/a.mp3")
        composeRule.waitForIdle()
        assertEquals(0, downloads)
        tap("Play")
        assertTrue(players.single().playWhenReady)
        tap("Pause")
        assertFalse(players.single().playWhenReady)
        tap("Play")
        assertTrue(players.single().playWhenReady)
        assertEquals(1, downloads)
        assertNull(opened())
    }

    @Test
    fun aTapWhileLoadingCancelsForGood() {
        gate = CompletableDeferred()
        show("/a.mp3")
        tap("Play")
        tap("Cancel")
        gate.complete(true)
        composeRule.waitForIdle()
        button("Play").assertIsDisplayed()
        assertEquals(0, players.size)
        assertEquals(0, copies())
        assertEquals(1, downloads)
    }

    @Test
    fun anotherClipCancelsADownloadStillRunning() {
        gate = CompletableDeferred()
        show("/a.mp3", "/b.mp3")
        composeRule.onAllNodesWithContentDescription("Play")[0].performClick()
        composeRule.waitForIdle()
        tap("Play")
        assertEquals(2, downloads)
        assertEquals(1, copies())
        onMain { gate.complete(true) }
        assertTrue(players.single().playWhenReady)
    }

    @Test
    fun aFailedDownloadSaysSoAndPlayTriesAgain() {
        gate = CompletableDeferred(false)
        show("/a.mp3")
        tap("Play")
        assertFailed("Couldn't open this file")
        gate = CompletableDeferred(true)
        tap("Play")
        assertTrue(players.single().playWhenReady)
        composeRule.onNodeWithText("Couldn't open this file").assertDoesNotExist()
    }

    @Test
    fun aClipThatStopsDecodingSaysSoAndPlayTriesAgain() {
        show("/a.mp3")
        tap("Play")
        onMain { players[0].listener.onPlayerError(PlaybackException("bad", null, PlaybackException.ERROR_CODE_DECODING_FAILED)) }
        assertFailed(UNSUPPORTED)
        tap("Play")
        assertTrue(players[1].playWhenReady)
        assertEquals(2, downloads)
    }

    @Test
    fun aTrackWithoutADecoderIsNotPlayedInSilence() {
        val track = Tracks.Group(
            TrackGroup(Format.Builder().setSampleMimeType("audio/alac").build()),
            false,
            intArrayOf(C.FORMAT_UNSUPPORTED_SUBTYPE),
            booleanArrayOf(false),
        )
        show("/a.mp3")
        tap("Play")
        onMain { players[0].listener.onTracksChanged(Tracks(listOf(track))) }
        assertFailed(UNSUPPORTED)
    }

    // --- what pauses a clip ---

    @Test
    fun leavingReleasesThePlayerAndDeletesTheCopy() {
        show("/a.mp3")
        tap("Play")
        assertEquals(1, copies())
        onMain { shown = emptySet() }
        assertTrue(players.single().released)
        assertEquals(0, copies())
    }

    @Test
    fun onlyTheBackgroundPauses() {
        show("/a.mp3")
        tap("Play")
        onMain { owner.lifecycle.currentState = Lifecycle.State.STARTED }
        assertTrue("split screen keeps playing", players.single().playWhenReady)
        onMain { owner.lifecycle.currentState = Lifecycle.State.CREATED }
        assertFalse(players.single().playWhenReady)
        onMain { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
        assertFalse(players.single().playWhenReady)
    }

    @Test
    fun aDownloadThatEndsInTheBackgroundStaysPaused() {
        gate = CompletableDeferred()
        show("/a.mp3")
        tap("Play")
        onMain { owner.lifecycle.currentState = Lifecycle.State.CREATED }
        onMain { gate.complete(true) }
        onMain { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
        assertEquals(0, players.single().plays)
        tap("Play")
        assertTrue(players.single().playWhenReady)
        assertEquals(1, downloads)
    }

    @Test
    fun aCallPausesForGoodAndOneInProgressRefusesPlay() {
        show("/a.mp3")
        tap("Play")
        onMain {
            players.single().listener.onPlaybackSuppressionReasonChanged(
                Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS,
            )
        }
        assertFalse(players.single().playWhenReady)
        tap("Play")
        button("Pause").assertIsDisplayed()
        // ExoPlayer asks for the audio focus after play() returns.
        onMain { players.single().refuse() }
        button("Play").assertIsDisplayed()
    }

    @Test
    fun theEndLeavesTheClipPausedAtItsStart() {
        show("/a.mp3")
        tap("Play")
        onMain {
            players.single().position = 200_000
            players.single().listener.onPlaybackStateChanged(Player.STATE_ENDED)
        }
        button("Play").assertIsDisplayed()
        assertEquals(0L, players.single().position)
        assertFalse(players.single().released)
    }

    @Test
    fun dictationPausesAndTurnsPlayOffWithoutOpeningTheFile() {
        show("/a.mp3")
        tap("Play")
        onMain {
            ComposerDictationService(app).reserveStart()
            InlineAudio.dictating = true
        }
        assertFalse(players.single().playWhenReady)
        button("Play").assertIsNotEnabled()
        tap("Play")
        assertEquals(1, players.single().plays)
        assertNull(opened())
    }

    @Test
    fun aVoiceConversationKeepsPlaySilent() {
        InlineAudio.microphoneHeld = { true }
        show("/a.mp3")
        tap("Play")
        assertEquals(0, downloads)
    }

    // --- the hold on wake listening, shared with Read Aloud ---

    private fun readAloud() = ReadAloudController(app, VoicePrefs(app)) { null }.also {
        it.pauseWake = ::pauseWake
        it.resumeWake = ::resumeWake
        InlineAudio.stopReading = it::stop
    }

    @Test
    fun playStopsReadAloudAndThenHoldsWakeForItself() {
        slowWake()
        val readAloud = readAloud()
        show("/a.mp3")
        onMain { readAloud.toggle("m", "Hello") }
        tap("Play")
        assertFalse(readAloud.isActive("m"))
        assertTrue(wakeHeld)
        onMain { wakeReady!!() }
        assertTrue(players.single().playWhenReady)
        onMain { readAloud.release() }
    }

    @Test
    fun readAloudPausesTheClipAndKeepsItsOwnHoldOnWake() {
        slowWake()
        val readAloud = readAloud()
        show("/a.mp3")
        tap("Play")
        onMain { wakeReady!!() }
        onMain { readAloud.toggle("m", "Hello") }
        assertFalse(players.single().playWhenReady)
        assertTrue(readAloud.isActive("m"))
        onMain { shown = emptySet() }
        assertTrue(wakeHeld)
        assertNotNull(wakeReady)
        onMain { readAloud.release() }
        assertFalse(wakeHeld)
    }

    @Test
    fun aSecondClipPausesTheFirstWhichDoesNotReleaseItsHoldOnWake() {
        slowWake()
        show("/a.mp3", "/b.mp3")
        composeRule.onAllNodesWithContentDescription("Play")[0].performClick()
        composeRule.waitForIdle()
        onMain { wakeReady!!() }
        assertTrue(players[0].playWhenReady)
        tap("Play")
        assertFalse(players[0].playWhenReady)
        onMain { wakeReady!!() }
        onMain { shown = setOf("/b.mp3") }
        assertTrue(players[0].released)
        assertTrue(players[1].playWhenReady)
        assertTrue(wakeHeld)
        onMain { shown = emptySet() }
        assertFalse(wakeHeld)
    }

    @Test
    fun nothingSoundsWhenWakeLetsGoTooLate() {
        slowWake()
        show("/a.mp3")
        val interruptions = listOf<() -> Unit>(
            { InlineAudio.current!!.toggle() },
            { ComposerDictationService(app).reserveStart() },
            { owner.lifecycle.currentState = Lifecycle.State.CREATED },
            { shown = emptySet() },
        )
        for (interrupt in interruptions) {
            onMain {
                owner.lifecycle.currentState = Lifecycle.State.RESUMED
                shown = setOf("/a.mp3")
            }
            tap("Play")
            val late = wakeReady!!
            onMain(interrupt)
            assertFalse(wakeHeld)
            onMain(late)
            assertEquals(0, players.sumOf { it.plays })
        }
        assertTrue(players.single().released)
    }

    // --- the card ---

    @Test
    fun aTapOnTheCardPlaysAndPausesLikeTheButton() {
        show("/a.mp3")
        tapName()
        assertTrue(players.single().playWhenReady)
        tapName()
        assertFalse(players.single().playWhenReady)
        assertEquals(1, downloads)
        assertNull(opened())
    }

    @Test
    fun theMenuAndTalkBackOpenTheFileAndPauseTheClip() {
        show("/a.mp3")
        tap("Play")
        val name = composeRule.onNodeWithText("a.mp3")
        name.performTouchInput { longClick() }
        composeRule.onNodeWithText("Open").performClick()
        composeRule.waitForIdle()
        assertFalse(players.single().playWhenReady)
        assertNotNull(opened())
        assertEquals("the copy handed over is not the clip's", 2, copies())
        val actions = name.fetchSemanticsNode().config[SemanticsActions.CustomActions]
        assertEquals(listOf("Open", "Save to Files"), actions.map { it.label })
        onMain { actions[0].action() }
        assertNotNull(opened())
    }

    @Test
    fun aTapOnAClipThatFailedOffersToOpenIt() {
        show("/a.mp3")
        tap("Play")
        onMain { players[0].listener.onPlayerError(PlaybackException("bad", null, PlaybackException.ERROR_CODE_DECODING_FAILED)) }
        tapName()
        assertEquals(1, players.size)
        composeRule.onNodeWithText("Open").performClick()
        composeRule.waitForIdle()
        assertNotNull(opened())
    }

    @Test
    fun aFailedSaveLeavesTheTapPausing() {
        show("/a.mp3")
        tap("Play")
        gate = CompletableDeferred(false)
        composeRule.onNodeWithText("a.mp3").performTouchInput { longClick() }
        composeRule.onNodeWithText("Save to Files").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Couldn't save the file. Try again.").assertIsDisplayed()
        assertTrue(players.single().playWhenReady)
        tapName()
        assertFalse(players.single().playWhenReady)
    }

    @Test
    fun aTapBesideTheSliderDoesNotPause() {
        show("/a.mp3")
        tap("Play")
        onMain { players.single().ready() }
        composeRule.onNodeWithText("0:00 / 3:20", useUnmergedTree = true).performClick()
        composeRule.waitForIdle()
        assertTrue(players.single().playWhenReady)
        button("Playback position").assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun theSliderSeeksWithoutOpeningTheFileOrItsMenu() {
        show("/a.mp3")
        tap("Play")
        onMain { players.single().ready() }
        button("Playback position").assert(hasStateDescription("0:00 / 3:20"))
        button("Pause").assert(hasStateDescription("a.mp3"))
        // Material's slider reports 10 dp more on each side than it takes touches on.
        button("Playback position").performTouchInput { swipeRight(startX = centerX) }
        composeRule.waitForIdle()
        assertTrue(players.single().position > 150_000)
        button("Playback position").performTouchInput { longClick() }
        composeRule.onNodeWithText("Save to Files").assertDoesNotExist()
        assertNull(opened())
    }

    @Test
    fun anUnknownDurationShowsNoSlider() {
        show("/a.mp3")
        tap("Play")
        players.single().duration = C.TIME_UNSET
        onMain { players.single().ready() }
        button("Playback position").assertDoesNotExist()
        composeRule.onNodeWithText("Audio").assertIsDisplayed()
        assertTrue(players.single().playWhenReady)
    }

    @Test
    fun onlyAudioFilesHavePlay() {
        show("/list.m3u", "/a.pdf")
        composeRule.onNodeWithText("a.pdf").assertIsDisplayed()
        composeRule.onAllNodesWithContentDescription("Play").assertCountEquals(0)
    }

    @Test
    fun theTimeFollowsThePlayerAndGoesBackAfterTheEnd() {
        show("/a.mp3")
        tap("Play")
        onMain { players.single().ready() }
        players.single().position = 65_000
        composeRule.mainClock.advanceTimeBy(300)
        button("Playback position").assert(hasStateDescription("1:05 / 3:20"))
        onMain { players.single().listener.onPlaybackStateChanged(Player.STATE_ENDED) }
        composeRule.mainClock.advanceTimeBy(300)
        button("Playback position").assert(hasStateDescription("0:00 / 3:20"))
    }

    /** [Player] has over a hundred methods; a clip uses these. */
    private class FakePlayer {
        lateinit var listener: Player.Listener
        var playWhenReady = false
        var plays = 0
        var released = false
        var position = 0L
        var duration = 200_000L

        val player = Proxy.newProxyInstance(
            Player::class.java.classLoader,
            arrayOf(Player::class.java),
            InvocationHandler { self, method, args ->
                when (method.name) {
                    "addListener" -> listener = args!![0] as Player.Listener
                    "play" -> {
                        check(!released)
                        playWhenReady = true
                        plays++
                    }
                    "pause" -> if (playWhenReady) {
                        playWhenReady = false
                        listener.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
                    }
                    "seekTo" -> position = args!![0] as Long
                    "release" -> released = true
                    "getPlayWhenReady" -> return@InvocationHandler playWhenReady
                    "getDuration" -> return@InvocationHandler duration
                    "getCurrentPosition" -> return@InvocationHandler position
                    "equals" -> return@InvocationHandler self === args!![0]
                    "hashCode" -> return@InvocationHandler System.identityHashCode(self)
                    "toString" -> return@InvocationHandler "FakePlayer"
                    "setMediaItem", "prepare" -> Unit
                    else -> error("Not faked: ${method.name}")
                }
                null
            },
        ) as Player

        fun refuse() {
            playWhenReady = false
            listener.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS)
        }

        fun ready() = listener.onEvents(player, Player.Events(FlagSet.Builder().build()))
    }

    private companion object {
        const val UNSUPPORTED = "Can't play this format here. Open it full screen instead."
    }
}
