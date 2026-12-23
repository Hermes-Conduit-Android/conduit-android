package app.conduit.android.push

import android.app.Application
import android.app.NotificationManager
import android.graphics.Bitmap
import android.graphics.Color
import android.util.Base64
import androidx.core.app.NotificationCompat
import app.conduit.android.data.BotPictureStore
import app.conduit.android.proto.BotProfile
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    private val png = solidPng(Color.RED)

    private fun solidPng(color: Int): ByteArray = ByteArrayOutputStream().also {
        Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
            .compress(Bitmap.CompressFormat.PNG, 100, it)
    }.toByteArray()

    private fun avatarFile(key: String): File = File(
        context.filesDir,
        "notification-avatars/profile-${Base64.encodeToString(key.toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)}.png",
    )

    private fun centerPixel(bmp: Bitmap): Int = bmp.getPixel(bmp.width / 2, bmp.height / 2)

    private fun pixelOf(drawable: android.graphics.drawable.Drawable?): Int? = drawable?.let {
        val bmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        it.setBounds(0, 0, 16, 16)
        it.draw(android.graphics.Canvas(bmp))
        centerPixel(bmp)
    }

    private fun newNotifier(cache: NotificationAvatarCache) = PushNotifier(
        context, InMemoryPushStore().apply { notificationDetail = NotificationDetail.Previews },
        MemorySeenStore(), avatarCache = cache, dashboardScopeProvider = { "d" }, dashboardIdProvider = { "dash-1" },
    )

    private fun PushNotifier.post(
        id: String,
        profile: String?,
        type: String = "response.ready",
        sessionId: String? = null,
        roomId: String? = null,
        isBotChat: Boolean = false,
    ) = postDirectNotification(DirectAlert(id, type, profile, sessionId, roomId = roomId, body = id, collapseId = id, isBotChat = isBotChat))

    private fun active(id: Int? = null) = context.getSystemService(NotificationManager::class.java).activeNotifications
        .let { list -> if (id == null) list.single() else list.first { it.id == id } }.notification

    private fun messagePixels(id: Int? = null) =
        NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(active(id))!!.messages
            .map { pixelOf(it.person?.icon?.loadDrawable(context)) }

    private val roster = listOf(
        BotProfile(name = "atlas", hasAvatar = true),
        BotProfile(name = "nova"),
    )

    @Test
    fun `a copy dropped while the stored picture stays fresh is read again from the host`() = runTest {
        val cache = NotificationAvatarCache(context)
        val store = BotPictureStore(File(context.filesDir, "bot-pictures"))
        val reads = mutableListOf<String>()
        val read: suspend (String) -> ByteArray? = { name -> png.also { reads += name } }
        // A screen's read: the app writes the notification copy from every one of those.
        val screenRead: suspend () -> ByteArray? = { read("atlas")?.also { cache.put("atlas", it, "d") } }
        store.resolve("atlas", screenRead, this)

        cache.clear()
        store.resolve("atlas", screenRead, this)
        assertNull("the stored picture answers, so no screen refills the copy", cache.get("atlas", "d"))

        cache.readMissing(roster, "d", read = read)
        assertNotNull(cache.get("atlas", "d"))
        cache.readMissing(roster, "d", read = read)
        assertEquals(listOf("atlas", "atlas"), reads)
    }

    @Test
    fun `a failed read does not stop the others and is tried on the next roster`() = runTest {
        val cache = NotificationAvatarCache(context)
        val bots = listOf("atlas", "lyra", "vega").map { BotProfile(name = it, hasAvatar = true) }
        val reads = mutableListOf<String>()
        val read: suspend (String) -> ByteArray? = { name ->
            reads += name
            when (name) {
                "atlas" -> throw IOException("offline")
                "lyra" -> withTimeout(1) { delay(2); png } // the socket's call timeout
                else -> png
            }
        }

        cache.readMissing(bots, "d", read = read)
        cache.readMissing(bots, "d", read = read)

        assertEquals(listOf("atlas", "lyra", "vega", "atlas", "lyra"), reads)
    }

    @Test
    fun `a picture arriving after the dashboard was left is not kept`() = runTest {
        val cache = NotificationAvatarCache(context)
        val bots = listOf("atlas", "vega").map { BotProfile(name = it, hasAvatar = true) }
        val reads = mutableListOf<String>()
        var current = true

        cache.readMissing(bots, "d", isCurrent = { current }) { name ->
            reads += name
            current = false // the switch lands while the read is out
            png
        }

        assertNull(cache.get("atlas", "d"))
        assertEquals(listOf("atlas"), reads)
    }

    @Test
    fun `corrupt and empty files on disk are refetched and dropped on get`() = runTest {
        val cache = NotificationAvatarCache(context)
        avatarFile("d|atlas").apply { parentFile?.mkdirs(); writeBytes(ByteArray(0)) }
        val corrupt = avatarFile("d|vega").apply { parentFile?.mkdirs(); writeText("not-a-png") }
        assertNull(cache.get("vega", "d"))
        assertFalse(corrupt.exists())

        val reads = mutableListOf<String>()
        cache.readMissing(listOf("atlas", "vega").map { BotProfile(name = it, hasAvatar = true) }, "d") {
            reads += it; png
        }
        assertEquals(listOf("atlas", "vega"), reads)
        assertNotNull(cache.get("atlas", "d"))
        assertNotNull(cache.get("vega", "d"))
    }

    @Test
    fun `a clear or removal during an in-flight read prevents writing the picture back`() = runTest {
        val cache = NotificationAvatarCache(context)
        val bots = listOf(BotProfile(name = "atlas", hasAvatar = true))
        var reads = 0
        avatarFile("d|atlas").apply { parentFile?.mkdirs(); writeBytes(ByteArray(0)) }
        cache.readMissing(bots, "d") {
            reads++
            cache.removeWithoutPicture(listOf(BotProfile(name = "atlas")), "d")
            png
        }
        assertNull(cache.get("atlas", "d"))
        cache.readMissing(bots, "d") { reads++; cache.clear(); png }
        assertEquals(2, reads)
        assertNull(cache.get("atlas", "d"))
    }

    @Test
    fun `put ignores bytes when isCurrent flips false`() {
        val cache = NotificationAvatarCache(context)
        cache.put("atlas", png, "d", isCurrent = { false })
        assertNull(cache.get("atlas", "d"))
    }

    @Test
    fun `grouped reply refreshes prior sender portrait when photo loads or is removed`() {
        val cache = NotificationAvatarCache(context)
        val notifier = newNotifier(cache)
        val bundled = centerPixel(android.graphics.BitmapFactory.decodeResource(context.resources, app.conduit.android.R.drawable.ic_notification_large))

        notifier.post("r1", "atlas", sessionId = "bot-atlas", isBotChat = true)
        assertEquals(listOf<Int?>(bundled), messagePixels())

        cache.put("atlas", solidPng(Color.RED), "d")
        notifier.post("r2", "Atlas", sessionId = "bot-atlas", isBotChat = true)
        assertEquals(listOf<Int?>(Color.RED, Color.RED), messagePixels())

        cache.removeWithoutPicture(listOf(BotProfile(name = "atlas")), "d")
        notifier.post("r3", "atlas", sessionId = "bot-atlas", isBotChat = true)
        assertEquals(listOf<Int?>(bundled, bundled, bundled), messagePixels())
    }

    @Test
    fun `grouped room refreshes only the matching sender portrait`() {
        val cache = NotificationAvatarCache(context).apply { put("mira", solidPng(Color.BLUE), "d") }
        val notifier = newNotifier(cache)
        notifier.post("g1", "atlas", roomId = "room-1")
        notifier.post("g2", "mira", roomId = "room-1")
        cache.put("atlas", solidPng(Color.RED), "d")
        notifier.post("g3", "atlas", roomId = "room-1")
        assertEquals(listOf<Int?>(Color.RED, Color.BLUE, Color.RED), messagePixels())
    }

    @Test
    fun `default bot reply with null profile uses cached default avatar while room invite does not`() {
        val cache = NotificationAvatarCache(context).apply { put("default", solidPng(Color.GREEN), "d") }
        val notifier = newNotifier(cache)
        notifier.post("d1", null, sessionId = "s-default", isBotChat = true)
        val replyId = NotificationTracker.notificationIdFor("response.ready", "d1", "s-default", null, NotificationTracker.botConversationKey(null), "dash-1")
        assertEquals(listOf<Int?>(Color.GREEN), messagePixels(replyId))
        assertEquals(Color.GREEN, pixelOf(active(replyId).getLargeIcon()?.loadDrawable(context)))

        notifier.post("i1", null, type = "room.invite", roomId = "r-1")
        val inviteId = NotificationTracker.notificationIdFor("room.invite", "i1", "room:r-1", "r-1", null, "dash-1")
        assertFalse(Color.GREEN == pixelOf(active(inviteId).getLargeIcon()?.loadDrawable(context)))
    }
}
