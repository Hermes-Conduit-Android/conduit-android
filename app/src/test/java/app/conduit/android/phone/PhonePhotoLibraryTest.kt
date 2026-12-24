package app.conduit.android.phone

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.ZoneId
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhonePhotoLibraryTest {
    @get:Rule val folder = TemporaryFolder()

    private var clock = 1_765_000_000_000L
    private val seen = mutableListOf<String>()
    private val lookups = mutableListOf<Pair<Double, Double>>()
    private var wanted = true

    private inner class Catalog(var assets: List<PhonePhotoAsset>) : PhonePhotoCatalog {
        override var access = PhonePhotoAccess.FULL
        var origins = mapOf<String, PhonePhotoOrigin>()
        var broken = setOf<String>()
        var onNewest: () -> Unit = {}
        var pixels: (Int) -> Bitmap = { Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888) }
        override fun newest(limit: Int): List<PhonePhotoAsset>? = assets.sortedByDescending { it.atMillis }.take(limit).also { onNewest() }
        override fun origin(localId: String) = origins[localId] ?: PhonePhotoOrigin()
        var edits = mapOf<String, Int>()
        override fun version(localId: String): String? = if (assets.any { it.localId == localId }) "v${edits[localId] ?: 1}" else null
        override fun bitmap(localId: String, side: Int): Bitmap? = if (localId in broken) null else pixels(side).also { seen += localId }
    }

    private class Looker(var available: Boolean = true) : PhonePhotoLooker {
        var answer: suspend () -> PhonePhotoLooker.Look = { PhonePhotoLooker.Look.Seen(listOf("Dog"), "HELLO") }
        override val isAvailable get() = available
        override suspend fun look(bitmap: Bitmap) = answer()
    }

    private val looker = Looker()
    private var place: PhonePhotoPlace? = PhonePhotoPlace("Lisbon, Portugal")
    private val index by lazy { File(folder.root, "photos/index.json") }

    private fun assets(vararg n: Int) = n.map { PhonePhotoAsset("$it:1", 1_760_000_000_000L + it * 1_000L, width = 40, height = 30) }

    private fun library(catalog: Catalog) = PhonePhotoLibrary(
        catalog, looker, { latitude, longitude -> lookups += latitude to longitude; place }, index, now = { clock },
    )

    private fun PhonePhotoLibrary.pass(budget: Int = 60) = runBlocking { describeMore(budget, 20_000) { wanted } }
    private fun PhonePhotoLibrary.wire(): List<JsonObject> = runBlocking { descriptions(ZoneId.of("UTC"))!! }
    private fun List<JsonObject>.ids() = map { it.getValue("id").jsonPrimitive.content }
    private fun id(n: Int) = PhonePhotoEntry.idFor("$n:1")

    @Test
    fun `newest first, a few at a time, each photo once, and gone ones forgotten`() {
        val catalog = Catalog(assets(1, 2, 3))
        val library = library(catalog)
        assertEquals(PhonePhotoPass(changed = true, more = true), library.pass(budget = 2))
        assertEquals(listOf(id(3), id(2)), library.wire().ids())
        assertEquals(PhonePhotoProgress(2, 3), library.progress)
        assertEquals(PhonePhotoPass(changed = true, more = false), library.pass(budget = 2))
        assertEquals(PhonePhotoPass(changed = false, more = false), library.pass())
        assertEquals(listOf("3:1", "2:1", "1:1"), seen)

        catalog.assets = assets(1, 3, 4)
        library.pass()
        assertEquals(listOf(id(4), id(3), id(1)), library.wire().ids())

        // The next start of the app reads what was kept instead of looking again.
        seen.clear()
        val again = library(catalog)
        assertFalse(again.pass().changed)
        assertEquals(3, again.wire().size)
        assertTrue(seen.isEmpty())
    }

    @Test
    fun `an unreadable photo is left for later without holding up the older ones`() {
        val catalog = Catalog(assets(1, 2, 3)).apply { broken = setOf("3:1") }
        val library = library(catalog)
        library.pass(budget = 1)
        assertTrue(library.wire().isEmpty())
        library.pass(budget = 1)
        assertEquals(listOf(id(2)), library.wire().ids())

        catalog.broken = emptySet()
        library.pass()
        assertEquals(listOf(id(2), id(1)), library.wire().ids())
        clock += PhonePhotoLibrary.UNREADABLE_RETRY_MS
        library.pass()
        assertEquals(listOf(id(3), id(2), id(1)), library.wire().ids())
    }

    @Test
    fun `models still downloading hold up no description, and each photo is looked at once they're here`() {
        val library = library(Catalog(assets(1, 2, 3)))
        looker.answer = { PhonePhotoLooker.Look.NotReady }
        assertEquals(PhonePhotoPass(changed = true, more = true), library.pass(budget = 2))
        assertEquals("asked once, not for every photo", 1, seen.size)
        assertEquals(listOf(id(3), id(2)), library.wire().ids())
        assertTrue(library.wire().none { "labels" in it })
        library.pass(budget = 2)
        assertEquals(3, library.wire().size)
        assertEquals("nothing left to try until they come", PhonePhotoPass(changed = false, more = false), library.pass())

        looker.answer = { PhonePhotoLooker.Look.Seen(listOf("Cat"), null) }
        assertEquals(PhonePhotoPass(changed = true, more = true), library.pass(budget = 2))
        assertEquals(3, library.wire().size)
        assertEquals(PhonePhotoPass(changed = true, more = false), library.pass(budget = 2))
        assertTrue(library.wire().all { "labels" in it })
    }

    @Test
    fun `a phone without the models describes by date and place, and looks once it has them`() {
        looker.available = false
        val catalog = Catalog(assets(1)).apply { origins = mapOf("1:1" to PhonePhotoOrigin(38.72, -9.14)) }
        val library = library(catalog)
        library.pass()
        assertTrue(seen.isEmpty())
        val plain = library.wire().single()
        assertNull(plain["labels"])
        assertEquals("Lisbon, Portugal", plain.getValue("place").jsonPrimitive.content)
        assertFalse(library.pass().changed)

        looker.available = true
        // Not reached for want of the models: what it had stays.
        looker.answer = { PhonePhotoLooker.Look.NotReady }
        library.pass()
        assertEquals(1, library.wire().size)
        looker.answer = { PhonePhotoLooker.Look.Seen(listOf("Dog"), null) }
        library.pass()
        assertEquals("Dog", library.wire().single().getValue("labels").jsonArray.single().jsonPrimitive.content)
    }

    @Test
    fun `places are asked once per kilometre, again after a failure, and a few per pass`() {
        val catalog = Catalog(assets(1, 2)).apply {
            origins = mapOf("1:1" to PhonePhotoOrigin(38.7221, -9.1393), "2:1" to PhonePhotoOrigin(38.7219, -9.1391))
        }
        val library = library(catalog)
        place = null
        library.pass()
        assertNull(library.wire().first()["place"])
        lookups.clear()
        place = PhonePhotoPlace("Lisbon, Portugal")
        assertTrue(library.pass().changed)
        assertEquals(1, lookups.size)
        assertEquals(listOf("Lisbon, Portugal", "Lisbon, Portugal"), library.wire().map { it.getValue("place").jsonPrimitive.content })

        lookups.clear()
        val many = (1..15).toList().toIntArray()
        val spread = Catalog(assets(*many)).apply { origins = many.associate { "$it:1" to PhonePhotoOrigin(it.toDouble(), 1.0) } }
        index.delete()
        val other = library(spread)
        assertTrue(other.pass().more)
        assertEquals(PhonePhotoLibrary.PLACES_PER_PASS, lookups.size)
        assertFalse(other.pass().more)
        assertEquals(15, lookups.size)
    }

    @Test
    fun `sharing turned off during a pass leaves nothing behind`() {
        val library = library(Catalog(assets(1, 2)))
        looker.answer = { library.forget(); PhonePhotoLooker.Look.Seen(listOf("Dog"), null) }
        assertEquals(PhonePhotoPass(), library.pass())
        assertEquals("stops reading photos too", 1, seen.size)
        assertTrue(library.wire().isEmpty())
        assertFalse(index.exists())
        assertEquals(PhonePhotoProgress(), library.progress)
    }

    @Test
    fun `photos turned off during a pass keeps what was described, reads no more and looks up no place`() {
        val catalog = Catalog(assets(1, 2, 3)).apply { origins = mapOf("3:1" to PhonePhotoOrigin(38.72, -9.14)) }
        val library = library(catalog)
        looker.answer = { if (seen.size == 2) wanted = false; PhonePhotoLooker.Look.Seen(listOf("Dog"), null) }
        library.pass()
        assertEquals(2, seen.size)
        assertEquals(listOf(id(3)), library.wire().ids())
        assertTrue(lookups.isEmpty())
        wanted = true
        library.pass()
        assertEquals(3, library.wire().size)
        assertEquals(1, lookups.size)
    }

    @Test
    fun `losing access isn't taken for the photos being deleted`() {
        val catalog = Catalog(assets(1, 2))
        val library = library(catalog)
        library.pass()
        catalog.assets = emptyList()
        catalog.onNewest = { catalog.access = PhonePhotoAccess.DENIED }
        library.pass()
        assertNull("nothing to say while it can't look", runBlocking { library.descriptions(ZoneId.of("UTC")) })
        catalog.assets = assets(1, 2)
        catalog.onNewest = {}
        catalog.access = PhonePhotoAccess.FULL
        assertEquals(2, library.wire().size)
    }

    @Test
    fun `access narrowed to some photos counts at once, before the next pass`() {
        val catalog = Catalog(assets(1, 2))
        val library = library(catalog)
        library.pass()
        catalog.access = PhonePhotoAccess.LIMITED
        catalog.assets = assets(1)
        assertEquals(listOf(id(1)), library.wire().ids())
        runBlocking {
            assertTrue(library.isReadable(id(1)))
            assertFalse(library.isReadable(id(2)))
        }
    }

    @Test
    fun `only the version the card showed can be sent`() = runBlocking {
        val catalog = Catalog(assets(1))
        val library = library(catalog)
        library.pass()
        assertNull("never shown", library.jpeg(id(1), 1_400_000))
        assertNotNull(library.thumbnail(id(1), 256))
        assertNotNull(library.jpeg(id(1), 1_400_000))

        catalog.edits = mapOf("1:1" to 2)
        assertNull("edited since", library.jpeg(id(1), 1_400_000))
        assertNotNull(library.thumbnail(id(1), 256))
        assertNotNull(library.jpeg(id(1), 1_400_000))

        catalog.pixels = { catalog.edits = mapOf("1:1" to 3); Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888) }
        assertNull("edited while it was read", library.jpeg(id(1), 1_400_000))
    }

    @Test
    fun `a photo newer ones pushed out of the described ones can still be shown and sent`() = runBlocking {
        val catalog = Catalog(assets(1))
        val library = library(catalog)
        library.pass()
        assertNotNull(library.thumbnail(id(1), 256))
        catalog.assets = assets(*IntArray(PhoneSyncLimits.MAX_PHOTOS + 1) { it + 1 })
        library.pass(budget = 1)
        assertFalse(id(1) in library.wire().ids())
        assertTrue(library.isReadable(id(1)))
        assertNotNull(library.jpeg(id(1), 1_400_000))
        assertNotNull(library.thumbnail(id(1), 256))
        catalog.assets = assets(2)
        assertFalse(library.isReadable(id(1)))
    }

    @Test
    fun `the wire form keeps the camera's offset and the host's limits`() {
        val entry = PhonePhotoEntry(
            id = "ph_1", localId = "1:1", atMillis = 1_785_834_000_000L, offset = "+09:00", screenshot = true, favorite = true,
            labels = List(20) { "label $it" }, text = "x".repeat(400), place = "p".repeat(200), width = 0, height = 200_000,
        )
        val wire = entry.toWireJson(ZoneId.of("UTC"))
        assertEquals("2026-08-04T18:00:00+09:00", wire.getValue("at").jsonPrimitive.content)
        assertEquals("screenshot", wire.getValue("kind").jsonPrimitive.content)
        assertEquals(12, wire.getValue("labels").jsonArray.size)
        assertEquals(300, wire.getValue("text").jsonPrimitive.content.length)
        assertEquals(100, wire.getValue("place").jsonPrimitive.content.length)
        assertEquals("1", wire.getValue("w").jsonPrimitive.content)
        assertEquals("100000", wire.getValue("h").jsonPrimitive.content)
        // Neither the phone's own identifier nor the position leaves the phone.
        assertEquals(setOf("id", "at", "kind", "favorite", "w", "h", "labels", "text", "place"), wire.keys)
        assertEquals("2026-08-04T09:00:00Z", entry.copy(offset = "nonsense").toWireJson(ZoneId.of("UTC")).getValue("at").jsonPrimitive.content)
        assertTrue(Regex("ph_[0-9a-f]{16}").matches(PhonePhotoEntry.idFor("1:1")))
    }

    @Test
    fun `the camera's own time wins over the library's`() {
        val catalog = Catalog(assets(1)).apply { origins = mapOf("1:1" to PhonePhotoOrigin(offset = "+09:00", takenMillis = 1_785_834_000_000L)) }
        val library = library(catalog)
        library.pass()
        assertEquals("2026-08-04T18:00:00+09:00", library.wire().single().getValue("at").jsonPrimitive.content)
    }

    @Test
    fun `a photo dated before 2000 stays here`() {
        val library = library(Catalog(listOf(PhonePhotoAsset("1:1", 0L)) + assets(2)))
        library.pass()
        assertEquals(listOf(id(2)), library.wire().ids())
        assertEquals(1, library.progress.described)
    }

    @Test
    fun `labels are plain words, best first, and text is one line`() {
        val pairs = listOf("sky" to 0.6f, "Mobile_phone" to 0.9f, "Sky" to 0.8f, "Mud" to 0.2f, " " to 0.9f)
        assertEquals(listOf("Mobile phone", "Sky"), PhonePhotoLibrary.labels(pairs, 0.5f))
        assertEquals("Gate 12 Boarding", PhonePhotoLibrary.joined(listOf(" Gate 12 ", "", "Boarding")))
        assertNull(PhonePhotoLibrary.joined(listOf(" ", "")))
    }

    @Test
    fun `the picture to send is a jpeg that fits`() {
        val noise = Random(1)
        val catalog = Catalog(assets(1)).apply {
            pixels = { side ->
                val edge = side / 8
                Bitmap.createBitmap(IntArray(edge * edge) { Color.rgb(noise.nextInt(256), noise.nextInt(256), noise.nextInt(256)) }, edge, edge, Bitmap.Config.ARGB_8888)
            }
        }
        val library = library(catalog)
        library.pass()
        runBlocking {
            assertNotNull(library.thumbnail(id(1), 256))
            val whole = library.jpeg(id(1), 1_400_000)!!
            assertEquals(PictureType.JPEG, PictureType.of(whole))
            val small = library.jpeg(id(1), whole.size - 1)!!
            assertTrue(small.size < whole.size)
            assertNull(library.jpeg(id(1), 100))
            assertNull(library.jpeg("ph_unknown", 1_400_000))
            catalog.broken = setOf("1:1")
            assertNull(library.thumbnail(id(1), 256))
        }
    }
}
