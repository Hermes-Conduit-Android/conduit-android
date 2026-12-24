package app.conduit.android.ui

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import app.conduit.android.data.AppStrings
import app.conduit.android.phone.PhoneChange
import app.conduit.android.phone.PhoneChangeFields
import app.conduit.android.phone.PhoneChangePrompt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** What the user decides on, the reason and the photo, is on the card without scrolling, measured with real fonts. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h640dp-xhdpi")
class PhotoCardLayoutTest {
    @get:Rule val composeRule = createComposeRule()

    private val usual = "You asked which beach the picture with the dog was from, so I want to look at it."

    /** As long as the host lets a reason be. */
    private val longest = "You asked which beach it was. ".repeat(7).take(200).trim()

    @Before fun setUp() { AppStrings.resolver = null }

    private fun SemanticsNodeInteraction.assertWhole(smallest: Dp) {
        val whole = getUnclippedBoundsInRoot()
        val node = fetchSemanticsNode()
        val seen = with(node.layoutInfo.density) { node.boundsInRoot.height.toDp() }
        assertEquals("cut off", whole.height.value, seen.value, 0.6f)
        assertTrue("${whole.height} is too small", whole.height >= smallest)
    }

    private fun show(bodyMaxHeight: Dp, reason: String) {
        val photo = Bitmap.createBitmap(900, 1600, Bitmap.Config.ARGB_8888).asImageBitmap()
        val change = PhoneChange(
            id = "ch_1", kind = PhoneChange.Kind.SEND_PHOTO, photoId = "ph_1", reason = reason,
            fields = PhoneChangeFields(takenMillis = 1_785_834_000_000L, place = "Lisbon, Portugal"),
        )
        composeRule.setContent {
            ConduitTheme {
                Box(Modifier.padding(12.dp)) { PhoneChangeCard(listOf(PhoneChangePrompt(change)), 1, onAnswer = {}, bodyMaxHeight = bodyMaxHeight, photo = { photo }) }
            }
        }
        composeRule.onNodeWithText("Lisbon, Portugal", substring = true).assertWhole(12.dp)
        composeRule.onNodeWithContentDescription("The photo Hermes asks for").assertWhole(95.dp)
        composeRule.onNodeWithText("Send").assertWhole(12.dp)
    }

    private fun check(bodyMaxHeight: Dp, reason: String) {
        show(bodyMaxHeight, reason)
        composeRule.onNodeWithText(reason).assertWhole(12.dp)
    }

    /** Send must not be there to tap while the photo is out of view. */
    @Test fun `line breaks in the reason don't push the photo out of view`() = show(280.dp, "a\n".repeat(100))
    @Test @Config(qualifiers = "w640dp-h360dp-xhdpi", fontScale = 1.6f) fun `nor on a phone held sideways, large text`() = show(200.dp, "a\n".repeat(100))

    @Test fun `over the app`() = check(280.dp, usual)
    @Test fun `on the assistant sheet`() = check(200.dp, usual)
    @Test @Config(fontScale = 1.6f) fun `over the app, large text`() = check(280.dp, usual)
    @Test @Config(fontScale = 1.6f) fun `on the assistant sheet, large text`() = check(200.dp, usual)
    @Test @Config(fontScale = 1.6f) fun `the longest reason, large text`() = check(200.dp, longest)
    @Test @Config(qualifiers = "w640dp-h360dp-xhdpi") fun `on a phone held sideways`() = check(280.dp, usual)
}
