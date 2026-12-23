package app.conduit.android.ui

import android.app.Application
import android.content.Intent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.conduit.android.computer.DesktopOffer
import app.conduit.android.data.AppStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h800dp")
class ConduitDesktopUiTest {
    @get:Rule val composeRule = createComposeRule()
    private val app = RuntimeEnvironment.getApplication()

    @Before fun resetStrings() { AppStrings.resolver = null }

    @Test
    fun `the page says whether the desktop has used this Hermes, once connected`() {
        var connected by mutableStateOf(false)
        composeRule.setContent {
            ConduitTheme { ConduitDesktopScreen({ true }, connected, onPairComputer = {}, onBack = {}) }
        }
        composeRule.onNodeWithText("hermesconduit.app/desktop").assertExists()
        composeRule.onNodeWithText("Conduit for desktop has used this Hermes.").assertDoesNotExist()
        connected = true
        composeRule.onNodeWithText("Conduit for desktop has used this Hermes.").assertExists()
    }

    @Test
    fun `sharing the card's link opens the share sheet and ends the offer`() {
        var retired = 0
        composeRule.setContent { ConduitTheme { ConduitDesktopCard({ retired++ }) } }
        composeRule.onNodeWithText("Send the Link to Your Computer").performClick()
        val chooser = shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        @Suppress("DEPRECATION")
        val send = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
        assertEquals(DesktopOffer.DOWNLOAD_URL, send?.getStringExtra(Intent.EXTRA_TEXT))
        assertEquals(1, retired)
    }

    @Test
    fun `closing the card ends the offer and shares nothing`() {
        var retired = 0
        composeRule.setContent { ConduitTheme { ConduitDesktopCard({ retired++ }) } }
        composeRule.onNodeWithContentDescription("Dismiss").performClick()
        assertEquals(1, retired)
        assertNull(shadowOf(app).nextStartedActivity)
    }
}
