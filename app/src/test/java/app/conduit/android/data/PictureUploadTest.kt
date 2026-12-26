package app.conduit.android.data

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import java.io.File
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** What a picture is sent as, with real decoding and encoding. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class)
class PictureUploadTest {
    @get:Rule val folder = TemporaryFolder()

    private fun picture(bitmap: Bitmap): Attachment {
        val file = folder.newFile()
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        bitmap.recycle()
        return Attachment("p", "photo.jpg", file.toURI().toString(), "image/jpeg", AttachmentKind.Image, file.length())
    }

    private fun plain(width: Int, height: Int) =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(90, 140, 60)) }

    private fun noise(width: Int, height: Int): Bitmap {
        val random = Random(1)
        return Bitmap.createBitmap(IntArray(width * height) { random.nextInt() or (0xFF shl 24) }, width, height, Bitmap.Config.ARGB_8888)
    }

    private fun size(bytes: ByteArray): Pair<Int, Int> {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        return bounds.outWidth to bounds.outHeight
    }

    @Test fun `a photo keeps up to 4096 pixels`() {
        assertEquals(4000 to 3000, size(AttachmentStaging.preparePicture(picture(plain(4000, 3000)))!!.bytes))
        assertEquals(4096 to 2048, size(AttachmentStaging.preparePicture(picture(plain(5000, 2500)))!!.bytes))
    }

    @Test fun `a picture up to 2048 pixels goes as it is`() {
        val small = picture(plain(2048, 1000))
        assertArrayEquals(AttachmentStaging.fileOf(small)!!.readBytes(), AttachmentStaging.preparePicture(small)!!.bytes)
    }

    @Test fun `a photo too heavy at full size is made smaller`() {
        val heavy = picture(noise(4000, 3000))
        val sent = AttachmentStaging.preparePicture(heavy)!!
        assertTrue("${sent.bytes.size}", sent.bytes.size <= PictureUpload.TARGET_BYTES)
        assertTrue("${size(sent.bytes)}", size(sent.bytes) in listOf(3072 to 2304, 2000 to 1500))
        assertEquals("nothing is left behind", listOf(AttachmentStaging.fileOf(heavy)), folder.root.listFiles()!!.toList<File>())
    }
}
