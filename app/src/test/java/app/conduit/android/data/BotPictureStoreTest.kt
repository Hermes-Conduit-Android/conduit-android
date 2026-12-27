package app.conduit.android.data

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The durable bot-picture copy both the pickers/headers and Bots Home read through. */
class BotPictureStoreTest {

    private lateinit var root: File
    private var now = 1_000_000L

    @Before fun setUp() {
        root = Files.createTempDirectory("bot-pictures-test").toFile()
        now = 1_000_000L
    }

    @After fun tearDown() {
        root.deleteRecursively()
    }

    private fun store(ttlMs: Long = 1_000L) =
        BotPictureStore(root, ttlMs = ttlMs, clock = { now }, ioDispatcher = Dispatchers.Unconfined)

    @Test
    fun `a stored picture survives a cold store and serves without the host`() = runTest {
        val bytes = byteArrayOf(1, 2, 3)
        assertTrue(store().put("atlas", bytes))

        var fetches = 0
        val served = store().resolve("atlas", fetch = { fetches += 1; byteArrayOf(9) }, scope = this)
        assertArrayEquals(bytes, served)
        assertEquals(0, fetches)
        // The copy is on disk, not only in the first store instance.
        assertArrayEquals(bytes, store().read("atlas")!!.bytes)
    }

    @Test
    fun `a stale copy serves at once and a changed re-read replaces it`() = runTest {
        now = 5_000L
        store().put("atlas", byteArrayOf(1))
        now += 2_000L // past the 1s TTL

        var fetches = 0
        var refreshed: ByteArray? = null
        val served = store().resolve(
            "atlas",
            fetch = { fetches += 1; byteArrayOf(2) },
            scope = this,
            onRefreshed = { refreshed = it },
        )
        // Instant stale serve: the background re-read has not run yet.
        assertArrayEquals(byteArrayOf(1), served)
        assertEquals(0, fetches)

        advanceUntilIdle()
        assertEquals(1, fetches)
        assertArrayEquals(byteArrayOf(2), refreshed)
        assertArrayEquals(byteArrayOf(2), store().read("atlas")!!.bytes)
    }

    @Test
    fun `a stale copy is kept when the background re-read fails`() = runTest {
        store().put("atlas", byteArrayOf(1))
        now += 2_000L

        val served = store().resolve(
            "atlas",
            fetch = { throw RuntimeException("host unreachable") },
            scope = this,
        )
        assertArrayEquals(byteArrayOf(1), served)
        advanceUntilIdle()
        assertArrayEquals(byteArrayOf(1), store().read("atlas")!!.bytes)
    }

    @Test
    fun `the TTL boundary decides staleness`() {
        val stored = BotPictureStore.Stored(byteArrayOf(1), fetchedAt = 10_000L)
        val store = store(ttlMs = 1_000L)
        assertFalse(store.isStale(stored, now = 10_999L))
        assertTrue(store.isStale(stored, now = 11_000L))
        assertFalse(store.isStale(stored, now = 9_000L))
    }

    @Test
    fun `an upload invalidates the stored copy instead of resurrecting it`() = runTest {
        val store = store()
        store.put("atlas", byteArrayOf(1))

        // The picker uploaded a new picture: Bots Home drops the stored
        // copy, then force-reads. The new bytes replace it…
        store.remove("atlas")
        val served = store.resolve(
            "atlas",
            fetch = { byteArrayOf(2) },
            scope = this,
            forceRefresh = true,
        )
        assertArrayEquals(byteArrayOf(2), served)
        assertArrayEquals(byteArrayOf(2), store.read("atlas")!!.bytes)

        // …and if that re-read finds nothing, the old picture stays gone.
        store.remove("atlas")
        val missing = store.resolve("atlas", fetch = { null }, scope = this, forceRefresh = true)
        assertNull(missing)
        assertNull(store.read("atlas"))
    }

    @Test
    fun `a fresh copy is re-read when forced`() = runTest {
        val store = store()
        store.put("atlas", byteArrayOf(1))
        var fetches = 0
        val served = store.resolve(
            "atlas",
            fetch = { fetches += 1; byteArrayOf(2) },
            scope = this,
            forceRefresh = true,
        )
        assertEquals(1, fetches)
        assertArrayEquals(byteArrayOf(2), served)
    }

    @Test
    fun `a fresh copy of another revision is replaced, and one of the same revision is served`() = runTest {
        store().resolve("atlas", fetch = { byteArrayOf(1) }, scope = this, revision = "png:1")
        var reads = 0
        val unread: suspend () -> ByteArray? = { reads += 1; null }
        assertArrayEquals(byteArrayOf(1), store().resolve("atlas", unread, this, revision = "png:1"))
        assertArrayEquals("not known yet", byteArrayOf(1), store().resolve("atlas", unread, this))
        assertEquals(0, reads)

        assertTrue(store().isOutdated("atlas", "png:2"))
        assertArrayEquals(byteArrayOf(2), store().resolve("atlas", { byteArrayOf(2) }, this, revision = "png:2"))
        assertFalse(store().isOutdated("atlas", "png:2"))
        assertArrayEquals(byteArrayOf(2), store().read("atlas")!!.bytes)
    }

    @Test
    fun `a changed picture that can't be read keeps the old one, still outdated`() = runTest {
        store().put("atlas", byteArrayOf(1), revision = "png:1")
        val served = store().resolve("atlas", { throw RuntimeException("offline") }, this, revision = "png:2")
        assertArrayEquals(byteArrayOf(1), served)
        assertTrue(store().isOutdated("atlas", "png:2"))
    }

    @Test
    fun `a picture without a copy here is outdated once its revision is known`() {
        assertTrue(store().isOutdated("atlas", "png:1"))
        assertFalse(store().isOutdated("atlas", null))
    }

    @Test
    fun `a day-old copy read again behind the screen never replaces a newer picture`() = runTest {
        val store = store().apply { put("atlas", byteArrayOf(1), fetchedAt = 0, revision = "png:1") }
        val shown = mutableListOf<ByteArray>()
        val late: suspend () -> ByteArray? = { delay(50); byteArrayOf(1, 1) }
        // Two screens: one gets the old copy with a read behind it, the other knows of the new picture.
        launch { store.resolve("atlas", { delay(10); byteArrayOf(2) }, this, revision = "png:2") }
        launch { store.resolve("atlas", late, this) { shown += it } }
        advanceUntilIdle()
        assertArrayEquals(byteArrayOf(2), store.read("atlas")!!.bytes)
        assertEquals("png:2", store.read("atlas")!!.revision)
        assertTrue(shown.isEmpty())
    }

    @Test
    fun `screens asking for a changed picture together share one fetch`() = runTest {
        val store = store().apply { put("atlas", byteArrayOf(1), revision = "png:1") }
        var fetches = 0
        repeat(3) {
            launch {
                val fetch: suspend () -> ByteArray? = { fetches += 1; delay(10); byteArrayOf(2) }
                assertArrayEquals(byteArrayOf(2), store.resolve("atlas", fetch, this, revision = "png:2"))
            }
        }
        advanceUntilIdle()
        assertEquals(1, fetches)
    }

    @Test
    fun `no host picture stores nothing`() = runTest {
        assertNull(store().resolve("atlas", fetch = { null }, scope = this))
        assertNull(store().resolve("atlas", fetch = { throw IllegalStateException("no route") }, scope = this))
        assertNull(store().read("atlas"))
        assertFalse(store().put("atlas", ByteArray(0)))
    }

    @Test
    fun `profile names are sanitized without collisions or traversal`() {
        val store = store()
        assertNotEquals(BotPictureStore.fileKey("a/b"), BotPictureStore.fileKey("a_b"))
        assertFalse(BotPictureStore.fileKey("../../etc").contains('/'))
        assertFalse(BotPictureStore.fileKey("../../etc").contains(File.separator))

        for (name in listOf("a/b", "..\\evil", "a b:c*d", "  padded  ")) {
            assertTrue(store.put(name, byteArrayOf(7)))
            assertArrayEquals(byteArrayOf(7), store.read(name)!!.bytes)
        }
        // Every file sits directly in the store root.
        root.listFiles()!!.forEach { file ->
            assertEquals(root.canonicalPath, file.parentFile!!.canonicalPath)
        }
    }

    @Test
    fun `a corrupt sidecar reads as missing`() {
        val store = store()
        store.put("atlas", byteArrayOf(1))
        root.listFiles()!!.first { it.name.endsWith(".meta") }.writeText("not a time")

        assertNull(store.read("atlas"))
    }
}
