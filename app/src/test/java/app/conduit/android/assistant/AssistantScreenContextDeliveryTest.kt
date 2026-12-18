package app.conduit.android.assistant

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Looper
import android.provider.Settings
import android.service.voice.VoiceInteractionSession
import app.conduit.android.data.*
import app.conduit.android.net.SocketState
import app.conduit.android.push.VisibleChat
import app.conduit.android.ui.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import org.junit.*
import org.junit.Assert.*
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

    @Before fun setUp() {
        AppStrings.resolver = null; AssistantActivityTestHooks.reset()
        AssistantActivityTestHooks.signedIn = true; AssistantActivityTestHooks.locked = false
        AssistantActivityTestHooks.keyguardLocked = false; AssistantActivityTestHooks.contextStore = store
    }

    @After fun tearDown() {
        store.clear(); AssistantActivityTestHooks.reset()
        VisibleChat.clear(); VisibleChat.clearOverlay(); AppStrings.resolver = null
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun awaitUntil(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000L
        while (!done() && System.currentTimeMillis() < deadline) { idle(); Thread.sleep(15L) }
        idle()
    }

    private fun withReadyActivity(token: String, chat: ChatViewModel, lockScreen: Boolean = false, block: (AssistantActivity) -> Unit) {
        val intent = Intent(app, AssistantActivity::class.java).setAction(Intent.ACTION_ASSIST).putExtra(AssistantActivity.EXTRA_TOKEN, token)
        val controller = Robolectric.buildActivity(AssistantActivity::class.java, intent).setup()
        idle()
        val activity = controller.get().apply { lockScreenMode = lockScreen; session = AssistantSession(chat, "default"); loadingConversation = false }
        try { block(activity) } finally { controller.pause().stop().destroy() }
    }

    @Test fun `systemScreenAccess reads android assist structure and screenshot toggles`() {
        val r = app.contentResolver
        AssistantRole.systemScreenAccess(app).let { assertNull(it.textEnabled); assertNull(it.screenshotEnabled); assertFalse(it.anyDisabled) }
        Settings.Secure.putInt(r, "assist_structure_enabled", 0); Settings.Secure.putInt(r, "assist_screenshot_enabled", 0)
        AssistantRole.systemScreenAccess(app).let { assertTrue(it.allDisabled); assertTrue(it.anyDisabled) }
        Settings.Secure.putInt(r, "assist_structure_enabled", 1)
        AssistantRole.systemScreenAccess(app).let { assertFalse(it.allDisabled); assertTrue(it.anyDisabled); assertEquals(true, it.textEnabled); assertEquals(false, it.screenshotEnabled) }
        Settings.Secure.putInt(r, "assist_screenshot_enabled", 1)
        assertFalse(AssistantRole.systemScreenAccess(app).anyDisabled)
    }

    @Test fun `voice interaction session keeps unfocused fallback and upgrades when focused window arrives`() {
        var launched: Intent? = null
        val session = ConduitVoiceInteractionSession(app).apply { testStore = store; startOverlay = { launched = it } }
        val flags = VoiceInteractionSession.SHOW_WITH_ASSIST or VoiceInteractionSession.SHOW_WITH_SCREENSHOT
        session.onShow(Bundle(), flags)
        val token = store.current()?.token
        assertNotNull(token); assertEquals(token, launched?.getStringExtra(AssistantActivity.EXTRA_TOKEN))
        assertEquals(4_000L, ConduitVoiceInteractionSession.SESSION_TIMEOUT_MS)

        session.deliverAssistWindow(0, 2, isFocused = false, null, "https://fallback.example/page")
        assertFalse(store.forToken(token)!!.assistDone); assertEquals("https://fallback.example/page", store.forToken(token)!!.screen?.url)
        session.deliverAssistWindow(1, 2, isFocused = true, null, null)
        assertTrue(store.forToken(token)!!.assistDone); assertEquals("https://fallback.example/page", store.forToken(token)!!.screen?.url)

        session.onHandleScreenshot(null)
        assertTrue(store.forToken(token)!!.screenshotDone); assertNull(store.forToken(token)!!.screenshot)

        val session2 = ConduitVoiceInteractionSession(app).apply { testStore = store; startOverlay = {} }
        session2.onShow(Bundle(), flags)
        val token2 = store.current()?.token!!
        session2.onHandleScreenshot(null); assertNull(store.forToken(token2)!!.screenshot)
        session2.onHandleScreenshot(Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888))
        assertNotNull(store.forToken(token2)!!.screenshot)
    }

    @Test fun `sendPrompt waits for new chat open then attaches screenshot and wraps screen text`() {
        val sessionGate = CompletableDeferred<ChatIds>()
        val base = FakeConnection()
        val conn = object : ConduitConnection by base { override suspend fun createSession() = sessionGate.await() }
        val chat = ChatViewModel.forNew(conn)
        store.beginSession("tok-send-both", expectAssist = true, expectScreenshot = true)
        store.deliverAssist("tok-send-both", AssistantScreenContext("Browser", "https://example.com", "Order total: $42", false))
        store.deliverScreenshot("tok-send-both", Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888))

        val sentLatch = CountDownLatch(1)
        withReadyActivity("tok-send-both", chat) { activity ->
            activity.sendPrompt("Review my screen", attachScreenText = true, attachScreenshot = true, onSent = { sentLatch.countDown() })
            sessionGate.complete(ChatIds("live-42", "stored-42"))
            awaitUntil { base.sendCalls.isNotEmpty() }
            assertTrue("onSent should fire after staging and open", sentLatch.await(2, TimeUnit.SECONDS))
            assertEquals(1, base.attachImageCalls.size)
            assertEquals("live-42", base.attachImageCalls.single().id); assertEquals("assistant-screenshot.jpg", base.attachImageCalls.single().filename)
            assertEquals(1, base.sendCalls.size); assertEquals("live-42", base.sendCalls.single().first)
            assertEquals("[Screen context — App: Browser | URL: https://example.com]\nOrder total: $42\n\nReview my screen", base.sendCalls.single().second)
            assertEquals(listOf(listOf("/staged/photo.png")), base.sendImages)
        }
    }

    @Test fun `sendPrompt stays strictly opt-in and never attaches context on lock screen`() {
        val conn = FakeConnection()
        val chat = ChatViewModel(conn, ChatIds("live-1", "stored-1"), ioDispatcher = Dispatchers.Unconfined)
        store.beginSession("tok-opt-in", expectAssist = true, expectScreenshot = true)
        store.deliverAssist("tok-opt-in", AssistantScreenContext("Notes", null, "Secret note", false))
        store.deliverScreenshot("tok-opt-in", Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888))

        withReadyActivity("tok-opt-in", chat, lockScreen = false) { activity ->
            var sent = false
            activity.sendPrompt("Plain question", attachScreenText = false, attachScreenshot = false, onSent = { sent = true }); idle()
            assertTrue(sent); assertTrue(conn.attachImageCalls.isEmpty()); assertEquals(listOf("live-1" to "Plain question"), conn.sendCalls)
        }
        conn.sendCalls.clear()
        withReadyActivity("tok-opt-in", chat, lockScreen = true) { activity ->
            var sent = false
            activity.sendPrompt("Lock question", attachScreenText = true, attachScreenshot = true, onSent = { sent = true }); idle()
            assertTrue(sent); assertTrue(conn.attachImageCalls.isEmpty()); assertEquals(listOf("live-1" to "Lock question"), conn.sendCalls)
        }
    }

    @Test fun `sendPrompt offline preserves draft deletes staged screenshot and reports error`() {
        val conn = FakeConnection().apply { state.value = SocketState.Closed }
        val chat = ChatViewModel(conn, ChatIds("live-off", "stored-off"), ioDispatcher = Dispatchers.Unconfined)
        store.beginSession("tok-offline", expectAssist = false, expectScreenshot = true)
        store.deliverScreenshot("tok-offline", Bitmap.createBitmap(12, 12, Bitmap.Config.ARGB_8888))

        val errorLatch = CountDownLatch(1); var sentCalled = false
        withReadyActivity("tok-offline", chat) { activity ->
            val beforeFiles = AttachmentStaging.directory(app).listFiles().orEmpty().map { it.name }.toSet()
            activity.sendPrompt("Check this", attachScreenText = false, attachScreenshot = true, onSent = { sentCalled = true }, onError = { errorLatch.countDown() })
            awaitUntil { errorLatch.count == 0L }
            assertTrue(errorLatch.await(2, TimeUnit.SECONDS)); assertFalse(sentCalled)
            assertEquals("Gateway connection is unavailable.", activity.errorMessage)
            assertTrue(conn.attachImageCalls.isEmpty()); assertTrue(conn.sendCalls.isEmpty())
            assertEquals(beforeFiles, AttachmentStaging.directory(app).listFiles().orEmpty().map { it.name }.toSet())
        }
    }

    @Test fun `stageScreenshot downscales large bitmaps into a valid staged jpeg`() {
        val chat = ChatViewModel(FakeConnection(), ChatIds("live-scale", "stored-scale"), ioDispatcher = Dispatchers.Unconfined)
        withReadyActivity("tok-scale", chat) { activity ->
            val big = Bitmap.createBitmap(2400, 1200, Bitmap.Config.ARGB_8888)
            try {
                val staged = activity.stageScreenshot(big)
                assertTrue("Expected Staged, got $staged", staged is StageResult.Staged)
                val attachment = (staged as StageResult.Staged).attachment
                assertEquals("image/jpeg", attachment.mimeType); assertEquals("assistant-screenshot.jpg", attachment.name)
                assertTrue((attachment.byteCount ?: 0L) > 0L)
                AttachmentStaging.delete(attachment)
            } finally { big.recycle() }
        }
    }
}
