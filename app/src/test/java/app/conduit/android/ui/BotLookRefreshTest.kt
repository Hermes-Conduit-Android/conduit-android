package app.conduit.android.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import app.conduit.android.data.BotPictureStore
import app.conduit.android.data.ChatIds
import app.conduit.android.proto.BotProfile
import app.conduit.android.proto.BotRosterSnapshot
import app.conduit.android.push.NotificationAvatarCache
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A bot renamed or given another picture on another device shows it here without a restart. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class)
class BotLookRefreshTest {

    private lateinit var root: File
    private val red = png(Color.RED)
    private val blue = png(Color.BLUE)
    private val connection = FakeConnection()
    private val reads = mutableListOf<String>()
    private var host: ByteArray? = red

    @Before fun setUp() {
        root = Files.createTempDirectory("bot-look").toFile()
    }

    @After fun tearDown() {
        root.deleteRecursively()
    }

    private fun png(color: Int): ByteArray = ByteArrayOutputStream().also {
        Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }.compress(Bitmap.CompressFormat.PNG, 100, it)
    }.toByteArray()

    private fun atlas(revision: String?, title: String = "Atlas", hasAvatar: Boolean = true) =
        BotProfile("atlas", botTitle = title, hasAvatar = hasAvatar, pictureRevision = revision)

    private fun colorOf(picture: ImageBitmap?): Int? = picture?.asAndroidBitmap()?.getPixel(4, 4)

    private fun waitUntil(what: String, done: () -> Boolean) {
        val end = System.currentTimeMillis() + 5_000
        while (!done()) {
            assertTrue(what, System.currentTimeMillis() < end)
            shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
    }

    /** Lets reads that should not happen show themselves. */
    private fun settle() = repeat(20) {
        shadowOf(android.os.Looper.getMainLooper()).idle()
        Thread.sleep(5)
    }

    private fun arrives(bot: BotProfile) {
        connection.botRosters.tryEmit(BotRosterSnapshot(listOf(bot)))
    }

    private fun showing(store: BotPictureStore?): BotsViewModel {
        connection.botAvatars["atlas"] = red
        connection.botRosterResult = BotRosterSnapshot(listOf(atlas("1")))
        return BotsViewModel(connection, pictureStore = store).also { vm ->
            waitUntil("the first picture") { colorOf(vm.state.value.pictures["atlas"]) == Color.RED }
            settle()
        }
    }

    @Test fun `Bots Home takes a new name and picture from any roster`() {
        val store = BotPictureStore(root)
        val vm = showing(store)

        connection.botAvatars["atlas"] = blue
        arrives(atlas("2", title = "Renamed"))
        waitUntil("the new picture") { colorOf(vm.state.value.pictures["atlas"]) == Color.BLUE }
        assertEquals("Renamed", vm.state.value.roster.single().displayLabel)
        waitUntil("the new picture on disk") { store.read("atlas")?.revision == "2" }
        assertTrue(blue.contentEquals(store.read("atlas")!!.bytes))
    }

    @Test fun `another combined dashboard's bot, which keeps no copy, changes too`() {
        val vm = showing(store = null)
        connection.botAvatars["atlas"] = blue
        arrives(atlas("2"))
        waitUntil("the new picture") { colorOf(vm.state.value.pictures["atlas"]) == Color.BLUE }
    }

    @Test fun `a removed picture goes, on disk too`() {
        val store = BotPictureStore(root)
        val vm = showing(store)
        arrives(atlas(null, hasAvatar = false))
        waitUntil("no picture") { vm.state.value.pictures.isEmpty() && store.read("atlas") == null }
    }

    @Test fun `the last picture stays while the new one can't be read, and the next roster tries again`() {
        val store = BotPictureStore(root)
        val vm = showing(store)

        connection.botAvatars -= "atlas"
        arrives(atlas("2"))
        settle()
        assertEquals(Color.RED, colorOf(vm.state.value.pictures["atlas"]))
        assertEquals("1", store.read("atlas")?.revision)

        connection.botAvatars["atlas"] = blue
        arrives(atlas("2"))
        waitUntil("the new picture") { colorOf(vm.state.value.pictures["atlas"]) == Color.BLUE }
    }

    @Test fun `a picture removed after its new one couldn't be read goes too`() {
        val vm = showing(BotPictureStore(root))
        connection.botAvatars -= "atlas"
        arrives(atlas("2"))
        settle()
        arrives(atlas(null, hasAvatar = false))
        waitUntil("no picture") { vm.state.value.pictures.isEmpty() }
    }

    @Test fun `a pull reads every picture again`() {
        val vm = showing(BotPictureStore(root))
        connection.botAvatars["atlas"] = blue
        vm.reload()
        settle()
        assertEquals("nothing says it changed", Color.RED, colorOf(vm.state.value.pictures["atlas"]))
        vm.refresh()
        waitUntil("the new picture") { colorOf(vm.state.value.pictures["atlas"]) == Color.BLUE }
    }

    @Test fun `an open chat shows its bot's new name`() {
        connection.botRosterResult = BotRosterSnapshot(listOf(BotProfile("default", botTitle = "Ellie")))
        val vm = ChatViewModel(connection, ChatIds("live", "stored"))
        waitUntil("the first name") { vm.resolvedAgentName() == "Ellie" }
        arrives(BotProfile("default", botTitle = "Renamed"))
        waitUntil("the new name") { vm.resolvedAgentName() == "Renamed" }
    }

    @Test fun `a chat's face is read once per picture and dropped with it`() {
        val pictures = BotPictureCache({ name -> host.also { reads += name } }, BotPictureStore(root))
        try {
            repeat(3) { pictures.load(atlas("1")) }
            waitUntil("the first picture") { colorOf(pictures.pictures["atlas"]) == Color.RED }
            pictures.load(atlas("1"))
            pictures.load("atlas")
            settle()
            assertEquals(1, reads.size)

            host = blue
            pictures.load(atlas("2"))
            waitUntil("the new picture") { colorOf(pictures.pictures["atlas"]) == Color.BLUE }
            assertEquals(2, reads.size)

            pictures.load(atlas(null, hasAvatar = false))
            assertNull(pictures.pictures["atlas"])
            pictures.load(atlas("3"))
            waitUntil("a picture given back") { pictures.pictures["atlas"] != null }
        } finally {
            pictures.close()
        }
    }

    @Test fun `a chat's face tries again while the new picture can't be read`() {
        val store = BotPictureStore(root).apply { put("atlas", red, revision = "1") }
        val pictures = BotPictureCache({ name -> reads += name; if (reads.size < 2) null else blue }, store)
        try {
            pictures.load(atlas("2"))
            waitUntil("the last picture meanwhile") { colorOf(pictures.pictures["atlas"]) == Color.RED }
            waitUntil("the new picture") {
                shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofSeconds(1)) // the wait between two tries
                colorOf(pictures.pictures["atlas"]) == Color.BLUE
            }
        } finally {
            pictures.close()
        }
    }

    @Test fun `an older picture that arrives late doesn't replace the newer one`() {
        val old = CompletableDeferred<ByteArray>()
        val pictures = BotPictureCache({ name -> reads += name; if (reads.size == 1) old.await() else blue }, null)
        try {
            pictures.load(atlas("1"))
            waitUntil("the first read") { reads.size == 1 }
            pictures.load(atlas("2"))
            waitUntil("the new picture") { colorOf(pictures.pictures["atlas"]) == Color.BLUE }
            old.complete(red)
            settle()
            assertEquals(Color.BLUE, colorOf(pictures.pictures["atlas"]))
        } finally {
            pictures.close()
        }
    }

    @Test fun `notifications take a changed picture with no screen open`() = runBlocking(Dispatchers.Default) {
        val store = BotPictureStore(root).apply { put("atlas", red, revision = "1") }
        val cache = NotificationAvatarCache(RuntimeEnvironment.getApplication()).apply { put("atlas", red, "d") }
        suspend fun roster(revision: String) = cache.readMissing(
            listOf(atlas(revision)), "d", isOutdated = { store.isOutdated(it.name, it.pictureRevision) },
        ) { name -> store.resolve(name, { blue.also { reads += name } }, this, revision = revision) }

        roster("1")
        assertEquals(Color.RED, cache.get("atlas", "d")!!.getPixel(96, 96))
        roster("2")
        roster("2")
        assertEquals(Color.BLUE, cache.get("atlas", "d")!!.getPixel(96, 96))
        assertEquals(1, reads.size)
    }
}
