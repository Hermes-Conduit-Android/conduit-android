package app.conduit.android.ui

import app.conduit.android.data.AttachmentStaging
import app.conduit.android.data.tr
import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AddPhotoAlternate
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import app.conduit.android.phone.PhonePhotoAlbum
import app.conduit.android.ui.theme.ConduitDropdownMenu
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.compose.AsyncImage
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * One picture a viewer can show: its URL (a staged file, a data URL or the
 * dashboard's own path) and the title above it (iOS `ImageGalleryItem`,
 * ImageGalleryViewer.swift:23-52).
 */
data class Picture(val url: String, val title: String)

/**
 * The full-screen picture viewer, copied from iOS `ImageGalleryViewer`
 * (ImageGalleryViewer.swift): a chat's pictures paged left and right, closed
 * with a swipe down. Pinch and a double tap zoom; Done closes; Share offers
 * the system share sheet; Save has a menu: Save to Files writes the picture
 * where the user picks, and Save to Hermes Album (in iOS's share sheet) puts
 * it in the phone's gallery.
 *
 * @param onBytes the picture's bounded bytes, for Share and Save.
 */
@Composable
fun PictureViewer(
    pictures: List<Picture>,
    startIndex: Int,
    imageLoader: ImageLoader?,
    onBytes: suspend (String) -> ByteArray?,
    onClose: () -> Unit,
) {
    if (pictures.isEmpty()) return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val loader = imageLoader ?: SingletonImageLoader.get(context)
    val start = startIndex.coerceIn(0, pictures.lastIndex)
    val pagerState = rememberPagerState(initialPage = start, pageCount = { pictures.size })
    val current = pictures[pagerState.currentPage.coerceIn(0, pictures.lastIndex)]
    val view = LocalView.current
    fun failed(message: String) {
        Haptics.error(view)
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    }
    /** The picture for [use], or a word about why there is none. */
    fun withBytes(picture: Picture, use: suspend (bytes: ByteArray, name: String) -> Unit) {
        scope.launch {
            val bytes = PictureSharing.bytesOrNull { onBytes(picture.url) }
            if (bytes == null) failed(tr("Couldn't load this picture. Check your connection and try again."))
            else use(bytes, PictureSharing.fileName(picture.title, picture.url))
        }
    }

    fun share(picture: Picture) = withBytes(picture) { bytes, name ->
        val opened = runCatching {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = PictureSharing.mimeType(picture.url)
                putExtra(Intent.EXTRA_STREAM, PictureSharing.stage(context, bytes, name)!!)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(send, tr("Share")))
        }.isSuccess
        if (!opened) failed(tr("Couldn't open the share sheet. Try again."))
    }

    // Asks where to, and says so itself when the file can't be written.
    val files = rememberReplyFiles(Unit, "image/*") { _, _ -> false }
    fun saveToFiles(picture: Picture) = withBytes(picture) { bytes, name ->
        PictureSharing.stageFile(context, bytes, name)?.let(files.save) ?: failed(tr("Couldn't save the file. Try again."))
    }

    fun saveToAlbum(picture: Picture) = withBytes(picture) { bytes, name ->
        if (PhonePhotoAlbum.save(context, bytes, name) == null) failed(tr("Couldn't save the file. Try again."))
        else {
            Haptics.success(view)
            Toast.makeText(context, tr("Saved"), Toast.LENGTH_SHORT).show()
        }
    }
    var pendingAlbum by remember { mutableStateOf<Picture?>(null) }
    val askStorage = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val picture = pendingAlbum
        pendingAlbum = null
        if (!granted) failed(tr("Conduit can't save to the Hermes album. Allow Storage for Conduit in Settings, then try again."))
        else picture?.let(::saveToAlbum)
    }
    var saveMenuOpen by remember { mutableStateOf(false) }

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
            HorizontalPager(state = pagerState, modifier = Modifier.fillMaxSize()) { page ->
                val picture = pictures[page]
                PicturePage(
                    picture = picture,
                    imageLoader = loader,
                    onSwipeDown = onClose,
                )
            }

            // The chrome: Done, the picture's name and its place in the chat,
            // then Share and Save (iOS setUpTopBar, ImageGalleryViewer.swift:370-410).
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ViewerTextButton(text = tr("Done"), onClick = onClose)
                Column(modifier = Modifier.weight(1f).padding(horizontal = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = tr(current.title),
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (pictures.size > 1) {
                        Text(
                            text = "${pagerState.currentPage + 1} / ${pictures.size}",
                            color = Color.White.copy(alpha = 0.7f),
                            fontSize = 12.sp,
                        )
                    }
                }
                ViewerIconButton(Icons.Filled.Share, tr("Share")) { share(current) }
                Box {
                    ViewerTextButton(text = tr("Save"), opensMenu = true) { saveMenuOpen = true }
                    ConduitDropdownMenu(expanded = saveMenuOpen, onDismissRequest = { saveMenuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text(tr("Save to Hermes Album")) },
                            leadingIcon = { Icon(Icons.Filled.AddPhotoAlternate, contentDescription = null) },
                            onClick = {
                                saveMenuOpen = false
                                if (PhonePhotoAlbum.needsPermission(context)) {
                                    pendingAlbum = current
                                    askStorage.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                                } else saveToAlbum(current)
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(tr("Save to Files")) },
                            leadingIcon = { Icon(Icons.Filled.Folder, contentDescription = null) },
                            onClick = { saveMenuOpen = false; saveToFiles(current) },
                        )
                    }
                }
            }
        }
    }
}

/** One page: pinch or double-tap zoom, pan while zoomed, swipe down to close. */
@Composable
private fun PicturePage(
    picture: Picture,
    imageLoader: ImageLoader,
    onSwipeDown: () -> Unit,
) {
    var scale by remember(picture.url) { mutableFloatStateOf(1f) }
    var offset by remember(picture.url) { mutableStateOf(Offset.Zero) }
    var dragY by remember(picture.url) { mutableFloatStateOf(0f) }
    val dismissAt = 120.dp

    Box(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer { translationY = dragY }
            .pointerInput(picture.url) {
                detectVerticalDragGestures(
                    onVerticalDrag = { change, amount ->
                        if (scale <= 1f) {
                            change.consume()
                            dragY += amount
                        }
                    },
                    onDragEnd = {
                        // Down closes, as on iOS; up springs back.
                        if (dragY > dismissAt.toPx()) onSwipeDown() else dragY = 0f
                    },
                    onDragCancel = { dragY = 0f },
                )
            }
            .pointerInput(picture.url) {
                detectTapGestures(
                    onDoubleTap = {
                        if (scale > 1f) {
                            scale = 1f
                            offset = Offset.Zero
                        } else {
                            scale = 2.5f
                        }
                    },
                )
            }
            .pointerInput(picture.url) {
                // Pinch takes two fingers; one finger pans only while zoomed,
                // and otherwise is left to the pager and the swipe-down.
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    var pinch = 1f
                    do {
                        val event = awaitPointerEvent()
                        if (event.changes.any { it.isConsumed }) break
                        val pressed = event.changes.count { it.pressed }
                        when {
                            pressed >= 2 -> {
                                pinch = (pinch * event.calculateZoom()).coerceIn(1f, 4f)
                                if (pinch > 1f) {
                                    scale = pinch
                                    offset += event.calculatePan()
                                }
                                event.changes.forEach { change ->
                                    if (change.positionChanged()) change.consume()
                                }
                            }
                            pressed == 1 && scale > 1f -> {
                                offset += event.calculatePan()
                                event.changes.forEach { change ->
                                    if (change.positionChanged()) change.consume()
                                }
                            }
                        }
                    } while (event.changes.any { it.pressed })
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        AsyncImage(
            model = picture.url,
            contentDescription = picture.title,
            imageLoader = imageLoader,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationX = offset.x
                    translationY = offset.y
                },
        )
    }
}

@Composable
private fun ViewerTextButton(text: String, opensMenu: Boolean = false, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .heightIn(min = 40.dp)
            .widthIn(min = 64.dp)
            .clip(CircleShape)
            .background(Color.White.copy(alpha = 0.08f))
            .clickable(role = if (opensMenu) Role.DropdownList else Role.Button, onClick = onClick)
            .padding(start = 12.dp, end = if (opensMenu) 6.dp else 12.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = text, color = Color.White, fontSize = 14.sp, maxLines = 1)
        if (opensMenu) Icon(Icons.Filled.ArrowDropDown, contentDescription = null, tint = Color.White, modifier = Modifier.size(20.dp))
    }
}

/** A long press names the icon. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ViewerIconButton(icon: ImageVector, contentDescription: String, onClick: () -> Unit) = TooltipBox(
    positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
    tooltip = { PlainTooltip { Text(contentDescription) } },
    state = rememberTooltipState(),
) {
    Box(
        modifier = Modifier
            .size(40.dp)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = Color.White,
            modifier = Modifier.size(20.dp),
        )
    }
}

/**
 * Files the viewer shares or saves: a copy in the app's cache, handed out
 * through its FileProvider so nothing needs a storage permission.
 */
object PictureSharing {
    /** A picture's bytes, or null when they can't be fetched: a workspace or artifact picture throws when the connection fails. */
    suspend fun bytesOrNull(load: suspend () -> ByteArray?): ByteArray? = try {
        load()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    fun fileName(title: String, url: String): String {
        val clean = title.trim().takeIf { it.isNotEmpty() && it.length <= 80 && !it.contains('/') }
        val ext = extensionOf(url) ?: "jpg"
        if (clean != null) {
            val hasPictureExtension = extensionOf(clean) != null
            if (hasPictureExtension) return clean
            return "$clean.$ext"
        }
        return "Picture-${System.currentTimeMillis()}.$ext"
    }

    fun mimeType(url: String): String = when (extensionOf(url)) {
        "png" -> "image/png"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "heic", "heif" -> "image/heic"
        else -> "image/jpeg"
    }

    private fun extensionOf(value: String): String? {
        val path = value.substringBefore('?').substringBefore('#')
        val ext = path.substringAfterLast('.', "").lowercase()
        return ext.takeIf { it in setOf("jpg", "jpeg", "png", "gif", "webp", "heic", "heif") }
    }

    fun stage(context: Context, bytes: ByteArray, name: String): Uri? = try {
        stageFile(context, bytes, name)?.let { FileProvider.getUriForFile(context, context.packageName + ".fileprovider", it) }
    } catch (_: Throwable) {
        null
    }

    /** In a folder of its own, so the save picker and other apps see the picture's plain name. Swept at a later start. */
    fun stageFile(context: Context, bytes: ByteArray, name: String): File? = try {
        File(AttachmentStaging.replyFilesDirectory(context), "${UUID.randomUUID()}/${replyFileName(name)}").apply {
            parentFile!!.mkdirs()
            writeBytes(bytes)
        }
    } catch (_: Throwable) {
        null
    }
}
