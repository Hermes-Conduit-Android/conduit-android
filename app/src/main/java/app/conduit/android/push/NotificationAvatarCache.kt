package app.conduit.android.push

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.util.Base64
import android.util.LruCache
import androidx.core.graphics.createBitmap
import app.conduit.android.proto.BotProfile
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException

/**
 * Dashboard-scoped disk + bounded memory cache of circular-cropped bot avatars
 * for notification large icons (Android counterpart of iOS `NotificationAvatars`
 * / `NotificationSenderPicture`).
 */
class NotificationAvatarCache(context: Context) {

    private val dir = File(context.filesDir, "notification-avatars").apply { mkdirs() }
    private val memory = object : LruCache<String, Bitmap>(MAX_MEMORY_AVATARS) {}

    /** Persists a circular 192px PNG for [profile] (scoped by [scope]) from raw image bytes. */
    fun put(profile: String, rawBytes: ByteArray, scope: String = "") {
        val key = normalizeKey(profile, scope) ?: return
        if (rawBytes.isEmpty()) return
        var tmp: File? = null
        try {
            val decoded = decodeSampled(rawBytes, TARGET_PX) ?: return
            val circular = cropCircular(decoded, TARGET_PX)
            decoded.recycle()
            synchronized(memory) { memory.put(key, circular) }
            val out = fileFor(key)
            tmp = File.createTempFile("avatar-", ".tmp", dir)
            FileOutputStream(tmp).use { stream ->
                circular.compress(Bitmap.CompressFormat.PNG, 90, stream)
            }
            if (!tmp.renameTo(out)) {
                tmp.copyTo(out, overwrite = true)
                tmp.delete()
            }
            tmp = null
        } catch (_: Throwable) {
            tmp?.delete()
            // Avatar rendering is purely cosmetic; never disrupt notification delivery.
        }
    }

    /** Drops the copies of bots the roster says have no picture, removed here or on another client. */
    fun removeWithoutPicture(bots: List<BotProfile>, scope: String = "") {
        for (bot in bots) {
            if (bot.hasAvatar) continue
            val key = normalizeKey(bot.name, scope) ?: continue
            synchronized(memory) { memory.remove(key) }
            fileFor(key).delete()
        }
    }

    /** Returns the cached circular avatar for [profile] (scoped by [scope]), or null when absent. */
    fun get(profile: String?, scope: String = ""): Bitmap? {
        val key = normalizeKey(profile, scope) ?: return null
        synchronized(memory) { memory.get(key) }?.let { if (!it.isRecycled) return it }
        val file = fileFor(key)
        if (!file.exists()) return null
        return try {
            BitmapFactory.decodeFile(file.absolutePath)?.also { bmp ->
                synchronized(memory) { memory.put(key, bmp) }
            }
        } catch (_: Throwable) {
            null
        }
    }

    /** Clears cached notification avatars (e.g., on sign-out or dashboard switch). */
    fun clear() {
        synchronized(memory) { memory.evictAll() }
        try {
            dir.listFiles()?.forEach { it.delete() }
        } catch (_: Throwable) {
        }
    }

    /**
     * Reads and keeps the picture of each bot that has one but no copy here. [clear] runs on
     * sign-out and dashboard switch while the screens' stored pictures stay, so a screen would
     * not read them from the host again for up to a day. A failed read waits for the next
     * roster. The pass stops, writing nothing more, once [isCurrent] says [scope] was left.
     */
    suspend fun readMissing(
        bots: List<BotProfile>,
        scope: String = "",
        isCurrent: () -> Boolean = { true },
        read: suspend (String) -> ByteArray?,
    ) {
        for (bot in bots) {
            if (!bot.hasAvatar) continue
            val key = normalizeKey(bot.name, scope) ?: continue
            if (fileFor(key).exists()) continue
            try {
                val bytes = read(bot.name)
                if (!isCurrent()) return
                if (bytes != null) put(bot.name, bytes, scope)
            } catch (_: TimeoutCancellationException) {
                // One slow picture, not a cancelled pass.
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
    }

    private fun normalizeKey(profile: String?, scope: String): String? {
        val cleanProfile = profile?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        val cleanScope = scope.trim().lowercase()
        return if (cleanScope.isEmpty()) cleanProfile else "$cleanScope|$cleanProfile"
    }

    private fun fileFor(key: String): File {
        val encoded = Base64.encodeToString(
            key.toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
        )
        return File(dir, "profile-$encoded.png")
    }

    private companion object {
        const val TARGET_PX = 192
        const val MAX_MEMORY_AVATARS = 32

        fun decodeSampled(rawBytes: ByteArray, targetPx: Int): Bitmap? {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
            val minDim = minOf(bounds.outWidth, bounds.outHeight)
            var sampleSize = 1
            if (minDim > targetPx) {
                while ((minDim / (sampleSize * 2)) >= targetPx) {
                    sampleSize *= 2
                }
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            return BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, opts)
        }

        fun cropCircular(source: Bitmap, size: Int): Bitmap {
            val side = minOf(source.width, source.height).coerceAtLeast(1)
            val left = (source.width - side) / 2
            val top = (source.height - side) / 2
            val output = createBitmap(size, size)
            val canvas = Canvas(output)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            val radius = size / 2f
            canvas.drawCircle(radius, radius, radius, paint)
            paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
            val srcRect = Rect(left, top, left + side, top + side)
            val dstRect = Rect(0, 0, size, size)
            canvas.drawBitmap(source, srcRect, dstRect, paint)
            return output
        }
    }
}
