package app.conduit.android.ui

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.performClick
import app.conduit.android.data.Attachment
import app.conduit.android.data.AttachmentKind
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A sent message's pictures as its bubble draws them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w400dp-h900dp")
class PictureMosaicTest {
    @get:Rule val compose = createComposeRule()

    private val opened = mutableListOf<String>()

    private fun show(count: Int) {
        val pictures = (1..count).map {
            Attachment(id = "$it", name = "photo-$it.jpg", uri = "file:///photo-$it.jpg", mimeType = "image/jpeg", kind = AttachmentKind.Image)
        }
        val message = ChatMessage("m", Role.User, "", attachments = pictures)
        compose.setContent { MaterialTheme { MessageItem(message, onOpenPicture = { opened += it }) } }
    }

    private fun tiles() = compose.onAllNodes(hasContentDescription("photo-", substring = true), useUnmergedTree = true)
    private fun badges() = compose.onAllNodes(hasText("+", substring = true), useUnmergedTree = true)

    @Test fun `nine pictures each have a tile`() {
        show(9)
        tiles().assertCountEquals(9)
        badges().assertCountEquals(0)
    }

    @Test fun `past nine the last tile counts the rest and opens`() {
        show(12)
        tiles().assertCountEquals(9)
        compose.onNode(hasText("+4")).performClick()
        assertEquals(listOf("file:///photo-9.jpg"), opened)
    }
}
