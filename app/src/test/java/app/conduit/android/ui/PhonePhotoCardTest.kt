package app.conduit.android.ui

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsToggleable
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.conduit.android.data.AppStrings
import app.conduit.android.phone.PhoneChange
import app.conduit.android.phone.PhoneChangeFields
import app.conduit.android.phone.PhoneChangePrompt
import app.conduit.android.phone.PhonePhotoAccess
import app.conduit.android.phone.PhonePhotoProgress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h640dp")
class PhonePhotoCardTest {
    @get:Rule val composeRule = createComposeRule()

    @Before fun setUp() { AppStrings.resolver = null }

    private fun prompt(n: Int) = PhoneChangePrompt(
        PhoneChange(
            id = "ch_$n", kind = PhoneChange.Kind.SEND_PHOTO, photoId = "ph_$n", reason = "You asked about the receipt",
            fields = PhoneChangeFields(takenMillis = 1_785_834_000_000L, place = "Lisbon, Portugal"),
        ),
    )
    private val shown = "The photo Hermes asks for"
    private fun picture(): ImageBitmap = Bitmap.createBitmap(40, 30, Bitmap.Config.ARGB_8888).asImageBitmap()

    @Test fun `a photo can be sent only once it shows, and the next request starts over`() {
        val answers = mutableListOf<Pair<String, Boolean>>()
        val reads = mapOf("ph_1" to CompletableDeferred<ImageBitmap?>(), "ph_2" to CompletableDeferred())
        var current by mutableStateOf(prompt(1))
        composeRule.setContent {
            MaterialTheme { PhoneChangeCard(listOf(current), 2, onAnswer = { answers += current.id to it }, photo = { reads.getValue(it).await() }) }
        }
        composeRule.mainClock.autoAdvance = false
        composeRule.onNodeWithText("Hermes wants to see a photo").assertIsDisplayed()
        composeRule.onNodeWithText("Lisbon, Portugal", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("Send").assertIsNotEnabled().performClick()
        assertEquals(emptyList<Pair<String, Boolean>>(), answers)

        reads.getValue("ph_1").complete(picture())
        composeRule.mainClock.autoAdvance = true
        composeRule.onNodeWithContentDescription(shown).assertIsDisplayed()
        composeRule.onNodeWithText("Send").assertIsEnabled().performClick()
        assertEquals(listOf("ch_1" to true), answers)

        composeRule.mainClock.autoAdvance = false
        composeRule.runOnUiThread { current = prompt(2) }
        composeRule.mainClock.advanceTimeBy(100)
        composeRule.onAllNodesWithContentDescription(shown).assertCountEquals(0)
        composeRule.onNodeWithText("Send").assertIsNotEnabled()
    }

    @Test fun `another photo under the same request has to show before it can be sent`() {
        val second = CompletableDeferred<ImageBitmap?>()
        var current by mutableStateOf(prompt(1))
        val answers = mutableListOf<Boolean>()
        composeRule.setContent {
            MaterialTheme { PhoneChangeCard(listOf(current), 1, onAnswer = { answers += it }, photo = { if (it == "ph_1") picture() else second.await() }) }
        }
        composeRule.onNodeWithText("Send").assertIsEnabled()
        composeRule.mainClock.autoAdvance = false
        composeRule.runOnUiThread {
            current = prompt(1).let { it.copy(change = it.change.copy(photoId = "ph_2")) }
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeBy(100)
        composeRule.onAllNodesWithContentDescription(shown).assertCountEquals(0)
        composeRule.onNodeWithText("Send").assertIsNotEnabled()
    }

    @Test fun `a picture whose download fails is no picture, and closing the viewer still cancels`() = runBlocking {
        assertNull(PictureSharing.bytesOrNull { throw IOException("offline") })
        val cancelled = runCatching { PictureSharing.bytesOrNull { throw CancellationException("closed") } }
        assertTrue(cancelled.exceptionOrNull() is CancellationException)
    }

    @Test fun `a photo that can't be read can be tried again, or refused`() {
        val answers = mutableListOf<Boolean>()
        var found: ImageBitmap? = null
        composeRule.setContent { MaterialTheme { PhoneChangeCard(listOf(prompt(1)), 1, onAnswer = { answers += it }, photo = { found }) } }
        composeRule.onNodeWithText("This photo isn't on your phone any more.").assertIsDisplayed()
        composeRule.onNodeWithText("Send").assertIsNotEnabled()
        composeRule.onNodeWithText("Not now").assertIsEnabled().performClick()
        assertEquals(listOf(false), answers)
        found = picture()
        composeRule.onNodeWithText("Try again").performClick()
        composeRule.onNodeWithContentDescription(shown).assertIsDisplayed()
        composeRule.onNodeWithText("Send").assertIsEnabled()
    }

    @Test fun `settings say how far it got and offer more access`() {
        var access by mutableStateOf(PhonePhotoAccess.FULL)
        var asked = 0
        composeRule.setContent {
            MaterialTheme {
                androidx.compose.foundation.layout.Column {
                    PhotosChoice(on = true, sharing = true, access = access, progress = PhonePhotoProgress(120, 900), onChange = {}, onAllow = { asked += 1 })
                }
            }
        }
        composeRule.onNodeWithContentDescription("Toggle Let Hermes search your photos", substring = true, useUnmergedTree = true).assertIsToggleable()
        composeRule.onNodeWithText("Photos described so far: 120").assertExists()
        composeRule.onNodeWithText("Allow").assertDoesNotExist()
        composeRule.runOnIdle { access = PhonePhotoAccess.LIMITED }
        composeRule.onNodeWithText("Conduit sees only the photos you chose for it.", substring = true).assertExists()
        composeRule.onNodeWithText("Allow").performClick()
        assertEquals(1, asked)
        composeRule.runOnIdle { access = PhonePhotoAccess.DENIED }
        composeRule.onNodeWithText("Conduit can't see your photos.", substring = true).assertExists()
    }
}
