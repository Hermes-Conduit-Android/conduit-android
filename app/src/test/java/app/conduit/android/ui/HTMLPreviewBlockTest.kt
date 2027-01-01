package app.conduit.android.ui

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h640dp")
class HTMLPreviewBlockTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `a preview in a reply opens full screen and closes`() {
        composeRule.setContent {
            HTMLPreviewBlock(path = "/work/board.html", read = { "<p>Board</p>" }, isComplete = true)
        }

        composeRule.onNodeWithText("Done").assertDoesNotExist()
        composeRule.onNodeWithText("Open").performClick()
        composeRule.onNodeWithText("Done").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("Done").assertDoesNotExist()
        composeRule.onNodeWithText("Open").assertIsDisplayed()
    }

    @Test
    fun `a file that can't be read has nothing to open`() {
        composeRule.setContent {
            HTMLPreviewBlock(path = "/work/board.html", read = { null }, isComplete = true)
        }

        composeRule.onNodeWithText("Couldn't open this file").assertIsDisplayed()
        composeRule.onNodeWithText("Open").assertDoesNotExist()
    }
}
