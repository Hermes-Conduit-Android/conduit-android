package app.conduit.android.push

import android.app.Application
import android.graphics.Bitmap
import app.conduit.android.proto.BotProfile
import java.io.ByteArrayOutputStream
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
class NotificationAvatarRemovalTest {

    private val png = ByteArrayOutputStream().also {
        Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it)
    }.toByteArray()

    private fun cache() = NotificationAvatarCache(RuntimeEnvironment.getApplication())

    @Test
    fun `a bot the roster shows without a picture loses its copy, on disk too`() {
        val cache = cache()
        cache.put("Atlas", png, "d")
        cache.put("nova", png, "d")
        cache.put("atlas", png, "other")

        cache.removeWithoutPicture(
            listOf(BotProfile(name = "Atlas"), BotProfile(name = "nova", hasAvatar = true)),
            "d",
        )

        assertNull(cache.get("atlas", "d"))
        assertNull(cache().get("atlas", "d"))
        assertNotNull(cache().get("nova", "d"))
        assertNotNull(cache().get("atlas", "other"))
    }
}
