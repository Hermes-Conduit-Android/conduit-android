package app.conduit.android.ui.cards

import android.app.Application
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.conduit.android.proto.Cards
import app.conduit.android.proto.ComposedCard
import java.security.MessageDigest
import java.util.Base64
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h640dp")
class InteractiveCardUiTest {
    @get:Rule val composeRule = createComposeRule()

    private val runtime = FakeRuntime()

    @Test fun `a field and a run button reach the code and show what it draws`() {
        composeRule.setContent { ComposedCardView(counterCard, runtime) }
        composeRule.onNodeWithText("Count 1").assertExists()
        composeRule.onNodeWithText("Add").performClick()
        composeRule.onNodeWithText("Count 2").assertExists()
        // The stepper follows the code, and its next step starts there.
        composeRule.onNodeWithContentDescription("n +").performClick()
        composeRule.onNodeWithText("Count 3").assertExists()
        composeRule.onNodeWithText("3").assertExists()
    }

    @Test fun `a card whose code stopped says so and turns its run buttons off`() {
        composeRule.setContent { ComposedCardView(counterCard, runtime) }
        composeRule.onNodeWithText("Add").assertIsEnabled()
        composeRule.runOnIdle { repeat(7) { runtime.losePage() } }
        composeRule.onNodeWithText("This card's code stopped, so it shows as it came.").assertExists()
        composeRule.onNodeWithText("Add").assertIsNotEnabled()
    }

    @Test fun `tabs show one section at a time`() {
        val card = Cards.cards(
            Json.parseToJsonElement(
                """[{"type":"composed","sections":[{"id":"t","layout":"tabs","items":[]},
                {"in":"t","label":"Day","items":[{"kind":"text","text":"Today"}]},
                {"in":"t","label":"Week","items":[{"kind":"text","text":"Seven days"}]}]}]""",
            ),
        ).single() as ComposedCard
        composeRule.setContent { ComposedCardView(card, runtime) }
        composeRule.onNodeWithText("Today").assertExists()
        composeRule.onNodeWithText("Seven days").assertDoesNotExist()
        composeRule.onNodeWithText("Week").performClick()
        composeRule.onNodeWithText("Seven days").assertExists()
        composeRule.onNodeWithText("Today").assertDoesNotExist()
    }

    @Test fun `the runtime page lets only its own script run and reaches nothing`() {
        val script = CardRuntime.pageScript("var a = '</script><b>';")
        assertFalse(script.contains("</script>"))
        val html = CardRuntime.pageHtml(script)
        val hash = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(script.toByteArray()))
        assertTrue(html.contains("default-src 'none'; script-src 'sha256-$hash' 'unsafe-eval'; worker-src blob:;"))
        assertFalse(html.contains("connect-src"))
        assertEquals(1, Regex("<script>").findAll(html).count())
    }
}
