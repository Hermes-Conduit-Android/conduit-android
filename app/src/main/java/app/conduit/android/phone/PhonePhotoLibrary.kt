package app.conduit.android.phone

import android.graphics.Bitmap
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale

/*
 * Photos for Hermes (iOS `PhonePhotoLibrary.swift`, notifier `phone-photos`): what the phone says
 * about each photo in the library, made here by on-device models (labels for what's in it, the
 * words in it) and the town or area it was taken in, never the picture. Hermes searches that on
 * the host and asks for a photo by id; the picture goes only once the user says yes on its card.
 *
 * The newest [PhoneSyncLimits.MAX_PHOTOS] are described, newest first, a few dozen at a time while
 * Conduit is open. The descriptions stay on the phone (not backed up), so each photo is described once.
 */

enum class PhonePhotoAccess {
    DENIED, LIMITED, FULL;

    val canRead: Boolean get() = this != DENIED
}

/** How many of the newest photos are described. */
data class PhonePhotoProgress(val described: Int = 0, val total: Int = 0)

/** What one pass did: whether there is something new to upload, and whether another pass would find more to do. */
data class PhonePhotoPass(val changed: Boolean = false, val more: Boolean = false)

/** One photo as Hermes knows it: what the models saw, the place, and when. */
@Serializable
data class PhonePhotoEntry(
    /** `ph_` and 16 hex digits of the photo's local identifier, hashed, so the host never sees the identifier itself. */
    val id: String,
    val localId: String,
    val atMillis: Long,
    /** The UTC offset the camera wrote (`+09:00`), when it did. */
    val offset: String? = null,
    val screenshot: Boolean = false,
    val favorite: Boolean = false,
    val labels: List<String> = emptyList(),
    val text: String? = null,
    val place: String? = null,
    val width: Int = 1,
    val height: Int = 1,
    val latitude: Double? = null,
    val longitude: Double? = null,
    /** Looked up already (found or not), so it isn't asked again. */
    val placeLooked: Boolean = false,
    /** False when the models weren't there to look with (still downloading, or no Google Play services): looked at once they are. */
    val looked: Boolean = true,
) {
    /** As `/phone/ingest`'s `photos` section takes it. */
    fun toWireJson(zone: ZoneId): JsonObject = buildJsonObject {
        val taken = offset?.let { runCatching { ZoneOffset.of(it) }.getOrNull() } ?: zone
        put("id", id)
        put("at", PhoneDates.format(atMillis, taken))
        put("kind", if (screenshot) "screenshot" else "photo")
        put("favorite", favorite)
        put("w", width.coerceIn(1, PIXELS_MAX))
        put("h", height.coerceIn(1, PIXELS_MAX))
        if (labels.isNotEmpty()) put("labels", JsonArray(labels.take(LABELS_MAX).map(::JsonPrimitive)))
        text?.takeIf { it.isNotEmpty() }?.let { put("text", it.take(TEXT_CHARS)) }
        place?.takeIf { it.isNotEmpty() }?.let { put("place", it.take(PLACE_CHARS)) }
    }

    companion object {
        /** The host's limits (phone_store `_parse_photo`). */
        const val LABELS_MAX = 12
        const val LABEL_CHARS = 40
        const val TEXT_CHARS = 300
        const val PLACE_CHARS = 100
        const val PIXELS_MAX = 100_000

        /** The host refuses times before 2000. */
        const val EARLIEST_MILLIS = 946_684_800_000L

        fun idFor(localId: String): String =
            "ph_" + MessageDigest.getInstance("SHA-256").digest(localId.toByteArray()).take(8).joinToString("") { "%02x".format(it) }
    }
}

@Serializable
data class PhonePhotoPlace(val name: String? = null)

/** The descriptions kept between runs. */
@Serializable
data class PhonePhotoIndex(
    val entries: List<PhonePhotoEntry> = emptyList(),
    /** Places looked up, by coordinates rounded to about a kilometre. */
    val places: Map<String, PhonePhotoPlace> = emptyMap(),
    val total: Int = 0,
) {
    companion object {
        fun placeKey(latitude: Double, longitude: Double): String = "%.2f,%.2f".format(Locale.ROOT, latitude, longitude)
    }
}

/** The photo library as phone sync uses it. */
interface PhonePhotoSource {
    val access: PhonePhotoAccess

    /** From what's in memory: never reads the disk, so a screen can ask. */
    val progress: PhonePhotoProgress

    /**
     * Describes up to [budget] photos not described yet, newest first, for at most [forMillis] and while
     * [wanted]; photos gone from the library are forgotten.
     */
    suspend fun describeMore(budget: Int, forMillis: Long, wanted: () -> Boolean): PhonePhotoPass

    /** The photos described so far that Conduit may still see, as the host takes them; null when the library can't be read now. */
    suspend fun descriptions(zone: ZoneId): List<JsonObject>?

    /** Whether Conduit may still see this photo. */
    suspend fun isReadable(photoId: String): Boolean

    /** A small copy for the card. */
    suspend fun thumbnail(photoId: String, side: Int): Bitmap?

    /** The picture [thumbnail] last showed, as a JPEG of at most [maxBytes]; null when it's gone, or was changed since. */
    suspend fun jpeg(photoId: String, maxBytes: Int): ByteArray?

    /** Sharing turned off: the descriptions go. */
    fun forget()

    companion object {
        val Empty = object : PhonePhotoSource {
            override val access = PhonePhotoAccess.DENIED
            override val progress = PhonePhotoProgress()
            override suspend fun describeMore(budget: Int, forMillis: Long, wanted: () -> Boolean) = PhonePhotoPass()
            override suspend fun descriptions(zone: ZoneId): List<JsonObject>? = null
            override suspend fun isReadable(photoId: String) = false
            override suspend fun thumbnail(photoId: String, side: Int): Bitmap? = null
            override suspend fun jpeg(photoId: String, maxBytes: Int): ByteArray? = null
            override fun forget() {}
        }
    }
}

/** One picture in the library, before anything looked at it. */
data class PhonePhotoAsset(
    val localId: String,
    val atMillis: Long,
    val screenshot: Boolean = false,
    val favorite: Boolean = false,
    val width: Int = 1,
    val height: Int = 1,
)

/** What only the file itself says: where it was taken, the camera's UTC offset, and with that the exact time. */
data class PhonePhotoOrigin(
    val latitude: Double? = null, val longitude: Double? = null, val offset: String? = null, val takenMillis: Long? = null,
)

/** The phone's pictures ([MediaStorePhotoCatalog]). */
interface PhonePhotoCatalog {
    val access: PhonePhotoAccess

    /** The newest [limit] pictures, newest first; null when the library couldn't be read. */
    fun newest(limit: Int): List<PhonePhotoAsset>?
    fun origin(localId: String): PhonePhotoOrigin

    /** Changes when the picture is edited; null when it's gone, or Conduit may not see it. */
    fun version(localId: String): String?

    /** An upright copy at most [side] pixels on its longer edge, or null when the picture is gone or unreadable. */
    fun bitmap(localId: String, side: Int): Bitmap?
}

/** What the on-device models make of a picture ([MlKitPhotoLooker]). */
interface PhonePhotoLooker {
    /** Whether this phone has the models at all. */
    val isAvailable: Boolean
    suspend fun look(bitmap: Bitmap): Look

    /** Frees the models after a pass. */
    fun release() {}

    sealed interface Look {
        data class Seen(val labels: List<String>, val text: String?) : Look

        /** This picture couldn't be looked at. */
        data object Unreadable : Look

        /** The models aren't here (still downloading, or the phone can't get them): no picture can be looked at now. */
        data object NotReady : Look
    }
}

/** The town or area at a position; an empty place when nothing is known there, null when the lookup failed. */
fun interface PhonePhotoPlaces {
    suspend fun find(latitude: Double, longitude: Double): PhonePhotoPlace?
}

class PhonePhotoLibrary(
    private val catalog: PhonePhotoCatalog,
    private val looker: PhonePhotoLooker,
    private val places: PhonePhotoPlaces,
    private val file: File,
    private val now: () -> Long = System::currentTimeMillis,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : PhonePhotoSource {
    private val passes = Mutex()

    /** Guards [index], [generation] and the file, so a late write can't bring forgotten descriptions back. */
    private val lock = Any()
    private var index: PhonePhotoIndex? = null

    /** Counts forgets: a pass started before one never puts its copy back. */
    private var generation = 0

    /** Photos that couldn't be read lately, and when: skipped for a while so they never hold up older photos behind them. */
    private val unreadable = mutableMapOf<String, Long>()

    /** The version of each photo a card showed, by photo id: the yes is to that one. */
    private val shown = mutableMapOf<String, String>()

    @Volatile
    override var progress = PhonePhotoProgress()
        private set

    override val access: PhonePhotoAccess get() = catalog.access

    override suspend fun descriptions(zone: ZoneId): List<JsonObject>? = withContext(io) {
        // The user may have narrowed what Conduit sees since these were described: the rest never goes.
        val visible = catalog.newest(PhoneSyncLimits.MAX_PHOTOS)?.mapTo(HashSet()) { it.localId }
        if (visible == null || !access.canRead) return@withContext null
        loaded().first.entries.filter { it.localId in visible && it.atMillis >= PhonePhotoEntry.EARLIEST_MILLIS }.map { it.toWireJson(zone) }
    }

    override suspend fun isReadable(photoId: String): Boolean = withContext(io) { localId(photoId)?.let(catalog::version) != null }

    override fun forget() = synchronized(lock) {
        generation += 1
        index = PhonePhotoIndex()
        unreadable.clear()
        shown.clear()
        progress = PhonePhotoProgress()
        file.delete()
        Unit
    }

    override suspend fun describeMore(budget: Int, forMillis: Long, wanted: () -> Boolean): PhonePhotoPass {
        if (!passes.tryLock()) return PhonePhotoPass()
        return try {
            withContext(io) { describe(budget, now() + forMillis, wanted) }
        } finally {
            looker.release()
            passes.unlock()
        }
    }

    private suspend fun describe(budget: Int, deadline: Long, wanted: () -> Boolean): PhonePhotoPass {
        if (!access.canRead) return PhonePhotoPass()
        val (before, started) = loaded()
        val assets = catalog.newest(PhoneSyncLimits.MAX_PHOTOS)
        // Access taken away meanwhile makes the library look empty: that isn't photos being deleted.
        if (assets == null || !access.canRead) return PhonePhotoPass()

        // Photos or all sharing turned off, or access taken away: no more photos are read, and no place looked up.
        fun goesOn() = isCurrent(started) && access.canRead && wanted()

        val canLook = looker.isAvailable
        val known = before.entries.associateBy { it.localId }
        val kept = mutableListOf<PhonePhotoEntry>()
        val waiting = mutableListOf<PhonePhotoAsset>()
        for (asset in assets) {
            val entry = known[asset.localId]
            when {
                entry != null && (entry.looked || !canLook) -> kept += entry.copy(favorite = asset.favorite)
                recentlyUnreadable(asset.localId) -> entry?.let { kept += it.copy(favorite = asset.favorite) }
                else -> waiting += asset
            }
        }

        var looks = canLook
        var stopped = false
        var left = false
        var tried = 0
        var described = 0
        for (asset in waiting) {
            val old = known[asset.localId]?.copy(favorite = asset.favorite)
            // Described before the models came, and they still aren't here: it keeps what it has.
            if (old != null && !looks) { kept += old; continue }
            stopped = stopped || tried >= budget || now() >= deadline || !goesOn()
            if (stopped) { left = true; old?.let(kept::add); continue }
            val look = if (looks) lookAt(asset.localId) else PhonePhotoLooker.Look.NotReady
            // Stopped during the read: its outcome belongs to no pass.
            if (!goesOn()) { stopped = true; old?.let(kept::add); continue }
            if (look is PhonePhotoLooker.Look.NotReady) {
                // No photo's fault: the rest of the pass goes by date and place, and is looked at once the models are here.
                looks = false
                if (old != null) { kept += old; continue }
            }
            tried += 1
            if (look is PhonePhotoLooker.Look.Unreadable) {
                synchronized(lock) { unreadable[asset.localId] = now() }
                old?.let(kept::add)
                continue
            }
            val seen = look as? PhonePhotoLooker.Look.Seen
            val origin = catalog.origin(asset.localId)
            kept += PhonePhotoEntry(
                id = PhonePhotoEntry.idFor(asset.localId), localId = asset.localId, atMillis = origin.takenMillis ?: asset.atMillis,
                offset = origin.offset, screenshot = asset.screenshot, favorite = asset.favorite,
                labels = seen?.labels.orEmpty(), text = seen?.text, width = asset.width, height = asset.height,
                latitude = origin.latitude, longitude = origin.longitude,
                placeLooked = origin.latitude == null || origin.longitude == null, looked = seen != null,
            )
            described += 1
        }

        // Places last, from the ones already looked up where possible.
        kept.sortByDescending { it.atMillis }
        val foundPlaces = before.places.toMutableMap()
        var lookups = 0
        var placed = 0
        for (i in kept.indices) {
            val entry = kept[i]
            if (entry.placeLooked) continue
            val latitude = entry.latitude
            val longitude = entry.longitude
            if (latitude == null || longitude == null) { kept[i] = entry.copy(placeLooked = true); continue }
            val key = PhonePhotoIndex.placeKey(latitude, longitude)
            if (key !in foundPlaces) {
                if (lookups >= PLACES_PER_PASS || now() >= deadline || !goesOn()) continue
                lookups += 1
                // No answer (offline, throttled, too slow): asked again next pass.
                foundPlaces[key] = places.find(latitude, longitude) ?: continue
            }
            kept[i] = entry.copy(place = foundPlaces[key]?.name, placeLooked = true)
            placed += 1
        }

        val next = PhonePhotoIndex(kept.toList(), foundPlaces, assets.size)
        val saved = synchronized(lock) {
            // Sharing turned off (and the descriptions forgotten) meanwhile.
            if (generation != started) return PhonePhotoPass()
            keep(next)
            runCatching { write(next) }.isSuccess
        }
        val moreToDo = left || kept.any { !it.placeLooked }
        // Going on only makes sense while passes get somewhere, and stay on disk.
        return PhonePhotoPass(changed = next.entries != before.entries, more = saved && moreToDo && (described > 0 || placed > 0))
    }

    override suspend fun thumbnail(photoId: String, side: Int): Bitmap? = withContext(io) {
        val localId = localId(photoId) ?: return@withContext null
        val version = catalog.version(localId) ?: return@withContext null
        val bitmap = catalog.bitmap(localId, side) ?: return@withContext null
        if (catalog.version(localId) != version) return@withContext null
        synchronized(lock) { shown[photoId] = version }
        bitmap
    }

    override suspend fun jpeg(photoId: String, maxBytes: Int): ByteArray? = withContext(io) {
        val localId = localId(photoId) ?: return@withContext null
        val version = synchronized(lock) { shown[photoId] } ?: return@withContext null
        if (catalog.version(localId) != version) return@withContext null
        for (side in JPEG_SIDES) {
            val bitmap = catalog.bitmap(localId, side) ?: return@withContext null
            for (quality in JPEG_QUALITIES) {
                val out = ByteArrayOutputStream()
                if (bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out) && out.size() <= maxBytes) {
                    return@withContext out.toByteArray().takeIf { catalog.version(localId) == version }
                }
            }
        }
        null
    }

    private suspend fun lookAt(localId: String): PhonePhotoLooker.Look {
        val bitmap = catalog.bitmap(localId, LOOK_SIDE) ?: return PhonePhotoLooker.Look.Unreadable
        return looker.look(bitmap)
    }

    private fun recentlyUnreadable(localId: String): Boolean = synchronized(lock) {
        unreadable[localId]?.let { now() - it in 0 until UNREADABLE_RETRY_MS } == true
    }

    private fun isCurrent(started: Int): Boolean = synchronized(lock) { generation == started }

    /** A photo Hermes asked for may have left the newest ones described since, so the whole library is asked then. */
    private fun localId(photoId: String): String? = loaded().first.entries.firstOrNull { it.id == photoId }?.localId
        ?: catalog.newest(Int.MAX_VALUE)?.firstOrNull { PhonePhotoEntry.idFor(it.localId) == photoId }?.localId

    private fun loaded(): Pair<PhonePhotoIndex, Int> = synchronized(lock) {
        val current = index ?: runCatching { phoneStoreJson.decodeFromString<PhonePhotoIndex>(file.readText()) }
            .getOrDefault(PhonePhotoIndex()).also(::keep)
        current to generation
    }

    private fun keep(next: PhonePhotoIndex) {
        index = next
        // Counted as the host gets them: a photo dated before 2000 never goes.
        val described = next.entries.count { it.atMillis >= PhonePhotoEntry.EARLIEST_MILLIS }
        progress = PhonePhotoProgress(described, maxOf(next.total, described))
    }

    private fun write(next: PhonePhotoIndex) = file.writeWhole(phoneStoreJson.encodeToString(next).toByteArray())

    companion object {
        /** Place lookups per pass: the geocoder is a shared, rate-limited service. */
        const val PLACES_PER_PASS = 10
        const val UNREADABLE_RETRY_MS = 6L * 3_600_000L
        const val LOOK_SIDE = 1_024
        private val JPEG_SIDES = listOf(2_048, 1_600, 1_200)
        private val JPEG_QUALITIES = listOf(80, 65, 50)

        /** The labels a model is fairly sure of, best first, as plain words. */
        fun labels(pairs: List<Pair<String, Float>>, atLeast: Float): List<String> = pairs
            .filter { it.second >= atLeast }
            .sortedByDescending { it.second }
            .map { it.first.replace('_', ' ').trim().take(PhonePhotoEntry.LABEL_CHARS) }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase(Locale.ROOT) }
            .take(PhonePhotoEntry.LABELS_MAX)

        /** Lines of text in a picture as one line, cut to what the host keeps. */
        fun joined(lines: List<String>): String? = lines.map { it.trim() }.filter { it.isNotEmpty() }
            .joinToString(" ").take(PhonePhotoEntry.TEXT_CHARS).ifEmpty { null }
    }
}

/** Writes the whole file or leaves the old one: a process killed halfway never leaves half a file. */
internal fun File.writeWhole(bytes: ByteArray) {
    parentFile?.mkdirs()
    val part = File(parentFile, "$name.part")
    part.writeBytes(bytes)
    if (!part.renameTo(this)) {
        part.delete()
        throw java.io.IOException("Couldn't save $name")
    }
}
