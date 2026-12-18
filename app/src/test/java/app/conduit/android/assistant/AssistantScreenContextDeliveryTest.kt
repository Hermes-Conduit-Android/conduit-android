package app.conduit.android.assistant

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Looper
import android.provider.Settings
import android.service.voice.VoiceInteractionSession
import app.conduit.android.data.AppStrings
import app.conduit.android.data.AttachmentStaging
import app.conduit.android.data.ChatIds
import app.conduit.android.data.StageResult
import app.conduit.android.net.SocketState
import app.conduit.android.push.VisibleChat
import app.conduit.android.ui.ChatViewModel
import app.conduit.android.ui.ConduitConnection
import app.conduit.android.ui.FakeConnection
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AssistantScreenContextDeliveryTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val store = AssistantContextStore()

    @Before
    fun setUp() {
        AppStrings.resolver = null
        AssistantActivityTestHooks.reset()
        AssistantActivityTestHooks.signedIn = true
        AssistantActivityTestHooks.locked = false
        AssistantActivityTestHooks.keyguardLocked = false
        AssistantActivityTestHooks.contextStore = store
    }

    @After
    fun tearDown() {
        store.clear()
        AssistantActivityTestHooks.reset()
        VisibleChat.clear()
        VisibleChat.clearOverlay()
        AppStrings.resolver = null
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun withReadyActivity(
        token: String,
        chat: ChatViewModel,
        lockScreen: Boolean = false,
        block: (AssistantActivity) -> Unit,
    ) {
        val intent = Intent(app, AssistantActivity::class.java)
            .setAction(Intent.ACTION_ASSIST)
            .putExtra(AssistantActivity.EXTRA_TOKEN, token)
        val controller = Robolectric.buildActivity(AssistantActivity::class.java, intent).setup()
        idle()
        val activity = controller.get()
        activity.lockScreenMode = lockScreen
        activity.session = AssistantSession(chat, "default")
        activity.loadingConversation = false
        try {
            block(activity)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `systemScreenAccess reads android assist structure and screenshot toggles`() {
        val resolver = app.contentResolver
        assertNull(AssistantRole.systemScreenAccess(app).textEnabled)
        assertNull(AssistantRole.systemScreenAccess(app).screenshotEnabled)
        assertFalse(AssistantRole.systemScreenAccess(app).anyDisabled)

        Settings.Secure.putInt(resolver, "assist_structure_enabled", 0)
        Settings.Secure.putInt(resolver, "assist_screenshot_enabled", 0)
        val bothOff = AssistantRole.systemScreenAccess(app)
        assertTrue(bothOff.allDisabled)
        assertTrue(bothOff.anyDisabled)

        Settings.Secure.putInt(resolver, "assist_structure_enabled", 1)
        val shotOffOnly = AssistantRole.systemScreenAccess(app)
        assertFalse(shotOffOnly.allDisabled)
        assertTrue(shotOffOnly.anyDisabled)
        assertEquals(true, shotOffOnly.textEnabled)
        assertEquals(false, shotOffOnly.screenshotEnabled)

        Settings.Secure.putInt(resolver, "assist_screenshot_enabled", 1)
        assertFalse(AssistantRole.systemScreenAccess(app).anyDisabled)
    }

    @Test
    fun `voice interaction session keeps unfocused fallback and upgrades when focused window arrives`() {
        var launched: Intent? = null
        val session = ConduitVoiceInteractionSession(app).apply {
            testStore = store
            startOverlay = { launched = it }
        }
        session.onShow(Bundle(), VoiceInteractionSession.SHOW_WITH_ASSIST or VoiceInteractionSession.SHOW_WITH_SCREENSHOT)
        val token = store.current()?.token
        assertNotNull(token)
        assertEquals(token, launched?.getStringExtra(AssistantActivity.EXTRA_TOKEN))
        assertEquals(4_000L, ConduitVoiceInteractionSession.SESSION_TIMEOUT_MS)

        // Window 0 (unfocused) carries a valid URL; window 1 (focused) carries none: fallback survives.
        session.deliverAssistWindow(index = 0, count = 2, isFocused = false, structure = null, webUri = "https://fallback.example/page")
        assertFalse(store.forToken(token)!!.assistDone)
        assertEquals("https://fallback.example/page", store.forToken(token)!!.screen?.url)

        session.deliverAssistWindow(index = 1, count = 2, isFocused = true, structure = null, webUri = null)
        assertTrue(store.forToken(token)!!.assistDone)
        assertEquals("https://fallback.example/page", store.forToken(token)!!.screen?.url)

        // A late real screenshot upgrades an earlier null delivery before the session completes.
        session.onHandleScreenshot(null)
        assertTrue(store.forToken(token)!!.screenshotDone)
        assertNull(store.forToken(token)!!.screenshot)
        // Session finishes once complete, so let's also verify a fresh session where null screenshot arrives before assist completes.
        val session2 = ConduitVoiceInteractionSession(app).apply {
            testStore = store
            startOverlay = {}
        }
        session2.onShow(Bundle(), VoiceInteractionSession.SHOW_WITH_ASSIST or VoiceInteractionSession.SHOW_WITH_SCREENSHOT)
        val token2 = store.current()?.token
        assertNotNull(token2)
        session2.onHandleScreenshot(null)
        assertNull(store.forToken(token2)!!.screenshot)
        val shot = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        session2.onHandleScreenshot(shot)
        assertNotNull(store.forToken(token2)!!.screenshot)
    }

    @Test
    fun `sendPrompt waits for new chat open then attaches screenshot and wraps screen text`() {
        val sessionGate = CompletableDeferred<ChatIds>()
        val base = FakeConnection()
        val conn = object : ConduitConnection by base {
            override suspend fun createSession(): ChatIds = sessionGate.await()
        }
        val chat = ChatViewModel.forNew(conn)
        val token = "tok-send-both"
        store.beginSession(token, expectAssist = true, expectScreenshot = true)
        store.deliverAssist(token, AssistantScreenContext("Browser", "https://example.com", "Order total: $42", false))
        store.deliverScreenshot(token, Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888))

        val sentLatch = CountDownLatch(1)
        withReadyActivity(token, chat) { activity ->
            activity.sendPrompt(
                question = "Review my screen",
                attachScreenText = true,
                attachScreenshot = true,
                onSent = { sentLatch.countDown() },
            )
            // Complete session creation while screenshot staging/awaitOpen is in flight.
            sessionGate.complete(ChatIds(live = "live-42", stored = "stored-42"))
            val deadline = System.currentTimeMillis() + 5_000L
            while (base.sendCalls.isEmpty() && System.currentTimeMillis() < deadline) {
                idle()
                Thread.sleep(15L)
            }
            idle()
            assertTrue("onSent should fire after staging and open", sentLatch.await(2, TimeUnit.SECONDS))
            assertEquals(1, base.attachImageCalls.size)
            assertEquals("live-42", base.attachImageCalls.single().id)
            assertEquals("assistant-screenshot.jpg", base.attachImageCalls.single().filename)
            assertEquals(1, base.sendCalls.size)
            assertEquals("live-42", base.sendCalls.single().first)
            assertEquals(
                "[Screen context — App: Browser | URL: https://example.com]\nOrder total: $42\n\nReview my screen",
                base.sendCalls.single().second,
            )
            assertEquals(listOf(listOf("/staged/photo.png")), base.sendImages)
        }
    }

    @Test
    fun `sendPrompt stays strictly opt-in and never attaches context on lock screen`() {
        val conn = FakeConnection()
        val chat = ChatViewModel(conn, ChatIds(live = "live-1", stored = "stored-1"), ioDispatcher = Dispatchers.Unconfined)
        val token = "tok-opt-in"
        store.beginSession(token, expectAssist = true, expectScreenshot = true)
        store.deliverAssist(token, AssistantScreenContext("Notes", null, "Secret note", false))
        store.deliverScreenshot(token, Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888))

        withReadyActivity(token, chat, lockScreen = false) { activity ->
            var sent = false
            activity.sendPrompt("Plain question", attachScreenText = false, attachScreenshot = false, onSent = { sent = true })
            idle()
            assertTrue(sent)
            assertTrue(conn.attachImageCalls.isEmpty())
            assertEquals(listOf("live-1" to "Plain question"), conn.sendCalls)
        }

        conn.sendCalls.clear()
        withReadyActivity(token, chat, lockScreen = true) { activity ->
            var sent = false
            activity.sendPrompt("Lock question", attachScreenText = true, attachScreenshot = true, onSent = { sent = true })
            idle()
            assertTrue(sent)
            assertTrue(conn.attachImageCalls.isEmpty())
            assertEquals(listOf("live-1" to "Lock question"), conn.sendCalls)
        }
    }

    @Test
    fun `sendPrompt offline preserves draft deletes staged screenshot and reports error`() {
        val conn = FakeConnection().apply { state.value = SocketState.Closed }
        val chat = ChatViewModel(conn, ChatIds(live = "live-off", stored = "stored-off"), ioDispatcher = Dispatchers.Unconfined)
        val token = "tok-offline"
        store.beginSession(token, expectAssist = false, expectScreenshot = true)
        store.deliverScreenshot(token, Bitmap.createBitmap(12, 12, Bitmap.Config.ARGB_8888))

        val errorLatch = CountDownLatch(1)
        var sentCalled = false
        withReadyActivity(token, chat) { activity ->
            val beforeFiles = AttachmentStaging.directory(app).listFiles().orEmpty().map { it.name }.toSet()
            activity.sendPrompt(
                question = "Check this",
                attachScreenText = false,
                attachScreenshot = true,
                onSent = { sentCalled = true },
                onError = { errorLatch.countDown() },
            )
            val deadline = System.currentTimeMillis() + 5_000L
            while (errorLatch.count > 0 && System.currentTimeMillis() < deadline) {
                idle()
                Thread.sleep(15L)
            }
            idle()
            assertTrue(errorLatch.await(2, TimeUnit.SECONDS))
            assertFalse(sentCalled)
            assertEquals("Gateway connection is unavailable.", activity.errorMessage)
            assertTrue(conn.attachImageCalls.isEmpty())
            assertTrue(conn.sendCalls.isEmpty())
            val afterFiles = AttachmentStaging.directory(app).listFiles().orEmpty().map { it.name }.toSet()
            assertEquals(beforeFiles, afterFiles)
        }
    }

    @Test
    fun `stageScreenshot downscales large bitmaps into a valid staged jpeg`() {
        val conn = FakeConnection()
        val chat = ChatViewModel(conn, ChatIds(live = "live-scale", stored = "stored-scale"), ioDispatcher = Dispatchers.Unconfined)
        withReadyActivity("tok-scale", chat) { activity ->
            val big = Bitmap.createBitmap(2400, 1200, Bitmap.Config.ARGB_8888)
            try {
                val staged = activity.stageScreenshot(big)
                assertTrue("Expected Staged, got $staged", staged is StageResult.Staged)
                val attachment = (staged as StageResult.Staged).attachment
                assertEquals("image/jpeg", attachment.mimeType)
                assertEquals("assistant-screenshot.jpg", attachment.name)
                assertTrue((attachment.byteCount ?: 0L) > 0L)
                AttachmentStaging.delete(attachment)
            } finally {
                big.recycle()
            }
        }
    }
}
