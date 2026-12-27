package app.conduit.android.launch

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import app.conduit.android.ConduitApp
import app.conduit.android.data.AgentWidgetRecord
import app.conduit.android.data.AgentWidgetStore
import java.io.File
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject

internal object AgentWidgetPictures {
    private const val MAX_BYTES = 2 * 1024 * 1024
    private const val DAY = 86_400_000L

    private val decoded = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }

    suspend fun fetch(
        context: Context, app: ConduitApp, record: AgentWidgetRecord, data: JsonObject?, retry: Boolean = false,
    ) {
        val name = record.spec.pictureName(data) ?: return
        val file = File(AgentWidgetStore.pictureDir(context, record.id), name)
        if (System.currentTimeMillis() - file.lastModified() in 0 until DAY && (!retry || file.length() > 0)) return
        if (AgentWidgetRefresh.dashboard(app, record) == null) return
        val bytes = read(app, record, name)
        val source = bytes?.let(::source)
        synchronized(AgentWidgetStore) {
            val latest = AgentWidgetStore.get(context, record.id)
            if (latest?.nonce != record.nonce || latest.spec != record.spec) return
            runCatching {
                file.parentFile?.mkdirs()
                // An empty file records a failed read until the next day or a manual refresh.
                if (source == null) file.writeBytes(byteArrayOf()) else {
                    file.writeBytes(bytes)
                    decoded.put(cacheKey(record, file), source)
                }
            }
        }
    }

    suspend fun read(app: ConduitApp, record: AgentWidgetRecord, name: String): ByteArray? = try {
        val path = record.spec.pictures.getValue(name)
        val scope = AgentWidgetRefresh.dashboard(app, record)
        scope?.let { app.connection.workspaceApi(it) }?.fileBytes(path, record.profile, 3 * 1024 * 1024)
            ?.takeIf { it.size in 1..MAX_BYTES }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private fun cacheKey(record: AgentWidgetRecord, file: File) = "${record.nonce}:${file.name}:${file.lastModified()}"

    fun cached(context: Context, record: AgentWidgetRecord, width: Int, height: Int): Bitmap? {
        val name = record.spec.pictureName(record.state.data ?: record.spec.data) ?: return null
        val file = File(AgentWidgetStore.pictureDir(context, record.id), name)
        if (file.length() !in 1..MAX_BYTES.toLong()) return null
        val key = cacheKey(record, file)
        val bitmap = decoded.get(key) ?: runCatching { source(file.readBytes()) }.getOrNull()?.also { decoded.put(key, it) }
        return bitmap?.let { crop(it, width, height) }
    }

    /** Keep the top of the picture. At most 384 x 384 pixels travel to the launcher. */
    fun decode(bytes: ByteArray, width: Int, height: Int): Bitmap? = source(bytes)?.let { crop(it, width, height) }

    private fun source(bytes: ByteArray): Bitmap? {
        if (bytes.size > MAX_BYTES) return null
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        if (options.outMimeType !in setOf("image/png", "image/jpeg", "image/webp") ||
            options.outWidth !in 1..8192 || options.outHeight !in 1..8192
        ) return null
        options.inJustDecodeBounds = false
        options.inSampleSize = 1
        while (options.outWidth * options.outHeight / options.inSampleSize / options.inSampleSize > 4_000_000) {
            options.inSampleSize *= 2
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }

    private fun crop(source: Bitmap, width: Int, height: Int): Bitmap {
        val target = width.coerceIn(1, 384)
        val crop = if (height > 0) (source.width.toLong() * height / width.coerceAtLeast(1))
            .coerceIn(1, source.height.toLong()).toInt() else source.height
        val top = Bitmap.createBitmap(source, 0, 0, source.width, crop)
        val scale = minOf(1f, target.toFloat() / source.width, 384f / crop)
        return Bitmap.createScaledBitmap(top, (source.width * scale).roundToInt().coerceAtLeast(1), (crop * scale).roundToInt().coerceAtLeast(1), true)
    }
}
