package app.conduit.android.launch

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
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

    suspend fun fetch(context: Context, app: ConduitApp, record: AgentWidgetRecord, data: JsonObject?) {
        val name = record.spec.pictureName(data) ?: return
        val file = File(AgentWidgetStore.pictureDir(context, record.id), name)
        if (System.currentTimeMillis() - file.lastModified() in 0 until DAY) return
        val bytes = read(app, record, name) ?: return
        synchronized(AgentWidgetStore) {
            val latest = AgentWidgetStore.get(context, record.id)
            if (latest?.nonce != record.nonce || latest.spec.pictures != record.spec.pictures) return
            runCatching {
                file.parentFile?.mkdirs()
                file.writeBytes(bytes)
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

    fun cached(context: Context, record: AgentWidgetRecord, width: Int, height: Int): Bitmap? {
        val name = record.spec.pictureName(record.state.data ?: record.spec.data) ?: return null
        val file = File(AgentWidgetStore.pictureDir(context, record.id), name)
        if (file.length() !in 1..MAX_BYTES.toLong()) return null
        return runCatching { decode(file.readBytes(), width, height) }.getOrNull()
    }

    /** Keep the top of the picture. At most 384 x 384 pixels travel to the launcher. */
    fun decode(bytes: ByteArray, width: Int, height: Int): Bitmap? {
        if (bytes.size > MAX_BYTES) return null
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        if (options.outMimeType !in setOf("image/png", "image/jpeg", "image/webp") ||
            options.outWidth !in 1..8192 || options.outHeight !in 1..8192
        ) return null
        options.inJustDecodeBounds = false
        options.inSampleSize = 1
        val target = width.coerceIn(1, 384)
        while (options.outWidth / options.inSampleSize > target * 2 || options.outHeight / options.inSampleSize > 1024) {
            options.inSampleSize *= 2
        }
        val source = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
        val crop = if (height > 0) (source.width.toLong() * height / width.coerceAtLeast(1))
            .coerceIn(1, source.height.toLong()).toInt() else source.height
        val top = Bitmap.createBitmap(source, 0, 0, source.width, crop)
        val scale = minOf(1f, target.toFloat() / source.width, 384f / crop)
        return Bitmap.createScaledBitmap(top, (source.width * scale).roundToInt().coerceAtLeast(1), (crop * scale).roundToInt().coerceAtLeast(1), true)
    }
}
