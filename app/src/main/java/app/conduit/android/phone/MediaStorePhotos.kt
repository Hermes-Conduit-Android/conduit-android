package app.conduit.android.phone

import android.Manifest
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.location.Address
import android.location.Geocoder
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.tasks.Task
import com.google.mlkit.common.MlKitException
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.label.ImageLabeler
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.PriorityQueue
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max
import kotlin.math.roundToInt

/** The phone's pictures, read from Android's MediaStore. */
class MediaStorePhotoCatalog(private val context: Context) : PhonePhotoCatalog {
    private val resolver: ContentResolver get() = context.contentResolver

    override val access: PhonePhotoAccess get() = accessFor(Build.VERSION.SDK_INT) {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * With "select photos", Android also shows an app every picture it saved itself (the Hermes album), chosen
     * or not. The user was told Conduit sees only the ones they chose, so its own don't count.
     */
    private val leavesOutOwn: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && access == PhonePhotoAccess.LIMITED

    override fun newest(limit: Int): List<PhonePhotoAsset>? {
        val leavesOutOwn = leavesOutOwn
        val columns = buildList {
            if (leavesOutOwn) add(MediaStore.MediaColumns.OWNER_PACKAGE_NAME)
            add(MediaStore.Images.Media._ID)
            add(MediaStore.Images.Media.DATE_TAKEN)
            add(MediaStore.Images.Media.DATE_ADDED)
            add(MediaStore.Images.Media.WIDTH)
            add(MediaStore.Images.Media.HEIGHT)
            add(MediaStore.Images.Media.ORIENTATION)
            add(MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) add(MediaStore.Images.Media.IS_FAVORITE)
        }
        return try {
            resolver.query(COLLECTION, columns.toTypedArray(), Bundle(), null)?.use { row ->
                val id = row.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val taken = row.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_TAKEN)
                val added = row.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
                val width = row.getColumnIndexOrThrow(MediaStore.Images.Media.WIDTH)
                val height = row.getColumnIndexOrThrow(MediaStore.Images.Media.HEIGHT)
                val turn = row.getColumnIndexOrThrow(MediaStore.Images.Media.ORIENTATION)
                val folder = row.getColumnIndexOrThrow(MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
                val favorite = row.getColumnIndex(MediaStore.MediaColumns.IS_FAVORITE)
                val owner = row.getColumnIndex(MediaStore.MediaColumns.OWNER_PACKAGE_NAME)
                // The oldest one kept comes first, so a big library never sits in memory whole.
                val newest = PriorityQueue<PhonePhotoAsset>(compareBy { it.atMillis })
                while (row.moveToNext()) {
                    if (leavesOutOwn && row.getString(owner) == context.packageName) continue
                    val addedSeconds = row.getLong(added)
                    // A saved or received picture often has no capture time.
                    val atMillis = row.getLong(taken).takeIf { it > 0 } ?: (addedSeconds * 1_000L)
                    if (newest.size >= limit && atMillis <= (newest.peek()?.atMillis ?: Long.MAX_VALUE)) continue
                    // As it's shown, not as it's stored.
                    val sideways = row.getInt(turn) % 180 != 0
                    newest += PhonePhotoAsset(
                        localId = localId(row.getLong(id), addedSeconds),
                        atMillis = atMillis,
                        screenshot = isScreenshotFolder(row.getString(folder)),
                        favorite = favorite >= 0 && row.getInt(favorite) == 1,
                        width = row.getInt(if (sideways) height else width), height = row.getInt(if (sideways) width else height),
                    )
                    if (newest.size > limit) newest.poll()
                }
                newest.sortedByDescending { it.atMillis }
            }
        } catch (_: Exception) {
            null
        }
    }

    override fun origin(localId: String): PhonePhotoOrigin {
        return try {
            val uri = uri(localId) ?: return PhonePhotoOrigin()
            // Android strips the position from a picture unless the original is asked for, with its own permission.
            val source = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && granted(Manifest.permission.ACCESS_MEDIA_LOCATION)) {
                MediaStore.setRequireOriginal(uri)
            } else uri
            resolver.openInputStream(source)?.use { stream ->
                val exif = ExifInterface(stream)
                val position = exif.latLong?.takeIf { isPosition(it[0], it[1]) }
                val offset = exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL)?.trim()
                PhonePhotoOrigin(position?.get(0), position?.get(1), offset, takenMillis(exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL), offset))
            } ?: PhonePhotoOrigin()
        } catch (_: Exception) {
            PhonePhotoOrigin()
        }
    }

    override fun bitmap(localId: String, side: Int): Bitmap? = try {
        uri(localId)?.let { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) decode(it, side) else decodeLegacy(it, side) }
    } catch (_: Exception) {
        null
    } catch (_: OutOfMemoryError) {
        null
    }

    /** From Android 10: Android 9's ImageDecoder crashes the whole app (SIGFPE) on a scaled-down photo with an EXIF rotation. */
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun decode(uri: Uri, side: Int): Bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
        // The models and the JPEG encoder read the pixels, which a hardware bitmap doesn't allow.
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val (width, height) = fitted(info.size.width, info.size.height, side)
        decoder.setTargetSize(width, height)
    }

    private fun decodeLegacy(uri: Uri, side: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = Integer.highestOneBit(max(1, max(bounds.outWidth, bounds.outHeight) / side))
        }
        val raw = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) } ?: return null
        val (turn, mirrored) = resolver.openInputStream(uri)?.use { stream -> ExifInterface(stream).let { it.rotationDegrees to it.isFlipped } } ?: (0 to false)
        val scale = minOf(1f, side.toFloat() / max(raw.width, raw.height))
        if (turn == 0 && !mirrored && scale == 1f) return raw
        val upright = Matrix().apply { postScale(if (mirrored) -scale else scale, scale); postRotate(turn.toFloat()) }
        return Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, upright, true)
    }

    override fun version(localId: String): String? = try { find(localId)?.second } catch (_: Exception) { null }

    private fun uri(localId: String): Uri? = find(localId)?.first

    /** The picture behind [localId] and its version, as long as it's still the same one: MediaStore can hand an id to another file. */
    private fun find(localId: String): Pair<Uri, String>? {
        val id = localId.substringBefore(':').toLongOrNull() ?: return null
        val uri = ContentUris.withAppendedId(COLLECTION, id)
        val leavesOutOwn = leavesOutOwn
        val columns = listOfNotNull(
            MediaStore.Images.Media.DATE_ADDED, MediaStore.Images.Media.DATE_MODIFIED, MediaStore.Images.Media.SIZE,
            MediaStore.MediaColumns.OWNER_PACKAGE_NAME.takeIf { leavesOutOwn },
        )
        return resolver.query(uri, columns.toTypedArray(), null, null, null)?.use { row ->
            if (!row.moveToFirst() || localId(id, row.getLong(0)) != localId) return null
            if (leavesOutOwn && row.getString(3) == context.packageName) return null
            uri to "${row.getLong(1)}:${row.getLong(2)}"
        }
    }

    private fun granted(permission: String) = ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    companion object {
        private val COLLECTION: Uri = MediaStore.Images.Media.EXTERNAL_CONTENT_URI

        private fun localId(id: Long, addedSeconds: Long) = "$id:$addedSeconds"

        /** What to ask Android for: the pictures, and (from Android 10) the place in them. */
        fun permissions(sdk: Int = Build.VERSION.SDK_INT): Array<String> = buildList {
            if (sdk >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.READ_MEDIA_IMAGES) else add(Manifest.permission.READ_EXTERNAL_STORAGE)
            if (sdk >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) add(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
            if (sdk >= Build.VERSION_CODES.Q) add(Manifest.permission.ACCESS_MEDIA_LOCATION)
        }.toTypedArray()

        internal fun accessFor(sdk: Int, granted: (String) -> Boolean): PhonePhotoAccess = when {
            granted(if (sdk >= Build.VERSION_CODES.TIRAMISU) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE) ->
                PhonePhotoAccess.FULL
            sdk >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && granted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) -> PhonePhotoAccess.LIMITED
            else -> PhonePhotoAccess.DENIED
        }

        /** 0,0 is what a camera without a fix writes, and a damaged file can say anything: Android's geocoder throws on 200 degrees. */
        internal fun isPosition(latitude: Double, longitude: Double): Boolean =
            latitude in -90.0..90.0 && longitude in -180.0..180.0 && (latitude != 0.0 || longitude != 0.0)

        /**
         * The moment the camera's clock and UTC offset name. Android 9's MediaStore reads the clock in the
         * phone's own time zone, so a photo from a trip came out hours off.
         */
        internal fun takenMillis(clock: String?, offset: String?): Long? = runCatching {
            LocalDateTime.parse(clock!!.trim(), EXIF_CLOCK).toInstant(ZoneOffset.of(offset!!)).toEpochMilli()
        }.getOrNull()

        private val EXIF_CLOCK = DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss", Locale.ROOT)

        /** Phones name the folder "Screenshots" whatever their language; some makers write "Screenshot". */
        internal fun isScreenshotFolder(name: String?): Boolean = name?.lowercase(Locale.ROOT)?.startsWith("screenshot") == true

        /** [width] x [height] scaled down (never up) so the longer edge is at most [side]. */
        internal fun fitted(width: Int, height: Int, side: Int): Pair<Int, Int> {
            val scale = minOf(1.0, side.toDouble() / max(width, height))
            return max(1, (width * scale).roundToInt()) to max(1, (height * scale).roundToInt())
        }
    }
}

/**
 * Labels and words from Google's ML Kit, on the phone. The models come from Google Play services
 * instead of the APK (bundled they would add about 40 MB for a feature that is off by default). It
 * fetches them on the first look; until then, and on a phone without Play services, photos are
 * described by date and place only.
 */
class MlKitPhotoLooker(private val context: Context) : PhonePhotoLooker {
    private var labeler: ImageLabeler? = null
    private var reader: TextRecognizer? = null

    override val isAvailable: Boolean
        get() = GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS

    override suspend fun look(bitmap: Bitmap): PhonePhotoLooker.Look = try {
        val image = InputImage.fromBitmap(bitmap, 0)
        // Both asked before either is waited for, so Play services fetches both models at once.
        val labeling = (labeler ?: ImageLabeling.getClient(ImageLabelerOptions.DEFAULT_OPTIONS).also { labeler = it }).process(image)
        val reading = (reader ?: TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS).also { reader = it }).process(image)
        val labels = labeling.result()
        val text = reading.result()
        PhonePhotoLooker.Look.Seen(
            labels = PhonePhotoLibrary.labels(labels.map { it.text to it.confidence }, LABEL_CONFIDENCE),
            text = PhonePhotoLibrary.joined(
                // An older Play services module reports no confidence at all (0).
                text.textBlocks.flatMap { it.lines }.filter { it.confidence == 0f || it.confidence >= TEXT_CONFIDENCE }.map { it.text },
            ),
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: MlKitException) {
        if (e.errorCode in NOT_READY) PhonePhotoLooker.Look.NotReady else PhonePhotoLooker.Look.Unreadable
    } catch (_: Exception) {
        PhonePhotoLooker.Look.Unreadable
    }

    override fun release() {
        labeler?.close()
        reader?.close()
        labeler = null
        reader = null
    }

    private suspend fun <T> Task<T>.result(): T = suspendCancellableCoroutine { waiting ->
        addOnCompleteListener({ it.run() }) { task ->
            val error = task.exception
            when {
                error != null -> waiting.resumeWithException(error)
                task.isCanceled -> waiting.cancel()
                else -> waiting.resume(task.result)
            }
        }
    }

    private companion object {
        const val LABEL_CONFIDENCE = 0.5f
        const val TEXT_CONFIDENCE = 0.4f

        /** The phone's problem, not the picture's: Play services is still fetching the models, or can't yet. */
        val NOT_READY = setOf(MlKitException.UNAVAILABLE, MlKitException.NETWORK_ISSUE, MlKitException.NOT_ENOUGH_SPACE)
    }
}

/** The town or area and country, from the phone's own geocoder. */
class GeocoderPhotoPlaces(private val context: Context) : PhonePhotoPlaces {
    override suspend fun find(latitude: Double, longitude: Double): PhonePhotoPlace? {
        if (!Geocoder.isPresent()) return PhonePhotoPlace()
        val geocoder = Geocoder(context, Locale.getDefault())
        return withTimeoutOrNull(TIMEOUT_MS) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                suspendCancellableCoroutine { waiting ->
                    geocoder.getFromLocation(latitude, longitude, 1, object : Geocoder.GeocodeListener {
                        override fun onGeocode(addresses: MutableList<Address>) { if (waiting.isActive) waiting.resume(place(addresses.firstOrNull())) }
                        override fun onError(errorMessage: String?) { if (waiting.isActive) waiting.resume(null) }
                    })
                }
            } else runInterruptible(Dispatchers.IO) {
                // Interruptible, or a lookup that hangs would hold the pass for as long as Android lets it (a minute on Android 12).
                try {
                    @Suppress("DEPRECATION")
                    place(geocoder.getFromLocation(latitude, longitude, 1)?.firstOrNull())
                } catch (_: IOException) {
                    null
                }
            }
        }
    }

    companion object {
        private const val TIMEOUT_MS = 3_000L

        internal fun place(address: Address?): PhonePhotoPlace {
            val area = address?.locality ?: address?.subAdminArea ?: address?.adminArea
            return PhonePhotoPlace(listOfNotNull(area, address?.countryName).joinToString(", ").ifEmpty { null })
        }
    }
}

/** Saves pictures to an album called Hermes: the `Pictures/Hermes` folder, which Android's gallery apps show as one. */
object PhonePhotoAlbum {
    const val TITLE = "Hermes"

    /** Android 10 and later let an app add its own pictures without asking. */
    fun needsPermission(context: Context): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED

    suspend fun save(context: Context, bytes: ByteArray, name: String): Uri? = withContext(Dispatchers.IO) {
        // Named by what it is, not by what its link said: a gallery skips a PNG called .jpg.
        val type = PictureType.of(bytes) ?: return@withContext null
        val fileName = name.substringBeforeLast('.').replace(UNSAFE, " ").trim().take(80).ifEmpty { "Picture" } + "." + type.extension
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) insert(context, bytes, fileName, type) else writeFile(context, bytes, fileName, type)
        }.getOrNull()
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun insert(context: Context, bytes: ByteArray, fileName: String, type: PictureType): Uri? {
        val resolver = context.contentResolver
        val uri = resolver.insert(
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, type.mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/$TITLE")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            },
        ) ?: return null
        return try {
            (resolver.openOutputStream(uri) ?: throw IOException("no stream")).use { it.write(bytes) }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            uri
        } catch (e: Exception) {
            // Never leaves an empty picture behind.
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }

    /** One at a time, so two pictures of the same name never pick the same file. */
    @Synchronized
    @Suppress("DEPRECATION")
    private fun writeFile(context: Context, bytes: ByteArray, fileName: String, type: PictureType): Uri {
        val folder = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), TITLE)
        var file = File(folder, fileName)
        if (file.exists()) file = File(folder, "${file.nameWithoutExtension}-${UUID.randomUUID().toString().take(8)}.${type.extension}")
        file.writeWhole(bytes)
        MediaScannerConnection.scanFile(context, arrayOf(file.path), arrayOf(type.mime), null)
        return Uri.fromFile(file)
    }

    private val UNSAFE = Regex("""[\\/:*?"<>|\p{Cntrl}\s]+""")
}

/** A picture's format by its first bytes. */
internal enum class PictureType(val mime: String, val extension: String) {
    JPEG("image/jpeg", "jpg"), PNG("image/png", "png"), GIF("image/gif", "gif"), WEBP("image/webp", "webp"),
    HEIC("image/heic", "heic"), AVIF("image/avif", "avif");

    companion object {
        fun of(bytes: ByteArray): PictureType? {
            fun at(offset: Int, text: String) = bytes.size >= offset + text.length &&
                text.indices.all { bytes[offset + it] == text[it].code.toByte() }
            return when {
                at(0, "\u00FF\u00D8\u00FF") -> JPEG
                at(0, "\u0089PNG") -> PNG
                at(0, "GIF8") -> GIF
                at(0, "RIFF") && at(8, "WEBP") -> WEBP
                at(4, "ftypavif") -> AVIF
                at(4, "ftyphei") || at(4, "ftyphev") || at(4, "ftypmif1") -> HEIC
                else -> null
            }
        }
    }
}
