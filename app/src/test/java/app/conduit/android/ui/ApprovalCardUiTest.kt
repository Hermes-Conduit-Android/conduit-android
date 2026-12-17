package app.conduit.android.ui

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.conduit.android.data.AppStrings
import app.conduit.android.proto.Approval
import app.conduit.android.proto.ApprovalStatus
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Semantic Compose UI tests on Robolectric at a fixed 360x640dp phone viewport. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h640dp")
class ApprovalCardUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Before
    @After
    fun resetStrings() {
        AppStrings.resolver = null
    }

    private fun longLines(prefix: String, count: Int = 120): String =
        (1..count).joinToString("\n") { "$prefix line $it with extra words to wrap and overflow the viewport" }

    private fun assertActionsDisplayed(command: String, description: String) {
        var picked: String? = null
        composeRule.setContent {
            MaterialTheme(typography = ConduitTypography) {
                ApprovalCard(
                    approval = Approval(
                        sessionId = "sess-1",
                        requestId = "req-1",
                        command = command,
                        description = description,
                        status = ApprovalStatus.Pending,
                    ),
                    onChoice = { picked = it },
                )
            }
        }
        for (label in listOf("Once", "This session", "Always", "Deny")) {
            composeRule.onNodeWithText(label).assertIsDisplayed()
        }
        composeRule.onNodeWithText("Deny").performClick()
        assertEquals("deny", picked)
    }

    @Test
    fun `over-long command keeps Deny and Allow buttons displayed inside viewport`() =
        assertActionsDisplayed(
            command = longLines("echo approval"),
            description = "Run a multi-step deployment script.",
        )

    @Test
    fun `over-long description keeps Deny and Allow buttons displayed inside viewport`() =
        assertActionsDisplayed(
            command = "rm -rf /tmp/build",
            description = longLines("Deployment note"),
        )

    @Test
    fun `over-long command and description together keep Deny and Allow buttons displayed inside viewport`() =
        assertActionsDisplayed(
            command = longLines("echo approval"),
            description = longLines("Deployment note"),
        )
}
