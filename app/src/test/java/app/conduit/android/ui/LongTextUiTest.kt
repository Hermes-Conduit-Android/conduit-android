package app.conduit.android.ui

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import app.conduit.android.data.AppStrings
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role
import app.conduit.android.proto.ToolStep
import app.conduit.android.ui.cards.replyContext
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Long code, tables, thoughts and tool results show a page, and Show more leads to all the rest. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h640dp")
class LongTextUiTest {
    @get:Rule val compose = createComposeRule()

    @Before fun setUp() {
        AppStrings.resolver = null
    }

    private fun words(count: Int) = (1..count).joinToString("\n") { "word$it." }

    private fun showMarkdown(text: String) =
        compose.setContent { ConduitTheme { Column(Modifier.verticalScroll(rememberScrollState())) { MarkdownContent(text) } } }

    private fun showReply(message: ChatMessage) = compose.setContent {
        val host = LocalContext.current
        CompositionLocalProvider(LocalContext provides remember(host) { replyContext(host) }) {
            Column(Modifier.verticalScroll(rememberScrollState())) { MessageItem(message) }
        }
    }

    private fun shows(word: String) = compose.onNodeWithText(word, substring = true).assertExists()
    private fun hides(word: String) = compose.onNodeWithText(word, substring = true).assertDoesNotExist()
    private fun more(label: String) = compose.onNodeWithText("Show more ($label remaining)")
    private fun noMore() = compose.onAllNodesWithText("Show more", substring = true).fetchSemanticsNodes().let { assertEquals(0, it.size) }

    @Test fun codeOfManyScreensIsShownWhole() {
        showMarkdown("```\n${words(500)}\n```")
        shows("word500.")
        noMore()
    }

    @Test fun longerCodeGoesOnUnderShowMore() {
        showMarkdown("```\n${words(900)}\n```")
        hides("word801.")
        more("100 lines").performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
        shows("word900.")
        noMore()
    }

    /** Taps Show more on a reply that is still being written, then writes one more line. */
    private fun assertStaysOpen(start: String, more: String, line: String) {
        var text by mutableStateOf(start)
        compose.setContent { Column(Modifier.verticalScroll(rememberScrollState())) { MarkdownContent(text, isComplete = false) } }
        more(more).performScrollTo().performClick()
        text += line
        shows("newest")
        noMore()
    }

    @Test fun moreOfStreamingCodeStaysShown() = assertStaysOpen("```\n${words(900)}", "100 lines", "\nnewest")

    @Test fun moreOfAStreamingTableStaysShown() =
        assertStaysOpen("| a |\n|---|\n" + "| cell |\n".repeat(150), "50 rows", "| newest |\n")

    @Test fun codeInPiecesKeepsItsLineSpacing() {
        showMarkdown("```\n${words(300)}\n```")
        val tops = listOf("word1.", "word101.", "word201.")
            .map { compose.onNodeWithText(it, substring = true).fetchSemanticsNode().positionInRoot.y }
        // 100 lines of 18 sp.
        assertEquals(listOf(1_800f, 1_800f), tops.zipWithNext { a, b -> b - a })
    }

    @Test fun aTableShowsAHundredRowsAtATime() {
        showMarkdown("| a |\n|---|\n" + (1..130).joinToString("\n") { "| word$it. |" })
        shows("word100.")
        hides("word101.")
        more("30 rows").performScrollTo().performClick()
        shows("word130.")
        noMore()
    }

    @Test fun aThoughtIsShownWhole() {
        showReply(ChatMessage("a", Role.Assistant, "", reasoning = words(60)))
        compose.onNodeWithText("Thought process").performClick()
        shows("word60.")
        noMore()
    }

    @Test fun whatAToolWasGivenAndAnsweredIsAllThere() {
        val input = (1..40).joinToString("\n") { "given$it." }
        showReply(ChatMessage("a", Role.Assistant, "", tools = listOf(ToolStep("t", "terminal", input, "0%\r50%\r\n" + words(1_048) + "\n", done = true))))
        compose.onNodeWithText("Terminal").performClick()
        shows("given40.")
        shows("0%\n50%\nword1.\n")
        shows("word198.")
        hides("word199.")
        more("850 lines").performScrollTo().performClick()
        shows("word998.")
        more("50 lines").performScrollTo().performClick()
        shows("word1048.")
        noMore()
    }
}
