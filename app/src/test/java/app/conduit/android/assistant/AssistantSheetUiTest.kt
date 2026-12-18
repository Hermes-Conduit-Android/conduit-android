package app.conduit.android.assistant

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsNotSelected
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
}
