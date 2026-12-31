package app.conduit.android.ui

import android.app.Application
import android.content.ClipboardManager
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.conduit.android.data.BotMentions
import app.conduit.android.data.MiniAppGuidance
import app.conduit.android.proto.BotProfile
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The note that tells the agent who a tag means is not the user's words. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TaggedBotNoteTest {
    @get:Rule val compose = createComposeRule()

    private val words = "@sam good morning"
    private val sent = BotMentions.annotated(words, listOf(BotProfile(name = "sam", botTitle = "Study Tracker")))
    private val quoted = mutableListOf<String>()
    private val edited = mutableListOf<String>()

    private fun show(text: String) = compose.setContent {
        MaterialTheme {
            MessageItem(ChatMessage("u1", Role.User, text), onQuote = { quoted += it }, onEditAndResend = { edited += it })
        }
    }

    private fun menu(label: String) {
        compose.onNodeWithContentDescription("More", substring = true).performClick()
        compose.onNodeWithText(label).performClick()
    }

    private fun bubble(text: String) {
        show(text)
        compose.onNodeWithText("mentions resolved", substring = true).assertDoesNotExist()
        compose.onNodeWithText(words).assertIsDisplayed()
    }

    @Test fun bubbleShowsOnlyTheWords() = bubble(sent)

    @Test fun bubbleWithAGuideShowsOnlyTheWords() = bubble(sent + MiniAppGuidance.guide(emptyList()))

    @Test fun quotedReplyShowsOnlyTheWords() = bubble(ReplyQuoteEnvelope.outboundText(reply = "earlier", message = sent))

    @Test fun copyTakesOnlyTheWords() {
        show(sent)
        compose.onNodeWithContentDescription("Copy").performClick()
        val clip = RuntimeEnvironment.getApplication().getSystemService(ClipboardManager::class.java).primaryClip
        assertEquals(words, clip?.getItemAt(0)?.text.toString())
    }

    @Test fun quoteTakesOnlyTheWords() {
        show(sent)
        menu("Quote")
        assertEquals(listOf(words), quoted)
    }

    @Test fun editAndResendTakesOnlyTheWords() {
        show(sent)
        menu("Edit and resend")
        assertEquals(listOf(words), edited)
    }

    @Test fun anEditedMessageIsSentAgainWithOneNote() {
        show(sent)
        menu("Edit and resend")
        val again = BotMentions.middlewareAnnotation(edited.single(), listOf(BotProfile(name = "sam", botTitle = "Study Tracker")), null)
        assertEquals(sent, again)
    }

    @Test fun textThatOnlyLooksLikeANoteStaysAsTyped() {
        val typed = "Explain this format:\n\n[@mentions resolved from the Bot Mode roster — the user is referring to: example only]"
        show(typed)
        compose.onNodeWithText("example only", substring = true).assertIsDisplayed()
        menu("Edit and resend")
        assertEquals(listOf(typed), edited)
    }
}
