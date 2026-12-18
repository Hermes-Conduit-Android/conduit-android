package app.conduit.android.assistant

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.conduit.android.data.AppStrings
import app.conduit.android.ui.ConduitTypography
import org.junit.After
import org.junit.Assert.assertEquals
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
    @After
    fun resetStrings() {
        AppStrings.resolver = null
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
}
