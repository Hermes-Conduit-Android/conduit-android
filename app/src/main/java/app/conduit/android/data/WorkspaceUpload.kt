package app.conduit.android.data

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okio.BufferedSink
import okio.ByteString.Companion.encodeUtf8
import okio.buffer
import okio.source
import java.io.File
import java.io.InputStream

/** A file the system's picker gave, as its provider describes it. Both [name] and [size] may be missing or wrong. */
class PickedFile(val name: String?, val size: Long?, private val open: () -> InputStream?) {

    /** Copies at most [limit] bytes into [copy], whatever [size] says. Cancelling closes the file, which ends a slow read. */
    suspend fun copyTo(copy: File, limit: Long): CopyOutcome = coroutineScope {
        val input = runCatching(open).getOrNull() ?: return@coroutineScope CopyOutcome.Failed
        val closer = launch(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { runCatching { input.close() } }
        }
        try {
            copy.outputStream().use { AttachmentCopy.copyBounded(input, it, limit) }
        } finally {
            closer.cancel()
        }
    }

    companion object {
        fun of(resolver: ContentResolver, uri: Uri): PickedFile {
            var name: String? = null
            var size: Long? = null
            runCatching {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { row ->
                    if (!row.moveToFirst()) return@use
                    name = row.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let(row::getString)
                    size = row.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !row.isNull(it) }?.let(row::getLong)
                }
            }
            return PickedFile(name, size) { resolver.openInputStream(uri) }
        }
    }
}

/**
 * [fields] and then [file] as the base64 `data` the plugin's upload takes, read from
 * disk as it goes out. [onSending] is called before the first byte: until then the
 * host can't have done anything.
 */
internal class WorkspaceUploadBody(
    fields: JsonObject,
    private val file: File,
    private val onSending: () -> Unit,
) : RequestBody() {
    private val head = (fields.toString().dropLast(1) + ",\"data\":\"").encodeUtf8()
    private val length = head.size + (file.length() + 2) / 3 * 4 + TAIL.length

    override fun contentType() = "application/json; charset=utf-8".toMediaType()
    override fun contentLength() = length

    override fun writeTo(sink: BufferedSink) {
        onSending()
        sink.write(head)
        file.source().buffer().use { source ->
            while (!source.exhausted()) {
                source.request(CHUNK)
                sink.writeUtf8(source.readByteString(minOf(CHUNK, source.buffer.size)).base64())
            }
        }
        sink.writeUtf8(TAIL)
    }

    private companion object {
        /** A multiple of 3, so only the last piece is padded. */
        const val CHUNK = 24L * 1024
        const val TAIL = "\"}"
    }
}
