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
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext

/**
 * Dashboard-scoped disk + bounded memory cache of circular-cropped bot avatars
 * for notification large icons (Android counterpart of iOS `NotificationAvatars`
 * / `NotificationSenderPicture`).
 */
class NotificationAvatarCache(context: Context) {

    private val dir = File(context.filesDir, "notification-avatars").apply { mkdirs() }
    private val memory = object : LruCache<String, Bitmap>(MAX_MEMORY_AVATARS) {}
    private val lock = Any()
    private var generation = 0L

    /** Persists a circular 192px PNG for [profile] (scoped by [scope]) from raw image bytes. */
    fun put(profile: String, rawBytes: ByteArray, scope: String = "", isCurrent: () -> Boolean = { true }) =
        store(profile, rawBytes, scope, synchronized(lock) { generation }, isCurrent)

    private fun store(profile: String, rawBytes: ByteArray, scope: String, expectedGen: Long, isCurrent: () -> Boolean) {
        val key = normalizeKey(profile, scope) ?: return
        if (rawBytes.isEmpty() || !isCurrent()) return
        var tmp: File? = null
        var circular: Bitmap? = null
        var stored = false
        try {
            val decoded = decodeSampled(rawBytes, TARGET_PX) ?: return
            circular = try { cropCircular(decoded, TARGET_PX) } finally { decoded.recycle() }
            val buf = ByteArrayOutputStream()
            if (!circular.compress(Bitmap.CompressFormat.PNG, 90, buf) || buf.size() == 0 || !isCurrent()) return
            synchronized(lock) {
                if (generation != expectedGen) return
                memory.put(key, circular)
                stored = true
                val out = fileFor(key)
                val temp = File.createTempFile("avatar-", ".tmp", dir).also { tmp = it }
                temp.writeBytes(buf.toByteArray())
                if (!temp.renameTo(out)) {
                    runCatching { temp.copyTo(out, overwrite = true) }.onFailure { out.delete(); throw it }
                    temp.delete()
                }
                tmp = null
            }
        } catch (_: Throwable) {
            tmp?.delete()
            // Avatar rendering is purely cosmetic; never disrupt notification delivery.
        } finally {
            if (!stored) circular?.recycle()
        }
    }

    /** Drops the copies of bots the roster says have no picture, removed here or on another client. */
    fun removeWithoutPicture(bots: List<BotProfile>, scope: String = "") = synchronized(lock) {
        var removed = false
        for (bot in bots) {
            if (bot.hasAvatar) continue
            val key = normalizeKey(bot.name, scope) ?: continue
            val evicted = memory.remove(key) != null
            if (fileFor(key).delete() || evicted) removed = true
        }
        // Invalidate in-flight reads from before the removal so they can't write the picture back.
        if (removed) generation++
    }

    /** Returns the cached circular avatar for [profile] (scoped by [scope]), or null when absent. */
    fun get(profile: String?, scope: String = ""): Bitmap? = synchronized(lock) {
        val key = normalizeKey(profile, scope) ?: return null
        memory.get(key)?.let { if (!it.isRecycled) return it }
        val file = fileFor(key)
        if (!file.isFile) return null
        try {
            BitmapFactory.decodeFile(file.absolutePath)?.also { memory.put(key, it) }
                ?: run { file.delete(); null }
        } catch (_: Throwable) {
            null
        }
    }

    /** Clears cached notification avatars (e.g., on sign-out or dashboard switch). */
    fun clear() = synchronized(lock) {
        generation++
        memory.evictAll()
        runCatching { dir.listFiles()?.forEach { it.delete() } }
    }

    /**
     * Reads and keeps the picture of each bot that has one but no copy here, or whose copy
     * [isOutdated]. [clear] runs on sign-out and dashboard switch while the screens' stored
     * pictures stay, so a screen would not read them from the host again for up to a day. A
     * failed read waits for the next roster. The pass stops, writing nothing more, once
     * [isCurrent] says [scope] was left or a clear/removal invalidates the pass.
     */
    suspend fun readMissing(
        bots: List<BotProfile>,
        scope: String = "",
        isCurrent: () -> Boolean = { true },
        isOutdated: (BotProfile) -> Boolean = { false },
        read: suspend (String) -> ByteArray?,
    ) {
        val startGen = synchronized(lock) { generation }
        val job = currentCoroutineContext()[Job]
        val stillCurrent = { job?.isActive != false && isCurrent() }
        for (bot in bots) {
            if (!bot.hasAvatar) continue
            val key = normalizeKey(bot.name, scope) ?: continue
            if (!stillCurrent()) return
            val alreadyValid = synchronized(lock) {
                if (generation != startGen) return
                hasValidFile(fileFor(key))
            }
            if (alreadyValid && !isOutdated(bot)) continue
            try {
                val bytes = read(bot.name)
                if (!stillCurrent()) return
                if (bytes != null) store(bot.name, bytes, scope, expectedGen = startGen, isCurrent = stillCurrent)
            } catch (_: TimeoutCancellationException) {
                // One slow picture, not a cancelled pass.
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
    }

    private fun hasValidFile(file: File): Boolean = file.isFile && file.length() > 0L && try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        bounds.outWidth > 0 && bounds.outHeight > 0
    } catch (_: OutOfMemoryError) {
        true
    } catch (_: Throwable) {
        false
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
