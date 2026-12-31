package app.conduit.android.launch

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import app.conduit.android.data.AttachmentStaging
import app.conduit.android.data.MiniAppFeature
import app.conduit.android.data.MiniAppFilesScript
import app.conduit.android.data.MiniAppRecord
import app.conduit.android.data.MiniAppStore
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject

/**
 * Files for one open mini app, from the page's `hermes.files`, `navigator.share`
 * and `hermes.shared()`. Saving and sharing stream a Blob from the page in
 * chunks into a file the user chose with Android's "Save to" picker, or a
 * staged copy for the share sheet, so a large file is never held in memory.
 * What was shared to the app is read back the same way.
 *
 * Android's pickers and share sheet ask the user each time, so none of this
 * has a permission of its own; the app must be open on screen, still saved as
 * the instance the page loaded, and its dashboard not behind App Lock.
 */
internal class MiniAppFiles(private val activity: Activity, private val loaded: MiniAppRecord, private val blocked: () -> String?) {
    /** A file the page is writing: into the user's chosen document, or a staged copy for sharing. */
    private class Sink(val name: String, val type: String, val output: OutputStream, val staged: File?) {
        var written = 0L
    }

    /** A file the page is reading, such as one another app shared in. */
    private class Source(val token: String, val input: InputStream, val name: String, val type: String, val size: Long)

    private class Staged(val file: File, val type: String)

    /** A "Save to" or download waiting for the user to pick where. */
    private class Pending(val call: String, val name: String, val type: String, val reply: (JSONObject) -> Unit, val url: String?)

    private val sinks = LinkedHashMap<String, Sink>()
    private val staged = LinkedHashMap<String, Staged>()
    private val sources = LinkedHashMap<String, Source>()
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "mini-app-files").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())
    private var pending: Pending? = null
    private var sharedReady = false
    private var shared: JSONObject? = null

    /** Staged copies live under this app instance's own folder, so one app's reload never deletes another's. */
    private val stagingRoot: File get() = File(File(activity.cacheDir, STAGE_DIR), "${loaded.id}-${loaded.instance}")

    /** One `{id, file, ...}` message from the page. */
    fun receive(message: JSONObject, reply: (JSONObject) -> Unit) {
        val call = message.optString("id")
        blocked()?.let { return decline(call, reply, it) }
        when (message.optString("file")) {
            "save" -> pickTarget(call, message.optString("name"), message.optString("type"), reply)
            "stage" -> startStage(call, message, reply)
            "write" -> write(call, message, reply)
            "close" -> closeWrite(call, message, reply)
            "abort" -> abort(call, message, reply)
            "share" -> share(call, message, reply)
            "read" -> read(call, message, reply)
            "closeRead" -> closeRead(call, message, reply)
            "openFile" -> openFile(call, message, reply)
            "openWrite" -> openWrite(call, message, reply)
            "list" -> list(call, message, reply)
            "remove" -> remove(call, message, reply)
        }
    }

    /** The page asked WebView to download [url] (`<a download>` without the shim, or a redirect). */
    fun onDownload(url: String, contentDisposition: String?, mimeType: String?) {
        // Only http(s): blob: and data: links are saved by the page's own script, since WebView can't fetch them here.
        if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) return
        blocked()?.let { toast(it); return }
        if (pending != null) return toast(tr("Finish saving the other file first"))
        val name = fileName(dispositionName(contentDisposition) ?: urlName(url))
        // Where the user picks; the yes or no comes back to [onSaveResult].
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType(mimeOf(mimeType))
            .putExtra(Intent.EXTRA_TITLE, name)
        pending = Pending(call = "", name = name, type = mimeOf(mimeType), reply = {}, url = url)
        try {
            @Suppress("DEPRECATION")
            activity.startActivityForResult(intent, REQUEST_SAVE)
        } catch (_: ActivityNotFoundException) {
            pending = null
            toast(tr("No app can save files."))
        }
    }

    /** The user answered the "Save to" picker. */
    fun onSaveResult(resultCode: Int, data: Intent?) {
        val save = pending ?: return
        pending = null
        val uri = data?.data
        if (resultCode != Activity.RESULT_OK || uri == null) {
            if (save.url != null) toast(tr("Save cancelled")) else decline(save.call, save.reply, tr("Save cancelled"))
            return
        }
        if (save.url != null) return download(save.url, uri, save.name)
        val output = openOutput(uri)
        if (output == null) return decline(save.call, save.reply, tr("Couldn't save the file. Try another place."))
        val token = newToken()
        sinks[token] = Sink(save.name, save.type, output, staged = null)
        save.reply(JSONObject().put("id", save.call).put("ok", true).put("value", JSONObject().put("token", token).put("name", save.name)))
    }

    /**
     * What another app shared to this mini app, as the page sees it: the text
     * and one token per file. Null when the app wasn't opened from a share.
     * Built once and kept until the page loads again, so its files stay open.
     */
    fun sharedPayload(text: String?, uris: List<Uri>): JSONObject? {
        if (sharedReady) return shared
        sharedReady = true
        val files = JSONArray()
        for (uri in uris) {
            if (sources.size >= MAX_SOURCES) break
            val source = openSource(uri) ?: continue
            sources[source.token] = source
            files.put(
                JSONObject().put("name", source.name).put("type", source.type).put("size", source.size).put("token", source.token),
            )
        }
        val words = text?.takeIf { it.isNotEmpty() }
        shared = if (words == null && files.length() == 0) null
        else JSONObject().put("text", words ?: JSONObject.NULL).put("files", files)
        return shared
    }

    /** The page loaded again or closed: every open file ends and staged copies go. */
    fun close() {
        pending = null
        closeAll()
    }

    /** The page loaded again: as [close], but a new page may ask again what was shared. */
    fun reset() {
        pending = null
        closeAll()
        sharedReady = false
        shared = null
    }

    private fun closeAll() {
        sinks.values.forEach { runCatching { it.output.close() } }
        sinks.clear()
        sources.values.forEach { runCatching { it.input.close() } }
        sources.clear()
        staged.clear()
        runCatching { stagingRoot.deleteRecursively() }
    }

    /** Asks where to save [rawName] (a file name, never a path), then answers with its token. */
    private fun pickTarget(call: String, rawName: String, rawType: String, reply: (JSONObject) -> Unit) {
        if (pending != null) return decline(call, reply, tr("Finish saving the other file first"))
        val name = fileName(rawName)
        val type = typeFor(rawType, name)
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType(type)
            .putExtra(Intent.EXTRA_TITLE, name)
        pending = Pending(call, name, type, reply, url = null)
        try {
            @Suppress("DEPRECATION")
            activity.startActivityForResult(intent, REQUEST_SAVE)
        } catch (_: ActivityNotFoundException) {
            pending = null
            decline(call, reply, tr("No app can save files."))
        }
    }

    /** A staged copy for the share sheet, in the app's own cache. */
    private fun startStage(call: String, message: JSONObject, reply: (JSONObject) -> Unit) {
        val name = fileName(message.optString("name"))
        val token = newToken()
        val file = File(File(stagingRoot, token), name)
        val output = try {
            file.parentFile?.mkdirs()
            file.outputStream()
        } catch (_: IOException) {
            null
        }
        if (output == null) {
            runCatching { file.parentFile?.deleteRecursively() }
            return decline(call, reply, tr("There isn't enough space to share that file."))
        }
        sinks[token] = Sink(name, typeFor(message.optString("type"), name), output, staged = file)
        reply(JSONObject().put("id", call).put("ok", true).put("value", JSONObject().put("token", token).put("name", name)))
    }

    private fun write(call: String, message: JSONObject, reply: (JSONObject) -> Unit) {
        val token = message.optString("token")
        val sink = sinks[token] ?: return decline(call, reply, tr("That save has ended. Try again."))
        val raw = message.optString("data")
        val bytes = if (raw.length > MAX_CHUNK_TEXT) null else runCatching { Base64.getDecoder().decode(raw) }.getOrNull()
        if (bytes == null || bytes.size > MiniAppFilesScript.CHUNK_BYTES || message.optLong("offset", -1) != sink.written) {
            abortSink(token)
            return decline(call, reply, tr("That file couldn't be saved. Try again."))
        }
        try {
            sink.output.write(bytes)
            sink.written += bytes.size
        } catch (_: IOException) {
            abortSink(token)
            return decline(call, reply, tr("That file couldn't be saved. Try again."))
        }
        reply(JSONObject().put("id", call).put("ok", true))
    }

    private fun closeWrite(call: String, message: JSONObject, reply: (JSONObject) -> Unit) {
        val token = message.optString("token")
        val sink = sinks.remove(token) ?: return decline(call, reply, tr("That save has ended. Try again."))
        val closed = runCatching { sink.output.close() }.isSuccess
        if (!closed) {
            sink.staged?.let { f -> runCatching { f.delete() }; runCatching { f.parentFile?.delete() } }
            return decline(call, reply, tr("That file couldn't be saved. Try again."))
        }
        val value = JSONObject().put("name", sink.name).put("size", sink.written)
        if (sink.staged != null) {
            staged[token] = Staged(sink.staged, sink.type)
            value.put("token", token)
        }
        reply(JSONObject().put("id", call).put("ok", true).put("value", value))
    }

    private fun abort(call: String, message: JSONObject, reply: (JSONObject) -> Unit) {
        abortSink(message.optString("token"))
        reply(JSONObject().put("id", call).put("ok", true))
    }

    private fun abortSink(token: String) {
        val sink = sinks.remove(token) ?: return
        runCatching { sink.output.close() }
        sink.staged?.let { f -> runCatching { f.delete() }; runCatching { f.parentFile?.delete() } }
    }

    /** Opens Android's share sheet with the page's text and its staged files. */
    private fun share(call: String, message: JSONObject, reply: (JSONObject) -> Unit) {
        val tokens = message.optJSONArray("files")?.let { a -> List(a.length()) { a.optString(it) } }.orEmpty()
        val files = tokens.map { staged[it] }
        if (files.any { it == null }) return decline(call, reply, tr("That file is no longer there. Share it again."))
        val ready = files.filterNotNull()
        val uris = ready.map { AttachmentStaging.contentUri(activity, it.file) }
        val text = message.optString("text").takeIf { it.isNotEmpty() }
        val title = message.optString("title").takeIf { it.isNotEmpty() }
        val shared = Intent(if (uris.size > 1) Intent.ACTION_SEND_MULTIPLE else Intent.ACTION_SEND).apply {
            type = when {
                ready.isEmpty() -> "text/plain"
                ready.map { it.type }.distinct().size == 1 -> ready.first().type
                else -> "*/*"
            }
            if (text != null) putExtra(Intent.EXTRA_TEXT, text)
            if (title != null) putExtra(Intent.EXTRA_SUBJECT, title)
            when {
                uris.size == 1 -> putExtra(Intent.EXTRA_STREAM, uris.first())
                uris.size > 1 -> putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
            }
            if (uris.isNotEmpty()) {
                clipData = ClipData.newUri(activity.contentResolver, "", uris.first()).apply {
                    uris.drop(1).forEach { addItem(ClipData.Item(it)) }
                }
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        val chooser = Intent.createChooser(shared, null).apply {
            if (shared.clipData != null) {
                clipData = shared.clipData
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        try {
            activity.startActivity(chooser)
        } catch (_: ActivityNotFoundException) {
            return decline(call, reply, tr("No app can share that."))
        }
        reply(JSONObject().put("id", call).put("ok", true))
    }

    private fun read(call: String, message: JSONObject, reply: (JSONObject) -> Unit) {
        val token = message.optString("token")
        val source = sources[token] ?: return decline(call, reply, tr("That file is no longer there."))
        val size = message.optLong("size", CHUNK.toLong()).coerceIn(1L, CHUNK.toLong()).toInt()
        val buffer = ByteArray(size)
        val count = try {
            var n = 0
            while (n < size) {
                val read = source.input.read(buffer, n, size - n)
                if (read < 0) break
                n += read
            }
            n
        } catch (_: IOException) {
            closeSource(token)
            return decline(call, reply, tr("That file couldn't be read."))
        }
        val value = JSONObject()
        if (count <= 0) {
            value.put("data", "").put("eof", true)
        } else {
            value.put("data", Base64.getEncoder().encodeToString(buffer.copyOf(count))).put("eof", count < size)
        }
        reply(JSONObject().put("id", call).put("ok", true).put("value", value))
    }

    private fun closeRead(call: String, message: JSONObject, reply: (JSONObject) -> Unit) {
        closeSource(message.optString("token"))
        reply(JSONObject().put("id", call).put("ok", true))
    }

    private fun closeSource(token: String) {
        sources.remove(token)?.let { runCatching { it.input.close() } }
    }

    // ---- Photos, video and music; a folder the user picked; all files ----

    private val resolver get() = activity.contentResolver

    /** The user's stored answer for [feature] on this instance, or null. */
    private fun allowed(feature: MiniAppFeature): Boolean? =
        MiniAppStore.get(activity, loaded.id)?.takeIf { it.instance == loaded.instance }?.permissions?.get(feature.id)

    private fun notAllowed() = tr("This app isn't allowed to do that. You can allow it in Settings > Mini apps.")

    private fun granted(permission: String) = activity.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun mediaGranted(): Boolean =
        if (Build.VERSION.SDK_INT >= 33) {
            listOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_AUDIO).any(::granted)
        } else {
            granted(Manifest.permission.READ_EXTERNAL_STORAGE)
        }

    /**
     * Why files of [kind] may not be used now, or null. Each kind has its own
     * yes, and Android's own grant is checked again here, so turning either off
     * stops it at once.
     */
    private fun kindBlocked(kind: String): String? = when (kind) {
        "folder" -> if (allowed(MiniAppFeature.FOLDER) == true) null else notAllowed()
        "all" -> when {
            allowed(MiniAppFeature.ALL_FILES) != true -> notAllowed()
            Build.VERSION.SDK_INT >= 30 && !MiniAppDevice.allFilesAllowed() ->
                tr("Turn on all files access for Conduit in Settings, then try again")
            Build.VERSION.SDK_INT == 29 -> tr("Android 10 doesn't let an app use all your files. Choose a folder instead.")
            Build.VERSION.SDK_INT < 30 && !granted(Manifest.permission.WRITE_EXTERNAL_STORAGE) ->
                tr("Conduit needs access to your files for this. You can allow it in Settings.")
            else -> null
        }
        "media" -> when {
            allowed(MiniAppFeature.MEDIA) != true -> notAllowed()
            mediaGranted() -> null
            else -> tr("Conduit needs access to your photos, video and music for this. You can allow it in Settings.")
        }
        else -> tr("That kind of file can't be opened here")
    }

    /** Photos, video or music the app may see, newest first, capped. */
    fun mediaItems(kind: String): JSONArray {
        val out = JSONArray()
        val want = kind.takeIf { it == "images" || it == "video" || it == "audio" } ?: "all"
        if (want == "images" || want == "all") queryMedia(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "images", out, MAX_MEDIA)
        if (want == "video" || want == "all") queryMedia(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "video", out, MAX_MEDIA)
        if (want == "audio" || want == "all") queryMedia(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, "audio", out, MAX_MEDIA)
        return out
    }

    private fun queryMedia(uri: Uri, prefix: String, out: JSONArray, limit: Int) {
        val cursor = runCatching {
            resolver.query(uri, MEDIA_COLUMNS, null, null, "${MediaStore.MediaColumns.DATE_ADDED} DESC")
        }.getOrNull() ?: return
        collectMedia(cursor, prefix, out, limit)
    }

    private fun mediaUri(ref: String): Uri? {
        val (prefix, id) = ref.split(':', limit = 2).takeIf { it.size == 2 } ?: return null
        val base = when (prefix) {
            "images" -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            "video" -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            "audio" -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            else -> return null
        }
        return id.toLongOrNull()?.let { ContentUris.withAppendedId(base, it) }
    }

    private fun openFile(call: String, message: JSONObject, reply: (JSONObject) -> Unit) {
        val kind = message.optString("kind")
        kindBlocked(kind)?.let { return decline(call, reply, it) }
        if (sources.size >= MAX_SOURCES) return decline(call, reply, tr("Too many files are open. Try again."))
        val ref = message.optString("ref")
        val value: JSONObject? = when (kind) {
            "media" -> mediaUri(ref)?.let { uri -> openSource(uri)?.let(::register) }
            "folder" -> folderOpen(ref)
            "all" -> allOpen(ref)
            else -> null
        }
        if (value == null) decline(call, reply, tr("That file is no longer there."))
        else reply(JSONObject().put("id", call).put("ok", true).put("value", value))
    }

    private fun openWrite(call: String, message: JSONObject, reply: (JSONObject) -> Unit) {
        val kind = message.optString("kind")
        kindBlocked(kind)?.let { return decline(call, reply, it) }
        var parts = pathParts(message.optString("ref")) ?: return decline(call, reply, tr("That path isn't allowed"))
        if (parts.isEmpty()) parts = listOf(fileName(message.optString("name")))
        val name = parts.last()
        val type = typeFor(message.optString("type"), name)
        val output: OutputStream? = when (kind) {
            "all" -> allWrite(parts)
            "folder" -> folderWrite(parts, type)
            else -> null
        }
        if (output == null) return decline(call, reply, tr("That file couldn't be saved. Try another place."))
        val token = newToken()
        sinks[token] = Sink(name, type, output, staged = null)
        reply(JSONObject().put("id", call).put("ok", true).put("value", JSONObject().put("token", token).put("name", name)))
    }

    private fun list(call: String, message: JSONObject, reply: (JSONObject) -> Unit) {
        val kind = message.optString("kind")
        kindBlocked(kind)?.let { return decline(call, reply, it) }
        val parts = pathParts(message.optString("path")) ?: return decline(call, reply, tr("That path isn't allowed"))
        val items = when (kind) {
            "all" -> allList(parts)
            "folder" -> folderList(parts)
            else -> null
        }
        if (items == null) decline(call, reply, tr("That folder isn't there."))
        else reply(JSONObject().put("id", call).put("ok", true).put("value", JSONObject().put("items", items)))
    }

    private fun remove(call: String, message: JSONObject, reply: (JSONObject) -> Unit) {
        val kind = message.optString("kind")
        kindBlocked(kind)?.let { return decline(call, reply, it) }
        val parts = pathParts(message.optString("ref"))?.takeIf { it.isNotEmpty() }
            ?: return decline(call, reply, tr("That path isn't allowed"))
        val done = when (kind) {
            "all" -> resolve(parts)?.takeIf { it.exists() }?.delete() == true
            "folder" -> folderRemove(parts)
            else -> false
        }
        if (done) reply(JSONObject().put("id", call).put("ok", true))
        else decline(call, reply, tr("That file couldn't be deleted."))
    }

    /** A relative path as segments, or null for anything that climbs out of the folder. */
    private fun pathParts(raw: String): List<String>? =
        raw.split('/').map { it.trim() }.filter { it.isNotEmpty() }
            .takeIf { parts -> parts.none { it == "." || it == ".." || it.any(Char::isISOControl) } }

    // All files: shared storage through java.io, once Android 11+ allows it.

    private fun allRoot(): File? {
        val root = sharedRoot ?: Environment.getExternalStorageDirectory() ?: return null
        return root
    }

    private fun resolve(parts: List<String>): File? {
        val root = allRoot() ?: return null
        var file = root
        for (part in parts) file = File(file, part)
        val base = runCatching { root.canonicalPath }.getOrNull() ?: return null
        val full = runCatching { file.canonicalPath }.getOrNull() ?: return null
        return if (full == base || full.startsWith(base + File.separator)) File(full) else null
    }

    private fun allList(parts: List<String>): JSONArray? {
        val dir = resolve(parts) ?: return null
        if (!dir.isDirectory) return null
        val children = dir.listFiles() ?: return null
        val out = JSONArray()
        children.sortedWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase(Locale.ROOT) })).take(MAX_LIST).forEach { f ->
            val isDir = f.isDirectory
            out.put(
                JSONObject().put("name", f.name).put("dir", isDir).put("size", if (isDir) 0L else f.length())
                    .put("type", if (isDir) DocumentsContract.Document.MIME_TYPE_DIR else typeFor(null, f.name)),
            )
        }
        return out
    }

    private fun allOpen(ref: String): JSONObject? {
        val parts = pathParts(ref)?.takeIf { it.isNotEmpty() } ?: return null
        val file = resolve(parts) ?: return null
        if (!file.isFile) return null
        val input = runCatching { FileInputStream(file) }.getOrNull() ?: return null
        return register(Source("r" + newToken(), input, fileName(file.name), typeFor(null, file.name), file.length()))
    }

    private fun allWrite(parts: List<String>): OutputStream? {
        return try {
            val file = resolve(parts) ?: return null
            if (file.isDirectory) return null
            file.parentFile?.mkdirs()
            FileOutputStream(file)
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    // A folder the user picked: Android's document tree through DocumentsContract.

    private fun tree(): Uri? =
        MiniAppStore.get(activity, loaded.id)?.takeIf { it.instance == loaded.instance }?.folder?.takeIf { it.isNotEmpty() }?.let(Uri::parse)

    /** The display name of a picked folder, or null when its grant is gone. */
    fun folderName(tree: Uri): String? = try {
        val doc = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        var name: String? = null
        resolver.query(doc, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) name = c.getString(0)
        }
        name ?: "Folder"
    } catch (_: SecurityException) {
        null
    } catch (_: Exception) {
        "Folder"
    }

    private class Doc(val id: String, val name: String, val mime: String, val size: Long) {
        val dir: Boolean get() = mime == DocumentsContract.Document.MIME_TYPE_DIR
    }

    private fun children(tree: Uri, parentDoc: String): List<Doc>? {
        return try {
            val out = ArrayList<Doc>()
            val columns = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
            )
            val cursor = resolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentDoc), columns, null, null, null)
            if (cursor == null) return null
            cursor.use { c ->
                while (c.moveToNext()) {
                    out += Doc(c.getString(0) ?: continue, c.getString(1) ?: "", c.getString(2) ?: "", if (c.isNull(3)) 0L else c.getLong(3))
                }
            }
            out.sortedWith(compareBy<Doc>({ !it.dir }, { it.name.lowercase(Locale.ROOT) }))
        } catch (_: SecurityException) {
            forgetFolder()
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun docAt(tree: Uri, parts: List<String>): Doc? {
        var id = DocumentsContract.getTreeDocumentId(tree)
        var current: Doc? = null
        for (part in parts) {
            val found = children(tree, id)?.firstOrNull { it.name == part } ?: return null
            id = found.id
            current = found
        }
        if (current != null) return current
        // The root itself: find out whether it is a folder the user can write into.
        var mime = DocumentsContract.Document.MIME_TYPE_DIR
        var size = 0L
        runCatching {
            resolver.query(
                DocumentsContract.buildDocumentUriUsingTree(tree, id),
                arrayOf(DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE),
                null, null, null,
            )?.use { c ->
                if (c.moveToFirst()) {
                    c.getString(0)?.let { mime = it }
                    if (!c.isNull(1)) size = c.getLong(1)
                }
            }
        }
        return Doc(id, "Folder", mime, size)
    }

    private fun folderList(parts: List<String>): JSONArray? {
        val tree = tree() ?: return null
        val doc = docAt(tree, parts) ?: return null
        if (!doc.dir) return null
        val children = children(tree, doc.id) ?: return null
        val out = JSONArray()
        children.take(MAX_LIST).forEach { d ->
            out.put(JSONObject().put("name", d.name).put("dir", d.dir).put("size", d.size).put("type", d.mime))
        }
        return out
    }

    private fun folderOpen(ref: String): JSONObject? {
        val tree = tree() ?: return null
        val parts = pathParts(ref)?.takeIf { it.isNotEmpty() } ?: return null
        val doc = docAt(tree, parts) ?: return null
        if (doc.dir) return null
        return openSource(DocumentsContract.buildDocumentUriUsingTree(tree, doc.id))?.let(::register)
    }

    private fun folderWrite(parts: List<String>, type: String): OutputStream? {
        val tree = tree() ?: return null
        return try {
            val parent = docAt(tree, parts.dropLast(1)) ?: return null
            if (!parent.dir) return null
            val name = parts.last()
            val existing = children(tree, parent.id)?.firstOrNull { it.name == name }
            val uri = if (existing != null) {
                if (existing.dir) return null
                DocumentsContract.buildDocumentUriUsingTree(tree, existing.id)
            } else {
                DocumentsContract.createDocument(
                    resolver,
                    DocumentsContract.buildDocumentUriUsingTree(tree, parent.id),
                    type,
                    name,
                ) ?: return null
            }
            resolver.openOutputStream(uri, "w")
        } catch (_: SecurityException) {
            forgetFolder()
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun folderRemove(parts: List<String>): Boolean {
        val tree = tree() ?: return false
        return try {
            val doc = docAt(tree, parts) ?: return false
            DocumentsContract.deleteDocument(resolver, DocumentsContract.buildDocumentUriUsingTree(tree, doc.id))
        } catch (_: SecurityException) {
            forgetFolder()
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun forgetFolder() {
        runCatching { MiniAppStore.setFolder(activity, loaded.id, loaded.instance, "") }
    }

    private fun register(source: Source): JSONObject {
        sources[source.token] = source
        return JSONObject().put("token", source.token).put("name", source.name).put("type", source.type).put("size", source.size)
    }

    private fun openSource(uri: Uri): Source? {
        if (uri.scheme != "content") return null
        val resolver = activity.contentResolver
        var name = "file"
        var size = -1L
        runCatching {
            resolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIndex >= 0) cursor.getString(nameIndex)?.let { name = it }
                    val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) size = cursor.getLong(sizeIndex)
                }
            }
        }
        val type = runCatching { resolver.getType(uri) }.getOrNull()?.takeIf { it.contains('/') } ?: "application/octet-stream"
        val input = runCatching { resolver.openInputStream(uri) }.getOrNull() ?: return null
        return Source("r" + newToken(), input, fileName(name), type, size)
    }

    private fun download(url: String, uri: Uri, name: String) {
        io.execute {
            val ok = try {
                val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 15_000
                    readTimeout = 30_000
                }
                try {
                    if (connection.responseCode !in 200..299) throw IOException("HTTP ${connection.responseCode}")
                    val output = openOutput(uri) ?: throw IOException("No output stream")
                    connection.inputStream.use { input ->
                        output.use { out -> input.copyTo(out, COPY_BUFFER) }
                    }
                    true
                } finally {
                    connection.disconnect()
                }
            } catch (_: Exception) {
                runCatching { activity.contentResolver.delete(uri, null, null) }
                false
            }
            main.post {
                if (activity.isDestroyed) return@post
                if (ok) toast(trf("Saved %s", name)) else toast(tr("Couldn't save that file."))
            }
        }
    }

    private fun openOutput(uri: Uri): OutputStream? =
        runCatching { activity.contentResolver.openOutputStream(uri, "w") }.getOrNull()

    private fun decline(call: String, reply: (JSONObject) -> Unit, text: String) {
        reply(JSONObject().put("id", call).put("ok", false).put("text", text))
    }

    private fun toast(text: String) {
        if (!activity.isDestroyed) android.widget.Toast.makeText(activity, text, android.widget.Toast.LENGTH_LONG).show()
    }

    private fun newToken(): String = UUID.randomUUID().toString().replace("-", "").take(16)

    /** A display name: no folder, no control characters, short enough for any file manager. */
    private fun fileName(raw: String): String {
        val leaf = raw.trim().substringAfterLast('/').substringAfterLast('\\')
        val clean = leaf.filter { !it.isISOControl() && it != '"' && it != '<' && it != '>' && it != ':' && it != '|' && it != '?' && it != '*' }
        return clean.trim().trimEnd('.').take(MAX_NAME).ifEmpty { "file" }
    }

    private fun mimeOf(raw: String?): String =
        raw?.trim()?.lowercase(Locale.ROOT)?.takeIf { MIME_TYPE.matches(it) && !it.contains('*') } ?: "application/octet-stream"

    private fun typeFor(raw: String?, name: String): String =
        raw?.trim()?.lowercase(Locale.ROOT)?.takeIf { MIME_TYPE.matches(it) && !it.contains('*') }
            ?: runCatching { java.net.URLConnection.guessContentTypeFromName(name) }.getOrNull()
            ?: "application/octet-stream"

    private fun dispositionName(header: String?): String? {
        if (header == null) return null
        val match = FILENAME.find(header) ?: return null
        val value = (match.groupValues[2].ifEmpty { match.groupValues[3] }).trim()
        return runCatching { Uri.decode(value) }.getOrDefault(value).takeIf { it.isNotBlank() }
    }

    private fun urlName(url: String): String =
        runCatching { Uri.parse(url).lastPathSegment }.getOrNull()?.takeIf { it.isNotBlank() } ?: "download"

    companion object {
        const val REQUEST_SAVE = 5
        private const val MAX_SOURCES = 8
        const val MAX_NAME = 120
        private const val MAX_MEDIA = 600
        private const val MAX_LIST = 500
        const val MAX_CHUNK_TEXT = (MiniAppFilesScript.CHUNK_BYTES / 3 + 1) * 4
        const val CHUNK = MiniAppFilesScript.CHUNK_BYTES
        const val COPY_BUFFER = 64 * 1024
        const val STAGE_DIR = "mini-app-files"
        val MIME_TYPE = Regex("[a-z0-9.+\\-]+/[a-z0-9.+*\\-]+")
        val FILENAME = Regex("""filename\*?=(?:UTF-8'')?("([^"]*)"|([^;]*))""", RegexOption.IGNORE_CASE)
        private val MEDIA_COLUMNS = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_ADDED,
        )

        /** Where "all files" starts: shared storage. Replaceable in tests. */
        @Volatile
        internal var sharedRoot: File? = null

        /** Reads media rows, newest first, into [out] with ids prefixed by their collection. */
        internal fun collectMedia(cursor: Cursor, prefix: String, out: JSONArray, limit: Int): Int {
            var added = 0
            cursor.use {
                while (added < limit && it.moveToNext()) {
                    val name = it.getString(1) ?: continue
                    out.put(
                        JSONObject().put("id", "$prefix:${it.getLong(0)}").put("name", name)
                            .put("type", it.getString(2) ?: "").put("size", it.getLong(3)).put("date", it.getLong(4)),
                    )
                    added++
                }
            }
            return added
        }
    }
}
