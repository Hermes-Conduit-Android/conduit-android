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
}
