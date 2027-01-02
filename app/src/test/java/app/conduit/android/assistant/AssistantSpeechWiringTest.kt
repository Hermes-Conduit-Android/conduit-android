package app.conduit.android.assistant

import android.Manifest
import android.app.ActivityManager
import android.app.AppOpsManager
import android.app.Notification
import android.content.Intent
import android.media.AudioManager
import android.os.Bundle
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import app.conduit.android.*
import app.conduit.android.data.AppStrings
import app.conduit.android.data.Attachment
import app.conduit.android.data.AttachmentKind
import app.conduit.android.data.ChatIds
import app.conduit.android.data.Credentials
import app.conduit.android.data.BotWorkStore
import app.conduit.android.data.CombinedDashboard
import app.conduit.android.data.Connection
import app.conduit.android.data.DashboardMark
import app.conduit.android.data.DashboardRegistry
import app.conduit.android.data.InMemoryRegistryStorage
import app.conduit.android.data.KeptCredentialStore
import app.conduit.android.data.KeptDashboard
import app.conduit.android.net.SocketState
import app.conduit.android.phone.PhoneChange
import app.conduit.android.phone.PhoneChangePrompt
import app.conduit.android.proto.Approval
import app.conduit.android.proto.BotCanonicalSession
import app.conduit.android.proto.BotProfile
import app.conduit.android.proto.BotRosterSnapshot
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.HermesNotice
import app.conduit.android.proto.MessageReaction
import app.conduit.android.proto.NoticeLevel
import app.conduit.android.proto.Role
import app.conduit.android.proto.StreamEvent
import app.conduit.android.push.VisibleChat
import app.conduit.android.ui.*
import app.conduit.android.ui.orbs.OrbClock
import app.conduit.android.voice.DictationEngine
import app.conduit.android.voice.ReplyMediaService
import app.conduit.android.voice.ReplySpeaker
import app.conduit.android.voice.ReplyState
import app.conduit.android.voice.TurnPause
import java.security.Provider
import java.security.Security
import java.time.Duration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAppTask
import org.robolectric.shadows.ShadowSettings
import org.robolectric.shadows.ShadowSpeechRecognizer
import org.robolectric.util.ReflectionHelpers

/**
 * The real overlay with its real speaker: what the buttons do to a reply being read aloud.
 * A package name no other test shares gives it a sandbox of its own, as [ConduitApp] sets hooks in many objects.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ConduitApp::class, instrumentedPackages = ["app.conduit.android.assistantspeechtest"])
class AssistantSpeechWiringTest {
    @get:Rule val rule = createEmptyComposeRule()
    private val app get() = RuntimeEnvironment.getApplication() as ConduitApp
    private val connection = FakeConnection()

    @Before fun setUp() {
        AppStrings.resolver = null; LiquidOrbFramePolicy.isHeldStillForTests = true; OrbClock.isHeldStillForTests = true
        AssistantActivityTestHooks.reset()
        AssistantActivityTestHooks.keyguardLocked = false; AssistantActivityTestHooks.signedIn = true; AssistantActivityTestHooks.locked = false
        app.assistantPrefs.startWith = AssistantStart.Keyboard; app.assistantPrefs.speakTypedReplies = true
        app.voicePrefs.voiceMessageEngineChoice = DictationEngine.Android
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        ShadowSpeechRecognizer.setIsOnDeviceRecognitionAvailable(true)
    }

    @After fun tearDown() {
        val background = app.appScope.coroutineContext.job.apply { cancel() }
        rule.waitUntil(5_000) { pass(20); background.isCompleted } // Before the keystore goes.
        AssistantActivityTestHooks.reset(); ShadowSettings.setCanDrawOverlays(false)
        AppStrings.resolver = null; LiquidOrbFramePolicy.isHeldStillForTests = false; OrbClock.isHeldStillForTests = false
    }

    private fun pass(millis: Long) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis)); settle() }
    /** [rule] waits two seconds for a screen when none is in front, as behind the bubble. */
    private fun settle() { if (ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).isNotEmpty()) rule.waitForIdle() }
    private fun hasClickLabel(label: String) = SemanticsMatcher("click label $label") { it.config.getOrNull(SemanticsActions.OnClick)?.label == label }
    private fun tap(label: String) { rule.onNodeWithContentDescription(label).performClick(); settle() }

    /** Opens the keyboard view with a reply being read. The phone's voice never starts here, so the reply stays held and is still being prepared. */
    private fun whileSpeaking(block: (ActivityController<AssistantActivity>, AssistantSpeech) -> Unit) {
        val controller = Robolectric.buildActivity(AssistantActivity::class.java, Intent(app, AssistantActivity::class.java).setAction(Intent.ACTION_ASSIST)).setup()
        try {
            val activity = controller.get()
            rule.waitUntil(5_000) { pass(20); activity.session != null }
            activity.session = AssistantSession(ChatViewModel(connection, ChatIds("live-7", "stored-7"), ioDispatcher = Dispatchers.Unconfined), "default")
            pass(1_500)
            val speech = activity.activeSpeech!!
            speech.speak("Water, a light rain jacket and something to eat.", useHermes = false, rate = 1f); settle()
            rule.onNodeWithText(PREPARING_TO_SPEAK).assertIsDisplayed()
            block(controller, speech)
        } finally { controller.pause().stop().destroy() }
    }

    private fun recognizer(): RecognitionListener = ReflectionHelpers.getField(
        ReflectionHelpers.callInstanceMethod(shadowOf(ShadowSpeechRecognizer.getLatestSpeechRecognizer()), "getState"), "recognitionListener",
    )

    private fun talk(speech: AssistantSpeech) {
        tap("Talk"); pass(300); recognizer().onReadyForSpeech(Bundle()); pass(300)
        rule.onNodeWithText("Listening · Tap to resume reply").assertIsDisplayed(); assertEquals(AssistantSpeech.State.Paused, speech.state)
    }

    @Test fun `Talk holds the reply until new words are sent`() = whileSpeaking { _, speech ->
        tap("Voice"); pass(300)
        assertEquals(AssistantSpeech.State.Preparing, speech.state); assertNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())

        talk(speech); tap("Stop listening")
        rule.onNodeWithText("Paused · Tap to resume").assertIsDisplayed(); assertEquals(AssistantSpeech.State.Paused, speech.state)

        talk(speech); tap("Resume reading response")
        rule.onNodeWithText(PREPARING_TO_SPEAK).assertIsDisplayed(); assertEquals(AssistantSpeech.State.Preparing, speech.state)

        talk(speech); pass(5_000); recognizer().onError(SpeechRecognizer.ERROR_SPEECH_TIMEOUT); pass(1_000)
        rule.onNodeWithText("Paused · Tap to resume").assertIsDisplayed(); assertTrue(connection.sendCalls.isEmpty())

        talk(speech)
        recognizer().onResults(Bundle().apply { putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("What about shoes")) }); pass(1_000)
        assertEquals(1, connection.sendCalls.size); assertFalse(speech.isHeld)
    }

    @Test fun `typing leaves the reply playing and Send ends it`() = whileSpeaking { _, speech ->
        rule.onNode(hasSetTextAction()).performTextInput("What about shoes?"); settle()
        assertEquals(AssistantSpeech.State.Preparing, speech.state)
        tap("Send"); pass(300)
        assertEquals(listOf("What about shoes?"), connection.sendCalls.map { it.second }); assertFalse(speech.isHeld)
    }

    @Test fun `closing the overlay ends the reply`() = whileSpeaking { _, speech ->
        tap("Close"); assertFalse(speech.isHeld)
    }

    private fun leave(controller: ActivityController<AssistantActivity>) { controller.pause().stop(); pass(100) }
    private fun comeBack(controller: ActivityController<AssistantActivity>, intent: Intent = app.replies.opens!!) {
        controller.newIntent(intent); controller.restart().start().resume(); pass(300)
    }
    private val now get() = app.replies.now.value

    @Test fun `leaving keeps the reply, with media controls that say only who is speaking`() = whileSpeaking { controller, speech ->
        val chat = controller.get().session
        leave(controller)
        assertTrue(speech.isHeld); assertTrue(controller.get().isAway); assertFalse(app.wake.microphoneHeld)
        assertEquals(ReplyMediaService::class.java.name, shadowOf(app).nextStartedService.component?.className)

        val service = Robolectric.buildService(ReplyMediaService::class.java).create().startCommand(0, 1)
        fun shown() = shadowOf(service.get()).lastForegroundNotification
        assertEquals("Hermes", shown().extras.getString(Notification.EXTRA_TITLE))
        assertFalse(shown().extras.keySet().any { shown().extras.get(it).toString().contains("rain jacket") })
        assertEquals(listOf("Pause", "Stop"), shown().actions.map { it.title.toString() })
        app.replies.pause(); assertEquals(AssistantSpeech.State.Paused, speech.state)

        comeBack(controller)
        assertSame(chat, controller.get().session); assertFalse(controller.get().isAway)
        rule.onNodeWithText("Paused · Tap to resume").assertIsDisplayed()
        app.replies.stop(); pass(100)
        assertFalse(speech.isHeld); assertTrue(shadowOf(service.get()).isStoppedBySelf); service.destroy()
    }

    @Test fun `minimise keeps the reply and the assistant button starts again without a bubble`() = whileSpeaking { controller, speech ->
        tap("Minimize"); pass(1_000); assertFalse(controller.get().isFinishing); leave(controller)
        assertTrue(speech.isHeld)
        comeBack(controller, Intent(app, AssistantActivity::class.java).setAction(Intent.ACTION_ASSIST))
        assertFalse(speech.isHeld); assertEquals(ReplyState.None, now.state)
    }

    @Test fun `a typed question is still answered out loud after leaving`() = whileSpeaking { controller, speech ->
        val chat = controller.get().session!!.chat
        rule.onNode(hasSetTextAction()).performTextInput("What about shoes?"); settle(); tap("Send"); pass(300)
        assertFalse(speech.isHeld); assertEquals(ReplyState.None, now.state)
        leave(controller); assertEquals(ReplyState.Thinking, now.state)
        connection.events.tryEmit(StreamEvent.MessageStart("live-7")); connection.events.tryEmit(StreamEvent.MessageDelta("live-7", "Take the sturdy ones.")); pass(100)
        connection.events.tryEmit(StreamEvent.MessageComplete("live-7", "a9", "Take the sturdy ones.")); pass(1_000)
        assertFalse(chat.state.value.busy); assertEquals(ReplyState.Preparing, now.state); assertTrue(speech.isHeld)
    }

    private fun write(text: String) {
        connection.events.tryEmit(StreamEvent.MessageStart("live-7")); connection.events.tryEmit(StreamEvent.MessageDelta("live-7", text)); pass(300)
    }
    private fun type(words: String) { rule.onNode(hasSetTextAction()).performTextInput(words); settle(); tap("Send"); pass(300) }

    @Test fun `an answer is read while it is written, also across the keyboard and Pause`() = whileSpeaking { controller, speech ->
        val chat = controller.get().session!!.chat
        type("What about shoes?"); write("Take the"); assertTrue(chat.state.value.busy); assertEquals(AssistantSpeech.State.Preparing, speech.state)
        tap("Voice"); pass(300); assertTrue(speech.isHeld); assertTrue(controller.get().activeTurn!!.isReading)
        talk(speech); connection.events.tryEmit(StreamEvent.MessageDelta("live-7", " sturdy")); pass(300)
        assertEquals(AssistantSpeech.State.Paused, speech.state); tap("Resume reading response"); assertEquals(AssistantSpeech.State.Preparing, speech.state)
        connection.events.tryEmit(StreamEvent.MessageComplete("live-7", "a9", "Take the sturdy ones.")); pass(300)
        assertFalse(controller.get().activeTurn!!.isWaiting); assertTrue(speech.isHeld)
    }

    @Test fun `Stop ends the answer and its voice`() = whileSpeaking { _, speech ->
        type("What about shoes?"); write("Take the"); assertTrue(speech.isHeld)
        tap("Stop"); pass(300); assertFalse(speech.isHeld)
    }

    @Test fun `Stop before the first words keeps late ones quiet`() = whileSpeaking { controller, speech ->
        type("What about shoes?"); connection.events.tryEmit(StreamEvent.MessageStart("live-7")); pass(300)
        assertTrue(controller.get().session!!.chat.state.value.busy); assertFalse(speech.isHeld)
        tap("Stop")
        connection.events.tryEmit(StreamEvent.MessageDelta("live-7", "Take the sturdy ones.")); pass(300); assertFalse(speech.isHeld)
        connection.events.tryEmit(StreamEvent.MessageComplete("live-7", "a9", "Take the sturdy ones.")); pass(300); assertFalse(speech.isHeld)
    }

    @Test fun `Stop in the media controls ends a half-written answer for good`() = whileSpeaking { controller, speech ->
        allowBubble(); type("What about shoes?"); write("Take the"); leave(controller); assertEquals(ReplyState.Preparing, now.state)
        app.replies.stop(); pass(100); assertFalse(speech.isHeld); assertEquals(ReplyState.None, now.state)
        connection.events.tryEmit(StreamEvent.MessageComplete("live-7", "a9", "Take the sturdy ones.")); pass(300); assertFalse(speech.isHeld)
        assertEquals("Hermes", label(controller))
    }

    @Test fun `media Stop while thinking suppresses the late answer`() = whileSpeaking { controller, _ ->
        allowBubble(); ask(controller)
        assertEquals(ReplyState.Thinking, now.state)
        app.replies.stop(); answer()
        assertEquals("Hermes", label(controller))
    }

    @Test fun `panel Stop does not suppress a later dictated picture answer`() = whileSpeaking { controller, _ ->
        allowBubble(); type("What about shoes?"); write("Take the")
        tap("Stop"); connection.events.tryEmit(StreamEvent.Interrupted("live-7")); pass(300)
        tap("Voice"); pass(300); says("Show me a picture.")
        assertEquals("Show me a picture.", connection.sendCalls.last().second)
        leave(controller)
        connection.events.tryEmit(StreamEvent.MessageComplete("live-7", "a2", "MEDIA:/tmp/picture.png")); pass(500)
        assertEquals("Hermes · Answer ready", label(controller))
    }

    @Test fun `panel Stop before minimizing suppresses the interrupted answer`() = whileSpeaking { controller, _ ->
        allowBubble(); type("What about shoes?"); write("Take the")
        tap("Stop"); assertEquals(listOf("live-7"), connection.interruptCalls)
        tap("Minimize to bubble"); pass(1_000); leave(controller)
        assertEquals("Hermes · Thinking", label(controller))
        connection.events.tryEmit(StreamEvent.Interrupted("live-7")); pass(300)
        assertEquals("Hermes", label(controller))
    }

    @Test fun `media Stop before minimizing suppresses the late answer`() = whileSpeaking { controller, _ ->
        allowBubble(); type("What about shoes?"); write("Take the")
        app.replies.stop(); settle()
        tap("Minimize to bubble"); pass(1_000); leave(controller)
        assertEquals("Hermes · Thinking", label(controller))
        answer(); assertEquals("Hermes", label(controller))
    }

    @Test fun `the overlay listens with its own pause, not Classic's`() = whileSpeaking { _, speech ->
        app.voicePrefs.turnPause = TurnPause.Longest; app.voicePrefs.assistantTurnPause = TurnPause.Longer
        tap("Voice"); pass(300); talk(speech)
        val asked = shadowOf(ShadowSpeechRecognizer.getLatestSpeechRecognizer()).lastRecognizerIntent
        assertEquals(4_500, asked.getIntExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 0))
    }

    @Test fun `an answer that never comes is given up on`() = whileSpeaking { controller, _ ->
        rule.onNode(hasSetTextAction()).performTextInput("What about shoes?"); settle(); tap("Send"); pass(300)
        leave(controller); assertEquals(ReplyState.Thinking, now.state)
        pass(11 * 60_000L); assertEquals(ReplyState.None, now.state)
    }

    @Test fun `an answer is waited for while Hermes keeps working on it, however long that takes`() = whileSpeaking { controller, _ ->
        rule.onNode(hasSetTextAction()).performTextInput("What about shoes?"); settle(); tap("Send"); pass(300)
        leave(controller)
        repeat(3) { step ->
            pass(9 * 60_000L); connection.events.tryEmit(StreamEvent.ToolStart("live-7", "terminal", null, "step-$step")); pass(300)
            assertEquals(ReplyState.Thinking, now.state)
        }
        // A notice in the chat and a reaction are no news of the answer.
        pass(9 * 60_000L); connection.events.tryEmit(StreamEvent.Notice("live-7", HermesNotice("disk", null, "Disk almost full", NoticeLevel.Warn, null)))
        connection.events.tryEmit(StreamEvent.MessageReaction("live-7", 9, listOf(MessageReaction("👍", "user")), "assistant")); pass(300)
        val messages = controller.get().session!!.chat.state.value.messages
        assertTrue(messages.any { it.text == "Disk almost full" }); assertEquals(1, messages.last { it.role == Role.Assistant }.reactions.size)
        assertEquals(ReplyState.Thinking, now.state)
        pass(2 * 60_000L); assertEquals(ReplyState.None, now.state)
    }

    @Test fun `signing out, switching or a call ends a reply out of sight`() = whileSpeaking { controller, speech ->
        VoiceLaunch.active = true; VoiceLaunch.active = false; assertTrue(speech.isHeld) // On screen, it sees to itself.
        leave(controller); VoiceLaunch.active = true; VoiceLaunch.active = false
        assertFalse(speech.isHeld); assertTrue(controller.get().isFinishing); assertEquals(ReplyState.None, now.state)
    }

    @Test fun `locking the phone keeps the reply`() = whileSpeaking { controller, speech ->
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF)); pass(100); leave(controller)
        assertFalse(controller.get().isFinishing); assertTrue(speech.isHeld)
    }

    @Test fun `an assistant opened another way takes over, unless it leads back to the reply`() = whileSpeaking { controller, speech ->
        leave(controller)
        val back = Robolectric.buildActivity(AssistantActivity::class.java, app.replies.opens!!).create()
        assertTrue(back.get().isFinishing); assertTrue(speech.isHeld); back.destroy()
        val fresh = Robolectric.buildActivity(AssistantActivity::class.java, Intent(app, AssistantActivity::class.java)).create()
        assertFalse(fresh.get().isFinishing); assertFalse(speech.isHeld); assertTrue(controller.get().isFinishing); fresh.destroy()
    }

    private fun fullChat(chat: ChatViewModel, block: (ComponentActivity) -> Unit) {
        val host = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            host.get().setContent { ConduitTheme { ChatScreen(chat, connection, onBack = {}) } }
            pass(500)
            tap("Conversation options")
            block(host.get())
        } finally { host.pause().stop().destroy() }
    }

    @Test fun `a new empty chat has no bubble action even once it has an id`() {
        val chat = ChatViewModel.forNew(connection)
        fullChat(chat) {
            assertTrue(chat.ids.stored.isNotBlank())
            rule.onNodeWithText("Refresh").assertExists()
            rule.onNodeWithText("Continue in bubble").assertDoesNotExist()
        }
    }

    @Test fun `a live id without a saved session does not offer the bubble`() {
        val message = ChatMessage(id = "user", role = Role.User, text = "Hello")
        fullChat(ChatViewModel(connection, ChatIds("live", ""), listOf(message))) {
            rule.onNodeWithText("Refresh").assertExists()
            rule.onNodeWithText("Continue in bubble").assertDoesNotExist()
        }
    }

    @Test fun `the first chat action offers permission and waits for Android before leaving`() {
        fullChat(ChatViewModel.forStored(connection, "saved")) { host ->
            val item = rule.onNodeWithText("Continue in bubble")
            val refresh = rule.onNodeWithText("Refresh")
            val status = rule.onNodeWithText(connectionStatusWord(connection.status.value))
            assertTrue(status.fetchSemanticsNode().boundsInRoot.top < item.fetchSemanticsNode().boundsInRoot.top)
            assertTrue(item.fetchSemanticsNode().boundsInRoot.top < refresh.fetchSemanticsNode().boundsInRoot.top)
            item.performClick()
            rule.onNodeWithText("Turn on the floating bubble?").assertExists()
            rule.onNodeWithText("Not now").performClick()
            assertNull(shadowOf(host).nextStartedActivity)
            for (allowed in listOf(false, true)) {
                tap("Conversation options")
                item.performClick()
                rule.onNodeWithText("Turn on").performClick()
                val settings = shadowOf(host).nextStartedActivity
                assertEquals(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, settings.action)
                ShadowSettings.setCanDrawOverlays(allowed)
                shadowOf(host).receiveResult(settings, android.app.Activity.RESULT_CANCELED, Intent())
                pass(100)
                assertEquals(allowed, app.assistantPrefs.bubble)
                assertEquals(allowed, opened())
            }
        }
    }

    @Test fun `a saved Bot Chat can turn on an already permitted bubble without visiting settings`() {
        ShadowSettings.setCanDrawOverlays(true)
        val bot = BotProfile("work", canonicalSession = BotCanonicalSession("bot", null, null, null))
        connection.botRosterResult = BotRosterSnapshot(listOf(bot))
        fullChat(ChatViewModel.forStored(connection, "bot", profile = "work")) { host ->
            rule.onNodeWithText("Edit Bot").assertExists()
            rule.onNodeWithText("Continue in bubble").performClick()
            rule.onNodeWithText("Turn on").performClick()
            assertTrue(app.assistantPrefs.bubble)
            assertEquals(AssistantActivity::class.java.name, shadowOf(host).nextStartedActivity.component?.className)
        }
    }

    @Test fun `a superseded bubble request cannot open the default assistant`() {
        allowBubble()
        val owner = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val chat = ChatViewModel.forStored(connection, "7")
        fun request(): Intent {
            AssistantActivity.continueInBubble(owner.get(), chat, app.dashboardRegistry.activeId(), null)
            return shadowOf(owner.get()).nextStartedActivity
        }
        val first = request()
        val second = request()
        val stale = Robolectric.buildActivity(AssistantActivity::class.java, first).create()
        assertTrue(stale.get().isFinishing)
        stale.destroy()
        val current = Robolectric.buildActivity(AssistantActivity::class.java, second).create()
        assertSame(chat, current.get().session?.chat)
        current.destroy()
        owner.pause().stop().destroy()
    }

    @Test fun `a kept dashboard cannot start a Live call or close a later launch`() {
        allowBubble()
        val store = KeptCredentialStore(DashboardRegistry(InMemoryRegistryStorage()), "work")
        val far = KeptDashboard("work", "https://work.example", Connection(store, OkHttpClient(), app.appScope), BotWorkStore(), store, app.appScope)
        val group = MutableStateFlow(listOf(CombinedDashboard(DashboardMark("work", "Work", "W", 1), connection, far)))
        ReflectionHelpers.setField(app.combinedDashboards, "group", group)
        val owner = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        AssistantActivity.continueInBubble(owner.get(), ChatViewModel.forStored(connection, "7"), far.id, far)
        val controller = Robolectric.buildActivity(AssistantActivity::class.java, shadowOf(owner.get()).nextStartedActivity).create()
        val activity = controller.get()
        assertSame(far, activity.session?.far)
        activity.openLiveCallInConduit()
        assertFalse(activity.isFinishing)
        AssistantActivityTestHooks.signedIn = false
        controller.newIntent(button)
        assertNull(activity.session)
        group.value = emptyList()
        pass(100)
        assertFalse(activity.isFinishing)
        controller.destroy()
        owner.pause().stop().destroy()
    }

    @Test fun `replacing credentials at the same address discards the previous bubble drafts`() {
        val link = app.conduitConnection
        link.bubbleDrafts["work" to "7"] = BubbleDraft("private", emptyList(), null)
        runBlocking { app.connection.onDashboardCredentialsReplaced!!("https://dash.example") }
        assertTrue(link.bubbleDrafts.isEmpty())
    }

    @Test fun `a speaker that ends during handoff leaves the microphone free`() = whileSpeaking { controller, _ ->
        allowBubble()
        controller.get().openInConduit()
        val speaker = ReflectionHelpers.getField<ReplySpeaker>(app.readAloud, "speaker")
        speaker.transferCallbacks({}, {})
        speaker.stop()
        assertTrue(app.readAloud.holdsAdopted)
        val owner = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val chat = ChatViewModel.forStored(connection, "stored-7")
        AssistantActivity.continueInBubble(owner.get(), chat, app.dashboardRegistry.activeId(), null)
        val next = Robolectric.buildActivity(AssistantActivity::class.java, shadowOf(owner.get()).nextStartedActivity).create()
        assertFalse(app.readAloud.holdsAdopted)
        assertFalse(app.wake.microphoneHeld)
        next.destroy()
        owner.pause().stop().destroy()
    }

    private fun moveChat(chat: ChatViewModel): ActivityController<AssistantActivity> {
        val owner = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        AssistantActivity.continueInBubble(owner.get(), chat, app.dashboardRegistry.activeId(), null)
        val intent = shadowOf(owner.get()).nextStartedActivity
        owner.pause().stop()
        assertNull(intent.data)
        assertNull(intent.extras)
        val controller = Robolectric.buildActivity(AssistantActivity::class.java, intent)
        val task = ShadowAppTask.newInstance()
        shadowOf(task).setTaskInfo(ActivityManager.RecentTaskInfo().apply { taskId = controller.get().taskId })
        task.setExcludeFromRecents(true)
        shadowOf(app.getSystemService(ActivityManager::class.java)).setAppTasks(listOf(task))
        controller.setup()
        pass(500)
        assertTrue(shadowOf(owner.get()).isTaskMovedToBack)
        owner.destroy()
        assertTrue(shadowOf(controller.get()).isTaskMovedToBack)
        assertSame(chat, controller.get().session?.chat)
        assertEquals(chat.activeProfile, controller.get().session?.profile)
        assertTrue(controller.get().isAway)
        assertFalse(shadowOf(task).isExcludedFromRecents)
        rule.onNodeWithText("Swipe up to open in Conduit").assertDoesNotExist()
        rule.onNode(hasSetTextAction()).assertDoesNotExist()
        assertFalse(controller.get().bubbleDictation!!.isCapturing)
        assertNotNull(label(controller))
        leave(controller)
        return controller
    }

    private fun routeChat(store: ViewModelStore): ChatViewModel {
        connection.saved = Credentials("https://dash.example", null)
        val factory = chatViewModelFactory(
            store = { AssistantActivity.reclaimChatStore("7", "work", null) },
        ) { ChatViewModel.forStored(connection, "7", profile = "work") }
        return ViewModelProvider(store, factory)[RouteChat::class.java].chat
    }

    @Test fun `Back leaves the same idle bubble ready to talk until the assistant closes`() {
        allowBubble()
        app.assistantPrefs.startWith = AssistantStart.Voice
        val store = ViewModelStore()
        val chat = routeChat(store)
        val job = chat.viewModelScope.coroutineContext.job
        val controller = moveChat(chat)
        shown = controller
        val before = bubble
        store.clear(); pass(300)
        assertSame(before, bubble)
        assertTrue(controller.get().isAway && job.isActive)
        assertNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
        tapBubble(); answerMic(); says("Still here.")
        assertEquals(listOf("live-7" to "Still here."), connection.sendCalls)
        assertEquals(listOf("work"), connection.resumeProfiles)
        controller.get().closeOverlay()
        controller.destroy()
        assertTrue(job.isCancelled)
    }

    @Test fun `Back keeps a running reply and its queued words without a second resume`() {
        allowBubble()
        val store = ViewModelStore()
        val chat = routeChat(store)
        chat.send("Question")
        chat.queue("Next")
        val controller = moveChat(chat)
        assertTrue(label(controller)!!.endsWith("Thinking"))
        store.clear(); pass(300)
        assertTrue(label(controller)!!.endsWith("Thinking"))
        answer()
        assertTrue(label(controller)!!.endsWith("Answer ready"))
        assertEquals(listOf("7"), connection.resumeCalls)
        assertEquals(listOf("live-7" to "Question"), connection.sendCalls)
        assertEquals(listOf("live-7" to "Next"), connection.queuedSendCalls)
        assertTrue(connection.interruptCalls.isEmpty())
        comeBack(controller, button)
        assertSame(chat, controller.get().session?.chat)
        controller.get().openInConduit()
        assertEquals("conduit://session/7?profile=work", shadowOf(app).nextStartedActivity.dataString)
        controller.pause().stop().destroy()
    }

    private val draftFile = Attachment("id", "draft.pdf", "file:///draft.pdf", "application/pdf", AttachmentKind.Document)

    private fun leaveDraft(): Pair<ChatViewModel, ActivityController<AssistantActivity>> {
        allowBubble()
        val store = ViewModelStore()
        val chat = routeChat(store)
        chat.send("Question")
        chat.onComposerChange("Unsent")
        chat.addAttachment(draftFile)
        val controller = moveChat(chat)
        store.clear()
        return chat to controller
    }

    @Test fun `swiping up after Back returns the live chat before or after assistant destruction`() {
        for (destroyFirst in listOf(false, true)) {
            val (chat, controller) = leaveDraft()
            comeBack(controller, button)
            controller.get().openInConduit()
            if (destroyFirst) controller.pause().stop().destroy()
            val store = ViewModelStore()
            val reopened = routeChat(store)
            if (!destroyFirst) controller.pause().stop().destroy()
            assertSame(chat, reopened)
            assertEquals("Unsent", reopened.composer.value)
            assertEquals(listOf(draftFile), reopened.attachments.value)
            assertTrue(reopened.state.value.busy)
            answer()
            assertEquals("Take the sturdy ones.", reopened.state.value.messages.last().text)
            store.clear()
        }
        assertEquals(2, connection.resumeCalls.size)
        assertEquals(2, connection.sendCalls.size)
    }

    @Test fun `an unclaimed return releases the model but keeps the draft and file for its own chat`() {
        val (chat, controller) = leaveDraft()
        comeBack(controller, button)
        controller.get().openInConduit()
        controller.pause().stop().destroy()
        assertNull(AssistantActivity.reclaimChatStore("8", "work", null))
        pass(31_000)
        assertTrue(chat.viewModelScope.coroutineContext.job.isCancelled)
        val store = ViewModelStore()
        val reopened = routeChat(store)
        assertNotSame(chat, reopened)
        assertEquals("Unsent", reopened.composer.value)
        assertEquals(listOf(draftFile), reopened.attachments.value)
        store.clear()
    }

    @Test fun `dismissing or replacing a bubble after Back saves the composer before destruction`() {
        for (replace in listOf(false, true)) {
            val (chat, controller) = leaveDraft()
            val next = if (replace) moveChat(ChatViewModel.forStored(connection, "8")) else null
            if (!replace) controller.get().closeOverlay()
            val store = ViewModelStore()
            val reopened = routeChat(store)
            controller.destroy()
            assertTrue(chat.viewModelScope.coroutineContext.job.isCancelled)
            assertEquals("Unsent", reopened.composer.value)
            assertEquals(listOf(draftFile), reopened.attachments.value)
            next?.get()?.closeOverlay()
            next?.destroy()
            store.clear()
        }
    }

    @Test fun `held words go once across Back and reopening the chat from the list`() {
        allowBubble()
        val store = ViewModelStore()
        val chat = routeChat(store)
        val controller = moveChat(chat)
        connection.state.value = SocketState.Closed
        chat.queue("Later")
        store.clear(); pass(100)
        assertTrue(connection.queuedSendCalls.isEmpty())
        connection.state.value = SocketState.Open
        connection.reconnected.tryEmit(Unit); pass(300)
        assertEquals(listOf("live-7" to "Later"), connection.queuedSendCalls)
        assertNull(AssistantActivity.reclaimChatStore("7", "other", null))
        val reopened = ViewModelStore()
        assertSame(chat, routeChat(reopened))
        connection.reconnected.tryEmit(Unit); pass(300)
        assertEquals(1, connection.queuedSendCalls.size)
        controller.get().closeOverlay()
        controller.destroy()
        assertTrue(chat.viewModelScope.coroutineContext.job.isActive)
        reopened.clear()
        assertTrue(chat.viewModelScope.coroutineContext.job.isCancelled)
    }

    @Test fun `deleting a chat ends its bubble instead of keeping the deleted chat`() {
        allowBubble()
        val store = ViewModelStore()
        val chat = routeChat(store)
        val controller = moveChat(chat)
        chat.delete(); pass(100)
        store.clear(); pass(100)
        assertTrue(controller.get().isFinishing)
        assertNull(label(controller))
        assertEquals(listOf("7"), connection.resumeCalls)
        controller.destroy()
    }

    @Test fun `after Back only removing the bubble chat on its own profile closes its panel`() {
        allowBubble()
        val store = ViewModelStore()
        val chat = routeChat(store)
        val controller = moveChat(chat)
        comeBack(controller, button)
        store.clear(); pass(100)
        chat.viewModelScope.launch {
            connection.deleteSession("7", "other")
            connection.setArchived("8", true, "work")
        }
        pass(100)
        assertFalse(controller.get().isFinishing)
        rule.onNodeWithText("Swipe up to open in Conduit").assertExists()
        chat.viewModelScope.launch { connection.setArchived("7", true, "work") }
        pass(100)
        assertTrue(controller.get().isFinishing)
        controller.pause().stop().destroy()
    }

    @Test fun `two trips preserve the draft and live turn without listening or resending`() {
        allowBubble()
        app.assistantPrefs.startWith = AssistantStart.Voice
        connection.resumeMessages = listOf(ChatMessage(id = "u", role = Role.User, text = "What about shoes?"))
        connection.resumeRunning = true
        val chat = ChatViewModel.forStored(connection, "7", profile = "work")
        chat.onComposerChange("draft")
        pass(100)
        repeat(2) { index ->
            val controller = moveChat(chat)
            assertNull("microphone on trip $index", ShadowSpeechRecognizer.getLatestSpeechRecognizer())
            if (index == 0) {
                assertTrue(label(controller)!!.endsWith("Thinking"))
                answer()
                assertTrue(label(controller)!!.endsWith("Answer ready"))
                app.assistantPrefs.startWith = AssistantStart.Keyboard
            }
            comeBack(controller, button)
            assertSame(chat, controller.get().session?.chat)
            rule.onNodeWithText("Swipe up to open in Conduit").assertExists()
            assertTrue(shadowOf(app.getSystemService(ActivityManager::class.java).appTasks.single()).isExcludedFromRecents)
            assertNull(label(controller))
            assertEquals(listOf("What about shoes?", "Take the sturdy ones."), chat.state.value.messages.map { it.text })
            controller.get().openInConduit()
            assertEquals("conduit://session/7?profile=work", shadowOf(app).nextStartedActivity.dataString)
            controller.pause().stop().destroy()
        }
        assertEquals("draft", chat.composer.value)
        assertTrue(connection.sendCalls.isEmpty() && connection.interruptCalls.isEmpty())
        assertEquals(listOf("7"), connection.resumeCalls)
    }

    @Test fun `a tap sends only the spoken words and both views see them once`() {
        allowBubble()
        val chat = ChatViewModel.forStored(connection, "7")
        val file = Attachment("id", "draft.pdf", "file:///draft.pdf", "application/pdf", AttachmentKind.Document)
        chat.onComposerChange("draft")
        chat.addAttachment(file)
        val controller = moveChat(chat)
        shown = controller
        tapBubble(); answerMic(); says("Only this."); answer()
        assertEquals(listOf("live-7" to "Only this."), connection.sendCalls)
        assertEquals("draft", chat.composer.value)
        assertEquals(listOf(file), chat.attachments.value)
        assertEquals(listOf("Only this.", "Take the sturdy ones."), chat.state.value.messages.map { it.text })
        assertTrue(controller.get().activeSpeech!!.isHeld)
        controller.get().closeOverlay()
        controller.destroy()
    }

    @Test fun `a manual reading stays paused in the bubble and returns with the same reply`() {
        allowBubble()
        val reply = ChatMessage(id = "a1", role = Role.Assistant, text = "Read this one")
        val chat = ChatViewModel(connection, ChatIds("live-7", "7"), listOf(reply))
        app.readAloud.toggle(reply.id, reply.text)
        pass(300)
        app.readAloud.pause()
        val controller = moveChat(chat)
        assertEquals(AssistantSpeech.State.Paused, controller.get().activeSpeech!!.state)
        assertNull(app.readAloud.nowReading)
        comeBack(controller, button)
        controller.get().openInConduit()
        assertTrue(app.readAloud.isPaused)
        assertTrue(app.readAloud.isActive(reply.id))
        controller.pause().stop().destroy()
    }

    @Test fun `another chat replaces the speaking bubble and closing restores the conversation setting`() {
        allowBubble()
        app.assistantPrefs.conversationProfile = "usual"
        val first = moveChat(ChatViewModel.forStored(connection, "first"))
        val speech = first.get().activeSpeech!!
        speech.speak("Still reading", useHermes = false, rate = 1f)
        assertTrue(speech.isHeld)
        shown = first
        while (nextService() != null) Unit
        tapBubble(); answerMic()
        val microphone = first.get().bubbleDictation!!
        assertTrue(microphone.isCapturing)
        val second = moveChat(ChatViewModel.forStored(connection, "second"))
        assertFalse(microphone.isCapturing)
        assertTrue(first.get().isFinishing)
        assertNull(label(first))
        assertFalse(speech.isHeld)
        second.get().closeOverlay()
        assertNull(label(second))
        first.destroy()
        second.destroy()
        val outside = button.putExtra("profile", "other").putExtra("stored", "second").putExtra("sessionId", "second")
        val next = Robolectric.buildActivity(AssistantActivity::class.java, outside).setup()
        try {
            rule.waitUntil(5_000) { pass(20); next.get().session != null }
            assertEquals("usual", next.get().session!!.profile)
            assertNotEquals("second", next.get().session!!.chat.ids.stored)
            assertFalse(next.get().isAway)
        } finally { next.pause().stop().destroy() }
    }

    private fun allowBubble() { ShadowSettings.setCanDrawOverlays(true); app.assistantPrefs.bubble = true }
    private fun label(controller: ActivityController<AssistantActivity>) = controller.get().bubble?.view?.contentDescription?.toString()
    private fun ask(controller: ActivityController<AssistantActivity>) {
        rule.onNode(hasSetTextAction()).performTextInput("What about shoes?"); settle(); tap("Send"); pass(300); leave(controller)
    }
    private fun answer() {
        connection.events.tryEmit(StreamEvent.MessageStart("live-7")); connection.events.tryEmit(StreamEvent.MessageDelta("live-7", "Take the sturdy ones.")); pass(100)
        connection.events.tryEmit(StreamEvent.MessageComplete("live-7", "a9", "Take the sturdy ones.")); pass(1_000)
    }

    /** Whether a reply in the bubble's own chat would leave out its notification. */
    private fun isQuiet(isWaiting: Boolean = false) = VisibleChat.isToldAway(listOf("stored-7"), "default", null, isWaiting)

    @Test fun `the bubble's own chat sends no notification while it is read aloud or the bubble is in sight`() = whileSpeaking { controller, speech ->
        val screen = shadowOf(app.getSystemService(PowerManager::class.java))
        allowBubble(); assertFalse(isQuiet())
        leave(controller); assertNotNull(label(controller))
        assertTrue(isQuiet()); assertFalse(isQuiet(isWaiting = true)); assertFalse(VisibleChat.isToldAway(listOf("other"), "default", null, false))

        AssistantActivityTestHooks.keyguardLocked = true; screen.turnScreenOn(false)
        assertTrue("Still being read", isQuiet())
        speech.pause(); assertFalse("Nothing is heard or seen", isQuiet())
        screen.turnScreenOn(true); assertFalse("The bubble hides on the lock screen", isQuiet())
        AssistantActivityTestHooks.keyguardLocked = false; assertTrue(isQuiet())

        comeBack(controller); assertFalse(isQuiet())
    }

    @Test fun `without a bubble the chat sends no notification only while it is read aloud`() = whileSpeaking { controller, speech ->
        leave(controller); assertNull(label(controller)); assertTrue(isQuiet())
        speech.pause(); assertFalse(isQuiet())
    }

    @Test fun `only the minimize button keeps an empty chat and a tap talks in it`() = whileSpeaking { controller, speech ->
        shown = controller
        allowBubble(); speech.stop(); settle()
        val chat = controller.get().session
        assertTrue(chat!!.chat.state.value.messages.isEmpty())
        rule.onNode(hasClickLabel("Close assistant")).assertExists()
        tap("Minimize to bubble"); pass(1_000); leave(controller)
        assertEquals("Ready", bubble.stateDescription)
        while (nextService() != null) {}
        tapBubble(); answerMic(); says("What about shoes?")
        assertSame(chat, controller.get().session)
        assertEquals("What about shoes?", connection.sendCalls.single().second)
    }

    @Test fun `a tap while the panel shrinks starts listening instead of reopening it`() = whileSpeaking { controller, speech ->
        shown = controller
        allowBubble(); speech.stop(); settle()
        while (nextService() != null) {}
        opened()
        controller.get().beginMinimise()
        tapBubble()
        assertFalse(opened())
        answerMic()
        assertTrue(controller.get().bubbleDictation!!.isCapturing)
        controller.get().minimise()
        leave(controller)
        says("Still here?")
        assertEquals("Still here?", connection.sendCalls.single().second)
    }

    @Test fun `tapping outside an empty assistant closes it even with the button available`() = whileSpeaking { controller, speech ->
        allowBubble(); speech.stop(); settle()
        rule.onNodeWithContentDescription("Minimize to bubble").assertExists()
        rule.onNode(hasClickLabel("Close assistant")).performSemanticsAction(SemanticsActions.OnClick); settle(); pass(1_000)
        assertTrue(controller.get().isFinishing); assertNull(label(controller))
    }

    @Test fun `a silent picture opens on tap and a new turn clears it`() = whileSpeaking { controller, _ ->
        shown = controller
        allowBubble(); ask(controller)
        connection.events.tryEmit(StreamEvent.MessageComplete("live-7", "a1", "MEDIA:/tmp/picture.png")); pass(500)
        assertEquals("Hermes · Answer ready", label(controller)); assertEquals("Open", tapAction())
        opened(); tapBubble(); assertTrue(opened())
        write("Another answer")
        assertEquals("Hermes · Thinking", label(controller)); assertEquals("Talk", tapAction())
    }

    @Test fun `a turn error opens on tap and clears on return`() = behindBubble { _, _ ->
        connection.events.tryEmit(StreamEvent.Error("live-7", "failed")); pass(300)
        assertEquals("Hermes · Something went wrong.", label(shown!!)); assertEquals("Open", tapAction())
        tapBubble(); assertTrue(opened()); assertNull(nextService())
        comeBack(shown!!, button); leave(shown!!)
        assertEquals("Hermes", label(shown!!))
    }

    @Test fun `a brief loss stays quiet and a lasting loss clears on reconnect without a turn`() = behindBubble { _, _ ->
        connection.state.value = SocketState.Closed; pass(2_500)
        assertEquals("Hermes", label(shown!!))
        connection.state.value = SocketState.Open; pass(1_000)
        assertEquals("Hermes", label(shown!!))
        connection.state.value = SocketState.Closed; pass(3_100)
        assertEquals("Hermes · Something went wrong.", label(shown!!))
        repeat(2) { // A retry that fails isn't a connection.
            connection.state.value = SocketState.Connecting; pass(500)
            assertEquals("Hermes · Something went wrong.", label(shown!!))
            connection.state.value = SocketState.Closed; pass(500)
            assertEquals("Hermes · Something went wrong.", label(shown!!))
        }
        connection.state.value = SocketState.Open; pass(100)
        assertEquals("Hermes", label(shown!!))
        write("New turn")
        assertEquals("Hermes · Thinking", label(shown!!))
    }

    @Test fun `buffered sound stays yellow during a loss and reconnect restores the current reply`() = behindBubble { activity, _ ->
        write("One.")
        val speaker = FakeSpeaker()
        val speech = AssistantSpeech(speaker)
        activity.activeSpeech = speech; speech.onChange = activity::syncReply
        speech.speak("One.", true, 1f, isWhole = false)
        connection.state.value = SocketState.Closed; pass(3_100)
        assertEquals("Hermes · Speaking", label(shown!!))
        speaker.drained = 50; pass(1_200)
        assertEquals("Hermes · Something went wrong.", label(shown!!))
        connection.state.value = SocketState.Open; pass(100)
        assertEquals("Hermes · Thinking", label(shown!!))
        speaker.drained = null; pass(150)
        assertEquals("Hermes · Speaking", label(shown!!))
    }

    @Test fun `the bubble thinks between sounds without changing playback and stays ready after the end`() = whileSpeaking { controller, _ ->
        allowBubble(); ask(controller)
        val activity = controller.get()
        val speaker = FakeSpeaker()
        val speech = AssistantSpeech(speaker)
        activity.activeSpeech = speech; speech.onChange = activity::syncReply
        val reply = speech.speak("One.", true, 1f, isWhole = false)
        assertEquals("Hermes · Speaking", label(controller))
        speaker.drained = 50
        var duringPause: String? = null
        activity.bubble!!.view!!.postDelayed({ duringPause = label(controller) }, 800)
        pass(1_200)
        assertEquals("Hermes · Speaking", duringPause)
        assertEquals("Hermes · Thinking", label(controller)); assertEquals(ReplyState.Playing, now.state)
        reply.append(" Two."); pass(200); assertEquals("Hermes · Thinking", label(controller))
        speaker.drained = null; pass(150); assertEquals("Hermes · Speaking", label(controller))
        speaker.drained = 100; pass(1_200)
        assertEquals("Hermes · Thinking", label(controller))
        activity.activeTurn!!.end(); answer()
        reply.finish(); pass(200)
        assertFalse(activity.session!!.chat.state.value.busy)
        assertEquals("Hermes · Thinking", label(controller))
        speaker.drained = null; pass(150)
        assertEquals("Hermes · Speaking", label(controller))
        // A new gap can start even after Hermes has finished writing.
        speaker.drained = 150; pass(1_200)
        assertEquals("Hermes · Thinking", label(controller))
        speaker.drained = null; pass(150)
        assertEquals("Hermes · Speaking", label(controller))
        speaker.finish()
        assertEquals("Ready", activity.bubble!!.view!!.stateDescription)
    }

    @Test fun `a failed or prematurely finished voice leaves the written answer ready`() = whileSpeaking { controller, _ ->
        allowBubble(); ask(controller)
        val activity = controller.get()
        activity.activeTurn!!.end()
        val speaker = FakeSpeaker()
        val speech = AssistantSpeech(speaker)
        activity.activeSpeech = speech; speech.onChange = activity::syncReply
        speech.speak("One.", true, 1f, isWhole = false)
        speaker.finish()
        answer(); assertEquals("Hermes · Answer ready", label(controller))
        write("Two.")
        speech.speak("Two.", true, 1f)
        speaker.finish(ReplySpeaker.Outcome.Failed("lost voice"))
        answer(); assertEquals("Hermes · Answer ready", label(controller))
    }

    @Test fun `voice failure without an answer shows an error`() = whileSpeaking { controller, speech ->
        allowBubble(); speech.stop()
        val speaker = FakeSpeaker()
        val voice = AssistantSpeech(speaker)
        controller.get().activeSpeech = voice; voice.onChange = controller.get()::syncReply
        voice.speak("One.", true, 1f); leave(controller)
        speaker.finish(ReplySpeaker.Outcome.Failed("lost voice"))
        assertEquals("Hermes · Something went wrong.", label(controller))
    }

    @Test fun `the bubble says what the bot is doing, then that its answer is ready, until the chat is opened`() = whileSpeaking { controller, speech ->
        allowBubble(); ask(controller); assertEquals("Hermes · Thinking", label(controller))
        answer(); assertEquals("Hermes · Thinking", label(controller)) // Its voice is being made.
        app.replies.pause(); assertEquals("Hermes · Paused", label(controller))
        app.replies.stop(); assertEquals("Hermes", label(controller)) // Stopped by the person, who knows it is there.

        val chat = controller.get().session
        comeBack(controller, Intent(app, AssistantActivity::class.java).setAction(Intent.ACTION_ASSIST))
        assertSame(chat, controller.get().session); assertNull(label(controller)); assertFalse(speech.isHeld)
    }

    @Test fun `a typed answer nobody asked to hear shows as ready`() = whileSpeaking { controller, speech ->
        allowBubble(); rule.onNodeWithText("Speak replies").performClick(); settle(); assertFalse(speech.isHeld)
        ask(controller); assertEquals("Hermes · Thinking", label(controller)); assertEquals(ReplyState.None, now.state)
        answer(); assertEquals("Hermes · Answer ready", label(controller))
        connection.state.value = SocketState.Closed; pass(3_100)
        assertEquals("Hermes · Something went wrong.", label(controller))
        connection.state.value = SocketState.Open; pass(100)
        assertEquals("Hermes · Answer ready", label(controller))
        comeBack(controller, Intent(app, AssistantActivity::class.java).setAction(Intent.ACTION_ASSIST)); assertNull(label(controller))
        leave(controller); assertEquals("Hermes", label(controller))
    }

    @Test fun `tapping outside leaves the bubble only once there is a chat, and dragging it down ends that`() = whileSpeaking { controller, speech ->
        rule.onNode(hasClickLabel("Close assistant")).assertExists()
        allowBubble(); ask(controller); comeBack(controller); pass(500)
        rule.onNode(hasClickLabel("Minimize assistant")).performClick(); pass(1_000); assertFalse(controller.get().isFinishing); leave(controller)
        val bubble = controller.get().bubble!!.view!!
        fun touch(action: Int, y: Float) = SystemClock.uptimeMillis().let { bubble.onTouchEvent(MotionEvent.obtain(it, it, action, 10f, y, 0)) }
        touch(MotionEvent.ACTION_DOWN, 100f); touch(MotionEvent.ACTION_MOVE, 180f); touch(MotionEvent.ACTION_UP, 180f)
        assertFalse(controller.get().isFinishing); assertNotNull(label(controller))
        touch(MotionEvent.ACTION_DOWN, 100f); touch(MotionEvent.ACTION_MOVE, 5_000f); touch(MotionEvent.ACTION_UP, 5_000f)
        assertTrue(controller.get().isFinishing); assertNull(label(controller)); assertFalse(speech.isHeld)
    }

    private val button get() = Intent(app, AssistantActivity::class.java).setAction(Intent.ACTION_ASSIST)

    @Test fun `minimising shows the bubble at once, and the way back works before Android calls it stopped`() = whileSpeaking { controller, speech ->
        allowBubble(); ask(controller); answer(); comeBack(controller); pass(500)
        tap("Voice"); pass(300); assertTrue(speech.isHeld)
        tap("Minimize to bubble"); assertNotNull(label(controller)); pass(1_000)
        assertNotNull(label(controller)); assertTrue(speech.isHeld); assertTrue(controller.get().activeDictation!!.isAway)

        val chat = controller.get().session
        controller.pause().newIntent(button).resume(); pass(500)
        assertSame(chat, controller.get().session); assertNull(label(controller)); assertTrue(speech.isHeld)
        talk(speech) // The microphone works again too.
    }

    /** A chat with something in it, minimized with its button and opened again from the bubble. */
    private fun minimisedAndBack(block: (ActivityController<AssistantActivity>) -> Unit) = whileSpeaking { controller, _ ->
        allowBubble(); ask(controller); answer(); comeBack(controller); pass(500)
        tap("Minimize to bubble"); pass(1_000); assertTrue(controller.get().isAway); leave(controller)
        comeBack(controller); pass(500); assertFalse(controller.get().isAway); assertFalse(controller.get().isFinishing)
        block(controller)
    }

    @Test fun `Close works after minimizing and coming back`() = minimisedAndBack { controller ->
        tap("Close"); pass(1_000); assertTrue(controller.get().isFinishing); assertNull(label(controller))
    }

    @Test fun `Minimize works again after coming back`() = minimisedAndBack { controller ->
        repeat(2) {
            tap("Minimize to bubble"); pass(1_000); assertTrue(controller.get().isAway); assertNotNull(label(controller)); leave(controller)
            comeBack(controller); pass(500); assertFalse(controller.get().isAway)
        }
    }

    @Test fun `Close works when the assistant is asked for again while open`() = whileSpeaking { controller, _ ->
        controller.pause().newIntent(button).resume(); rule.waitUntil(5_000) { pass(20); controller.get().session != null }; pass(1_500)
        tap("Close"); pass(1_000); assertTrue(controller.get().isFinishing)
    }

    @Test fun `Close works when the assistant is asked for again while closing`() = whileSpeaking { controller, _ ->
        rule.mainClock.autoAdvance = false
        rule.onNodeWithContentDescription("Close").performClick(); rule.mainClock.advanceTimeByFrame(); assertFalse(controller.get().isFinishing)
        controller.pause().newIntent(button).resume(); rule.mainClock.autoAdvance = true
        rule.waitUntil(5_000) { pass(20); controller.get().session != null }; pass(1_500); assertFalse(controller.get().isFinishing)
        tap("Close"); pass(1_000); assertTrue(controller.get().isFinishing)
    }

    @Test fun `the assistant button while it is still shrinking brings the same chat back`() = whileSpeaking { controller, _ ->
        allowBubble(); ask(controller); answer(); comeBack(controller); pass(500)
        val chat = controller.get().session; val speech = controller.get().activeSpeech!!
        rule.mainClock.autoAdvance = false
        rule.onNodeWithContentDescription("Minimize to bubble").performClick(); rule.mainClock.advanceTimeByFrame()
        assertNotNull(label(controller)); assertFalse(controller.get().isAway)
        controller.pause().newIntent(button).resume(); rule.mainClock.autoAdvance = true; pass(1_000)
        assertSame(chat, controller.get().session); assertTrue(speech.isHeld)
        assertFalse(controller.get().isAway); assertNull(label(controller))
        tap("Close"); pass(1_000); assertTrue(controller.get().isFinishing)
    }

    @Test fun `coming back keeps waiting for the answer to words not sent yet`() = whileSpeaking { controller, speech ->
        allowBubble(); app.assistantPrefs.startWith = AssistantStart.Voice
        speech.stop(); val turn = controller.get().activeTurn!!; turn.start(send = {}); pass(100)
        assertTrue(turn.isWaiting); assertFalse(controller.get().session!!.chat.state.value.busy)
        leave(controller); comeBack(controller); pass(500)
        assertTrue(turn.isWaiting); assertSame(turn, controller.get().activeTurn)
    }

    /** Swipes up into Conduit, then presses the assistant button. */
    private fun openAgain(from: ActivityController<AssistantActivity>, between: () -> Unit = {}, block: (ActivityController<AssistantActivity>) -> Unit) {
        from.get().openInConduit(); pass(300)
        assertTrue(from.get().isFinishing); assertTrue(app.readAloud.holdsAdopted)
        between()
        val next = Robolectric.buildActivity(AssistantActivity::class.java, button).setup()
        try { rule.waitUntil(5_000) { pass(20); next.get().session != null }; pass(1_500); block(next) } finally { next.pause().stop().destroy() }
    }

    @Test fun `after a swipe up the assistant button brings the same chat back, still being read`() = whileSpeaking { controller, _ ->
        allowBubble()
        openAgain(controller) { next ->
            assertEquals("stored-7", next.get().session!!.chat.ids.stored)
            assertTrue(next.get().activeSpeech!!.isHeld); assertTrue(now.state.isHeld); assertNotEquals("Digital assistant", now.name); assertFalse(app.readAloud.holdsAdopted)
            leave(next); assertNotNull(label(next)); assertTrue(now.state.isHeld)
            app.replies.stop(); pass(100); assertFalse(next.get().activeSpeech!!.isHeld)
        }
    }

    private fun focusChange(change: Int) {
        shadowOf(app.getSystemService(AudioManager::class.java)).lastAudioFocusRequest.listener.onAudioFocusChange(change)
    }

    @Test fun `an interrupted reply resumes in Read Aloud after a swipe up`() = whileSpeaking { controller, _ ->
        focusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        controller.get().openInConduit(); pass(300)
        assertTrue(app.readAloud.holdsAdopted); assertTrue(app.readAloud.isPaused)
        focusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(ReplyState.Playing, now.state); assertFalse(app.readAloud.isPaused)
    }

    @Test fun `an interrupted reply resumes when handed back to the assistant`() = whileSpeaking { controller, _ ->
        allowBubble()
        openAgain(controller, between = { focusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) }) { next ->
            val speech = next.get().activeSpeech!!
            assertEquals(AssistantSpeech.State.Paused, speech.state)
            focusChange(AudioManager.AUDIOFOCUS_GAIN)
            assertEquals(AssistantSpeech.State.Preparing, speech.state)
        }
    }

    @Test fun `Pause during a prompt keeps the reply paused across both moves`() = whileSpeaking { controller, _ ->
        allowBubble()
        focusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        openAgain(controller, between = { app.replies.pause() }) { _ ->
            focusChange(AudioManager.AUDIOFOCUS_GAIN)
            assertEquals(ReplyState.Paused, now.state)
        }
    }

    @Test fun `unplugging headphones during a prompt cancels resume in Read Aloud`() = whileSpeaking { controller, _ ->
        val service = Robolectric.buildService(ReplyMediaService::class.java).create().startCommand(0, 1)
        try {
            focusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
            controller.get().openInConduit(); pass(300)
            app.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY)); pass(100)
            focusChange(AudioManager.AUDIOFOCUS_GAIN)
            assertTrue(app.readAloud.isPaused)
            app.replies.resume(); assertEquals(ReplyState.Playing, now.state)
        } finally { service.destroy() }
    }

    private fun endsInterruptedReading(end: () -> Unit) = whileSpeaking { controller, _ ->
        focusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        controller.get().openInConduit(); pass(300); assertTrue(app.readAloud.holdsAdopted)
        end()
        focusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertFalse(app.readAloud.holdsAdopted); assertEquals(ReplyState.None, now.state)
    }

    @Test fun `signing out ends the interrupted reading`() = endsInterruptedReading { app.connection.onSignedOut!!() }
    @Test fun `switching dashboards ends the interrupted reading`() = endsInterruptedReading { app.connection.onDashboardChanged!!("other") }
    @Test fun `switching profiles ends the interrupted reading`() = endsInterruptedReading { app.connection.onProfileChanged!!("other") }

    @Test fun `a paused reply comes back paused`() = whileSpeaking { controller, _ ->
        allowBubble()
        openAgain(controller, between = { app.readAloud.togglePause() }) { next -> assertEquals(AssistantSpeech.State.Paused, next.get().activeSpeech!!.state) }
    }

    @Test fun `App Lock coming on ends a reply that was taken along into Conduit`() = whileSpeaking { controller, _ ->
        controller.get().openInConduit(); pass(300); assertTrue(app.readAloud.holdsAdopted)
        app.appLock.lockIfNeeded(Credentials("https://hermes.example", mode = null, requireBiometric = true))
        rule.waitUntil(5_000) { pass(20); !app.readAloud.holdsAdopted } // The lock is noticed off the main thread.
        assertEquals(ReplyState.None, now.state)
    }

    @Test fun `needs you pulses twice only on entry and all motion stops with the screen or animations off`() = behindBubble { _, _ ->
        bubble.show("Bot", BubbleLook.NeedsYou, "Open")
        var secondPulse = false
        bubble.postDelayed({
            secondPulse = bubble.isMoving
            bubble.show("Bot", BubbleLook.NeedsYou, "Open")
        }, 1_200)
        pass(2_200); assertTrue(secondPulse); assertFalse(bubble.isMoving)
        bubble.onScreenStateChanged(View.SCREEN_STATE_OFF)
        bubble.show("Bot", BubbleLook.Thinking, "Talk"); assertFalse(bubble.isMoving)
        bubble.onScreenStateChanged(View.SCREEN_STATE_ON); assertTrue(bubble.isMoving)
        val key = Settings.Global.ANIMATOR_DURATION_SCALE
        try {
            Settings.Global.putFloat(app.contentResolver, key, 0f); pass(100)
            assertFalse(bubble.isMoving)
            for (look in BubbleLook.entries) {
                bubble.show("Bot", look, "Talk")
                assertFalse(bubble.isMoving)
            }
        } finally { Settings.Global.putFloat(app.contentResolver, key, 1f) }
        bubble.show("Bot", BubbleLook.NeedsYou, "Open"); assertTrue(bubble.isMoving)
    }

    @Test fun `needs you arriving with the screen off pulses on the first wake only`() = behindBubble { _, _ ->
        bubble.onScreenStateChanged(View.SCREEN_STATE_OFF)
        bubble.show("Bot", BubbleLook.NeedsYou, "Open"); assertFalse(bubble.isMoving)
        bubble.onScreenStateChanged(View.SCREEN_STATE_ON); assertTrue(bubble.isMoving)
        pass(2_200); assertFalse(bubble.isMoving)
        bubble.onScreenStateChanged(View.SCREEN_STATE_OFF)
        bubble.onScreenStateChanged(View.SCREEN_STATE_ON); assertFalse(bubble.isMoving)
    }

    @Test fun `Battery Saver stills the ring of a bubble already showing`() = whileSpeaking { controller, _ ->
        allowBubble(); ask(controller); assertTrue(controller.get().bubble!!.view!!.isMoving)
        val power = shadowOf(app.getSystemService(PowerManager::class.java))
        try {
            power.setIsPowerSaveMode(true); app.sendBroadcast(Intent(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)); pass(100)
            assertFalse(controller.get().bubble!!.view!!.isMoving)
        } finally { power.setIsPowerSaveMode(false) }
    }

    private val bubble get() = shown!!.get().bubble!!.view!!
    private var shown: ActivityController<AssistantActivity>? = null

    /** A chat with something in it, left behind its bubble with nothing being said. */
    private fun behindBubble(block: (AssistantActivity, AssistantSpeech) -> Unit) = whileSpeaking { controller, speech ->
        shown = controller; allowBubble(); ask(controller); answer(); app.replies.stop(); pass(100)
        assertEquals("Hermes", label(controller)); assertNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
        while (nextService() != null) Unit
        opened(); block(controller.get(), speech)
    }
    private fun touch(action: Int, y: Float = 100f, x: Float = 10f) = SystemClock.uptimeMillis().let { bubble.onTouchEvent(MotionEvent.obtain(it, it, action, x, y, 0)) }
    private fun tapBubble() { touch(MotionEvent.ACTION_DOWN); touch(MotionEvent.ACTION_UP) }
    /** What a screen reader says a tap does. */
    private fun tapAction() = bubble.createAccessibilityNodeInfo().actionList.last { it.id == AccessibilityNodeInfo.ACTION_CLICK }.label.toString()
    private fun nextService() = shadowOf(app).nextStartedService?.component?.className
    /** Android's answer to the microphone service that the tap asked for. */
    private fun answerMic(hears: Boolean = true) {
        assertEquals(BubbleMicrophoneService::class.java.name, nextService())
        shadowOf(app.getSystemService(AppOpsManager::class.java)).setMode(
            AppOpsManager.OPSTR_RECORD_AUDIO, Process.myUid(), app.packageName, if (hears) AppOpsManager.MODE_ALLOWED else AppOpsManager.MODE_IGNORED,
        )
        val service = Robolectric.buildService(BubbleMicrophoneService::class.java).create().startCommand(0, 1).get(); pass(300)
        assertEquals(!hears, shadowOf(service).isStoppedBySelf)
    }
    private fun says(words: String) {
        recognizer().onResults(Bundle().apply { putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(words)) }); pass(1_000)
    }
    /** Whether the tap asked for the assistant itself. The intent only shows in tests, where the task can't be moved. */
    private fun opened() = generateSequence { shadowOf(app).nextStartedActivity }.any { it.component?.className == AssistantActivity::class.java.name }

    @Test fun `speech detected during startup pulses only in that listening session`() = behindBubble { _, _ ->
        bubble.show("Bot", BubbleLook.Starting, "Stop")
        bubble.setHearing(true); assertFalse(bubble.isMoving)
        bubble.show("Bot", BubbleLook.Listening, "Stop"); assertTrue(bubble.isMoving)
        bubble.show("Bot", BubbleLook.Ready, "Talk"); assertFalse(bubble.isMoving)
        bubble.show("Bot", BubbleLook.Starting, "Stop")
        bubble.show("Bot", BubbleLook.Listening, "Stop"); assertFalse(bubble.isMoving)
    }

    @Test fun `only detected speech pulses the listening bubble and reduced motion stops it`() = behindBubble { _, _ ->
        tapBubble(); answerMic()
        val mic = recognizer()
        mic.onReadyForSpeech(Bundle()); mic.onRmsChanged(10f)
        assertFalse(bubble.isMoving)
        mic.onBeginningOfSpeech(); mic.onRmsChanged(-2f)
        assertTrue(bubble.isMoving)
        val key = Settings.Global.ANIMATOR_DURATION_SCALE
        try {
            Settings.Global.putFloat(app.contentResolver, key, 0f); pass(100)
            assertFalse(bubble.isMoving)
            mic.onEndOfSpeech(); mic.onBeginningOfSpeech()
            assertFalse(bubble.isMoving)
        } finally { Settings.Global.putFloat(app.contentResolver, key, 1f); pass(100) }
        assertTrue(bubble.isMoving)
        mic.onEndOfSpeech(); assertFalse(bubble.isMoving)
        assertEquals("Hermes · Listening", label(shown!!))
    }

    @Test fun `a tap on the bubble hears one turn, sends it and reads the answer, all out of sight`() = behindBubble { activity, speech ->
        assertEquals("Talk", tapAction()); tapBubble()
        assertEquals("Hermes · Starting microphone…", label(shown!!)); assertEquals("Stop", tapAction()) // At once, before Android answers.
        answerMic(); recognizer().onReadyForSpeech(Bundle()); pass(100); assertEquals("Hermes · Listening", label(shown!!))
        says("And socks?"); assertEquals("Hermes · Thinking", label(shown!!)); assertEquals("And socks?", connection.sendCalls.last().second)
        assertTrue(generateSequence { shadowOf(app).nextStoppedService }.any { it.component?.className == BubbleMicrophoneService::class.java.name })
        answer(); assertTrue(speech.isHeld); assertTrue(activity.isAway); assertFalse(opened())
        val last = ShadowSpeechRecognizer.getLatestSpeechRecognizer()
        app.replies.stop(); pass(5_000); assertSame(last, ShadowSpeechRecognizer.getLatestSpeechRecognizer()); assertEquals("Hermes", label(shown!!))
    }

    @Test fun `a listening tap sends the last words once and a silent tap sends nothing`() = behindBubble { _, _ ->
        val before = connection.sendCalls.size
        tapBubble(); answerMic(); recognizer().onReadyForSpeech(Bundle())
        assertEquals("Send", tapAction())
        tapBubble(); pass(3_500)
        assertEquals(before, connection.sendCalls.size)
        assertEquals("Talk", tapAction())

        tapBubble(); answerMic(); recognizer().onReadyForSpeech(Bundle())
        recognizer().onPartialResults(Bundle().apply {
            putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("And socks?"))
        })
        assertEquals("Send", tapAction())
        tapBubble(); pass(3_500)
        assertEquals(before + 1, connection.sendCalls.size)
        assertEquals("And socks?", connection.sendCalls.last().second)
        assertEquals("Hermes · Thinking", label(shown!!))
    }

    @Test fun `talking over a held reply leaves a new picture answer ready`() = whileSpeaking { controller, speech ->
        shown = controller
        allowBubble(); ask(controller); answer()
        while (nextService() != null) {}
        tapBubble(); answerMic(); says("Show me a picture.")
        assertFalse(speech.isHeld); assertEquals("Show me a picture.", connection.sendCalls.last().second)
        connection.events.tryEmit(StreamEvent.MessageComplete("live-7", "a2", "MEDIA:/tmp/picture.png")); pass(500)
        assertEquals("Hermes · Answer ready", label(controller))
    }

    @Test fun `a tap while it is speaking pauses the reply, and another goes on with it`() = behindBubble { _, speech ->
        speech.speak("Water, a light rain jacket.", useHermes = false, rate = 1f); pass(100); while (nextService() != null) Unit
        val before = connection.sendCalls.size
        tapBubble(); assertEquals(AssistantSpeech.State.Paused, speech.state)
        assertEquals("Hermes · Paused", label(shown!!)); assertEquals("Resume", tapAction()); answerMic()
        tapBubble(); assertEquals(AssistantSpeech.State.Preparing, speech.state) // Before the microphone was ready.
        tapBubble(); answerMic(); recognizer().onReadyForSpeech(Bundle()); pass(100)
        assertEquals("Hermes · Paused · Listening", label(shown!!)); assertEquals("Resume", tapAction())
        tapBubble(); pass(100)
        assertEquals(AssistantSpeech.State.Preparing, speech.state); assertFalse(shown!!.get().bubbleDictation!!.isCapturing)
        assertEquals(before, connection.sendCalls.size); assertNull(nextService()); assertFalse(opened())
    }

    @Test fun `talking over a paused reply turns the bubble to listening, and a tap then sends`() = behindBubble { _, speech ->
        speech.speak("Water, a light rain jacket.", useHermes = false, rate = 1f); pass(100); while (nextService() != null) Unit
        val before = connection.sendCalls.size
        tapBubble(); answerMic(); recognizer().onReadyForSpeech(Bundle()); pass(100)
        recognizer().onBeginningOfSpeech()
        assertEquals("Hermes · Listening", label(shown!!)); assertEquals("Send", tapAction()); assertTrue(bubble.isMoving)
        recognizer().onPartialResults(Bundle().apply { putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("And socks?")) })
        pass(1_500); assertEquals("Hermes · Listening", label(shown!!)) // A breath doesn't go back to paused.
        tapBubble(); pass(3_500)
        assertEquals(before + 1, connection.sendCalls.size); assertEquals("And socks?", connection.sendCalls.last().second); assertFalse(speech.isHeld)
    }

    @Test fun `another tap while the words are being sent keeps them`() = behindBubble { activity, _ ->
        tapBubble(); answerMic(); recognizer().onReadyForSpeech(Bundle()); recognizer().onBeginningOfSpeech(); pass(100)
        val dictation = activity.bubbleDictation!!
        ReflectionHelpers.getField<AssistantDictationListener>(dictation, "listener").onTranscribing!!.invoke()
        assertEquals("Hermes · Thinking", label(shown!!))
        tapBubble(); pass(100); assertEquals(AssistantDictationPhase.Transcribing, dictation.phase); assertFalse(opened())
        says("And socks?"); assertEquals("And socks?", connection.sendCalls.last().second)
    }

    @Test fun `after silence the reply stays paused, and the next tap goes on with it`() = behindBubble { _, speech ->
        speech.speak("Water, a light rain jacket.", useHermes = false, rate = 1f); pass(100); while (nextService() != null) Unit
        tapBubble(); answerMic(); recognizer().onReadyForSpeech(Bundle()); pass(5_000); recognizer().onError(SpeechRecognizer.ERROR_SPEECH_TIMEOUT); pass(1_000)
        assertEquals("Hermes · Paused", label(shown!!)); assertEquals("Resume", tapAction()); assertEquals(AssistantSpeech.State.Paused, speech.state)
        tapBubble(); pass(100)
        assertEquals(AssistantSpeech.State.Preparing, speech.state); assertNull(nextService()); assertFalse(opened())
        tapBubble(); answerMic(); assertEquals(AssistantSpeech.State.Paused, speech.state)
        says("What about shoes?")
        assertFalse(speech.isHeld); assertEquals("What about shoes?", connection.sendCalls.last().second)
    }

    @Test fun `an answer that comes while the person talks waits, paused`() = behindBubble { activity, speech ->
        activity.activeTurn!!.start(send = { activity.sendPrompt("What about shoes?", false, false, {}) }); pass(100)
        while (nextService() != null) Unit
        tapBubble(); answerMic(); write("Take the"); assertEquals(AssistantSpeech.State.Paused, speech.state)
        assertTrue(activity.bubbleDictation!!.isCapturing)
    }

    @Test fun `screen off never replays a slide after another drag or rotation`() = behindBubble { _, _ ->
        val edge = bubble.params.x
        fun drag() {
            touch(MotionEvent.ACTION_DOWN, x = 100f)
            touch(MotionEvent.ACTION_MOVE, x = 50f)
            assertEquals(edge - 50, bubble.params.x)
        }
        drag(); touch(MotionEvent.ACTION_UP, x = 50f); pass(300)
        assertEquals(edge, bubble.params.x)
        drag(); bubble.onScreenStateChanged(View.SCREEN_STATE_OFF)
        assertEquals(edge - 50, bubble.params.x)
        bubble.onScreenStateChanged(View.SCREEN_STATE_ON)
        touch(MotionEvent.ACTION_UP, x = 50f)
        RuntimeEnvironment.setQualifiers("w640dp-h360dp-land")
        bubble.dispatchConfigurationChanged(app.resources.configuration); pass(300)
        val rotated = bubble.params.x
        assertNotEquals(edge, rotated)
        bubble.onScreenStateChanged(View.SCREEN_STATE_OFF)
        assertEquals(rotated, bubble.params.x)
    }

    @Test fun `a hold opens the assistant and a drag does neither`() = behindBubble { activity, _ ->
        touch(MotionEvent.ACTION_DOWN); touch(MotionEvent.ACTION_MOVE, 180f); pass(2_000); touch(MotionEvent.ACTION_UP, 180f)
        assertFalse(opened()); assertNull(nextService())
        touch(MotionEvent.ACTION_DOWN); pass(1_000); assertTrue(opened()); touch(MotionEvent.ACTION_UP)
        assertFalse(opened()); assertNull(nextService()); assertTrue(activity.isAway)
    }

    @Test fun `a tap opens the assistant when Hermes needs an answer`() = behindBubble { _, _ ->
        connection.events.tryEmit(StreamEvent.MessageStart("live-7"))
        connection.events.tryEmit(StreamEvent.ApprovalRequest("live-7", Approval("live-7", "r1", "water the roses", null))); pass(300)
        assertEquals("Hermes · Needs you", label(shown!!)); assertEquals("Open", tapAction())
        tapBubble(); assertTrue(opened()); assertNull(nextService())
    }

    @Test fun `a tap opens the assistant while a change to the phone waits for an answer`() = behindBubble { _, _ ->
        val prompts = ReflectionHelpers.getField<MutableStateFlow<List<PhoneChangePrompt>>>(app.phoneSyncController.engine, "_prompts")
        prompts.value = listOf(PhoneChangePrompt(PhoneChange("c1", PhoneChange.Kind.SET_ALARM))); pass(100)
        assertEquals("Hermes", label(shown!!)); assertEquals("Open", tapAction()); tapBubble(); assertTrue(opened()); assertNull(nextService())
        prompts.value = emptyList(); pass(100); assertEquals("Talk", tapAction())
    }

    @Test fun `microphone startup failure stays red until a tap opens the reason`() = behindBubble { activity, _ ->
        tapBubble(); answerMic(hears = false)
        assertNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
        activity.syncReply(); pass(300)
        assertFalse(opened()); assertTrue(activity.isAway)
        assertEquals("Hermes · Something went wrong.", label(shown!!)); assertEquals("Open", tapAction())
        assertEquals("The microphone is not available right now.", activity.errorMessage)
        tapBubble(); assertTrue(opened()); assertNull(nextService())
        comeBack(shown!!, button)
        rule.onNodeWithText("The microphone is not available right now.").assertIsDisplayed()
        leave(shown!!); assertEquals("Hermes", label(shown!!))
    }

    @Test fun `a microphone that fails mid-speech stops listening and leaves the reason on red`() = behindBubble { activity, _ ->
        tapBubble(); answerMic()
        val mic = recognizer()
        mic.onReadyForSpeech(Bundle()); mic.onBeginningOfSpeech()
        assertEquals("Hermes · Listening", label(shown!!)); assertTrue(bubble.isMoving)
        // Before any words Android can still hand the turn to another recognizer.
        mic.onPartialResults(Bundle().apply { putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("And")) })
        mic.onError(SpeechRecognizer.ERROR_AUDIO); pass(300)
        assertFalse(opened()); assertFalse(activity.bubbleDictation!!.isCapturing); assertFalse(bubble.isMoving)
        assertEquals("Hermes · Something went wrong.", label(shown!!))
        assertEquals("The microphone is not available right now.", activity.errorMessage)
        assertTrue(generateSequence { shadowOf(app).nextStoppedService }.any { it.component?.className == BubbleMicrophoneService::class.java.name })
        tapBubble(); assertTrue(opened())
        comeBack(shown!!, button)
        rule.onNodeWithText("The microphone is not available right now.").assertIsDisplayed()
    }

    @Test fun `a paused reply cannot hide a dictation failure and a new turn clears red`() = behindBubble { activity, speech ->
        speech.speak("One.", useHermes = false, rate = 1f); pass(100)
        while (nextService() != null) {}
        tapBubble(); answerMic()
        recognizer().onPartialResults(Bundle().apply { putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("And")) })
        recognizer().onError(SpeechRecognizer.ERROR_AUDIO); pass(300)
        assertEquals(AssistantSpeech.State.Paused, speech.state)
        activity.syncReply(); assertFalse(opened())
        assertEquals("Hermes · Something went wrong.", label(shown!!))
        app.replies.stop(); assertEquals("Hermes · Something went wrong.", label(shown!!))
        write("New turn"); assertEquals("Hermes · Thinking", label(shown!!))
    }

    @Test fun `silence leaves the plain picture without opening the panel`() = behindBubble { activity, _ ->
        tapBubble(); answerMic(); recognizer().onReadyForSpeech(Bundle()); pass(5_000)
        recognizer().onError(SpeechRecognizer.ERROR_SPEECH_TIMEOUT); pass(1_000)
        assertFalse(opened()); assertNull(activity.errorMessage)
        assertEquals("Hermes", label(shown!!)); assertEquals("Talk", tapAction())
    }

    @Test fun `a tap opens the assistant without the microphone permission, behind the lock screen and behind App Lock`() = behindBubble { _, _ ->
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO); tapBubble(); assertTrue(opened())
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        AssistantActivityTestHooks.keyguardLocked = true; tapBubble(); assertTrue(opened()); AssistantActivityTestHooks.keyguardLocked = false
        AssistantActivityTestHooks.locked = true; tapBubble(); assertTrue(opened())
        assertNull(nextService())
    }

    @Test fun `the screen going off, closing the bubble and coming back all turn the microphone off`() = behindBubble { activity, _ ->
        fun listens() = activity.bubbleDictation!!.isCapturing
        tapBubble(); answerMic(); assertEquals(AssistantDictationPhase.Listening, activity.bubbleDictation!!.phase)
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF)); pass(100); assertFalse(listens()); assertEquals("Hermes", label(shown!!))
        tapBubble(); answerMic(); assertTrue(listens())
        comeBack(shown!!, button); assertFalse(listens()) // It was left in the keyboard view.
        leave(shown!!); tapBubble(); answerMic(); assertTrue(listens())
        app.assistantPrefs.bubble = false; AssistantActivity.bubbleChanged(); assertFalse(listens())
        allowBubble(); AssistantActivity.bubbleChanged(); tapBubble(); answerMic(); assertTrue(listens())
        activity.closeOverlay(); assertFalse(listens()); assertNull(label(shown!!))
    }

    @Test fun `without the bubble Read Aloud keeps the reply and the assistant starts again`() = whileSpeaking { controller, _ ->
        openAgain(controller) { next ->
            assertNotEquals("stored-7", next.get().session!!.chat.ids.stored); assertFalse(next.get().activeSpeech!!.isHeld); assertTrue(app.readAloud.holdsAdopted)
        }
    }

    @Test fun `once that reply is over the assistant starts again`() = whileSpeaking { controller, _ ->
        allowBubble()
        openAgain(controller, between = { app.readAloud.stop() }) { next -> assertNotEquals("stored-7", next.get().session!!.chat.ids.stored) }
    }

    @Test fun `a reply that ends while the assistant is still opening leaves an ordinary start`() = whileSpeaking { controller, _ ->
        allowBubble(); controller.get().openInConduit(); pass(300)
        val next = Robolectric.buildActivity(AssistantActivity::class.java, button).create()
        try {
            pass(1_000); assertNull(next.get().session)
            app.readAloud.stop(); next.start().postCreate(null).resume().visible()
            rule.waitUntil(5_000) { pass(20); next.get().session != null }
            assertNotEquals("stored-7", next.get().session!!.chat.ids.stored); assertNull(next.get().session!!.speech)
        } finally { next.pause().stop().destroy() }
    }

    @Test fun `without its permission there is no bubble and the reply still carries on`() = whileSpeaking { controller, speech ->
        allowBubble(); leave(controller); assertNotNull(label(controller))
        ShadowSettings.setCanDrawOverlays(false); AssistantActivity.bubbleChanged()
        assertNull(label(controller)); assertTrue(speech.isHeld)
    }

    companion object {
        @JvmStatic @BeforeClass fun addKeystore() {
            Security.addProvider(object : Provider("AndroidKeyStore", 1.0, "Keys in memory") {
                init { put("KeyStore.AndroidKeyStore", FakeKeyStoreSpi::class.java.name); put("KeyGenerator.AES", FakeAesSpi::class.java.name) }
            })
        }
        @JvmStatic @AfterClass fun removeKeystore() { Security.removeProvider("AndroidKeyStore") }
    }
}
