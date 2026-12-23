package app.conduit.android.ui

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.conduit.android.data.AppStrings
import app.conduit.android.voice.TurnPause
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h640dp")
class TurnPauseSettingUiTest {
    @get:Rule val composeRule = createComposeRule()

    @Before fun resetStrings() { AppStrings.resolver = null }

    @Test fun `a pause can be chosen unless push to talk is on`() {
        var pause by mutableStateOf(TurnPause.Standard)
        var pushToTalk by mutableStateOf(false)
        composeRule.setContent {
            MaterialTheme(typography = ConduitTypography) { TurnPauseSetting(pause, pushToTalk) { pause = it } }
        }
        composeRule.onNodeWithText("Standard").assertIsSelected()
        composeRule.onNodeWithText("Longer").assertIsEnabled().performClick()
        composeRule.runOnIdle { assertEquals(TurnPause.Longer, pause) }

        pushToTalk = true
        composeRule.onNodeWithText("Longer").assertIsSelected().assertIsNotEnabled()
        composeRule.onNodeWithText("Longest").performClick()
        composeRule.runOnIdle { assertEquals(TurnPause.Longer, pause) }
        composeRule.onNodeWithText("Not used while push to talk is on: each turn starts when you hold the button.").assertExists()
    }
}
