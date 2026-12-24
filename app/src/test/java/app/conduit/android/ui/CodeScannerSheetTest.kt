package app.conduit.android.ui

import android.app.Application
import android.content.pm.PackageManager
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import app.conduit.android.data.AppStrings
import com.google.mlkit.common.MlKit
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** QR code scanner sheet: Ask Hermes prompt card and unsupported/denied camera states. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h800dp")
class CodeScannerSheetTest {
    @get:Rule val composeRule = createComposeRule()

    @Before fun setUp() {
        AppStrings.resolver = null
        runCatching { MlKit.initialize(RuntimeEnvironment.getApplication()) }
    }

    @Test
    fun `sign-in scanner shows Ask Hermes for a sign-in code prompt and unsupported notice without camera`() {
        val pm = shadowOf(RuntimeEnvironment.getApplication().packageManager)
        pm.setSystemFeature(PackageManager.FEATURE_CAMERA_ANY, false)

        composeRule.setContent {
            ConduitTheme {
                CodeScannerSheet(
                    onCode = { false },
                    onClose = {},
                    asksHermesForCode = true,
                )
            }
        }

        composeRule.onNodeWithText("Scan Code").assertExists()
        composeRule.onNodeWithText("This device can't scan codes. Type or paste the address instead.").assertExists()
        composeRule.onNodeWithText("Ask Hermes for a sign-in code").assertExists()
        composeRule.onNodeWithText("Open Settings").assertDoesNotExist()
    }

    @Test
    fun `pair computer scanner omits Ask Hermes sign-in code prompt`() {
        val pm = shadowOf(RuntimeEnvironment.getApplication().packageManager)
        pm.setSystemFeature(PackageManager.FEATURE_CAMERA_ANY, false)

        composeRule.setContent {
            ConduitTheme {
                CodeScannerSheet(
                    onCode = { false },
                    onClose = {},
                    title = "Pair a Computer",
                    hint = "Point the camera at the code Conduit shows on your computer.",
                    unsupportedText = "This device can't scan codes.",
                    asksHermesForCode = false,
                )
            }
        }

        composeRule.onNodeWithText("Pair a Computer").assertExists()
        composeRule.onNodeWithText("This device can't scan codes.").assertExists()
        composeRule.onNodeWithText("Ask Hermes for a sign-in code").assertDoesNotExist()
    }
}
