package app.conduit.android.ui

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.conduit.android.data.BotMentions
import app.conduit.android.proto.BotProfile
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The note that tells the agent who a tag means is not the user's words. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TaggedBotNoteTest {
    @get:Rule val compose = createComposeRule()

    private val words = "@sam good morning"
    private val roster = listOf(BotProfile(name = "sam", botTitle = "Study Tracker"))
    private val sent = BotMentions.annotated(words, roster)
    private val edited = mutableListOf<String>()

    private fun show(text: String) = compose.setContent {
        MaterialTheme {
            MessageItem(ChatMessage("u1", Role.User, text), onEditAndResend = { edited += it })
        }
    }

    private fun editAndResend() {
        compose.onNodeWithContentDescription("More", substring = true).performClick()
        compose.onNodeWithText("Edit and resend").performClick()
    }

    @Test fun editAndResendTakesOnlyTheWords() {
        show(sent)
        editAndResend()
        assertEquals(listOf(words), edited)
    }

    @Test fun anEditedMessageIsSentAgainWithOneNote() {
        show(sent)
        editAndResend()
        val again = BotMentions.middlewareAnnotation(edited.single(), roster, null)
        assertEquals(sent, again)
    }
}
