package app.conduit.android.phone

import android.graphics.Bitmap
import app.conduit.android.location.LocationBinding
import app.conduit.android.location.bool
import app.conduit.android.location.string
import app.conduit.android.net.BoundDestinationChangedException
import app.conduit.android.net.DashboardHttpException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.time.ZoneId
import java.util.Base64

private class FakePhotoSource : PhonePhotoSource {
    override var access = PhonePhotoAccess.FULL
    override val progress get() = PhonePhotoProgress(photos.size, photos.size)
    var photos = listOf<PhonePhotoEntry>()
    var picture: ByteArray? = byteArrayOf(-1, -40, -1, 7, 8, 9)
    var jpegReads = 0
    var forgotten = 0
    var onDescriptions: () -> Unit = {}
    var describing: suspend () -> PhonePhotoPass = { PhonePhotoPass() }
    var wanted: () -> Boolean = { true }

    override suspend fun describeMore(budget: Int, forMillis: Long, wanted: () -> Boolean): PhonePhotoPass { this.wanted = wanted; return describing() }
    var libraryReadable = true
    var onJpeg: suspend () -> Unit = {}
    var onReadable: () -> Unit = {}
    var excluded = setOf<String>()
    override suspend fun descriptions(zone: ZoneId): List<JsonObject>? = photos.map { it.toWireJson(zone) }.also { onDescriptions() }.takeIf { libraryReadable }
    override suspend fun isReadable(photoId: String): Boolean { onReadable(); return access.canRead && photoId !in excluded }
    override suspend fun thumbnail(photoId: String, side: Int): Bitmap? = null
    override suspend fun jpeg(photoId: String, maxBytes: Int): ByteArray? { jpegReads += 1; onJpeg(); return picture }
    override fun forget() { forgotten += 1; photos = emptyList() }
}

/** Photos over the sealed phone sync (iOS `PhoneSyncTests` photo cases). */
class PhonePhotoSyncTest {
    @get:Rule val folder = TemporaryFolder()

    private val host = FakePhoneHost()
    private val source = FakePhotoSource()
    private val uploads: File by lazy { File(folder.root, "uploads") }
    private val prefs = PhoneSyncPreferences(destination = LocationBinding("dash-1", "default", "hermes.local"), photos = true)

    private fun engine(state: PhoneSyncState = PhoneSyncState(), keys: InMemoryKeyStore = InMemoryKeyStore()) = PhoneSyncEngine(
        keys = keys, host = host.call, calendarSource = FakeCalendarSource(), initialPreferences = prefs, initialState = state,
        now = { 1_765_000_000_000L }, zone = { ZoneId.of("UTC") }, photoSource = source, photoUploadsFolder = uploads,
    )

    private fun photo(n: Int, vararg labels: String) =
        PhonePhotoEntry(id = "ph_$n", localId = "$n:1", atMillis = 1_760_000_000_000L + n, labels = labels.toList())

    private fun ask(id: String = "ch_1", photoId: String = "ph_1") = buildJsonObject {
        put("id", id); put("kind", "send_photo")
        put("target", buildJsonObject { put("photo_id", photoId) })
        put("fields", buildJsonObject { put("taken", "2026-08-04T10:00:00+01:00"); put("place", "Lisbon, Portugal") })
    }

    private fun photosIn(batch: JsonObject) = batch["photos"]?.jsonObject
    private fun ids(section: JsonObject?, list: String = "upsert") =
        section?.get(list)?.jsonArray?.map { (it as? JsonObject)?.string("id") ?: it.jsonPrimitive.content }
    private fun outcomes() = host.reportedResults.map { it.string("id") to it.string("outcome") }

    @Test
    fun `descriptions replace what the host has once, then only changes go`() = runBlocking {
        source.photos = listOf(photo(2, "Beach"), photo(1))
        val engine = engine()
        assertEquals(PhoneSyncOutcome.Synced, engine.sync())
        val first = photosIn(host.batches.single())
        assertEquals(true, first?.bool("full"))
        assertEquals(listOf("ph_2", "ph_1"), ids(first))
        assertEquals(true, host.batches.single()["sharing"]!!.jsonObject.bool("photos"))

        engine.sync()
        assertEquals("nothing new, nothing sent", 1, host.batches.size)

        source.photos = listOf(photo(3), photo(2, "Beach", "Sky"))
        engine.sync()
        val next = photosIn(host.batches.last())
        assertEquals(false, next?.bool("full"))
        assertEquals(listOf("ph_3", "ph_2"), ids(next))
        assertEquals(listOf("ph_1"), ids(next, "delete"))
        assertEquals(engine.state.value, PhoneSyncState.fromJson(engine.state.value.toJson()))
    }

    @Test
    fun `without access to the library the host hears photos is off`() = runBlocking {
        source.photos = listOf(photo(1))
        source.access = PhonePhotoAccess.DENIED
        engine().sync()
        assertNull(photosIn(host.batches.single()))
        assertEquals(false, host.batches.single()["sharing"]!!.jsonObject.bool("photos"))
    }

    @Test
    fun `access taken away while a pass gets ready keeps the descriptions here, and giving it back sends them whole`() = runBlocking {
        source.photos = listOf(photo(1))
        val engine = engine()
        engine.sync()
        source.photos = listOf(photo(2), photo(1))
        source.onDescriptions = { source.access = PhonePhotoAccess.DENIED }
        engine.sync()
        val stripped = host.batches.last()
        assertNull(photosIn(stripped))
        assertEquals(false, stripped["sharing"]!!.jsonObject.bool("photos"))
        assertNull(engine.state.value.photoHashes)

        source.onDescriptions = {}
        source.access = PhonePhotoAccess.LIMITED
        engine.sync()
        val back = photosIn(host.batches.last())
        assertEquals(true, back?.bool("full"))
        assertEquals(listOf("ph_2", "ph_1"), ids(back))
    }

    @Test
    fun `a photo goes only after yes on its card, once`() = runBlocking {
        val engine = engine()
        host.pendingChanges = listOf(ask())
        engine.sync()
        val prompt = engine.prompts.value.single()
        assertEquals("ph_1", prompt.change.photoId)
        assertEquals("Lisbon, Portugal", prompt.change.fields.place)
        assertEquals(0, source.jpegReads)
        assertTrue(host.photoFiles.isEmpty())

        engine.answer(prompt, approve = true)
        assertEquals(mapOf("ch_1" to "ph_1"), engine.state.value.photoUploads)
        assertTrue(uploads.listFiles()!!.single().name == "ch_1.jpg")

        assertEquals(PhoneSyncOutcome.Synced, engine.sync())
        assertArrayEquals(source.picture, Base64.getDecoder().decode(host.photoFiles["ch_1"]))
        assertEquals(listOf<Pair<String?, String?>>("ch_1" to "applied"), outcomes())
        assertTrue(engine.prompts.value.isEmpty())
        assertTrue(engine.state.value.photoUploads.isEmpty())
        assertTrue(uploads.listFiles()!!.isEmpty())

        engine.sync()
        assertEquals(1, host.batches.count { "photo_files" in it })
    }

    @Test
    fun `not now reads and sends nothing`() = runBlocking {
        val engine = engine()
        host.pendingChanges = listOf(ask())
        engine.sync()
        engine.answer(engine.prompts.value.single(), approve = false)
        engine.sync()
        assertEquals(listOf<Pair<String?, String?>>("ch_1" to "dismissed"), outcomes())
        assertEquals(0, source.jpegReads)
        assertTrue(host.batches.none { "photo_files" in it })
    }

    @Test
    fun `a pulse approval or an auto flag never sends a photo without its card`() = runBlocking {
        val engine = engine()
        engine.approveFromCard("ch_1", PhoneChange.Kind.ADD_EVENT, engine.sharingSession)
        engine.savePreferences(prefs.copy(autoAdd = true))
        host.pendingChanges = listOf(JsonObject(ask() + ("auto" to kotlinx.serialization.json.JsonPrimitive(true))))
        engine.sync()
        assertEquals(listOf("ch_1"), engine.prompts.value.map { it.id })
        assertEquals(0, source.jpegReads)
    }

    @Test
    fun `a lost connection keeps the yes, asks nothing twice, and lets other changes through`() = runBlocking {
        val keys = InMemoryKeyStore()
        val engine = engine(keys = keys)
        host.pendingChanges = listOf(ask())
        engine.sync()
        engine.answer(engine.prompts.value.single(), approve = true)

        host.photoFileError = IOException("offline")
        host.pendingChanges = listOf(ask(), ask("ch_2", "ph_2"))
        assertTrue(engine.sync() is PhoneSyncOutcome.Failed)
        assertEquals(listOf("ch_2"), engine.prompts.value.map { it.id })
        assertEquals(mapOf("ch_1" to "ph_1"), engine.state.value.photoUploads)

        // The app was closed meanwhile.
        val restarted = engine(PhoneSyncState.fromJson(engine.state.value.toJson()), keys)
        host.photoFileError = null
        assertEquals(PhoneSyncOutcome.Synced, restarted.sync())
        assertNotNull(host.photoFiles["ch_1"])
        assertEquals(listOf("ch_2"), restarted.prompts.value.map { it.id })
    }

    @Test
    fun `a photo the host won't take says so and waits no more`() = runBlocking {
        val engine = engine()
        host.pendingChanges = listOf(ask())
        engine.sync()
        engine.answer(engine.prompts.value.single(), approve = true)
        host.photoFileError = DashboardHttpException(413, "too large")
        assertEquals(PhoneSyncOutcome.Synced, engine.sync())
        assertEquals(listOf<Pair<String?, String?>>("ch_1" to "failed"), outcomes())
        assertEquals("ch_1", engine.changeError.value?.id)
        assertTrue(uploads.listFiles()!!.isEmpty())
    }

    @Test
    fun `a photo Hermes no longer waits for isn't reported as sent`() = runBlocking {
        val engine = engine()
        host.pendingChanges = listOf(ask())
        engine.sync()
        engine.answer(engine.prompts.value.single(), approve = true)
        host.pendingChanges = emptyList()
        engine.sync()
        assertEquals(listOf<Pair<String?, String?>>("ch_1" to "failed"), outcomes())
        assertTrue(host.photoFiles.isEmpty())
    }

    @Test
    fun `a photo gone from the phone fails instead of going`() = runBlocking {
        source.picture = null
        val engine = engine()
        host.pendingChanges = listOf(ask())
        engine.sync()
        engine.answer(engine.prompts.value.single(), approve = true)
        engine.sync()
        assertEquals(listOf<Pair<String?, String?>>("ch_1" to "failed"), outcomes())
        assertEquals("ch_1", engine.changeError.value?.id)
        assertTrue(host.batches.none { "photo_files" in it })
    }

    @Test
    fun `turning photos off drops a picture still waiting to go`() = runBlocking {
        val engine = engine()
        host.pendingChanges = listOf(ask())
        engine.sync()
        engine.answer(engine.prompts.value.single(), approve = true)
        engine.savePreferences(prefs.copy(photos = false, status = true))
        assertTrue(engine.state.value.photoUploads.isEmpty())
        assertTrue(uploads.listFiles()!!.isEmpty())
        engine.sync()
        assertTrue(host.photoFiles.isEmpty())
        assertEquals(listOf<Pair<String?, String?>>("ch_1" to "failed"), outcomes())
    }

    private fun PhoneSyncEngine.photosOffAndOn() {
        savePreferences(prefs.copy(photos = false, status = true))
        savePreferences(prefs.copy(status = true))
    }

    @Test
    fun `photos off and on again while the picture is read takes the yes back`() = runBlocking {
        val engine = engine()
        host.pendingChanges = listOf(ask())
        engine.sync()
        source.onJpeg = { engine.photosOffAndOn() }
        engine.answer(engine.prompts.value.single(), approve = true)
        assertTrue(engine.state.value.photoUploads.isEmpty())
        engine.sync()
        assertTrue(host.batches.none { "photo_files" in it })
        assertEquals(listOf<Pair<String?, String?>>("ch_1" to "failed"), outcomes())
        assertTrue(uploads.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `photos off and on again right before the picture goes takes the yes back`() = runBlocking {
        val engine = engine()
        host.pendingChanges = listOf(ask())
        engine.sync()
        engine.answer(engine.prompts.value.single(), approve = true)
        source.onReadable = { engine.photosOffAndOn() }
        engine.sync()
        assertTrue(host.batches.none { "photo_files" in it })
        assertEquals(listOf<Pair<String?, String?>>("ch_1" to "failed"), outcomes())
        assertNull(engine.changeError.value)
    }

    @Test
    fun `a photo Conduit may no longer see doesn't go, whatever was said before`() = runBlocking {
        val engine = engine()
        host.pendingChanges = listOf(ask())
        engine.sync()
        engine.answer(engine.prompts.value.single(), approve = true)
        source.access = PhonePhotoAccess.LIMITED
        source.excluded = setOf("ph_1")
        engine.sync()
        assertTrue(host.batches.none { "photo_files" in it })
        assertEquals(listOf<Pair<String?, String?>>("ch_1" to "failed"), outcomes())
        assertTrue(uploads.listFiles()!!.isEmpty())
    }

    @Test
    fun `a library that can't be read deletes nothing on the host`() = runBlocking {
        source.photos = listOf(photo(1))
        val engine = engine()
        engine.sync()
        source.libraryReadable = false
        engine.sync()
        assertEquals(1, host.batches.size)
        source.libraryReadable = true
        source.photos = listOf(photo(2), photo(1))
        engine.sync()
        assertEquals(listOf("ph_2"), ids(photosIn(host.batches.last())))
    }

    @Test
    fun `a photo that fails after sharing was forgotten shows no error`() = runBlocking {
        val engine = engine()
        host.pendingChanges = listOf(ask())
        engine.sync()
        source.onJpeg = { engine.forgetLocal(); source.picture = null }
        engine.answer(engine.prompts.value.single(), approve = true)
        assertNull(engine.changeError.value)
        assertNull(engine.lastError.value)
    }

    @Test
    fun `turning sharing off deletes the descriptions and waiting pictures`() = runBlocking {
        val engine = engine()
        host.pendingChanges = listOf(ask())
        engine.sync()
        engine.answer(engine.prompts.value.single(), approve = true)
        engine.turnOff(deleteFromHost = true)
        assertEquals(1, source.forgotten)
        assertFalse(uploads.exists())
        assertTrue(engine.state.value.photoUploads.isEmpty())
    }

    @Test
    fun `describing photos never holds up a card`() = runBlocking {
        val release = CompletableDeferred<Unit>()
        source.describing = { release.await(); PhonePhotoPass(changed = true) }
        val engine = engine()
        val describing = async { engine.describePhotos() }
        host.pendingChanges = listOf(ask())
        withTimeout(5_000) { engine.sync() }
        assertEquals(listOf("ch_1"), engine.prompts.value.map { it.id })
        assertFalse(describing.isCompleted)
        release.complete(Unit)
        assertTrue(describing.await().changed)
    }

    @Test
    fun `switching dashboards before a photo went keeps the yes for its own host`() = runBlocking {
        val engine = engine()
        host.pendingChanges = listOf(ask())
        engine.sync()
        engine.answer(engine.prompts.value.single(), approve = true)
        host.photoFileError = BoundDestinationChangedException()
        assertEquals(PhoneSyncOutcome.Unfinished, engine.sync())
        assertNull(engine.lastError.value)
        assertEquals(mapOf("ch_1" to "ph_1"), engine.state.value.photoUploads)
        assertTrue(host.reportedResults.isEmpty())

        host.photoFileError = null
        assertEquals(PhoneSyncOutcome.Synced, engine.sync())
        assertNotNull(host.photoFiles["ch_1"])
    }

    @Test
    fun `turning photos off stops a pass that is describing them`() = runBlocking {
        val engine = engine()
        var before = false
        source.describing = {
            before = source.wanted()
            engine.savePreferences(prefs.copy(photos = false, status = true))
            PhonePhotoPass()
        }
        engine.describePhotos()
        assertTrue(before)
        assertFalse(source.wanted())
    }

    @Test
    fun `photos aren't described while they aren't shared`() = runBlocking {
        source.describing = { error("described") }
        val engine = engine()
        engine.savePreferences(prefs.copy(photos = false, status = true))
        assertEquals(PhonePhotoPass(), engine.describePhotos())
        engine.savePreferences(prefs)
        source.access = PhonePhotoAccess.DENIED
        assertEquals(PhonePhotoPass(), engine.describePhotos())
    }
}
