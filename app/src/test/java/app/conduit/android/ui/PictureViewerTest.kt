package app.conduit.android.ui

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Intent
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ApplicationProvider
import app.conduit.android.data.AppStrings
import app.conduit.android.data.AttachmentStaging
import coil3.ImageLoader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h640dp")
class PictureViewerTest {
    @get:Rule val composeRule = createComposeRule()
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val asked = mutableListOf<Any?>()

    @Before fun setUp() {
        AppStrings.resolver = null
        ShadowToast.reset()
    }

    /** Every permission is refused; a save picker stays open. */
    private val refusing = object : ActivityResultRegistryOwner {
        override val activityResultRegistry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                asked += input
                if (input == Manifest.permission.WRITE_EXTERNAL_STORAGE) dispatchResult(requestCode, Activity.RESULT_CANCELED, null as Intent?)
            }
        }
    }

    private fun open(bytes: ByteArray?) = composeRule.setContent {
        CompositionLocalProvider(LocalActivityResultRegistryOwner provides refusing) {
            PictureViewer(listOf(Picture("/chart.png", "chart.png")), 0, ImageLoader(app), onBytes = { bytes }, onClose = {})
        }
    }

    private fun save(where: String) {
        composeRule.onNodeWithText("Save").performClick()
        composeRule.onNodeWithText(where).assertIsDisplayed().performClick()
    }

    private fun assertSays(message: String) {
        composeRule.waitForIdle()
        assertEquals(message, ShadowToast.getTextOfLatestToast())
    }

    private val notLoaded = "Couldn't load this picture. Check your connection and try again."

    @Test fun `both ways to save have a name`() {
        open(byteArrayOf(1))
        composeRule.onNodeWithText("Save").performClick()
        composeRule.onNodeWithText("Save to Hermes Album").assertIsDisplayed()
        composeRule.onNodeWithText("Save to Files").assertIsDisplayed()
        assertNull(ShadowToast.getLatestToast())
    }

    @Test fun `Save to Files asks where to, under the picture's own name`() {
        open(byteArrayOf(1))
        save("Save to Files")
        composeRule.waitForIdle()
        assertEquals(listOf<Any?>("chart.png"), asked)
    }

    @Test fun `a picture that can't be loaded says so for every action`() {
        open(null)
        save("Save to Files")
        assertSays(notLoaded)
        ShadowToast.reset()
        save("Save to Hermes Album")
        assertSays(notLoaded)
        ShadowToast.reset()
        composeRule.onNodeWithContentDescription("Share").performClick()
        assertSays(notLoaded)
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun `sharing or saving without room for a copy says so`() {
        AttachmentStaging.replyFilesDirectory(app).apply { deleteRecursively(); parentFile!!.mkdirs() }.writeText("in the way")
        open(byteArrayOf(1))
        composeRule.onNodeWithContentDescription("Share").performClick()
        assertSays("Couldn't open the share sheet. Try again.")
        save("Save to Files")
        assertSays("Couldn't save the file. Try again.")
        assertEquals(emptyList<Any?>(), asked)
    }

    @Test @Config(sdk = [28]) fun `refusing the storage permission says what to do`() {
        open(byteArrayOf(1))
        save("Save to Hermes Album")
        assertSays("Conduit can't save to the Hermes album. Allow Storage for Conduit in Settings, then try again.")
        assertEquals(listOf<Any?>(Manifest.permission.WRITE_EXTERNAL_STORAGE), asked)
    }
}
