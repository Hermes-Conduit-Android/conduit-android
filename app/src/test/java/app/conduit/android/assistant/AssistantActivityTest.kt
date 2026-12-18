package app.conduit.android.assistant

import android.app.Application
import android.content.Intent
import android.os.Looper
import app.conduit.android.MainActivity
import app.conduit.android.data.AppStrings
import app.conduit.android.data.ChatIds
import app.conduit.android.data.Credentials
import app.conduit.android.net.AuthMode
import app.conduit.android.push.VisibleChat
import app.conduit.android.ui.ChatSource
import app.conduit.android.ui.ChatViewModel
import app.conduit.android.ui.ConduitConnection
import app.conduit.android.ui.FakeConnection
import app.conduit.android.ui.VoiceLaunch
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AssistantActivityTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val store = AssistantContextStore()

    @Before
    fun setUp() {
        AppStrings.resolver = null
        AssistantActivityTestHooks.reset()
        AssistantActivityTestHooks.keyguardLocked = false
        AssistantActivityTestHooks.contextStore = store
    }

    @After
    fun tearDown() {
        VoiceLaunch.clear()
        AssistantActivityTestHooks.reset()
        VisibleChat.clear()
        VisibleChat.clearOverlay()
        VisibleChat.clearBeside()
        VisibleChat.clearRoom()
        AppStrings.resolver = null
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun screenContext(token: String, text: String = "Private screen text") {
        store.beginSession(token, expectAssist = false, expectScreenshot = false)
        assertTrue(store.deliverAssist(token, AssistantScreenContext(appLabel = "Notes", url = null, text = text, truncated = false)))
    }

    private fun withActivity(token: String, block: (AssistantActivity) -> Unit) {
        val intent = Intent(app, AssistantActivity::class.java).setAction(Intent.ACTION_ASSIST).putExtra(AssistantActivity.EXTRA_TOKEN, token)
        val controller = Robolectric.buildActivity(AssistantActivity::class.java, intent).setup()
        idle()
        try {
            block(controller.get())
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun signedOutShowsSignedOutStateWithoutStartingAConversation() {
        AssistantActivityTestHooks.signedIn = false
        AssistantActivityTestHooks.locked = false
        screenContext("token-signed-out")
        withActivity("token-signed-out") { activity ->
            assertEquals(AssistantGate.SignedOut, activity.gate)
            assertNull(activity.session)
            assertNull(activity.errorMessage)
            // Screen context remains in RAM only until dismiss.
            assertEquals("Private screen text", store.forToken("token-signed-out")?.screen?.text)
            activity.closeOverlay()
            idle()
            assertNull(store.current())
            assertTrue(activity.isFinishing)
        }
    }

    @Test
    fun appLockGateBlocksConversationAndScreenContextUntilUnlocked() {
        AssistantActivityTestHooks.signedIn = true
        AssistantActivityTestHooks.locked = true
        AssistantActivityTestHooks.appLockEnabled = true
        AssistantActivityTestHooks.biometric = { _, _ -> false }
        screenContext("token-locked")
        withActivity("token-locked") { activity ->
            assertEquals(AssistantGate.Locked, activity.gate)
            assertNull(activity.session)
            assertEquals("Private screen text", store.forToken("token-locked")?.screen?.text)
            activity.unlock()
            idle()
            assertEquals(AssistantGate.Locked, activity.gate)
            assertFalse(activity.unlocking)
            assertNull(activity.session)
            assertNotNull(store.forToken("token-locked")?.screen)
        }
    }

    @Test
    fun dismissClearsTheContextStoreImmediately() {
        AssistantActivityTestHooks.signedIn = true
        AssistantActivityTestHooks.locked = true
        screenContext("token-dismiss")
        withActivity("token-dismiss") { activity ->
            assertEquals(AssistantGate.Locked, activity.gate)
            assertNotNull(store.current())
            activity.closeOverlay()
            assertNull(store.current())
            assertTrue(activity.isFinishing)
        }
        assertNull(store.current())
    }

    @Test
    fun screenOffDismissesUnpermittedOverlayAndClearsStore() {
        AssistantActivityTestHooks.signedIn = false
        AssistantActivityTestHooks.locked = false
        screenContext("token-screen-off")
        withActivity("token-screen-off") { activity ->
            assertEquals(AssistantGate.SignedOut, activity.gate)
            app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
            idle()
            assertTrue(activity.isFinishing)
            assertNull(store.current())
        }
    }

    @Test
    fun lockscreenShownDismissesOverlayAndClearsStore() {
        AssistantActivityTestHooks.signedIn = false
        AssistantActivityTestHooks.locked = false
        screenContext("token-lock-shown")
        withActivity("token-lock-shown") { activity ->
            assertEquals(AssistantGate.SignedOut, activity.gate)
            store.requestLockscreenShown()
            idle()
            assertTrue(activity.isFinishing)
            assertNull(store.current())
        }
    }

    @Test
    fun openLiveCallInConduitRequestsVoiceLaunchForActiveSession() {
        AssistantActivityTestHooks.signedIn = true
        AssistantActivityTestHooks.locked = false
        screenContext("token-live")
        val conn = FakeConnection()
        val chat = ChatViewModel(
            conn,
            ChatIds(live = "live-7", stored = "stored-7"),
            source = ChatSource.New(profile = "work"),
            ioDispatcher = Dispatchers.Unconfined,
        )
        chat.send("Hello from dictation")
        withActivity("token-live") { activity ->
            activity.session = AssistantSession(chat, "work")
            activity.loadingConversation = false
            idle()
            assertTrue(VisibleChat.matches("stored-new", null, "work"))
            activity.openLiveCallInConduit()
            idle()

            val started = shadowOf(activity).nextStartedActivity
            assertNotNull(started)
            assertEquals(MainActivity::class.java.name, started.component?.className)
            assertEquals("conduit://session/stored-new?profile=work", started.dataString)
            assertTrue(VoiceLaunch.take(profile = "work"))
            assertTrue(activity.isFinishing)
            assertNull(store.current())
            assertFalse(VisibleChat.matches("stored-new", null, "work"))
        }
    }

    @Test
    fun openLiveCallInConduitFallsBackToNewChatBeforeFirstMessage() {
        AssistantActivityTestHooks.signedIn = true
        AssistantActivityTestHooks.locked = false
        val conn = FakeConnection()
        val chat = ChatViewModel(
            conn,
            ChatIds(live = "live-empty", stored = ""),
            source = ChatSource.New(profile = "default"),
            ioDispatcher = Dispatchers.Unconfined,
        )
        withActivity("token-live-empty") { activity ->
            activity.session = AssistantSession(chat, "default")
            activity.loadingConversation = false
            activity.openLiveCallInConduit()
            idle()

            val started = shadowOf(activity).nextStartedActivity
            assertNotNull(started)
            assertEquals("conduit://new", started.dataString)
            assertTrue(VoiceLaunch.take(profile = "default"))
            assertTrue(activity.isFinishing)
        }
    }

    @Test
    fun onNewIntentIncrementsLaunchGenerationForFreshTriggerReplay() {
        AssistantActivityTestHooks.signedIn = true
        AssistantActivityTestHooks.locked = false
        val firstIntent = Intent(app, AssistantActivity::class.java)
            .setAction(Intent.ACTION_ASSIST)
            .putExtra(AssistantActivity.EXTRA_TOKEN, "token-gen-1")
        val controller = Robolectric.buildActivity(AssistantActivity::class.java, firstIntent).setup()
        idle()
        try {
            val activity = controller.get()
            assertEquals(0, activity.launchGeneration)

            val secondIntent = Intent(app, AssistantActivity::class.java)
                .setAction(Intent.ACTION_ASSIST)
                .putExtra(AssistantActivity.EXTRA_TOKEN, "token-gen-2")
            controller.newIntent(secondIntent)
            idle()
            assertEquals(1, activity.launchGeneration)
            assertEquals("token-gen-2", activity.token)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun assistantOverlayRegistersItsActiveChatAndClearsOnDismiss() {
        AssistantActivityTestHooks.signedIn = true
        AssistantActivityTestHooks.locked = false
        screenContext("token-visible")
        val conn = FakeConnection().apply {
            saved = Credentials(
                baseUrl = "https://example.com",
                mode = AuthMode.Token("token"),
                profile = "work",
            )
        }
        val chat = ChatViewModel(
            conn,
            ChatIds(live = "live-7", stored = "stored-7"),
            ioDispatcher = Dispatchers.Unconfined,
        )
        val shown = mutableListOf<Pair<String, Set<String>>>()
        var cleared = 0
        AssistantActivityTestHooks.onVisibleChat = { profile, ids -> shown += profile to ids }
        AssistantActivityTestHooks.onVisibleChatCleared = { cleared++ }
        withActivity("token-visible") { activity ->
            activity.session = AssistantSession(chat, "work")
            activity.loadingConversation = false
            idle()

            assertTrue(VisibleChat.matches("stored-7", null, "work"))
            assertTrue(VisibleChat.matches("live-7", null, "work", isWaiting = true))
            assertFalse(VisibleChat.matches("stored-7", null, "other"))
            assertFalse(VisibleChat.matches("other-chat", null, "work"))
            assertEquals("work" to setOf("live-7", "stored-7"), shown.last())

            activity.closeOverlay()
            idle()
            assertFalse(VisibleChat.matches("stored-7", null, "work"))
            assertEquals(1, cleared)
        }
    }

    @Test
    fun assistantOverlayRegistersTheNewChatSessionOnceResolved() {
        AssistantActivityTestHooks.signedIn = true
        AssistantActivityTestHooks.locked = false
        screenContext("token-new-chat")
        val sessionGate = CompletableDeferred<ChatIds>()
        val base = FakeConnection()
        val conn = object : ConduitConnection by base {
            override suspend fun createSession(): ChatIds = sessionGate.await()
        }
        val chat = ChatViewModel(
            conn,
            ChatIds(live = null, stored = ""),
            source = ChatSource.New(profile = "work"),
            ioDispatcher = Dispatchers.Unconfined,
        )
        val shown = mutableListOf<Pair<String, Set<String>>>()
        AssistantActivityTestHooks.onVisibleChat = { profile, ids -> shown += profile to ids }
        withActivity("token-new-chat") { activity ->
            activity.session = AssistantSession(chat, "work")
            activity.loadingConversation = false
            idle()
            assertFalse(VisibleChat.matches("stored-42", null, "work"))
            assertTrue(shown.isEmpty())

            sessionGate.complete(ChatIds(live = "live-42", stored = "stored-42"))
            idle()
            assertTrue(VisibleChat.matches("stored-42", null, "work"))
            assertTrue(VisibleChat.matches("live-42", null, "work"))
            assertEquals("work" to setOf("live-42", "stored-42"), shown.last())

            activity.closeOverlay()
            idle()
            assertFalse(VisibleChat.matches("stored-42", null, "work"))
        }
    }

    @Test
    fun assistantOverlayClearsVisibilityOnScreenOffAndNewIntent() {
        AssistantActivityTestHooks.signedIn = true
        AssistantActivityTestHooks.locked = false
        screenContext("token-screen-off-chat")
        val conn = FakeConnection()
        val chat = ChatViewModel(conn, ChatIds(live = "live-9", stored = "stored-9"), ioDispatcher = Dispatchers.Unconfined)
        withActivity("token-screen-off-chat") { activity ->
            activity.session = AssistantSession(chat, "default")
            activity.loadingConversation = false
            idle()
            assertTrue(VisibleChat.matches("stored-9", null, "default"))

            app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
            idle()
            assertTrue(activity.isFinishing)
            assertFalse(VisibleChat.matches("stored-9", null, "default"))
        }

        val chat2 = ChatViewModel(FakeConnection(), ChatIds(live = "live-10", stored = "stored-10"), ioDispatcher = Dispatchers.Unconfined)
        val intent = Intent(app, AssistantActivity::class.java)
            .setAction(Intent.ACTION_ASSIST)
            .putExtra(AssistantActivity.EXTRA_TOKEN, "token-new-intent")
        val controller = Robolectric.buildActivity(AssistantActivity::class.java, intent).setup()
        idle()
        try {
            val activity = controller.get()
            activity.session = AssistantSession(chat2, "default")
            activity.loadingConversation = false
            idle()
            assertTrue(VisibleChat.matches("stored-10", null, "default"))

            controller.newIntent(
                Intent(app, AssistantActivity::class.java)
                    .setAction(Intent.ACTION_ASSIST)
                    .putExtra(AssistantActivity.EXTRA_TOKEN, "token-new-intent-2"),
            )
            idle()
            assertFalse(VisibleChat.matches("stored-10", null, "default"))
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
