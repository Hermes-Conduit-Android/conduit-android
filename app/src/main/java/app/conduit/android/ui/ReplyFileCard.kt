package app.conduit.android.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.keepScreenOn
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.Player
import app.conduit.android.ConduitApp
import app.conduit.android.data.ArtifactLogic
import app.conduit.android.data.AttachmentStaging
import app.conduit.android.data.tr
import app.conduit.android.ui.theme.ConduitDropdownMenu
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What a reply's file cards need from the chat: the dashboard's download and the system's save picker. */
internal class ReplyFiles(
    val download: suspend (path: String, destination: File) -> Boolean,
    val save: (File) -> Unit,
)

/** Null where a `MEDIA:` file gets no card. */
internal val LocalReplyFiles = compositionLocalOf<ReplyFiles?> { null }

/**
 * The chat's [ReplyFiles]. The save picker belongs to the screen, not a card: its answer can come
 * after a rotation or a new process, before the card's row exists again.
 */
@Composable
internal fun rememberReplyFiles(key: Any, mimeType: String = "*/*", download: suspend (String, File) -> Boolean): ReplyFiles {
    val context = LocalContext.current.applicationContext
    val scope = (context as? ConduitApp)?.appScope ?: rememberCoroutineScope()
    var pending by rememberSaveable { mutableStateOf<String?>(null) }
    fun failed() = Toast.makeText(context, tr("Couldn't save the file. Try again."), Toast.LENGTH_LONG).show()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(mimeType)) { target ->
        val source = pending?.let(::File)
        pending = null
        if (target != null) {
            scope.launch {
                if (!saveReplyFile(context, source, target)) withContext(Dispatchers.Main) { failed() }
            }
        }
    }
    return remember(key) {
        ReplyFiles(download) { file ->
            pending = file.path
            try {
                picker.launch(file.name)
            } catch (_: ActivityNotFoundException) {
                failed()
            }
        }
    }
}

/** Copies [source] to the document the reader just made; a failure never leaves that document empty or cut short. */
internal suspend fun saveReplyFile(context: Context, source: File?, target: Uri): Boolean = withContext(Dispatchers.IO) {
    val resolver = context.contentResolver
    var writing = false
    val saved = runCatching {
        source!!.inputStream().use { input ->
            resolver.openOutputStream(target, "wt")!!.use { output ->
                writing = true
                input.copyTo(output)
            }
        }
    }.isSuccess
    if (!saved) {
        // The reader may have picked an existing document; one not written to yet keeps its content.
        runCatching {
            if (writing || resolver.openFileDescriptor(target, "r")!!.use { it.statSize } == 0L) {
                DocumentsContract.deleteDocument(resolver, target)
            }
        }
    }
    saved
}

/**
 * The name a file is shown, stored and typed by: [path]'s last part, without what could hide its real
 * extension (control and bidi characters) or outgrow the file system.
 */
internal fun replyFileName(path: String): String {
    val name = path.substringAfterLast('/').substringAfterLast('\\')
        .filterNot { it.isISOControl() || it.category in setOf(CharCategory.FORMAT, CharCategory.LINE_SEPARATOR, CharCategory.PARAGRAPH_SEPARATOR) }
        .trim().trimEnd('.', ' ')
    if (name.isEmpty()) return "file"
    val extension = name.substringAfterLast('.', "")
    val suffix = if (extension.isEmpty() || extension.toByteArray().size > 16) "" else ".$extension"
    var stem = name.removeSuffix(suffix).take(200)
    while ((stem + suffix).toByteArray().size > 200) stem = stem.dropLast(1)
    if (stem.lastOrNull()?.isHighSurrogate() == true) stem = stem.dropLast(1)
    return stem + suffix
}

internal fun replyFileMimeType(name: String): String {
    val known = ArtifactLogic.mimeType(name)
    if (known != "application/octet-stream") return known
    return MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: known
}

/**
 * A file a reply names with a `MEDIA:` tag. Nothing is fetched until a tap, which downloads it and
 * hands it to another app; a long press also offers Save to Files (iOS `GatewayMediaFileCard`).
 * It shows the file's own name, never the link's label as iOS does: `[bill.pdf](MEDIA:/x.apk)` would
 * open the installer under another name. A tap on an audio file plays it in the card instead (iOS
 * `InlineAudioClipView`), and opening it moves to the menu, which the tap shows if it can't be played.
 */
@Composable
internal fun ReplyFileCard(
    path: String,
    files: ReplyFiles,
    modifier: Modifier = Modifier,
    newPlayer: (Context) -> Player = ::newAudioPlayer,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    // Leaving the screen cancels the download, so nothing opens later.
    val scope = rememberCoroutineScope()
    val name = remember(path) { replyFileName(path) }
    val type = remember(name) { replyFileMimeType(name) }
    var busy by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    var menuOpen by remember { mutableStateOf(false) }
    // Downloaded while the app was in the background, for the next tap. Any other tap downloads
    // again: bots rewrite a file under the same path.
    var waiting by remember { mutableStateOf<File?>(null) }

    suspend fun download(): File? {
        val file = File(AttachmentStaging.replyFilesDirectory(context), "${UUID.randomUUID()}/$name")
        var downloaded = false
        try {
            downloaded = files.download(path, file).also { currentCoroutineContext().ensureActive() }
        } finally {
            if (!downloaded) file.parentFile?.deleteRecursively()
        }
        return file.takeIf { downloaded }
    }

    // Its copy is its own: the one Open hands over must outlive the card.
    val clip = if (name.substringAfterLast('.', "").lowercase() !in audioExtensions) null else {
        remember(path, files) { AudioClip(scope, { download() }, { newPlayer(context) }) { failure = it } }
    }
    if (clip != null) {
        DisposableEffect(clip) { onDispose { clip.release() } }
        LifecycleEventEffect(Lifecycle.Event.ON_STOP) { InlineAudio.pause(clip) }
    }

    fun fetch(problem: String, use: (File) -> Unit) {
        if (busy) return
        failure = null
        val ready = waiting?.takeIf { it.exists() }
        waiting = null
        if (ready != null) return use(ready)
        busy = true
        scope.launch {
            val file = try {
                download()
            } finally {
                busy = false
            }
            when {
                file == null -> failure = problem
                lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) -> use(file)
                else -> waiting = file
            }
        }
    }

    fun noApp() {
        failure = tr("No app can open this file")
        menuOpen = true
    }

    val open = {
        InlineAudio.pause(clip)
        fetch(tr("Couldn't open this file")) { file ->
            // Counts the cleanup's days from the moment another app may read it.
            file.parentFile?.setLastModified(System.currentTimeMillis())
            val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, type)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            try {
                context.startActivity(intent)
            } catch (_: ActivityNotFoundException) {
                noApp()
            } catch (_: SecurityException) {
                noApp()
            }
        }
    }
    val save = { fetch(tr("Couldn't save the file. Try again."), files.save) }

    // A failed Open or Save leaves a loaded clip playable.
    val broken = failure != null && clip?.player == null && clip?.loading == null

    Box(modifier) {
        PreviewFileCard(
            name = name,
            label = failure ?: if (clip != null || type.startsWith("audio/")) tr("Audio") else tr("File"),
            failed = failure != null,
            busy = busy,
            leading = if (clip == null) null else {
                { AudioButton(clip, name) }
            },
            detail = if (clip == null || clip.duration == 0L || failure != null) null else {
                { AudioPosition(clip) }
            },
            modifier = (if (clip?.playing == true) Modifier.keepScreenOn() else Modifier)
                .combinedClickable(
                    onClickLabel = if (broken) null else clip?.action,
                    onClick = { if (clip == null) open() else if (broken) menuOpen = true else clip.toggle() },
                    onLongClick = {
                        Haptics.longPress(view)
                        menuOpen = true
                    },
                )
                .semantics {
                    customActions = listOfNotNull(
                        clip?.let { CustomAccessibilityAction(tr("Open")) { open(); true } },
                        CustomAccessibilityAction(tr("Save to Files")) { save(); true },
                    )
                },
        )
        ConduitDropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            DropdownMenuItem(text = { Text(tr("Open")) }, onClick = { menuOpen = false; open() })
            DropdownMenuItem(text = { Text(tr("Save to Files")) }, onClick = { menuOpen = false; save() })
        }
    }
}
