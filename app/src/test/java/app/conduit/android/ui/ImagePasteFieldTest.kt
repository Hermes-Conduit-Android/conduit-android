package app.conduit.android.ui

import android.app.Application
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.net.Uri
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputContentInfo
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuItem
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuKeys
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuSession
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuToolbarProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuDataProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuProvider
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.withKeyDown
import app.conduit.android.data.AppStrings
import app.conduit.android.data.Attachment
import app.conduit.android.data.AttachmentKind
import app.conduit.android.data.AttachmentSizeLimit
import app.conduit.android.data.AttachmentStaging
import app.conduit.android.data.ChatDeviceSettings
import app.conduit.android.data.ChatDeviceSettingsValues
import app.conduit.android.data.ComposerAction
import java.io.ByteArrayInputStream
import java.util.Base64
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Pictures pasted into the chat composer (iOS `ComposerPasteTextViewTests`). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h640dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImagePasteFieldTest {

    @get:Rule val composeRule = createComposeRule()

    private val app get() = RuntimeEnvironment.getApplication()
    private val png = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+ip1sAAAAASUVORK5CYII=",
    )
    private val picture = Uri.parse("content://test.provider/screenshot")

    private var text by mutableStateOf("Look at ")
    private val attachments = mutableStateListOf<Attachment>()
    private val problems = mutableListOf<String>()
    private var errorLine: String? = null
    private lateinit var view: View
    private var menu: List<TextContextMenuItem> = emptyList()

    @Before fun setUp() {
        AppStrings.resolver = null
        ChatDeviceSettings.update(app) { it.copy(attachmentLimitMegabytes = 16) }
        composeRule.setContent {
            view = LocalView.current
            CompositionLocalProvider(LocalTextContextMenuToolbarProvider provides menuProbe) {
                Composer(
                    text = text,
                    placeholder = "Message Hermes…",
                    replyReference = null,
                    action = ComposerAction.Send,
                    attachments = attachments,
                    onTextChange = { text = it },
                    onSend = {},
                    onStop = {},
                    onSubmitMode = {},
                    onRemoveReply = {},
                    // The view model clears its error when a file joins.
                    onAttachmentAdded = { attachments += it; errorLine = null },
                    onAttachmentFailed = { problems += it; errorLine = it },
                )
            }
        }
        field().performClick()
    }

    @After fun tearDown() {
        AppStrings.resolver = null
        ChatDeviceSettings.update(app) { ChatDeviceSettingsValues() }
        attachments.forEach(AttachmentStaging::delete)
    }

    private val menuProbe = object : TextContextMenuProvider {
        override suspend fun showTextContextMenu(dataProvider: TextContextMenuDataProvider) {
            menu = dataProvider.data().components.filterIsInstance<TextContextMenuItem>()
        }
    }

    private fun field() = composeRule.onNode(hasSetTextAction())

    private fun copy(clip: ClipData) =
        app.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)

    /** What an app puts on the clipboard for a picture, with the words some add to it. */
    private fun copyPicture(bytes: ByteArray = png, words: String? = null) {
        shadowOf(app.contentResolver).registerInputStream(picture, ByteArrayInputStream(bytes))
        val types = listOfNotNull("image/png", "text/plain".takeIf { words != null })
        copy(ClipData(ClipDescription("picture", types.toTypedArray()), ClipData.Item(words, null, picture)))
    }

    /** Opens the field's menu and finds its Paste. (A real long press needs a magnifier Robolectric lacks.) */
    private fun menuPaste(): TextContextMenuItem? {
        menu = emptyList()
        field().performSemanticsAction(SemanticsActions.OnLongClick)
        composeRule.waitUntil { menu.isNotEmpty() }
        return menu.singleOrNull { it.label == app.getString(android.R.string.paste) }
    }

    @OptIn(ExperimentalTestApi::class)
    private fun pressCtrlV() = field().performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.V) } }

    /** What a keyboard app's Paste button sends. */
    @OptIn(ExperimentalTestApi::class)
    private fun pressPaste() = field().performKeyInput { pressKey(Key.Paste) }

    private fun assertPictureAttached() {
        composeRule.waitUntil(5_000) { attachments.isNotEmpty() || problems.isNotEmpty() }
        assertEquals(emptyList<String>(), problems)
        val attachment = attachments.single()
        assertEquals(AttachmentKind.Image, attachment.kind)
        assertEquals("image/png", attachment.mimeType)
        assertEquals(png.size.toLong(), attachment.byteCount)
        assertEquals("the words in the field stay as they were", "Look at ", text)
    }

    @Test fun `Paste in the menu attaches a copied picture`() {
        copyPicture()
        val paste = menuPaste()!!
        menu = emptyList()
        var closed = false
        composeRule.runOnUiThread {
            paste.onClick(object : TextContextMenuSession { override fun close() { closed = true } })
        }
        assertTrue(closed)
        assertPictureAttached()
        composeRule.waitForIdle()
        assertEquals("the menu stays closed", emptyList<TextContextMenuItem>(), menu)
        field().assertIsFocused()
    }

    @Test fun `a picture copied with words gives one Paste, for the picture`() {
        copyPicture(words = "screenshot")
        assertEquals(PasteImageKey, menuPaste()?.key)
        pressCtrlV()
        assertPictureAttached()
    }

    @Test fun `copied words still go into the field`() {
        copy(ClipData.newPlainText("words", "this"))
        assertEquals(TextContextMenuKeys.PasteKey, menuPaste()?.key)
        pressPaste() // Robolectric types a "v" for Ctrl+V.
        composeRule.waitForIdle()
        assertTrue(text, "this" in text)
        assertTrue(attachments.isEmpty())
    }

    @Test fun `the menu follows the clipboard each time it opens`() {
        assertEquals(null, menuPaste())
        copyPicture()
        assertEquals(PasteImageKey, menuPaste()?.key)
        copyPicture(words = "screenshot")
        assertEquals(PasteImageKey, menuPaste()?.key)
        copy(ClipData.newPlainText("words", "this"))
        assertEquals(TextContextMenuKeys.PasteKey, menuPaste()?.key)
    }

    @Test fun `a keyboard's Paste button attaches a copied picture`() {
        copyPicture()
        pressPaste()
        assertPictureAttached()
    }

    @Test fun `a keyboard may send a picture`() {
        shadowOf(app.contentResolver).registerInputStream(picture, ByteArrayInputStream(png))
        composeRule.runOnUiThread {
            val editorInfo = EditorInfo()
            val connection = view.onCreateInputConnection(editorInfo)!!
            assertEquals(listOf("image/*"), editorInfo.contentMimeTypes?.toList())
            fun send(type: String, uri: Uri = picture) =
                connection.commitContent(InputContentInfo(uri, ClipDescription("", arrayOf(type))), 0, null)
            assertFalse("only pictures are taken", send("audio/mpeg"))
            for (user in listOf("", "0@")) {
                val own = Uri.parse("content://$user${app.packageName}.fileprovider/diagnostics/log.txt")
                assertFalse("Conduit's own files are not: $own", send("image/png", own))
            }
            assertTrue(send("image/png"))
            // The connection still types.
            connection.commitText("this", 1)
        }
        composeRule.waitUntil(5_000) { attachments.isNotEmpty() }
        assertEquals(AttachmentKind.Image, attachments.single().kind)
        composeRule.waitUntil { "this" in text }
    }

    @Test fun `a picture that cannot be read says so`() {
        copy(ClipData(ClipDescription("picture", arrayOf("image/png")), ClipData.Item("no picture here")))
        pressCtrlV()
        composeRule.waitForIdle()
        assertEquals(listOf("Conduit couldn't read that image. Try copying it again."), problems)
        assertEquals("Look at ", text)
    }

    @Test fun `a picture over the attachment limit is refused`() {
        copyPicture(ByteArray(AttachmentSizeLimit.byteLimit(16).toInt() + 1))
        pressCtrlV()
        composeRule.waitUntil(5_000) { problems.isNotEmpty() }
        assertTrue(problems.single(), "larger than the 16 MB attachment limit" in problems.single())
        assertTrue(attachments.isEmpty())
    }

    @Test fun `a refused picture is still named when another one joins`() {
        val large = Uri.parse("content://test.provider/large")
        shadowOf(app.contentResolver)
            .registerInputStream(large, ByteArrayInputStream(ByteArray(AttachmentSizeLimit.byteLimit(16).toInt() + 1)))
        shadowOf(app.contentResolver).registerInputStream(picture, ByteArrayInputStream(png))
        copy(ClipData("pictures", arrayOf("image/png"), ClipData.Item(large)).apply { addItem(ClipData.Item(picture)) })
        pressCtrlV()
        composeRule.waitUntil(5_000) { attachments.isNotEmpty() && problems.isNotEmpty() }
        composeRule.waitForIdle()
        assertEquals(1, attachments.size)
        assertEquals(problems.single(), errorLine)
    }
}
