package app.conduit.android.launch

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import app.conduit.android.data.AttachmentStaging
import app.conduit.android.data.MiniAppFilesScript
import app.conduit.android.data.MiniAppRecord
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import java.io.File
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
        const val MAX_CHUNK_TEXT = (MiniAppFilesScript.CHUNK_BYTES / 3 + 1) * 4
        const val CHUNK = MiniAppFilesScript.CHUNK_BYTES
        const val COPY_BUFFER = 64 * 1024
        const val STAGE_DIR = "mini-app-files"
        val MIME_TYPE = Regex("[a-z0-9.+\\-]+/[a-z0-9.+*\\-]+")
        val FILENAME = Regex("""filename\*?=(?:UTF-8'')?("([^"]*)"|([^;]*))""", RegexOption.IGNORE_CASE)
    }
}
