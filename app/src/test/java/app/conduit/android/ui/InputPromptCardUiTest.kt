package app.conduit.android.ui

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.autofill.ContentDataType
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import app.conduit.android.data.AppStrings
import app.conduit.android.proto.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Semantic Compose UI tests for password visibility toggling in [InputPromptCard]. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h640dp")
class InputPromptCardUiTest {
    @get:Rule val composeRule = createComposeRule()

    @Before @After fun resetStrings() { AppStrings.resolver = null }

    private fun renderedText(field: SemanticsMatcher): String {
        val layouts = mutableListOf<TextLayoutResult>()
        assertTrue(composeRule.onNode(field).fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts))
        return layouts.single().layoutInput.text.text
    }

    @Test fun `vault login toggles visibility and remasks on submit`() {
        var prompt by mutableStateOf(InputPromptActivity("srq-1", "live-1", InputPromptKind.VaultSaveLogin, origin = "https://example.com", site = "example.com"))
        composeRule.setContent { MaterialTheme(typography = ConduitTypography) { InputPromptCard(prompt, {}, {}) } }
        val pwType = SemanticsMatcher.expectValue(SemanticsProperties.ContentType, ContentType.Password)
        composeRule.onNode(hasSetTextAction() and pwType).performTextInput("s3cr3t!")
        assertEquals("•••••••", renderedText(pwType))
        composeRule.onNodeWithContentDescription("Show password").performClick()
        assertEquals("s3cr3t!", renderedText(pwType))
        composeRule.onNodeWithContentDescription("Hide password").performClick()
        assertEquals("•••••••", renderedText(pwType))
        composeRule.onNodeWithContentDescription("Show password").performClick()
        prompt = prompt.copy(status = InputPromptStatus.Submitting)
        composeRule.onNodeWithContentDescription("Show password").assertIsNotEnabled()
        assertEquals("•••••••", renderedText(pwType))
    }

    @Test fun `vault unlock keeps autofill opt out and verification code omits toggle`() {
        var kind by mutableStateOf(InputPromptKind.VaultUnlock)
        composeRule.setContent { MaterialTheme(typography = ConduitTypography) { InputPromptCard(InputPromptActivity("srq-$kind", "live-1", kind), {}, {}) } }
        composeRule.onNodeWithContentDescription("Show password").performClick()
        composeRule.onNode(hasSetTextAction() and hasText("Master password"))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ContentDataType, ContentDataType.None))
        composeRule.onNodeWithContentDescription("Hide password").assertIsDisplayed()
        kind = InputPromptKind.VaultCode
        composeRule.onNodeWithContentDescription("Show password").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Hide password").assertDoesNotExist()
    }
}
