package app.conduit.android.data

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.Base64
import java.util.zip.CRC32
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
    fun aPhotoStoredOnItsSideIsTurnedUpright() {
        // Wide, red on the left: turned clockwise (orientation 6) that is tall, red at the top.
        val stored = Bitmap.createBitmap(200, 100, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.BLUE)
            for (x in 0 until 100) for (y in 0 until 100) setPixel(x, y, Color.RED)
        }
        val jpeg = ByteArrayOutputStream().also { stored.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
        val tiff = byteArrayOf(0x4D, 0x4D, 0, 42, 0, 0, 0, 8, 0, 1, 0x01, 0x12, 0, 3, 0, 0, 0, 1, 0, 6, 0, 0, 0, 0, 0, 0)
        val exif = "Exif\u0000\u0000".toByteArray() + tiff
        val sideways = jpeg.copyOf(2) + byteArrayOf(-1, 0xE1.toByte(), 0, (exif.size + 2).toByte()) + exif + jpeg.drop(2)
        val sent = MiniAppPhotos.prepare(listOf(base64(sideways))).single()
        val photo = BitmapFactory.decodeByteArray(sent, 0, sent.size)
        assertEquals(100 to 200, photo.width to photo.height)
        assertTrue(Color.red(photo.getPixel(50, 20)) > 200)
        assertTrue(Color.blue(photo.getPixel(50, 180)) > 200)
    }

    @Test
    fun aPictureWithFarTooManyPixelsIsNeverDecoded() {
        val png = picture(10, 10, Bitmap.CompressFormat.PNG)
        // Width and height in the header, then its checksum.
        val header = ByteBuffer.wrap(png).putInt(16, 20_000).putInt(20, 20_000)
        header.putInt(29, CRC32().apply { update(png, 12, 17) }.value.toInt())
        assertEquals("That photo is too large", error(base64(png)))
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
        assertEquals("A question can have up to 5 photos", error(*Array(6) { good }))
        assertEquals(5, MiniAppPhotos.prepare(List(5) { good }).size)
        val largest = base64(ByteArray(MiniAppPhotos.MAX_PHOTO_BYTES))
        assertEquals("Those photos are too large together", error(largest, largest, largest, good))
    }
}
