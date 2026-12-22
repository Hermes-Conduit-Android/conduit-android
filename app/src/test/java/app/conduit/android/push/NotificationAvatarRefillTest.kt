package app.conduit.android.push

import android.app.Application
import android.graphics.Bitmap
import app.conduit.android.data.BotPictureStore
import app.conduit.android.proto.BotProfile
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class)
class NotificationAvatarRefillTest {

    private val context get() = RuntimeEnvironment.getApplication()

    private val png = ByteArrayOutputStream().also {
        Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it)
    }.toByteArray()

    private val roster = listOf(
        BotProfile(name = "atlas", hasAvatar = true),
        BotProfile(name = "nova"),
    )

    @Test
    fun `a copy dropped while the stored picture stays fresh is read again from the host`() = runTest {
        val cache = NotificationAvatarCache(context)
        val store = BotPictureStore(File(context.filesDir, "bot-pictures"))
        val reads = mutableListOf<String>()
        val read: suspend (String) -> ByteArray? = { name -> png.also { reads += name; cache.put(name, it, "d") } }
        store.resolve("atlas", { read("atlas") }, this)

        cache.clear()
        store.resolve("atlas", { read("atlas") }, this)
        assertNull("the stored picture answers, so no screen refills the copy", cache.get("atlas", "d"))

        cache.readMissing(roster, "d") { read(it) }
        assertNotNull(cache.get("atlas", "d"))
        cache.readMissing(roster, "d") { read(it) }
        assertEquals(listOf("atlas", "atlas"), reads)
    }

    @Test
    fun `a failed read does not stop the others and is tried on the next roster`() = runTest {
        val cache = NotificationAvatarCache(context)
        val bots = listOf("atlas", "lyra", "vega").map { BotProfile(name = it, hasAvatar = true) }
        val reads = mutableListOf<String>()
        val read: suspend (String) -> Unit = { name ->
            reads += name
            when (name) {
                "atlas" -> throw IOException("offline")
                "lyra" -> withTimeout(1) { delay(2) } // the socket's call timeout
                else -> cache.put(name, png, "d")
            }
        }

        cache.readMissing(bots, "d", read)
        cache.readMissing(bots, "d", read)

        assertEquals(listOf("atlas", "lyra", "vega", "atlas", "lyra"), reads)
    }
}
