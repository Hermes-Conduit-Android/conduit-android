package app.conduit.android.ui

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import app.conduit.android.data.ChatDeviceSettings
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h640dp")
class ScheduledReportUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun previewExpansionAndQuote() {
        val body = "# Today\n1\n2\n3\n4\n5\nLast line"
        val message = ChatMessage(
            "daily", Role.System,
            "[Cron job \"Daily\" report: shown in the chat, no reply asked for]\n\n$body",
            displayKind = "internal_notification",
        )
        val app = RuntimeEnvironment.getApplication()
        val saved = ChatDeviceSettings.values.value
        var quoted = ""
        try {
            ChatDeviceSettings.update(app) { it.copy(openReportsInFull = false) }
            compose.setContent { MaterialTheme { MessageItem(message, onQuote = { quoted = it }) } }
            compose.onNodeWithText("Daily").assertIsDisplayed()
            compose.onNodeWithText("Last line", substring = true).assertDoesNotExist()
            compose.runOnIdle { ChatDeviceSettings.update(app) { it.copy(openReportsInFull = true) } }
            compose.onNodeWithText("Last line", substring = true).assertExists()
            compose.onNodeWithText("Show less").performClick()
            compose.onNodeWithText("Show all").performClick()
            compose.onNodeWithText("Quote").performClick()
            assertEquals("Daily\n$body", quoted)
        } finally {
            ChatDeviceSettings.update(app) { saved }
        }
    }

    private fun report(text: String) = ChatMessage("r", Role.System, text, displayKind = "internal_notification")

    @Test fun reportTheBotActsOnIsOneLineThatOpens() {
        val message = report("[Cronjob \"Stock check\" output — scheduled job, not the user.]\n\nTwo items low.")
        compose.setContent { MaterialTheme { MessageItem(message) } }
        compose.onNodeWithText("[Cronjob", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Two items low.").assertDoesNotExist()
        compose.onNodeWithText("Show all").assertDoesNotExist()
        compose.onNodeWithText("Stock check").performClick()
        compose.onNodeWithText("Two items low.").assertExists()
        compose.onNodeWithText("Show less").performClick()
        compose.onNodeWithText("Two items low.").assertDoesNotExist()
    }

    @Test fun reportTheBotActsOnWithNoWordsDoesNotOpen() {
        compose.setContent { MaterialTheme { MessageItem(report("[Cronjob \"Stock check\" output]")) } }
        compose.onNodeWithText("Stock check").assertIsNotEnabled()
    }
}
