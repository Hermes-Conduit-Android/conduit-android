package app.conduit.android.launch

import android.app.WallpaperManager
import android.content.Context
import android.graphics.BitmapFactory
import android.util.Base64
import app.conduit.android.data.MiniAppLimits
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import java.io.IOException
import java.util.Locale

/** Sets the phone's wallpaper from an image a mini app sends ([MiniAppControls.wallpaper]). */
internal object MiniAppWallpaper {
    /** The most base64 text a full-size image takes, so a big one is refused before it is decoded. */
    private const val MAX_TEXT = (MiniAppLimits.MAX_WALLPAPER_BYTES + 2) / 3 * 4

    /** Android's flags for a page's `which`: home (the default), lock or both; null for anything else. */
    fun which(name: String): Int? = when (name.trim().lowercase(Locale.US)) {
        "", "home" -> WallpaperManager.FLAG_SYSTEM
        "lock" -> WallpaperManager.FLAG_LOCK
        "both" -> WallpaperManager.FLAG_SYSTEM or WallpaperManager.FLAG_LOCK
        else -> null
    }

    /** Whether this phone has a wallpaper it lets Conduit change at all. */
    fun supported(context: Context): Boolean =
        context.getSystemService(WallpaperManager::class.java)?.isWallpaperSupported == true

    /** Sets the wallpaper [which] to the page's [image], or throws why it couldn't. */
    fun set(context: Context, image: String, which: Int) {
        val manager = context.getSystemService(WallpaperManager::class.java)
            ?.takeIf { it.isWallpaperSupported && it.isSetWallpaperAllowed }
            ?: throw MiniAppRefusal(tr("This phone doesn't allow changing the wallpaper"))
        val data = bytes(image)
        val bitmap = (if (looksLikeImage(data)) BitmapFactory.decodeByteArray(data, 0, data.size) else null)
            ?.takeIf { it.width > 0 && it.height > 0 }
            ?: throw MiniAppRefusal(tr("That image won't work as a wallpaper. Send a JPEG, PNG or WebP."))
        try {
            manager.setBitmap(bitmap, null, true, which)
        } catch (_: IOException) {
            throw MiniAppRefusal(tr("Couldn't set the wallpaper. Try again."))
        } catch (_: SecurityException) {
            throw MiniAppRefusal(tr("This phone doesn't allow changing the wallpaper"))
        } finally {
            bitmap.recycle()
        }
    }

    /** The image's bytes: base64, with or without a `data:image/…;base64,` address around it. */
    private fun bytes(image: String): ByteArray {
        val text = image.trim()
        val payload = if (text.startsWith("data:", ignoreCase = true)) {
            val comma = text.indexOf(',')
            val heading = if (comma < 0) "" else text.substring(5, comma).lowercase(Locale.US)
            if (!heading.startsWith("image/") || !heading.endsWith(";base64")) throw malformed()
            text.substring(comma + 1).trim()
        } else {
            text
        }
        if (payload.length > MAX_TEXT) {
            throw MiniAppRefusal(
                trf("That image is too big for a wallpaper. Use one under %d MB.", MiniAppLimits.MAX_WALLPAPER_BYTES / (1024 * 1024)),
            )
        }
        if (payload.isEmpty()) throw malformed()
        return try {
            Base64.decode(payload, Base64.DEFAULT)
        } catch (_: IllegalArgumentException) {
            throw malformed()
        }
    }

    private fun malformed() = MiniAppRefusal(tr("Send the wallpaper as an image in base64, or as a data: address"))

    /** Whether [data] starts like a JPEG, PNG or WebP, before the phone is asked to decode it. */
    private fun looksLikeImage(data: ByteArray): Boolean {
        fun at(offset: Int, text: String) =
            data.size >= offset + text.length && text.indices.all { data[offset + it] == text[it].code.toByte() }
        return at(0, "\u00ff\u00d8\u00ff") || at(0, "\u0089PNG\r\n\u001a\n") || (at(0, "RIFF") && at(8, "WEBP"))
    }
}
