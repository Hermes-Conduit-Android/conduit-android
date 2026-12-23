package app.conduit.android.ui

import android.content.ClipboardManager
import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.view.inputmethod.InputConnectionWrapper
import android.view.inputmethod.InputContentInfo
import androidx.compose.foundation.text.contextmenu.builder.item
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuKeys
import androidx.compose.foundation.text.contextmenu.modifier.appendTextContextMenuComponents
import androidx.compose.foundation.text.contextmenu.modifier.filterTextContextMenuComponents
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.res.stringResource
import app.conduit.android.data.tr

private const val IMAGE_TYPES = "image/*"

/** The menu's Paste while a picture is on the clipboard; the field's own Paste only knows text. */
internal data object PasteImageKey

/** The keys a text field pastes on. A keyboard app's Paste button arrives as [Key.Paste]. */
private fun KeyEvent.isPaste(): Boolean = type == KeyEventType.KeyDown && when (key) {
    Key.Paste -> true
    Key.V -> isCtrlPressed
    Key.Insert -> isShiftPressed
    else -> false
}

/**
 * A keyboard may name a file it can't read itself, and Conduit would then read it with its own
 * rights, so its own files are refused. ("0@" before the name is a user id Android skips.)
 */
private fun Context.takesFromKeyboard(uri: Uri): Boolean = uri.scheme == ContentResolver.SCHEME_CONTENT &&
    uri.authority?.substringAfterLast('@') != "$packageName.fileprovider"

/**
 * Lets a text field take pictures: Paste in its menu, the paste keys, and the ones a keyboard app
 * sends (its clipboard, a fresh screenshot, a GIF). Port of the picture half of iOS
 * `ImagePasteTextView`; as there, a picture wins over text copied with it.
 *
 * Compose's `Modifier.contentReceiver` does this for `TextFieldState` fields only, and the
 * composer's is a `TextFieldValue` one.
 *
 * @param onImages takes the pictures, and what to call once they are read: a keyboard lends its
 *   picture until then.
 * @param field the field, which must apply the given modifier.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun ImagePasteField(
    onImages: (images: List<Uri>, onRead: () -> Unit) -> Unit,
    onProblem: (String) -> Unit,
    field: @Composable (Modifier) -> Unit,
) {
    val context = LocalContext.current
    val clipboard = remember(context) { context.getSystemService(ClipboardManager::class.java) }
    val pasteLabel = stringResource(android.R.string.paste)
    val focusManager = LocalFocusManager.current
    val fieldFocus = remember { FocusRequester() }
    val takeImages by rememberUpdatedState(onImages)
    val reportProblem by rememberUpdatedState(onProblem)

    // A state, because Compose keeps the menu it built until a state it read changes. Android
    // reports no clipboard changes to an app in the background, so it is read again on return.
    var holdsImage by remember { mutableStateOf(false) }
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    DisposableEffect(clipboard, windowFocused) {
        // The description only: reading the clip makes Android say "Conduit pasted from …".
        val listener = ClipboardManager.OnPrimaryClipChangedListener {
            holdsImage = clipboard.primaryClipDescription?.hasMimeType(IMAGE_TYPES) == true
        }
        listener.onPrimaryClipChanged()
        clipboard.addPrimaryClipChangedListener(listener)
        onDispose { clipboard.removePrimaryClipChangedListener(listener) }
    }

    fun pasteImages() {
        // Android 11 and older throw here once the app that copied the picture can't share it anymore.
        val clip = runCatching { clipboard.primaryClip }.getOrNull()
        val images = clip?.run { (0 until itemCount).mapNotNull { getItemAt(it).uri } }.orEmpty()
            .filter { it.scheme == ContentResolver.SCHEME_CONTENT }
        if (images.isEmpty()) {
            reportProblem(tr("Conduit couldn't read that image. Try copying it again."))
        } else {
            takeImages(images) {}
        }
    }

    val keyboardImages = remember {
        PlatformTextInputInterceptor { request, session ->
            session.startInputMethod { editorInfo ->
                val connection = request.createInputConnection(editorInfo)
                editorInfo.contentMimeTypes = arrayOf(IMAGE_TYPES)
                object : InputConnectionWrapper(connection, false) {
                    override fun commitContent(image: InputContentInfo, flags: Int, opts: Bundle?): Boolean {
                        val readable = image.description.hasMimeType(IMAGE_TYPES) &&
                            context.takesFromKeyboard(image.contentUri) &&
                            runCatching { image.requestPermission() }.isSuccess
                        if (readable) takeImages(listOf(image.contentUri), image::releasePermission)
                        return readable
                    }
                }
            }
        }
    }

    InterceptPlatformTextInput(keyboardImages) {
        field(
            Modifier
                .focusRequester(fieldFocus)
                .onPreviewKeyEvent { event ->
                    val isPicture = holdsImage && event.isPaste()
                    if (isPicture) pasteImages()
                    isPicture
                }
                .filterTextContextMenuComponents { it.key != TextContextMenuKeys.PasteKey || !holdsImage }
                .appendTextContextMenuComponents {
                    if (holdsImage) {
                        item(PasteImageKey, pasteLabel) {
                            close()
                            pasteImages()
                            // Compose opens its menu again unless the text changed or focus left.
                            focusManager.clearFocus()
                            fieldFocus.requestFocus()
                        }
                    }
                },
        )
    }
}
