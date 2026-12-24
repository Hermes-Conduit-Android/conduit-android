package app.conduit.android.ui

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import app.conduit.android.data.AppStrings
import app.conduit.android.data.BackgroundReview
import app.conduit.android.data.HelperModelSetting
import app.conduit.android.data.HelperModelSlot
import app.conduit.android.data.ProfileModelDefaults
import app.conduit.android.data.ProfileSettingValue
import app.conduit.android.data.ProviderInfo
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w320dp-h1600dp")
class BackgroundReviewUiTest {
    @get:Rule val compose = createComposeRule()

    private val saves = mutableListOf<Pair<String, ProfileSettingValue>>()
    private var refuses = false

    private val connection = object : ConduitConnection by FakeConnection() {
        override suspend fun modelDefaults() =
            ProfileModelDefaults(listOf(ProviderInfo("p", emptyList())), model = "m", provider = "p", reasoning = "")
        override suspend fun helperModels() = listOf(
            HelperModelSlot(
                HelperModelSetting(BackgroundReview.TASK, "custom", "m", null, baseUrl = "http://box.test:8080/v1?key=secret"),
                title = "Background review", caption = "", followsTitle = null,
            ),
        )
        override suspend fun profileSettings(keys: List<String>): Map<String, ProfileSettingValue> =
            mapOf(BackgroundReview.MEMORY_INTERVAL to ProfileSettingValue.Number(5.0))
        override suspend fun setProfileSetting(key: String, value: ProfileSettingValue): Boolean {
            if (refuses) throw IOException("offline")
            saves += key to value
            return true
        }
    }

    @Before fun open() {
        AppStrings.resolver = null
        compose.setContent {
            MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) { HelperModelsSection(connection) } }
        }
        compose.onNodeWithText("Background review").performClick()
    }

    private val memory get() = compose.onNodeWithText("Messages between memory reviews")
    private val saveMemory get() = compose.onAllNodesWithText("Save").onFirst()

    @Test fun `an interval saves once it is a new whole number`() {
        saveMemory.assertIsNotEnabled()
        memory.performTextReplacement("1.5")
        compose.onNodeWithText("Enter a whole number, 0 or more.").assertExists()
        saveMemory.assertIsNotEnabled()
        memory.performTextReplacement("20")
        saveMemory.performScrollTo().performClick()
        assertEquals(listOf(BackgroundReview.MEMORY_INTERVAL to ProfileSettingValue.Number(20.0)), saves)
        saveMemory.assertIsNotEnabled()
    }

    @Test fun `a failed save keeps what was typed`() {
        refuses = true
        memory.performTextReplacement("20")
        saveMemory.performScrollTo().performClick()
        compose.onNodeWithText("Couldn’t save that change. Try again.").assertExists()
        compose.onNodeWithText("20").assertExists()
        saveMemory.assertIsEnabled()
    }

    @Test fun `switching it off saves and disables the intervals`() {
        compose.onNodeWithContentDescription("Toggle On").performScrollTo().performClick()
        assertEquals(listOf(BackgroundReview.ENABLED to ProfileSettingValue.Bool(false)), saves)
        memory.assertIsNotEnabled()
    }

    @Test fun `the slot's endpoint shows by host only`() {
        compose.onNodeWithText("Runs on your endpoint at box.test:8080. A model from another provider moves it off.").assertExists()
    }
}
