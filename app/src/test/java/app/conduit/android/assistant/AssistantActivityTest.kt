package app.conduit.android.assistant

import android.animation.ValueAnimator
import android.app.Application
import android.app.KeyguardManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Looper
import android.view.View
import android.view.WindowManager
import app.conduit.android.MainActivity
import app.conduit.android.data.*
import app.conduit.android.launch.VoiceSettingsLinkBus
import app.conduit.android.net.AuthMode
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role
import app.conduit.android.push.VisibleChat
import app.conduit.android.ui.*
import app.conduit.android.voice.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSettings
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AssistantActivityTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val store = AssistantContextStore()

    @Before fun setUp() {
        AppStrings.resolver = null
        AssistantActivityTestHooks.reset()
        AssistantActivityTestHooks.keyguardLocked = false
        AssistantActivityTestHooks.contextStore = store
    }

    @After fun tearDown() {
        VoiceLaunch.clear(); VoiceSettingsLinkBus.consume(); AssistantActivityTestHooks.reset()
        VisibleChat.clear(); VisibleChat.clearOverlay(); VisibleChat.clearBeside(); VisibleChat.clearRoom()
        AppStrings.resolver = null
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun allowReady() { AssistantActivityTestHooks.signedIn = true; AssistantActivityTestHooks.locked = false }
    private fun assistIntent(token: String) = Intent(app, AssistantActivity::class.java).setAction(Intent.ACTION_ASSIST).putExtra(AssistantActivity.EXTRA_TOKEN, token)

    private fun screenContext(token: String, text: String = "Private screen text") {
        store.beginSession(token, expectAssist = false, expectScreenshot = false)
        assertTrue(store.deliverAssist(token, AssistantScreenContext("Notes", null, text, false)))
    }

    private fun withController(token: String, block: (ActivityController<AssistantActivity>, AssistantActivity) -> Unit) {
        val controller = Robolectric.buildActivity(AssistantActivity::class.java, assistIntent(token)).setup()
        idle()
        try { block(controller, controller.get()) } finally { controller.pause().stop().destroy() }
    }

    private fun withActivity(token: String, block: (AssistantActivity) -> Unit) = withController(token) { _, a -> block(a) }

    @Test fun leavingAnEmptyChatWithoutMinimizingEndsIt() {
        allowReady()
        ShadowSettings.setCanDrawOverlays(true)
        val controller = Robolectric.buildActivity(AssistantActivity::class.java, assistIntent("empty")).setup()
        val activity = controller.get()
        try {
            activity.assistantPrefs.bubble = true
            activity.session = AssistantSession(ChatViewModel(FakeConnection(), ChatIds("live", ""), ioDispatcher = Dispatchers.Unconfined), "default")
            activity.syncReply()
            assertTrue(activity.bubbleAllowed)
            controller.pause().stop(); idle()
            assertFalse(activity.isAway); assertNull(activity.bubble)
        } finally {
            activity.assistantPrefs.bubble = false
            ShadowSettings.setCanDrawOverlays(false)
            controller.destroy()
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "xxxhdpi")
    @Test fun listeningStrokeFollowsHearingWithAndWithoutMotion() {
        val bubble = AssistantBubble(app, AssistantPrefs(app), { null }, {}, {}, {})
        val view = bubble.BubbleView()
        val size = View.MeasureSpec.makeMeasureSpec(256, View.MeasureSpec.EXACTLY)
        view.measure(size, size); view.layout(0, 0, 256, 256)
        val image = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
        // Count the blue pixels above the face at four pixels per dp.
        fun stroke(): Float {
            image.eraseColor(Color.TRANSPARENT)
            view.draw(Canvas(image))
            return (0 until 32).count { Color.alpha(image.getPixel(128, it)) > 100 } / 4f
        }
        view.show("Bot", BubbleLook.Listening, "Stop")
        assertEquals(2.5f, stroke()); assertFalse(view.isMoving)
        view.setHearing(true)
        assertEquals(7f, stroke()); assertTrue(view.isMoving)
        val pulse = ReflectionHelpers.getField<ValueAnimator>(view, "motion")
        assertEquals(1_000L, pulse.duration)
        assertEquals(ValueAnimator.REVERSE, pulse.repeatMode)
        pulse.currentPlayTime = 1_000
        assertEquals(5f, stroke())
        view.setHearing(false)
        assertEquals(2.5f, stroke()); assertFalse(pulse.isStarted); assertFalse(view.isMoving)

        view.onScreenStateChanged(View.SCREEN_STATE_OFF)
        view.setHearing(true)
        assertEquals(7f, stroke()); assertFalse(view.isMoving)
        view.setHearing(false)
        assertEquals(2.5f, stroke()); assertFalse(view.isMoving)
        view.onScreenStateChanged(View.SCREEN_STATE_ON)
        view.setHearing(true); assertTrue(view.isMoving)
        view.show("Bot", BubbleLook.Ready, "Talk"); assertFalse(view.isMoving)
        view.show("Bot", BubbleLook.Listening, "Stop")
        assertEquals(2.5f, stroke()); assertFalse(view.isMoving)
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "xxxhdpi")
    @Test fun bubbleLooksAndActions() {
        var taps = 0
        var opens = 0
        val bubble = AssistantBubble(app, AssistantPrefs(app), { null }, { taps++ }, { opens++ }, {})
        val view = bubble.BubbleView()
        val size = View.MeasureSpec.makeMeasureSpec(256, View.MeasureSpec.EXACTLY)
        view.measure(size, size); view.layout(0, 0, 256, 256)
        val image = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
        fun check(look: BubbleLook, label: String, ring: Long, width: Float, badge: Long, open: Boolean = false) {
            view.show("Bot", look, "Talk")
            assertEquals(label, look.label)
            assertEquals(ring, look.ring); assertEquals(width, look.width); assertEquals(badge, look.badge)
            assertEquals(1f, view.alpha)
            view.onScreenStateChanged(View.SCREEN_STATE_OFF)
            image.eraseColor(Color.TRANSPARENT)
            view.draw(Canvas(image))
            assertEquals(badge.toInt(), image.getPixel(212, 244))
            val ink = when (look) {
                BubbleLook.Ready -> Color.TRANSPARENT
                BubbleLook.Speaking, BubbleLook.Paused, BubbleLook.PausedListening -> 0xFF2A2008.toInt()
                else -> Color.WHITE
            }
            val icon = when (look) {
                BubbleLook.Starting, BubbleLook.Listening -> image.getPixel(212, 196)
                BubbleLook.Speaking -> image.getPixel(205, 196)
                BubbleLook.Paused, BubbleLook.PausedListening -> image.getPixel(222, 212)
                BubbleLook.NeedsYou, BubbleLook.Error -> image.getPixel(212, 231)
                BubbleLook.AnswerReady -> image.getPixel(206, 224)
                else -> image.getPixel(212, 212)
            }
            assertEquals(label, ink, icon)
            // The small microphone, on the other side.
            assertEquals(label, look == BubbleLook.PausedListening, image.getPixel(44, 239) == 0xFF3F6FD8.toInt())
            view.onScreenStateChanged(View.SCREEN_STATE_ON)
            if (look == BubbleLook.Ready) assertEquals(label, view.stateDescription)
            else assertEquals("Bot · $label", view.contentDescription)
            val action = view.createAccessibilityNodeInfo().actionList.last { it.id == android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK }
            assertEquals(if (open) "Open" else "Talk", action.label)
            taps = 0; opens = 0; view.performClick()
            assertEquals(if (open) 1 else 0, opens); assertEquals(if (open) 0 else 1, taps)
            if (look !in listOf(BubbleLook.Thinking, BubbleLook.Speaking, BubbleLook.NeedsYou)) assertFalse(view.isMoving)
        }
        check(BubbleLook.Ready, "Ready", 0, 0f, 0)
        check(BubbleLook.Starting, "Starting microphone…", 0xFFA9C4FF, 3f, 0xFF9DB6EA)
        check(BubbleLook.Listening, "Listening", 0xFF6194FA, 5f, 0xFF3F6FD8)
        check(BubbleLook.Thinking, "Thinking", 0xFFA57BF7, 3.5f, 0xFF7A4BDC)
        check(BubbleLook.Speaking, "Speaking", 0xFFF6C24E, 3.5f, 0xFFF6C24E)
        check(BubbleLook.Paused, "Paused", 0xFFF6C24E, 3f, 0xFFE9CB85)
        check(BubbleLook.PausedListening, "Paused · Listening", 0xFFF6C24E, 3f, 0xFFE9CB85)
        check(BubbleLook.NeedsYou, "Needs you", 0xFFF2682A, 4f, 0xFFD9501A, true)
        check(BubbleLook.AnswerReady, "Answer ready", 0xFF35B871, 3f, 0xFF1E8E50, true)
        check(BubbleLook.Error, "Something went wrong.", 0xFFE5484D, 3.5f, 0xFFC62F33, true)
    }

    @Test fun signedOutShowsSignedOutStateWithoutStartingAConversation() {
        AssistantActivityTestHooks.signedIn = false; AssistantActivityTestHooks.locked = false
        screenContext("token-signed-out")
        withActivity("token-signed-out") { activity ->
            assertEquals(AssistantGate.SignedOut, activity.gate); assertNull(activity.session); assertNull(activity.errorMessage)
            assertEquals("Private screen text", store.forToken("token-signed-out")?.screen?.text)
            assertFalse(hasKeepScreenOn(activity))
            activity.closeOverlay(); idle()
            assertNull(store.current()); assertTrue(activity.isFinishing)
        }
    }

    @Test fun appLockGateBlocksConversationAndScreenContextUntilUnlocked() {
        AssistantActivityTestHooks.signedIn = true; AssistantActivityTestHooks.locked = true
        AssistantActivityTestHooks.appLockEnabled = true; AssistantActivityTestHooks.biometric = { _, _ -> false }
        screenContext("token-locked")
        withActivity("token-locked") { activity ->
            assertEquals(AssistantGate.Locked, activity.gate); assertNull(activity.session)
            assertEquals("Private screen text", store.forToken("token-locked")?.screen?.text)
            activity.unlock(); idle()
            assertEquals(AssistantGate.Locked, activity.gate); assertFalse(activity.unlocking); assertNull(activity.session)
            assertNotNull(store.forToken("token-locked")?.screen)
        }
    }

    @Test fun dismissClearsTheContextStoreImmediately() {
        AssistantActivityTestHooks.signedIn = true; AssistantActivityTestHooks.locked = true
        screenContext("token-dismiss")
        withActivity("token-dismiss") { activity ->
            assertEquals(AssistantGate.Locked, activity.gate); assertNotNull(store.current())
            activity.closeOverlay()
            assertNull(store.current()); assertTrue(activity.isFinishing)
        }
        assertNull(store.current())
    }

    @Test fun screenOffDismissesUnpermittedOverlayAndClearsStore() {
        AssistantActivityTestHooks.signedIn = false; AssistantActivityTestHooks.locked = false
        screenContext("token-screen-off")
        withActivity("token-screen-off") { activity ->
            assertEquals(AssistantGate.SignedOut, activity.gate)
            app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF)); idle()
            assertTrue(activity.isFinishing); assertNull(store.current())
        }
    }

    @Test fun lockscreenShownDismissesOverlayAndClearsStore() {
        AssistantActivityTestHooks.signedIn = false; AssistantActivityTestHooks.locked = false
        screenContext("token-lock-shown")
        withActivity("token-lock-shown") { activity ->
            assertEquals(AssistantGate.SignedOut, activity.gate)
            store.requestLockscreenShown(); idle()
            assertTrue(activity.isFinishing); assertNull(store.current())
        }
    }

    @Test fun openLiveCallInConduitRequestsVoiceLaunchForActiveSession() {
        allowReady(); screenContext("token-live")
        val chat = ChatViewModel(FakeConnection(), ChatIds("live-7", "stored-7"), source = ChatSource.New(profile = "work"), ioDispatcher = Dispatchers.Unconfined)
        chat.send("Hello from dictation")
        withActivity("token-live") { activity ->
            activity.session = AssistantSession(chat, "work"); activity.loadingConversation = false; idle()
            assertTrue(VisibleChat.matches("stored-new", null, "work"))
            activity.openLiveCallInConduit(); idle()
            val started = shadowOf(activity).nextStartedActivity
            assertNotNull(started); assertEquals(MainActivity::class.java.name, started.component?.className)
            assertEquals("conduit://session/stored-new?profile=work", started.dataString)
            assertFalse(VoiceLaunch.take(profile = "work", sessionId = "other-chat"))
            assertTrue(VoiceLaunch.take(profile = "work", sessionId = "stored-new")); assertTrue(activity.isFinishing)
            assertNull(store.current()); assertFalse(VisibleChat.matches("stored-new", null, "work"))
        }
    }

    @Test fun theLinkToVoiceSettingsOpensConduit() {
        allowReady()
        withController("token-voice-settings") { controller, activity ->
            // Tapped in Conduit itself, with the overlay behind it: Conduit's own business.
            controller.pause(); VoiceSettingsLinkBus.set(); idle()
            VoiceSettingsLinkBus.consume(); controller.resume(); idle()
            assertNull(shadowOf(activity).nextStartedActivity); assertFalse(activity.isFinishing)

            VoiceSettingsLinkBus.set(); idle()
            val started = shadowOf(activity).nextStartedActivity
            assertEquals(MainActivity::class.java.name, started.component?.className); assertNull(started.data)
            assertTrue(activity.isFinishing)
            // Left for AppNav, which opens the settings.
            assertTrue(VoiceSettingsLinkBus.pending.value)
        }
    }

    @Test fun openLiveCallInConduitFallsBackToNewChatBeforeFirstMessage() {
        allowReady()
        val chat = ChatViewModel(FakeConnection(), ChatIds("live-empty", ""), source = ChatSource.New(profile = "default"), ioDispatcher = Dispatchers.Unconfined)
        withActivity("token-live-empty") { activity ->
            activity.session = AssistantSession(chat, "default"); activity.loadingConversation = false
            activity.openLiveCallInConduit(); idle()
            val started = shadowOf(activity).nextStartedActivity
            assertNotNull(started); assertEquals("conduit://new", started.dataString)
            assertTrue(VoiceLaunch.take(profile = "default")); assertTrue(activity.isFinishing)
        }
    }

    @Test fun openLiveCallInConduitPreservesExplicitProfileForEmptyChat() {
        allowReady()
        val conn = FakeConnection().apply { saved = Credentials("https://example.com", AuthMode.Token("token"), profile = "default") }
        val chat = ChatViewModel(conn, ChatIds("live-empty-work", ""), source = ChatSource.New(profile = "work"), ioDispatcher = Dispatchers.Unconfined)
        withActivity("token-live-empty-work") { activity ->
            activity.session = AssistantSession(chat, "work"); activity.loadingConversation = false
            activity.openLiveCallInConduit(); idle()
            val started = shadowOf(activity).nextStartedActivity
            assertNotNull(started); assertEquals("conduit://new?profile=work", started.dataString)
            assertEquals("default", conn.savedCredentials()?.profile)
            assertTrue(VoiceLaunch.take(profile = "work")); assertTrue(activity.isFinishing)
        }
    }

    @Test fun onNewIntentIncrementsLaunchGenerationForFreshTriggerReplay() {
        allowReady()
        withController("token-gen-1") { controller, activity ->
            assertEquals(0, activity.launchGeneration)
            controller.newIntent(assistIntent("token-gen-2")); idle()
            assertEquals(1, activity.launchGeneration); assertEquals("token-gen-2", activity.token)
        }
    }

    @Test fun assistantOverlayRegistersItsActiveChatAndClearsOnDismiss() {
        allowReady(); screenContext("token-visible")
        val conn = FakeConnection().apply { saved = Credentials("https://example.com", AuthMode.Token("token"), profile = "work") }
        val chat = ChatViewModel(conn, ChatIds("live-7", "stored-7"), ioDispatcher = Dispatchers.Unconfined)
        val shown = mutableListOf<Pair<String, Set<String>>>(); var cleared = 0
        AssistantActivityTestHooks.onVisibleChat = { p, ids -> shown += p to ids }
        AssistantActivityTestHooks.onVisibleChatCleared = { cleared++ }
        withActivity("token-visible") { activity ->
            activity.session = AssistantSession(chat, "work"); activity.loadingConversation = false; idle()
            assertTrue(VisibleChat.matches("stored-7", null, "work"))
            // Overlay cannot answer approvals/input prompts, so waiting alerts are not suppressed.
            assertFalse(VisibleChat.matches("live-7", null, "work", isWaiting = true))
            assertFalse(VisibleChat.matches("stored-7", null, "other"))
            assertFalse(VisibleChat.matches("other-chat", null, "work"))
            assertEquals("work" to setOf("live-7", "stored-7"), shown.last())
            activity.closeOverlay(); idle()
            assertFalse(VisibleChat.matches("stored-7", null, "work")); assertEquals(1, cleared)
        }
    }

    @Test fun assistantOverlayRegistersTheNewChatSessionOnceResolved() {
        allowReady(); screenContext("token-new-chat")
        val sessionGate = CompletableDeferred<ChatIds>()
        val base = FakeConnection()
        val conn = object : ConduitConnection by base {
            override suspend fun createSession() = sessionGate.await()
            override suspend fun createSession(profile: String?): ChatIds = sessionGate.await()
        }
        val chat = ChatViewModel(conn, ChatIds(null, ""), source = ChatSource.New(profile = "work"), ioDispatcher = Dispatchers.Unconfined)
        val shown = mutableListOf<Pair<String, Set<String>>>()
        AssistantActivityTestHooks.onVisibleChat = { p, ids -> shown += p to ids }
        withActivity("token-new-chat") { activity ->
            activity.session = AssistantSession(chat, "work"); activity.loadingConversation = false; idle()
            assertFalse(VisibleChat.matches("stored-42", null, "work")); assertTrue(shown.isEmpty())
            sessionGate.complete(ChatIds("live-42", "stored-42")); idle()
            assertTrue(VisibleChat.matches("stored-42", null, "work")); assertTrue(VisibleChat.matches("live-42", null, "work"))
            assertEquals("work" to setOf("live-42", "stored-42"), shown.last())
            activity.closeOverlay(); idle()
            assertFalse(VisibleChat.matches("stored-42", null, "work"))
        }
    }

    @Test fun assistantOverlayClearsVisibilityOnScreenOffAndNewIntent() {
        allowReady(); screenContext("token-screen-off-chat")
        val chat = ChatViewModel(FakeConnection(), ChatIds("live-9", "stored-9"), ioDispatcher = Dispatchers.Unconfined)
        withActivity("token-screen-off-chat") { activity ->
            activity.session = AssistantSession(chat, "default"); activity.loadingConversation = false; idle()
            assertTrue(VisibleChat.matches("stored-9", null, "default"))
            app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF)); idle()
            assertTrue(activity.isFinishing); assertFalse(VisibleChat.matches("stored-9", null, "default"))
        }
        val chat2 = ChatViewModel(FakeConnection(), ChatIds("live-10", "stored-10"), ioDispatcher = Dispatchers.Unconfined)
        withController("token-new-intent") { controller, activity ->
            activity.session = AssistantSession(chat2, "default"); activity.loadingConversation = false; idle()
            assertTrue(VisibleChat.matches("stored-10", null, "default"))
            controller.newIntent(assistIntent("token-new-intent-2")); idle()
            assertFalse(VisibleChat.matches("stored-10", null, "default"))
        }
    }

    @Test fun selectProfileUpdatesOnlyAssistantPreference() {
        allowReady()
        val chat = ChatViewModel(FakeConnection(), ChatIds("live-p", ""), source = ChatSource.New(profile = "default"), ioDispatcher = Dispatchers.Unconfined)
        withActivity("token-local-profile") { activity ->
            activity.assistantPrefs.conversationProfile = null
            activity.session = AssistantSession(chat, "default")
            activity.loadingConversation = false
            activity.selectProfile("Work")
            assertEquals("Work", activity.assistantPrefs.conversationProfile)
            assertNull(activity.session)
        }
    }

    @Test fun onStopClosesActiveDictationAndStopsHoldingMicrophone() {
        allowReady()
        var cancelled = 0
        val listener = object : AssistantDictationListener {
            override var onHearing: ((Boolean) -> Unit)? = null
            override var onLevel: ((Float) -> Unit)? = null
            override var onPartial: ((String) -> Unit)? = null
            override var onTranscribing: (() -> Unit)? = null
            override var onReady: ((Boolean) -> Unit)? = null
            override fun listen(engine: DictationEngine, words: List<String>, onResult: (VoiceListener.Result) -> Unit) = Unit
            override fun finishTurn() = Unit
            override fun restoreAudioNow() = Unit
            override fun cancel() { cancelled++ }
            override fun destroy() = Unit
        }
        val speaker = FakeSpeaker(); val speech = AssistantSpeech(speaker)
        speech.speak("Still talking", useHermes = true, rate = 1f)
        val chat = object : VoiceChatPort {
            override val updates = MutableStateFlow<Pair<List<ChatMessage>, Boolean>>(emptyList<ChatMessage>() to false)
            override fun send(text: String) = Unit
            override fun stop() = Unit
        }
        val dictation = AssistantDictationController(
            chat, listener, speech, AssistantTurn(chat, Dispatchers.Unconfined) { speech.speak(it, useHermes = false, rate = 1f) }, { DictationEngine.Android },
        )
        dictation.start()
        val controller = Robolectric.buildActivity(AssistantActivity::class.java, assistIntent("token-stop-mic")).setup()
        idle()
        try {
            val activity = controller.get()
            activity.activeDictation = dictation; activity.activeSpeech = speech
            activity.setVoiceActive(true)
            assertTrue(dictation.isActive)

            controller.pause().stop()
            idle()

            assertFalse(dictation.isActive)
            assertEquals(AssistantDictationPhase.Idle, dictation.phase)
            assertEquals(1, cancelled); assertEquals(1, speaker.stopCount); assertFalse(speech.isHeld)
            activity.activeDictation = null; activity.activeSpeech = null
        } finally {
            controller.destroy()
            dictation.release()
        }
    }

    private fun hasKeepScreenOn(a: AssistantActivity) =
        a.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0

    @Test fun keepsScreenOnOnlyWhileReadyAndStarted() {
        AssistantActivityTestHooks.signedIn = true; AssistantActivityTestHooks.locked = true
        AssistantActivityTestHooks.appLockEnabled = true; AssistantActivityTestHooks.biometric = { _, _ -> true }
        val controller = Robolectric.buildActivity(AssistantActivity::class.java, assistIntent("token-keep-on")).setup().also { idle() }
        try {
            val a = controller.get()
            assertEquals(AssistantGate.Locked, a.gate); assertFalse(hasKeepScreenOn(a))
            AssistantActivityTestHooks.locked = false; a.unlock(); idle()
            assertEquals(AssistantGate.Ready, a.gate); assertTrue(hasKeepScreenOn(a))
            controller.pause().stop(); idle(); assertFalse(hasKeepScreenOn(a))
            controller.start().resume(); idle(); assertTrue(hasKeepScreenOn(a))
            a.closeOverlay(); idle(); assertTrue(a.isFinishing); assertFalse(hasKeepScreenOn(a))
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun readyLockScreenOverlayKeepsScreenOnAndClearsOnScreenOff() {
        allowReady(); AssistantActivityTestHooks.keyguardLocked = true
        val prefs = AssistantPrefs(app); val prev = prefs.allowOnLockScreen; prefs.allowOnLockScreen = true
        try {
            withActivity("token-lock-screen-keep-on") { a ->
                assertTrue(a.lockScreenMode); assertEquals(AssistantGate.Ready, a.gate); assertTrue(hasKeepScreenOn(a))
                app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF)); idle()
                assertTrue(a.isFinishing); assertFalse(hasKeepScreenOn(a))
            }
        } finally { prefs.allowOnLockScreen = prev }
    }

    /** Anyone nearby can say the phrase, so "Allow on lock screen" doesn't count for it: Android asks to unlock, and there is no chat before that. */
    @Test fun theWakePhraseNeverStartsAChatOnALockedPhone() {
        allowReady(); AssistantActivityTestHooks.keyguardLocked = true
        val prefs = AssistantPrefs(app); prefs.allowOnLockScreen = true; prefs.startWith = AssistantStart.Keyboard
        val keyguard = shadowOf(app.getSystemService(KeyguardManager::class.java)); keyguard.setKeyguardLocked(true)
        val controller = Robolectric.buildActivity(AssistantActivity::class.java, assistIntent("token-wake").putExtra(AssistantActivity.EXTRA_WAKE, AssistantActivity.WAKE_KEY)).setup()
        val a = controller.get()
        try {
            idle()
            assertFalse(a.lockScreenMode); assertEquals(AssistantGate.Checking, a.gate); assertNull(a.session)
            assertTrue("turns the screen on", shadowOf(a).turnScreenOn); assertFalse("stays behind the lock", shadowOf(a).showWhenLocked)
            AssistantActivityTestHooks.keyguardLocked = false; keyguard.setKeyguardLocked(false); idle()
            assertEquals(AssistantGate.Ready, a.gate); assertTrue("listens, though it is set to the keyboard", a.startsWithVoice)

            // Another app can't make it listen, and gains nothing on the lock screen by trying.
            controller.newIntent(assistIntent("token-other").putExtra(AssistantActivity.EXTRA_WAKE, "guess")); idle()
            assertFalse(a.startsWithVoice); assertFalse(shadowOf(a).turnScreenOn)

            // Said again over a chat that was opened by hand on the lock screen.
            AssistantActivityTestHooks.keyguardLocked = true; keyguard.setKeyguardLocked(true)
            controller.newIntent(assistIntent("token-hand")); idle()
            assertTrue(a.lockScreenMode); assertEquals(AssistantGate.Ready, a.gate); assertFalse(shadowOf(a).turnScreenOn)
            controller.newIntent(assistIntent("token-wake-2").putExtra(AssistantActivity.EXTRA_WAKE, AssistantActivity.WAKE_KEY)); idle()
            assertFalse(a.lockScreenMode); assertEquals(AssistantGate.Checking, a.gate); assertNull(a.session)
        } finally { controller.pause().stop().destroy(); prefs.allowOnLockScreen = false; prefs.startWith = AssistantStart.Voice }
    }

    @Test fun openInConduitHandsOffActiveSpeechWhileLiveCallDoesNot() {
        allowReady()
        val liveSpeaker = ReplySpeaker(app) {
            object : VoiceBackend {
                override suspend fun transcribe(dataUrl: String) = ""
                override suspend fun speak(text: String) = byteArrayOf()
                override suspend fun openSpeechStream(
                    output: VoiceSpeechOutput, fallsBackToOnDevice: Boolean, onStart: (Int) -> Unit,
                    onPcm16: (ByteArray, Int) -> Unit, onEncodedAudio: suspend (ByteArray) -> Unit,
                    openOnDevice: () -> VoiceSpeechStream, hasStartedPlayback: (() -> Boolean)?, onDiscardPendingAudio: () -> Boolean,
                ) = object : VoiceSpeechStream {
                    override suspend fun append(text: String) {}
                    override suspend fun finish(): Boolean = CompletableDeferred<Boolean>().await()
                    override fun cancel() {}
                }
            }
        }
        val adopted = mutableListOf<Triple<String, String, ReplySpeaker>>()
        AssistantActivityTestHooks.onAdoptSpeech = { id, text, sp -> adopted += Triple(id, text, sp); true }
        val speech = AssistantSpeech(liveSpeaker.forAssistant()); val typed = AssistantSpeech(FakeSpeaker(liveSpeaker))
        val listener = object : AssistantDictationListener {
            override var onHearing: ((Boolean) -> Unit)? = null
            override var onLevel: ((Float) -> Unit)? = null; override var onPartial: ((String) -> Unit)? = null
            override var onTranscribing: (() -> Unit)? = null; override var onReady: ((Boolean) -> Unit)? = null
            override fun listen(engine: DictationEngine, words: List<String>, onResult: (VoiceListener.Result) -> Unit) = Unit
            override fun finishTurn() = Unit
            override fun restoreAudioNow() = Unit; override fun cancel() = Unit; override fun destroy() = Unit
        }
        val updates = MutableStateFlow(emptyList<ChatMessage>() to false)
        val chatPort = object : VoiceChatPort { override val updates = updates; override fun send(text: String) = Unit; override fun stop() = Unit }
        val dictation = AssistantDictationController(
            chatPort, listener, speech, AssistantTurn(chatPort, Dispatchers.Unconfined) { speech.speak(it, useHermes = true, rate = 1f) }, { DictationEngine.Android },
        )
        try {
            speech.speak("Still talking!", useHermes = true, rate = 1f); speech.pause(); idle()
            withActivity("token-live-no-handoff") { a ->
                a.activeSpeech = typed; typed.speak("Typed reply", useHermes = true, rate = 1f, messageId = "m2")
                a.openLiveCallInConduit(); idle()
                assertTrue(adopted.isEmpty()); assertFalse(typed.isHeld); assertTrue(a.isFinishing)
            }
            withActivity("token-handoff") { a ->
                a.activeSpeech = speech; a.activeDictation = dictation; dictation.start(); a.openInConduit(); idle()
                assertEquals(listOf(Triple("assistant-reply", "Still talking!", liveSpeaker)), adopted); assertFalse(dictation.isActive); assertTrue(a.isFinishing)
            }
            speech.shutdown(); assertTrue(liveSpeaker.isSpeaking); assertTrue(liveSpeaker.isPaused)

            adopted.clear()
            withActivity("token-typed-handoff") { a ->
                a.activeSpeech = typed; typed.speak("Typed reply", useHermes = true, rate = 1f, messageId = "m2")
                a.openInConduit(); idle()
                assertEquals(listOf(Triple("m2", "Typed reply", liveSpeaker)), adopted); assertTrue(a.isFinishing)
            }

            adopted.clear()
            withActivity("token-sending-no-handoff") { a ->
                val old = AssistantSpeech(FakeSpeaker(liveSpeaker))
                a.activeSpeech = old; old.speak("Old reply", useHermes = true, rate = 1f); old.pause()
                a.sendingPrompt = true; a.openInConduit(); idle()
                assertTrue("a newer question is on its way", adopted.isEmpty()); assertFalse(old.isHeld)
            }
        } finally { liveSpeaker.shutdown(); dictation.release() }
    }
}
