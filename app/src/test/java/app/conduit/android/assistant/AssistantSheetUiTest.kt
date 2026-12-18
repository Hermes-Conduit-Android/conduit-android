package app.conduit.android.assistant

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import app.conduit.android.data.AppStrings
import app.conduit.android.data.ChatState
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role as MessageRole
import app.conduit.android.ui.ConduitTypography
import app.conduit.android.ui.LiquidOrbFramePolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Semantic Compose UI tests for the floating assistant overlay on a 360x640dp phone viewport. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h640dp")
class AssistantSheetUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Before
    fun setUp() {
        AppStrings.resolver = null
        LiquidOrbFramePolicy.isHeldStillForTests = true
    }

    @After
    fun tearDown() {
        AppStrings.resolver = null
        LiquidOrbFramePolicy.isHeldStillForTests = false
    }

    @Test
    fun `floating gate card shows action and closes via button`() {
        var actions = 0
        var closes = 0
        composeRule.setContent {
            MaterialTheme(typography = ConduitTypography) {
                AssistantScaffold(visible = true, reduceMotion = false, onClose = { closes++ }) {
                    AssistantGateBody(
                        title = "Conduit isn't signed in",
                        message = "Sign in to Conduit to use the assistant.",
                        actionLabel = "Open Conduit",
                        onAction = { actions++ },
                        onClose = { closes++ },
                    )
                }
            }
        }

        composeRule.onNodeWithText("Conduit isn't signed in").assertIsDisplayed()
        composeRule.onNodeWithText("Sign in to Conduit to use the assistant.").assertIsDisplayed()
        composeRule.onNodeWithText("Open Conduit").assertIsDisplayed().performClick()
        assertEquals(1, actions)

        composeRule.onNodeWithContentDescription("Close").assertIsDisplayed().performClick()
        assertEquals(1, closes)
    }

    @Test
    fun `floating scaffold honors Reduce Motion and dismisses via scrim`() {
        var closes = 0
        composeRule.setContent {
            MaterialTheme(typography = ConduitTypography) {
                AssistantScaffold(visible = true, reduceMotion = true, onClose = { closes++ }) {
                    AssistantGateBody(
                        title = "Unlock Conduit",
                        message = "Unlock with biometrics to use the assistant.",
                        actionLabel = "Unlock Conduit",
                        onAction = {},
                        onClose = { closes++ },
                    )
                }
            }
        }

        composeRule.onNodeWithText("Unlock with biometrics to use the assistant.").assertIsDisplayed().performClick()
        assertEquals(0, closes)
        composeRule.onNodeWithContentDescription("Close").assertIsDisplayed()
        val scrimMatcher = SemanticsMatcher("has Close assistant click label") { node ->
            node.config.getOrElseNullable(SemanticsActions.OnClick) { null }?.label == "Close assistant"
        }
        composeRule.onNode(scrimMatcher).performClick()
        assertEquals(1, closes)
    }

    @Test
    fun `parseScreenContextBubble extracts app badge and user question`() {
        val plain = parseScreenContextBubble("Hello Hermes")
        assertNull(plain.screenContextApp)
        assertEquals("Hello Hermes", plain.body)

        val withContext = parseScreenContextBubble(
            "[Screen context — App: Browser | URL: https://example.com]\nOrder total: $42\n\nWhat is the total?",
        )
        assertEquals("Browser", withContext.screenContextApp)
        assertEquals("What is the total?", withContext.body)

        val contextOnly = parseScreenContextBubble("[Screen context — App: Notes]\nGrocery list")
        assertEquals("Notes", contextOnly.screenContextApp)
        assertEquals("", contextOnly.body)
    }

    @Test
    fun `unbounded dictation stage shows conversation chips above chat orb controls and swipe up`() {
        var micToggles = 0
        var interrupts = 0
        var liveClicks = 0
        var openConduitClicks = 0
        var attachShot by mutableStateOf(false)
        var attachText by mutableStateOf(false)
        var phase by mutableStateOf<AssistantDictationPhase>(AssistantDictationPhase.Listening)

        composeRule.setContent {
            MaterialTheme(typography = ConduitTypography) {
                AssistantScaffold(
                    visible = true,
                    reduceMotion = true,
                    onClose = {},
                    onSwipeUp = { openConduitClicks++ },
                ) {
                    AssistantReadyStage(
                        mode = AssistantMode.Voice,
                        headerTitle = "Hermes",
                        lockScreenMode = false,
                        chatState = ChatState(
                            messages = listOf(
                                ChatMessage(id = "u1", role = MessageRole.User, text = "Summarize my meeting"),
                                ChatMessage(id = "a1", role = MessageRole.Assistant, text = "You agreed to ship Friday."),
                            ),
                        ),
                        dictationPhase = phase,
                        isListeningReady = true,
                        isManuallyMuted = false,
                        isAutoMuted = phase == AssistantDictationPhase.Speaking,
                        isMicMuted = phase != AssistantDictationPhase.Listening,
                        micLevel = 0.4f,
                        liveTranscript = "What about next week?",
                        pendingUserText = "",
                        animateOrb = false,
                        reduceMotion = true,
                        canAttachScreenshot = true,
                        canAttachText = true,
                        attachScreenshot = attachShot,
                        attachText = attachText,
                        onToggleScreenshot = { attachShot = !attachShot },
                        onToggleText = { attachText = !attachText },
                        systemContextBlocked = false,
                        waitingForContext = false,
                        onOpenAssistantSettings = {},
                        onToggleMic = { micToggles++ },
                        onInterruptSpeech = { interrupts++ },
                        onOpenLiveCall = { liveClicks++ },
                        onOpenInConduit = { openConduitClicks++ },
                        onSwitchToKeyboard = {},
                        onSwitchToVoice = {},
                        onClose = {},
                    )
                }
            }
        }

        // Screen context buttons appear unchecked by default and toggle opt-in state.
        composeRule.onNodeWithText("Screenshot").assertIsDisplayed().assertIsNotSelected().performClick()
        composeRule.onNodeWithText("Screenshot").assertIsSelected()
        composeRule.onNodeWithText("Screen text").assertIsDisplayed().assertIsNotSelected().performClick()
        composeRule.onNodeWithText("Screen text").assertIsSelected()

        // Text-message conversation + live spoken words above orb.
        composeRule.onNodeWithText("Summarize my meeting").assertIsDisplayed()
        composeRule.onNodeWithText("You agreed to ship Friday.").assertIsDisplayed()
        composeRule.onNodeWithText("What about next week?").assertIsDisplayed()

        // Mic mute/unmute and Live controls flank the orb.
        composeRule.onNodeWithContentDescription("Mute microphone").assertIsDisplayed().performClick()
        assertEquals(1, micToggles)
        composeRule.onNodeWithContentDescription("Open live call in Conduit").assertIsDisplayed().performClick()
        assertEquals(1, liveClicks)

        // When Hermes is speaking, mic visibly reports auto-muted state.
        phase = AssistantDictationPhase.Speaking
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Hermes is speaking · Mic muted").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Unmute microphone").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Interrupt").assertIsDisplayed().performClick()
        assertEquals(1, interrupts)

        // Accessible swipe-up hint opens Conduit.
        composeRule.onNodeWithText("Swipe up to open in Conduit").assertIsDisplayed().performClick()
        assertEquals(1, openConduitClicks)

        // Vertical swipe-up gesture on the overlay also opens Conduit.
        composeRule.onRoot().performTouchInput {
            swipeUp(startY = centerY, endY = top + 10f, durationMillis = 120)
        }
        composeRule.waitForIdle()
        assertEquals(2, openConduitClicks)
    }

    @Test
    fun `unbounded keyboard stage renders conversation chips composer and voice switch`() {
        var voiceClicks = 0
        var submitClicks = 0
        composeRule.setContent {
            MaterialTheme(typography = ConduitTypography) {
                AssistantScaffold(visible = true, reduceMotion = true, onClose = {}) {
                    AssistantReadyStage(
                        mode = AssistantMode.Keyboard,
                        headerTitle = "Hermes",
                        lockScreenMode = false,
                        chatState = ChatState(
                            messages = listOf(
                                ChatMessage(id = "u1", role = MessageRole.User, text = "Quick question"),
                                ChatMessage(id = "a1", role = MessageRole.Assistant, text = "Here is the answer."),
                            ),
                        ),
                        dictationPhase = AssistantDictationPhase.Idle,
                        isListeningReady = false,
                        isManuallyMuted = false,
                        isAutoMuted = false,
                        isMicMuted = true,
                        micLevel = 0f,
                        liveTranscript = "",
                        pendingUserText = "",
                        animateOrb = false,
                        reduceMotion = true,
                        canAttachScreenshot = true,
                        canAttachText = true,
                        attachScreenshot = false,
                        attachText = false,
                        onToggleScreenshot = {},
                        onToggleText = {},
                        systemContextBlocked = false,
                        waitingForContext = false,
                        onOpenAssistantSettings = {},
                        onToggleMic = {},
                        onOpenLiveCall = {},
                        onOpenInConduit = {},
                        onSwitchToKeyboard = {},
                        onSwitchToVoice = { voiceClicks++ },
                        onClose = {},
                        draft = "Follow up",
                        onSubmitTyped = { submitClicks++ },
                    )
                }
            }
        }

        composeRule.onNodeWithText("Screenshot").assertIsDisplayed()
        composeRule.onNodeWithText("Screen text").assertIsDisplayed()
        composeRule.onNodeWithText("Speak replies").assertIsDisplayed()
        composeRule.onNodeWithText("Quick question").assertIsDisplayed()
        composeRule.onNodeWithText("Here is the answer.").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Send").assertIsDisplayed().performClick()
        assertEquals(1, submitClicks)
        composeRule.onNodeWithContentDescription("Voice").assertIsDisplayed().performClick()
        assertEquals(1, voiceClicks)
    }

    @Test
    fun `trigger frame sweeps full screen with RTL symmetry and collapses under Reduce Motion`() {
        val start = AssistantTriggerFrame.evaluate(0f, reduceMotion = false)
        assertEquals(AssistantTriggerFrame.WAVE_START_Y, start.waveFrontY, 0.001f)
        assertEquals(0f, start.waveAlpha, 0.001f)
        assertEquals(0f, start.dispersion, 0.001f)
        assertEquals(0f, start.edgeGlowAlpha, 0.001f)
        assertEquals(0f, start.veilSweep, 0.001f)
        assertEquals(0f, start.backdropBloom, 0.001f)
        assertEquals(0f, start.orbWakeAlpha, 0.001f)

        val lower = AssistantTriggerFrame.evaluate(0.14f, reduceMotion = false)
        val mid = AssistantTriggerFrame.evaluate(0.32f, reduceMotion = false)
        val upper = AssistantTriggerFrame.evaluate(0.62f, reduceMotion = false)

        // Wave crest sweeps continuously from bottom (>1) through mid-screen to past top (<0).
        assertTrue(lower.waveFrontY in 0.45f..0.85f)
        assertTrue(mid.waveFrontY in 0.10f..0.45f)
        assertTrue(upper.waveFrontY < 0f)
        assertTrue(lower.waveFrontY > mid.waveFrontY && mid.waveFrontY > upper.waveFrontY)

        // Active visual channels peak cleanly during the sweep.
        assertTrue(lower.waveAlpha > 0.9f)
        assertTrue(mid.waveAlpha > 0.9f)
        assertTrue(mid.dispersion > 0.7f)
        assertTrue(mid.edgeGlowAlpha > 0.9f)
        assertTrue(lower.backdropBloom > 0.6f)
        assertTrue(lower.orbWakeAlpha > 0.7f)
        assertTrue(upper.waveAlpha < mid.waveAlpha)

        // Sculpted wave geometry: center bow leads the edges, ripple trails behind crest, RTL mirrors cleanly.
        val leftY = AssistantTriggerFrame.crestYAt(0f, mid, rtlSign = 1f)
        val centerY = AssistantTriggerFrame.crestYAt(0.5f, mid, rtlSign = 1f)
        val rightY = AssistantTriggerFrame.crestYAt(1f, mid, rtlSign = 1f)
        assertTrue(centerY < (leftY + rightY) * 0.5f)
        assertTrue(AssistantTriggerFrame.trailingRippleYAt(0.5f, mid, rtlSign = 1f) > centerY + 0.08f)
        for (nx in listOf(0f, 0.2f, 0.35f, 0.5f, 0.8f, 1f)) {
            assertEquals(
                AssistantTriggerFrame.crestYAt(nx, mid, rtlSign = 1f),
                AssistantTriggerFrame.crestYAt(1f - nx, mid, rtlSign = -1f),
                0.0001f,
            )
            assertEquals(
                AssistantTriggerFrame.trailingRippleYAt(nx, mid, rtlSign = 1f),
                AssistantTriggerFrame.trailingRippleYAt(1f - nx, mid, rtlSign = -1f),
                0.0001f,
            )
        }

        // Clean zero-artifact settle at rest and under Reduce Motion.
        assertEquals(AssistantTriggerFrame.Settled, AssistantTriggerFrame.evaluate(1f, reduceMotion = false))
        for (sample in listOf(0f, 0.15f, 0.4f, 0.8f, 1f)) {
            assertEquals(AssistantTriggerFrame.Settled, AssistantTriggerFrame.evaluate(sample, reduceMotion = true))
        }
    }

    @Test
    fun `trigger animation replays on fresh generation cancels on dismiss and ignores mode or phase changes`() {
        composeRule.mainClock.autoAdvance = false
        var generation by mutableIntStateOf(0)
        var visible by mutableStateOf(true)
        var mode by mutableStateOf(AssistantMode.Voice)
        var phase by mutableStateOf<AssistantDictationPhase>(AssistantDictationPhase.Listening)
        var scaffoldState: AssistantScaffoldMotionState? = null
        var ignitionState: AssistantOrbIgnitionState? = null

        composeRule.setContent {
            // Read mode & phase in the same scope to ensure recompositions never replay the trigger.
            val currentMode = mode
            val currentPhase = phase
            scaffoldState = rememberAssistantScaffoldMotion(
                visible = visible,
                triggerGeneration = generation,
                reduceMotion = false,
                emphasizeTrigger = true,
            )
            ignitionState = rememberAssistantOrbIgnition(
                triggerGeneration = generation,
                reduceMotion = false,
            )
            // Keep references live so Compose tracks both states.
            assertTrue(currentMode == AssistantMode.Voice || currentMode == AssistantMode.Keyboard)
            assertTrue(currentPhase.toString().isNotEmpty())
        }

        // Mid-animation (~140 ms): full-screen wave and orb wake are actively sweeping.
        composeRule.mainClock.advanceTimeBy(140L)
        composeRule.waitForIdle()
        val activeScaffold = scaffoldState!!
        val activeIgnition = ignitionState!!
        assertTrue(activeScaffold.triggerProgress in 0.08f..0.60f)
        assertTrue(activeIgnition.progress in 0.08f..0.60f)
        val activeFrame = AssistantTriggerFrame.evaluate(activeScaffold.triggerProgress, reduceMotion = false)
        assertTrue(activeFrame.waveAlpha > 0.7f)
        assertTrue(activeFrame.waveFrontY in 0.15f..0.85f)
        assertTrue(activeIgnition.orbScale > ORB_IGNITION_START_SCALE)

        // Settled (~650 ms): wave dissipates completely and orb rests at 1.0 scale.
        composeRule.mainClock.advanceTimeBy(650L)
        composeRule.waitForIdle()
        assertEquals(1f, activeScaffold.triggerProgress, 0.01f)
        assertEquals(1f, activeScaffold.fadeAlpha, 0.01f)
        assertEquals(1f, activeIgnition.progress, 0.01f)
        assertEquals(1f, activeIgnition.orbScale, 0.02f)

        // Dictation phase changes and Voice <-> Keyboard toggles must NOT replay the trigger.
        composeRule.runOnIdle {
            phase = AssistantDictationPhase.Speaking
            mode = AssistantMode.Keyboard
        }
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(80L)
        composeRule.waitForIdle()
        assertEquals(1f, activeScaffold.triggerProgress, 0.001f)
        assertEquals(1f, activeIgnition.progress, 0.001f)

        composeRule.runOnIdle {
            mode = AssistantMode.Voice
            phase = AssistantDictationPhase.Thinking
        }
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(80L)
        composeRule.waitForIdle()
        assertEquals(1f, activeScaffold.triggerProgress, 0.001f)
        assertEquals(1f, activeIgnition.progress, 0.001f)

        // Fresh trigger generation (e.g. onNewIntent) replays cleanly from the start.
        composeRule.runOnIdle { generation = 1 }
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.waitForIdle()
        assertEquals(0f, activeScaffold.triggerProgress, 0.01f)
        assertEquals(0f, activeIgnition.progress, 0.01f)
        composeRule.mainClock.advanceTimeBy(140L)
        composeRule.waitForIdle()
        assertTrue(
            "expected active replay scaffold progress, got ${activeScaffold.triggerProgress}",
            activeScaffold.triggerProgress in 0.08f..0.60f,
        )
        assertTrue(
            "expected active replay ignition progress, got ${activeIgnition.progress}",
            activeIgnition.progress in 0.08f..0.60f,
        )

        // Dismissing mid-flight immediately cancels the wave cleanly.
        composeRule.runOnIdle { visible = false }
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.waitForIdle()
        assertEquals(1f, activeScaffold.triggerProgress, 0.01f)
        composeRule.mainClock.advanceTimeBy(300L)
        composeRule.waitForIdle()
        assertEquals(0f, activeScaffold.fadeAlpha, 0.01f)
    }

    @Test
    fun `trigger animation honors Reduce Motion and skips wave on non-ready gate`() {
        composeRule.mainClock.autoAdvance = false
        var generation by mutableIntStateOf(0)
        var emphasizeGate by mutableStateOf(false)
        var reducedScaffoldRef: AssistantScaffoldMotionState? = null
        var reducedIgnitionRef: AssistantOrbIgnitionState? = null
        var gateScaffoldRef: AssistantScaffoldMotionState? = null

        composeRule.setContent {
            reducedScaffoldRef = rememberAssistantScaffoldMotion(
                visible = true,
                triggerGeneration = generation,
                reduceMotion = true,
                emphasizeTrigger = true,
            )
            reducedIgnitionRef = rememberAssistantOrbIgnition(
                triggerGeneration = generation,
                reduceMotion = true,
            )
            gateScaffoldRef = rememberAssistantScaffoldMotion(
                visible = true,
                triggerGeneration = generation,
                reduceMotion = false,
                emphasizeTrigger = emphasizeGate,
            )
        }

        composeRule.mainClock.advanceTimeBy(80L)
        composeRule.waitForIdle()
        val reducedScaffold = reducedScaffoldRef!!
        val reducedIgnition = reducedIgnitionRef!!
        val gateScaffold = gateScaffoldRef!!
        // Reduce Motion: no wave, no slide, no orb scale; only calm opacity fade.
        assertEquals(1f, reducedScaffold.triggerProgress, 0.001f)
        assertEquals(1f, reducedScaffold.riseProgress, 0.001f)
        assertEquals(1f, reducedIgnition.progress, 0.001f)
        assertEquals(1f, reducedIgnition.orbScale, 0.001f)
        assertTrue(reducedScaffold.fadeAlpha in 0.05f..0.95f)
        // Gate state (emphasizeTrigger = false): no full-screen wave.
        assertEquals(1f, gateScaffold.triggerProgress, 0.001f)

        composeRule.mainClock.advanceTimeBy(300L)
        composeRule.waitForIdle()
        assertEquals(1f, reducedScaffold.fadeAlpha, 0.01f)
        assertEquals(1f, gateScaffold.fadeAlpha, 0.01f)

        // Unlocking a gate in the same generation does not spuriously trigger a mid-session wave.
        composeRule.runOnIdle { emphasizeGate = true }
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(80L)
        composeRule.waitForIdle()
        assertEquals(1f, gateScaffold.triggerProgress, 0.001f)

        // Generation replay under Reduce Motion still avoids wave/scale/slide.
        composeRule.runOnIdle { generation = 1 }
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(80L)
        composeRule.waitForIdle()
        assertEquals(1f, reducedScaffold.triggerProgress, 0.001f)
        assertEquals(1f, reducedScaffold.riseProgress, 0.001f)
        assertEquals(1f, reducedIgnition.orbScale, 0.001f)
        assertTrue(reducedScaffold.fadeAlpha in 0.05f..0.95f)
    }

    @Test
    fun `full-screen wave never blocks controls or upper scrim mid-flight`() {
        composeRule.mainClock.autoAdvance = false
        var micClicks = 0
        var liveClicks = 0
        var closeClicks = 0
        var attachShot by mutableStateOf(false)

        composeRule.setContent {
            MaterialTheme(typography = ConduitTypography) {
                AssistantScaffold(
                    visible = true,
                    reduceMotion = false,
                    triggerGeneration = 0,
                    emphasizeTrigger = true,
                    onClose = { closeClicks++ },
                ) {
                    AssistantReadyStage(
                        mode = AssistantMode.Voice,
                        headerTitle = "Hermes",
                        lockScreenMode = false,
                        chatState = ChatState(),
                        dictationPhase = AssistantDictationPhase.Listening,
                        isListeningReady = true,
                        isManuallyMuted = false,
                        isAutoMuted = false,
                        isMicMuted = false,
                        micLevel = 0.2f,
                        liveTranscript = "",
                        pendingUserText = "",
                        animateOrb = false,
                        reduceMotion = false,
                        triggerGeneration = 0,
                        canAttachScreenshot = true,
                        canAttachText = false,
                        attachScreenshot = attachShot,
                        attachText = false,
                        onToggleScreenshot = { attachShot = !attachShot },
                        onToggleText = {},
                        systemContextBlocked = false,
                        waitingForContext = false,
                        onOpenAssistantSettings = {},
                        onToggleMic = { micClicks++ },
                        onOpenLiveCall = { liveClicks++ },
                        onOpenInConduit = {},
                        onSwitchToKeyboard = {},
                        onSwitchToVoice = {},
                        onClose = { closeClicks++ },
                    )
                }
            }
        }

        // Only 80 ms into the 540 ms full-screen wave: every control and the scrim respond immediately.
        composeRule.mainClock.advanceTimeBy(80L)
        composeRule.onNodeWithText("Screenshot").performClick()
        composeRule.onNodeWithContentDescription("Mute microphone").performClick()
        composeRule.onNodeWithContentDescription("Open live call in Conduit").performClick()
        composeRule.onNodeWithContentDescription("Close").performClick()
        val scrimMatcher = SemanticsMatcher("has Close assistant click label") { node ->
            node.config.getOrElseNullable(SemanticsActions.OnClick) { null }?.label == "Close assistant"
        }
        composeRule.onNode(scrimMatcher).performTouchInput { click(Offset(centerX, top + 24f)) }
        composeRule.mainClock.advanceTimeByFrame()

        assertTrue(attachShot)
        assertEquals(1, micClicks)
        assertEquals(1, liveClicks)
        assertEquals(2, closeClicks)
    }
}
