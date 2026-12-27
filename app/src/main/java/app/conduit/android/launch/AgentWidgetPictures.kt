package app.conduit.android.launch

import android.appwidget.AppWidgetManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.os.Build
import android.util.LruCache
import android.util.SizeF
import app.conduit.android.ConduitApp
import app.conduit.android.data.AgentWidgetLogic
import app.conduit.android.data.AgentWidgetRecord
import app.conduit.android.data.AgentWidgetSpec
import app.conduit.android.data.AgentWidgetStore
import java.io.File
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun AgentWidgetRecord.background(size: SizeF) =
    spec.pictureName(state.data ?: spec.data, size.width >= AgentWidgetProvider.WIDE)

internal object AgentWidgetPictures {
    private const val MAX_BYTES = 2 * 1024 * 1024
    private const val HOUR = 3_600_000L

    private val decoded = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }

    data class Frame(val name: String, val count: Int, val index: Int)

    fun frames(record: AgentWidgetRecord, shown: AgentWidgetSpec): Map<String, Frame> = buildMap {
        if (shown.layout.values.none { it.icon != null }) return@buildMap
        val data = AgentWidgetLogic.displayData(shown, record.state.data ?: shown.data, record.state, System.currentTimeMillis())
        for (block in shown.blocks) {
            val icon = shown.layout[block.id]?.icon ?: continue
            val index = icon.frame(data) ?: continue
            put(block.id, Frame(icon.picture, icon.frames, index))
        }
    }

    fun icons(frames: Map<String, Frame>, sources: Map<String, Bitmap>, density: Float, budget: Int): Map<String, Bitmap> {
        if (frames.isEmpty()) return emptyMap()
        val side = minOf(40 * density, sqrt(budget.toFloat() / frames.size))
        val drawn = mutableMapOf<Frame, Bitmap>()
        return buildMap {
            for ((id, frame) in frames) {
                val strip = sources[frame.name] ?: continue
                if (strip.width < frame.count) continue
                put(id, drawn.getOrPut(frame) {
                    val width = strip.width.toFloat() / frame.count
                    val scale = minOf(1f, side / width, side / strip.height)
                    val src = android.graphics.Rect((frame.index * width).roundToInt(), 0,
                        ((frame.index + 1) * width).roundToInt(), strip.height)
                    val w = (width * scale).toInt().coerceAtLeast(1)
                    val h = (strip.height * scale).toInt().coerceAtLeast(1)
                    Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
                        this.density = Bitmap.DENSITY_NONE
                        Canvas(this).drawBitmap(strip, src, android.graphics.Rect(0, 0, w, h), Paint(Paint.FILTER_BITMAP_FLAG))
                    }
                })
            }
        }
    }

    /** True only if the cache changed and the launcher needs another redraw. */
    suspend fun fetch(context: Context, app: ConduitApp, record: AgentWidgetRecord, retry: Boolean = false): Boolean {
        val options = record.appWidgetId?.let { AppWidgetManager.getInstance(context).getAppWidgetOptions(it) }
        val sizes = AgentWidgetProvider.placementSizes(options ?: android.os.Bundle())
        val names = sizes.mapNotNullTo(mutableSetOf()) { record.background(it) }
        frames(record, record.shown).values.mapTo(names) { it.name }
        var changed = false
        for (name in names) {
            if (fetchFile(context, app, record, name, retry)) changed = true
        }
        return changed
    }

    private suspend fun fetchFile(
        context: Context, app: ConduitApp, record: AgentWidgetRecord, name: String, retry: Boolean,
    ): Boolean {
        val file = File(AgentWidgetStore.pictureDir(context, record.id), name)
        val lifetime = when {
            file.length() > 0 -> 24 * HOUR
            retry -> 0L
            else -> HOUR
        }
        if (System.currentTimeMillis() - file.lastModified() in 0 until lifetime) return false
        if (AgentWidgetRefresh.dashboard(app, record, readOnly = true) == null) return false
        val bytes = read(app, record, name)
        val source = withContext(Dispatchers.IO) { bytes?.let { decode(it, record) } }
        return synchronized(AgentWidgetStore) {
            val latest = AgentWidgetStore.get(context, record.id)
            if (latest?.nonce != record.nonce || latest.spec != record.spec) return false
            runCatching {
                file.parentFile?.mkdirs()
                // An empty file records a failed read for an hour or until a manual refresh.
                if (source == null) {
                    if (!file.createNewFile()) file.setLastModified(System.currentTimeMillis())
                } else {
                    file.writeBytes(requireNotNull(bytes))
                    decoded.put(cacheKey(record, file), source)
                }
            }.isSuccess
        }
    }

    suspend fun read(app: ConduitApp, record: AgentWidgetRecord, name: String): ByteArray? = try {
        val path = record.spec.pictures.getValue(name)
        val scope = AgentWidgetRefresh.dashboard(app, record, readOnly = true)
        scope?.let { app.connection.workspaceApi(it) }?.fileBytes(path, record.profile, 3 * 1024 * 1024)
            ?.takeIf { it.size in 1..MAX_BYTES }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private fun cacheKey(record: AgentWidgetRecord, file: File) = "${record.nonce}:${file.name}:${file.lastModified()}"

    fun cached(
        context: Context, record: AgentWidgetRecord,
        name: String? = record.spec.pictureName(record.state.data ?: record.spec.data),
    ): Bitmap? {
        if (name == null) return null
        val file = File(AgentWidgetStore.pictureDir(context, record.id), name)
        if (file.length() !in 1..MAX_BYTES.toLong()) return null
        val key = cacheKey(record, file)
        decoded.get(key)?.let { return it }
        return runCatching { decode(file.readBytes(), record) }.getOrNull()?.also { decoded.put(key, it) }
    }

    fun decode(bytes: ByteArray, record: AgentWidgetRecord? = null): Bitmap? {
        if (bytes.size > MAX_BYTES) return null
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        if (options.outMimeType !in setOf("image/png", "image/jpeg", "image/webp") ||
            options.outWidth !in 1..8192 || options.outHeight !in 1..8192
        ) return null
        options.inJustDecodeBounds = false
        options.inSampleSize = 1
        // Keep every selected file together in the decoded cache, even on a cold redraw.
        val limit = 4_000_000 / (record?.spec?.pictures?.size ?: 1).coerceAtLeast(1)
        while (options.outWidth * options.outHeight / options.inSampleSize / options.inSampleSize > limit) {
            options.inSampleSize *= 2
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }

    fun shade(bitmap: Bitmap, widthDp: Float, colors: AgentWidgetColors, fade: Boolean) {
        val canvas = Canvas(bitmap)
        val width = bitmap.width.toFloat()
        val height = bitmap.height.toFloat()
        val cols = minOf(64, bitmap.width)
        val rows = (cols * height / width).roundToInt().coerceIn(1, 128)
        // Halve in steps so the grid averages the crop instead of sampling single pixels.
        var small = bitmap
        while (small.width > cols || small.height > rows) {
            small = Bitmap.createScaledBitmap(small, maxOf(cols, small.width / 2), maxOf(rows, small.height / 2), true)
        }
        // Extend each tint two cells so smoothing cannot wash out a bright edge.
        val tint = IntArray(cols * rows) { colors.overlay(small.getPixel(it % cols, it / cols)) }
        val mask = Bitmap.createBitmap(cols, rows, Bitmap.Config.ARGB_8888)
        for (y in 0 until rows) for (x in 0 until cols) {
            var strongest = 0
            for (j in maxOf(0, y - 2)..minOf(rows - 1, y + 2)) {
                for (i in maxOf(0, x - 2)..minOf(cols - 1, x + 2)) {
                    val sample = tint[j * cols + i]
                    if ((sample ushr 24) > (strongest ushr 24)) strongest = sample
                }
            }
            mask.setPixel(x, y, strongest)
        }
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        val smooth = Bitmap.createScaledBitmap(mask, maxOf(1, cols / 2), maxOf(1, rows / 2), true)
        canvas.drawBitmap(smooth, null, android.graphics.RectF(0f, 0f, width, height), paint)
        if (fade) {
            paint.shader = LinearGradient(0f, (height - 1) * 0.9f, 0f, height - 0.5f,
                colors.background and 0xffffff, colors.background, Shader.TileMode.CLAMP)
            canvas.drawPaint(paint)
        }
        if (Build.VERSION.SDK_INT < 31) {
            val radius = 22f * width / widthDp
            canvas.clipOutPath(Path().apply { addRoundRect(0f, 0f, width, height, radius, radius, Path.Direction.CW) })
            canvas.drawColor(0, android.graphics.PorterDuff.Mode.CLEAR)
        }
    }

    /** Equal crops share a bitmap. Split the pixel allowance across different aspect ratios. */
    fun crops(source: Bitmap, sizes: List<SizeF>, density: Float, pixels: Int): Map<SizeF, Bitmap> {
        val groups = sizes.groupBy {
            val requested = source.width * it.height / it.width
            val height = if (it.height == 0f) source.height else requested.roundToInt().coerceIn(1, source.height)
            height to (requested > source.height)
        }
        return buildMap {
            for ((crop, placements) in groups) {
                val height = crop.first
                val target = placements.maxOf { it.width } * density
                val limit = sqrt(pixels.toFloat() / groups.size / source.width / height)
                val scale = minOf(1f, target / source.width, limit)
                val width = (source.width * scale).roundToInt().coerceAtLeast(1)
                val rows = minOf((height * scale).roundToInt(), pixels / groups.size / width).coerceAtLeast(1)
                val bitmap = Bitmap.createBitmap(width, rows, Bitmap.Config.ARGB_8888)
                Canvas(bitmap).apply {
                    scale(scale, scale)
                    drawBitmap(source, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG))
                }
                placements.forEach { put(it, bitmap) }
            }
        }
    }
}
