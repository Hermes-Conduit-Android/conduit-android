package app.conduit.android.phone

import android.Manifest
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.graphics.Color
import android.location.Address
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileNotFoundException
import java.util.Locale

/** Stands in for Android's own media provider. */
class FakeMediaProvider : ContentProvider() {
    val rows = mutableMapOf<Long, MutableMap<String, Any?>>()
    var refusesFiles = false
    fun file(id: Long) = File(context!!.cacheDir, "media-$id")
    override fun onCreate() = true
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor {
        val wanted = uri.lastPathSegment?.toLongOrNull()
        return MatrixCursor(projection!!).apply {
            rows.filterKeys { wanted == null || it == wanted }.forEach { (id, row) ->
                addRow(projection.map { if (it == MediaStore.MediaColumns._ID) id else row[it] })
            }
        }
    }
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri {
        val id = rows.size + 1L
        rows[id] = values!!.keySet().associateWith { values.get(it) }.toMutableMap()
        return Uri.withAppendedPath(uri, "$id")
    }
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int {
        values!!.keySet().forEach { rows.getValue(uri.lastPathSegment!!.toLong())[it] = values.get(it) }
        return 1
    }
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = if (rows.remove(uri.lastPathSegment!!.toLong()) != null) 1 else 0
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (refusesFiles) throw FileNotFoundException("full")
        return ParcelFileDescriptor.open(file(uri.lastPathSegment!!.toLong()), ParcelFileDescriptor.parseMode(mode))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MediaStorePhotosTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val media: FakeMediaProvider = Robolectric.buildContentProvider(FakeMediaProvider::class.java).create(MediaStore.AUTHORITY).get()
    private val png = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 1, 2, 3)

    private fun row(takenMillis: Long?, addedSeconds: Long, folder: String = "Camera", favorite: Int = 0) = mutableMapOf<String, Any?>(
        MediaStore.MediaColumns.DATE_TAKEN to takenMillis, MediaStore.MediaColumns.DATE_ADDED to addedSeconds,
        MediaStore.MediaColumns.WIDTH to 400, MediaStore.MediaColumns.HEIGHT to 300,
        MediaStore.MediaColumns.BUCKET_DISPLAY_NAME to folder, MediaStore.MediaColumns.IS_FAVORITE to favorite,
    )

    @Test
    fun `lists the newest pictures by when they were taken, or added when that isn't known`() {
        media.rows[1] = row(1_700_000_000_000L, 1_750_000_000L)
        media.rows[2] = row(null, 1_760_000_000L, folder = "Screenshots")
        media.rows[3] = row(1_740_000_000_000L, 1_740_000_001L, favorite = 1).apply { put(MediaStore.MediaColumns.ORIENTATION, 90) }
        val found = MediaStorePhotoCatalog(context).newest(2)!!
        assertEquals(listOf("2:1760000000", "3:1740000001"), found.map { it.localId })
        assertEquals(listOf(true, false), found.map { it.screenshot })
        assertEquals(listOf(false, true), found.map { it.favorite })
        assertEquals(1_760_000_000_000L, found.first().atMillis)
        assertEquals("as shown, not as stored", listOf(400 to 300, 300 to 400), found.map { it.width to it.height })
    }

    /** Android shows an app the pictures it saved itself, whatever the user picked under "select photos". */
    @Test
    fun `with chosen photos only, pictures Conduit saved itself are left out`() = runBlocking {
        val mine = MediaStore.MediaColumns.OWNER_PACKAGE_NAME to context.packageName
        media.rows[1] = (row(null, 1_760_000_000L) + mine).toMutableMap()
        media.rows[2] = (row(null, 1_750_000_000L) + (mine.first to "com.example.camera")).toMutableMap()
        media.rows[3] = row(null, 1_740_000_000L)
        val catalog = MediaStorePhotoCatalog(context)
        shadowOf(context as Application).grantPermissions(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        assertEquals(PhonePhotoAccess.LIMITED, catalog.access)
        assertEquals(listOf("2:1750000000", "3:1740000000"), catalog.newest(5)!!.map { it.localId })
        assertNull("not to be shown or sent either", catalog.version("1:1760000000"))
        assertNotNull(catalog.version("2:1750000000"))

        shadowOf(context as Application).grantPermissions(Manifest.permission.READ_MEDIA_IMAGES)
        assertEquals("with full access they count like any other", 3, catalog.newest(5)!!.size)
        assertNotNull(catalog.version("1:1760000000"))
    }

    @Test
    fun `an id Android gave to another file isn't the photo that was described`() {
        media.rows[1] = row(null, 1_760_000_000L)
        media.file(1).writeBytes(ByteArray(0))
        val catalog = MediaStorePhotoCatalog(context)
        assertNull(catalog.bitmap("1:1", 100))
        assertEquals(PhonePhotoOrigin(), catalog.origin("1:1"))
        assertNull(catalog.bitmap("nonsense", 100))
    }

    @Test
    fun `editing a picture makes it another version`() {
        media.rows[1] = row(null, 1_760_000_000L).apply { put(MediaStore.MediaColumns.DATE_MODIFIED, 5L); put(MediaStore.MediaColumns.SIZE, 100L) }
        val catalog = MediaStorePhotoCatalog(context)
        val before = catalog.version("1:1760000000")
        assertNotNull(before)
        assertEquals(before, catalog.version("1:1760000000"))
        media.rows.getValue(1)[MediaStore.MediaColumns.DATE_MODIFIED] = 6L
        assertNotEquals(before, catalog.version("1:1760000000"))
        media.rows.clear()
        assertNull(catalog.version("1:1760000000"))
    }

    /** Four coloured quarters, stored as each EXIF orientation says and read upright, in the decoder of old and new Android alike. */
    @Test
    @Config(sdk = [28, 35])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `turned and mirrored pictures come out upright`() {
        val red = Color.RED; val green = Color.GREEN; val blue = Color.BLUE; val white = Color.WHITE
        val stored = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        for (x in 0 until 64) for (y in 0 until 64) {
            stored.setPixel(x, y, if (y < 32) (if (x < 32) red else green) else (if (x < 32) blue else white))
        }
        media.rows[1] = row(null, 1_760_000_000L)
        val upright = mapOf(
            1 to listOf(red, green, blue, white), 2 to listOf(green, red, white, blue), 3 to listOf(white, blue, green, red),
            4 to listOf(blue, white, red, green), 5 to listOf(red, blue, green, white), 6 to listOf(blue, red, white, green),
            7 to listOf(white, green, blue, red), 8 to listOf(green, white, red, blue),
        )
        fun near(color: Int) = Color.rgb(if (Color.red(color) > 127) 255 else 0, if (Color.green(color) > 127) 255 else 0, if (Color.blue(color) > 127) 255 else 0)
        for ((orientation, corners) in upright) {
            media.file(1).outputStream().use { stored.compress(Bitmap.CompressFormat.JPEG, 100, it) }
            ExifInterface(media.file(1)).apply { setAttribute(ExifInterface.TAG_ORIENTATION, "$orientation"); saveAttributes() }
            val shown = MediaStorePhotoCatalog(context).bitmap("1:1760000000", 32)!!
            assertEquals(32, shown.width)
            assertEquals("orientation $orientation", corners, listOf(8 to 8, 24 to 8, 8 to 24, 24 to 24).map { (x, y) -> near(shown.getPixel(x, y)) })
        }
    }

    @Test
    fun `access follows what each Android version calls it`() {
        val all = Manifest.permission.READ_MEDIA_IMAGES
        val some = Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
        val old = Manifest.permission.READ_EXTERNAL_STORAGE
        fun access(sdk: Int, vararg granted: String) = MediaStorePhotoCatalog.accessFor(sdk) { it in granted }
        assertEquals(PhonePhotoAccess.FULL, access(35, all, some))
        assertEquals(PhonePhotoAccess.LIMITED, access(35, some))
        assertEquals(PhonePhotoAccess.DENIED, access(35, old))
        assertEquals(PhonePhotoAccess.DENIED, access(33, some))
        assertEquals(PhonePhotoAccess.FULL, access(32, old))
        assertEquals(PhonePhotoAccess.DENIED, access(28))
        assertEquals(listOf(old), MediaStorePhotoCatalog.permissions(28).toList())
        assertEquals(listOf(old, Manifest.permission.ACCESS_MEDIA_LOCATION), MediaStorePhotoCatalog.permissions(29).toList())
        assertEquals(listOf(all, some, Manifest.permission.ACCESS_MEDIA_LOCATION), MediaStorePhotoCatalog.permissions(34).toList())
    }

    @Test
    fun `the exact time needs both the camera's clock and its offset`() {
        assertEquals(1_785_834_000_000L, MediaStorePhotoCatalog.takenMillis("2026:08:04 18:00:00", "+09:00"))
        assertNull(MediaStorePhotoCatalog.takenMillis("2026:08:04 18:00:00", null))
        assertNull(MediaStorePhotoCatalog.takenMillis("0000:00:00 00:00:00", "+09:00"))
        assertNull(MediaStorePhotoCatalog.takenMillis(null, "+09:00"))
    }

    @Test
    fun `a position no map has is no position`() {
        assertTrue(MediaStorePhotoCatalog.isPosition(38.72, -9.14))
        for ((latitude, longitude) in listOf(0.0 to 0.0, 10.0 to 203.33, 91.0 to 0.0, Double.NaN to 1.0)) {
            assertEquals("$latitude,$longitude", false, MediaStorePhotoCatalog.isPosition(latitude, longitude))
        }
    }

    @Test
    fun `sizes, folders and places`() {
        assertEquals(1024 to 768, MediaStorePhotoCatalog.fitted(4000, 3000, 1024))
        assertEquals(300 to 200, MediaStorePhotoCatalog.fitted(300, 200, 1024))
        assertEquals(1024 to 1, MediaStorePhotoCatalog.fitted(100_000, 2, 1024))
        assertTrue(MediaStorePhotoCatalog.isScreenshotFolder("Screenshots"))
        assertEquals(false, MediaStorePhotoCatalog.isScreenshotFolder(null))
        val address = Address(Locale.UK).apply { subAdminArea = "Greater London"; adminArea = "England"; countryName = "United Kingdom" }
        assertEquals("Greater London, United Kingdom", GeocoderPhotoPlaces.place(address).name)
        assertNull(GeocoderPhotoPlaces.place(null).name)
    }

    @Test
    fun `saving puts the picture in the Hermes album under what it really is`() = runBlocking {
        assertEquals(false, PhonePhotoAlbum.needsPermission(context))
        val uri = PhonePhotoAlbum.save(context, png, "a/b: chart.jpg")
        assertNotNull(uri)
        val row = media.rows.values.single()
        assertEquals("Pictures/Hermes", row[MediaStore.MediaColumns.RELATIVE_PATH])
        assertEquals("a b chart.png", row[MediaStore.MediaColumns.DISPLAY_NAME])
        assertEquals("image/png", row[MediaStore.MediaColumns.MIME_TYPE])
        assertEquals(0, row[MediaStore.MediaColumns.IS_PENDING])
        assertArrayEquals(png, media.file(1).readBytes())
    }

    @Test
    fun `a save that fails leaves no empty picture`() = runBlocking {
        media.refusesFiles = true
        assertNull(PhonePhotoAlbum.save(context, png, "chart.png"))
        assertTrue(media.rows.isEmpty())
        assertNull("not a picture", PhonePhotoAlbum.save(context, "<html>".toByteArray(), "chart.png"))
    }

    @Test
    @Config(sdk = [28])
    fun `Android 9 needs the storage permission to save`() {
        assertEquals(true, PhonePhotoAlbum.needsPermission(context))
    }

    @Test
    fun `picture formats by their first bytes`() {
        fun type(vararg head: Int) = PictureType.of(ByteArray(16) { head.getOrElse(it) { 0 }.toByte() })
        assertEquals(PictureType.JPEG, type(0xFF, 0xD8, 0xFF))
        assertEquals(PictureType.GIF, PictureType.of("GIF89a".toByteArray()))
        assertEquals(PictureType.WEBP, PictureType.of("RIFF1234WEBP".toByteArray()))
        assertEquals(PictureType.HEIC, PictureType.of("1234ftypheic".toByteArray()))
        assertEquals(PictureType.AVIF, PictureType.of("1234ftypavif".toByteArray()))
        assertNull(PictureType.of(ByteArray(0)))
    }
}
