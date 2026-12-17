package app.conduit.android.ui

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.conduit.android.proto.Approval
import app.conduit.android.proto.ApprovalStatus
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Semantic Compose UI tests running on Robolectric with a fixed phone viewport
 * (`w360dp-h640dp`) so layout-overflow regressions fail reliably without a device
 * or brittle screenshot goldens.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h640dp")
class ApprovalCardUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `over-long command keeps Deny and Allow buttons displayed inside viewport`() {
        val longCommand = (1..120).joinToString("\n") { index ->
            "echo \"approval line $index with extra arguments to wrap and overflow the viewport\""
        }
        val approval = Approval(
            sessionId = "sess-1",
            requestId = "req-1",
            command = longCommand,
            description = "Run a multi-step deployment script that prints many lines.",
            status = ApprovalStatus.Pending,
        )
        var picked: String? = null

        composeRule.setContent {
            MaterialTheme {
                ApprovalCard(
                    approval = approval,
                    onChoice = { picked = it },
                )
            }
        }

        // All allow choices and Deny must remain visible inside the 360x640dp window.
        composeRule.onNodeWithText("Once").assertIsDisplayed()
        composeRule.onNodeWithText("This session").assertIsDisplayed()
        composeRule.onNodeWithText("Always").assertIsDisplayed()
        composeRule.onNodeWithText("Deny").assertIsDisplayed()

        composeRule.onNodeWithText("Deny").performClick()
        assertEquals("deny", picked)
    }
}
