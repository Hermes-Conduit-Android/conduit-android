package app.conduit.android.ui

import android.app.Application
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import app.conduit.android.data.FeedsState
import app.conduit.android.data.HermesInboxState
import app.conduit.android.data.PulseCard
import app.conduit.android.ui.theme.V2Tab
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "w411dp-h960dp")
class PlacesPulseUiTest {
    @get:Rule val compose = createComposeRule()
    private val title = "One\nTwo\nThree\nFour"

    private val profile = "Community garden greenhouse coordinator"

    private fun show() {
        val connection = FakeConnection()
        val state = PlacesState().apply {
            cards = listOf(PulseCard(1, title = title, profile = profile, createdAt = 1L), PulseCard(2, title = "Short"))
        }
        compose.setContent {
            ConduitTheme {
                PlacesScreen(
                    state, connection, "default", false, listOf(V2Tab.PULSE), null, null,
                    FeedsState(), emptySet(), {}, HermesInboxState(), 0, emptyMap(), rememberBotPictures({ null }),
                ) { _, _ -> }
            }
        }
    }

    private fun checkRow(lines: Int) {
        val first = compose.onNodeWithText(title).getUnclippedBoundsInRoot()
        val second = compose.onNodeWithText("Short").getUnclippedBoundsInRoot()
        assertEquals(first.top, second.top)
        assertEquals(first.bottom, second.bottom)
        assertTrue(first.right < second.left)
        assertEquals(lines, textLayout(title).lineCount)
    }

    private fun textLayout(text: String, substring: Boolean = true): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(text, substring = substring, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.single()
    }

    @Test fun foldedCardsShareHeightAndAllowThreeLines() {
        show()
        checkRow(3)
    }

    @Test @Config(fontScale = 1.35f, qualifiers = "w411dp-h960dp")
    fun largeTextStacksFoldedCards() {
        show()
        val first = compose.onNodeWithText(title).getUnclippedBoundsInRoot()
        val second = compose.onNodeWithText("Short").getUnclippedBoundsInRoot()
        assertEquals(first.left, second.left)
        assertEquals(first.right, second.right)
        assertTrue(first.bottom < second.top)
        val byline = textLayout(profile)
        assertTrue("A long byline should wrap", byline.lineCount > 1)
        assertTrue("The byline should fit", !byline.hasVisualOverflow)
        val initial = textLayout("C", substring = false)
        assertTrue("The initial should fit in the face", !initial.hasVisualOverflow)
    }

    @Test @Config(fontScale = 1.6f, qualifiers = "w860dp-h950dp")
    fun wideCardsKeepTwoColumnsEvenWithLargeText() {
        show()
        checkRow(2)
    }
}
