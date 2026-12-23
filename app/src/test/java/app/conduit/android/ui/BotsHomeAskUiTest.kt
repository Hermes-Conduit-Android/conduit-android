package app.conduit.android.ui

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import app.conduit.android.data.AppStrings
import app.conduit.android.net.SocketState
import app.conduit.android.proto.BotChatLookupRow
import app.conduit.android.proto.BotMode
import app.conduit.android.proto.BotProfile
import app.conduit.android.proto.BotRosterSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** With one bot showing, Bots Home's Ask field is typed in and sent from there (issue #481). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h1200dp")
class BotsHomeAskUiTest {
    @get:Rule val compose = createComposeRule()

    private val calls = mutableListOf<String>()
    private val connection = FakeConnection().apply {
        botRosterResult = BotRosterSnapshot(listOf(BotProfile("atlas")))
        botChatRows = listOf(BotChatLookupRow("s1", resolvedId = "s2", title = BotMode.CANONICAL_CHAT_TITLE))
    }

    private val field get() = compose.onNode(hasSetTextAction())
    private val send get() = compose.onNode(hasContentDescription("Send") and hasClickAction())

    @Before fun setUp() {
        AppStrings.resolver = null
        val viewModel = BotsViewModel(connection, sendToChat = { stored, text -> calls += "send $stored: $text" })
        compose.setContent {
            MaterialTheme { BotsScreen(viewModel, onOpenChat = { id, profile -> calls += "open $id in $profile" }, connection = connection) }
        }
    }

    @Test fun `what is typed is sent once in the bot's chat and leaves the field`() {
        field.performClick()
        assertTrue("a tap on the field stays on this page", calls.isEmpty())
        send.assertIsNotEnabled()

        field.performTextInput("  Move dinner to 8 ")
        send.assertIsEnabled().performClick()
        compose.waitForIdle()

        assertEquals(listOf("send s2: Move dinner to 8", "open s2 in atlas"), calls)
        compose.onNodeWithText("Ask Atlas…", useUnmergedTree = true).assertExists()
        send.assertIsNotEnabled()
    }

    @Test fun `a chat that can't be looked up keeps the words and says they weren't sent`() {
        connection.botChatRows = null
        assertKept()
    }

    @Test fun `with no connection the words stay too`() {
        connection.state.value = SocketState.Closed
        assertKept()
        assertTrue(connection.botChatFindCalls.isEmpty())
    }

    private fun assertKept() {
        field.performTextInput("Move dinner to 8")
        send.performClick()
        compose.waitForIdle()
        assertTrue(calls.isEmpty())
        field.assertTextContains("Move dinner to 8")
        compose.onNodeWithText("so nothing was sent", substring = true).assertExists()
    }
}
