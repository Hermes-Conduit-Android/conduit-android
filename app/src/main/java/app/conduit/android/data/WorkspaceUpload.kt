package app.conduit.android.data

import android.content.ContentResolver
import android.net.Uri
import android.os.CancellationSignal
import android.provider.OpenableColumns
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.JsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okio.BufferedSink
import okio.ByteString.Companion.encodeUtf8
import okio.buffer
import okio.source
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream

/**
 * A file the system's picker gave, as its provider describes it: [name] and [size] may be missing or wrong.
 * [open]'s stream fails when the provider does, rather than just ending.
 */
class PickedFile(val name: String?, val size: Long?, private val open: (CancellationSignal) -> InputStream?) {

    /** Copies at most [limit] bytes into [copy]. Fewer than [size] is a file cut short, so a failure. */
    suspend fun copyTo(copy: File, limit: Long): CopyOutcome = abandonable({ copy.delete() }) { signal ->
        try {
            val input = open(signal) ?: return@abandonable CopyOutcome.Failed
            signal.setOnCancelListener { runCatching { input.close() } }
            val outcome = input.use { copy.outputStream().use { out -> AttachmentCopy.copyBounded(input, out, limit) } }
            if (outcome == CopyOutcome.Copied && copy.length() < (size ?: 0)) CopyOutcome.Failed else outcome
        } catch (_: Exception) {
            CopyOutcome.Failed
        }
    }

    companion object {
        fun of(resolver: ContentResolver, uri: Uri, signal: CancellationSignal): PickedFile {
            var name: String? = null
            var size: Long? = null
            runCatching {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null, signal)?.use { row ->
                    if (!row.moveToFirst()) return@use
                    name = row.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let(row::getString)
                    size = row.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !row.isNull(it) }?.let(row::getLong)
                }
            }
            return PickedFile(name, size) { opening ->
                resolver.openAssetFileDescriptor(uri, "r", opening)?.let { file ->
                    object : FilterInputStream(file.createInputStream()) {
                        override fun read(into: ByteArray, offset: Int, length: Int) =
                            super.read(into, offset, length).also { if (it < 0) file.parcelFileDescriptor.checkError() }
                    }
                }
            }
        }
    }
}

/**
 * Runs [block], which waits on another app, off the main thread. Cancelling tells that app through
 * the signal, also off the main thread, and goes on at once: an app that ignores it is left behind,
 * and [clean] runs once it ends.
 */
internal suspend fun <T> abandonable(clean: () -> Unit = {}, block: (CancellationSignal) -> T): T = suspendCancellableCoroutine { waiting ->
    val signal = CancellationSignal()
    val io = CoroutineScope(Dispatchers.IO)
    waiting.invokeOnCancellation { io.launch { signal.cancel() } }
    io.launch {
        val result = runCatching { block(signal) }
        // Not the signal, which may be told later than this ends.
        if (!waiting.isActive) clean()
        waiting.resumeWith(result)
    }
}

/**
 * [fields], which can't be empty, and then [file] as the base64 [key] the plugin's
 * uploads take, read from disk as it goes out. [onSending] is called before the first
 * byte: until then the host can't have done anything.
 */
internal class Base64FileBody(
    fields: JsonObject,
    key: String,
    private val file: File,
    private val onSending: () -> Unit = {},
) : RequestBody() {
    private val head = (fields.toString().dropLast(1) + ",\"$key\":\"").encodeUtf8()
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
