package app.conduit.android.data

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import java.io.ByteArrayOutputStream
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** What a mini app's photos are sent as, with real decoding and encoding. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class)
class MiniAppPhotosTest {
    private fun base64(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)

    private fun picture(width: Int, height: Int, format: Bitmap.CompressFormat, color: Int = Color.RED): ByteArray =
        ByteArrayOutputStream().also { out ->
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }.compress(format, 90, out)
        }.toByteArray()

    private fun error(vararg images: String): String? =
        assertThrows(MiniAppPhotoException::class.java) { MiniAppPhotos.prepare(images.toList()) }.message

    @Test
    fun aPhotoIsWrittenOutAgainAsASmallerJpegWithoutItsMetadata() {
        val jpeg = picture(3000, 1500, Bitmap.CompressFormat.JPEG)
        val exif = "Exif\u0000\u0000GPS 51.5,-0.1".toByteArray()
        // An APP1 segment right after the start marker, where a camera puts the location.
        val withLocation = jpeg.copyOf(2) + byteArrayOf(-1, 0xE1.toByte(), 0, (exif.size + 2).toByte()) + exif + jpeg.drop(2)
        val sent = MiniAppPhotos.prepare(listOf(base64(withLocation))).single()
        val photo = BitmapFactory.decodeByteArray(sent, 0, sent.size)
        assertEquals(2048 to 1024, photo.width to photo.height)
        assertEquals("image/jpeg", AttachmentStaging.sniffImageMagic(sent))
        assertFalse(sent.toString(Charsets.ISO_8859_1).contains("GPS"))
    }

    @Test
    fun aSeeThroughPictureGetsAWhiteBackground() {
        val sent = MiniAppPhotos.prepare(listOf(base64(picture(20, 10, Bitmap.CompressFormat.PNG, Color.TRANSPARENT)))).single()
        val photo = BitmapFactory.decodeByteArray(sent, 0, sent.size)
        assertEquals(20 to 10, photo.width to photo.height)
        assertTrue(Color.red(photo.getPixel(5, 5)) > 250)
    }

    @Test
    fun anythingElseIsRefused() {
        val good = base64(picture(10, 10, Bitmap.CompressFormat.PNG))
        assertEquals("That photo can't be read", error(good, base64("<svg xmlns='http://www.w3.org/2000/svg'/>".toByteArray())))
        assertEquals("That photo can't be read", error("not base64!"))
        assertEquals("That photo can't be read", error(""))
        assertEquals("That photo can't be read", error(base64(picture(10, 10, Bitmap.CompressFormat.PNG).copyOf(30))))
        assertEquals("That photo is too large", error(base64(ByteArray(MiniAppPhotos.MAX_PHOTO_BYTES + 3))))
        assertEquals("A question can have up to 3 photos", error(good, good, good, good))
    }
}
