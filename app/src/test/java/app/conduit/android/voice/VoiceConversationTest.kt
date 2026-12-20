package app.conduit.android.voice

import android.app.Application
import android.os.Looper
import app.conduit.android.data.VoiceBackend
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role
import java.time.Duration
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAudioRecord
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class VoiceConversationTest {
    private class FakeChatPort : VoiceChatPort {
        val flow = MutableStateFlow<Pair<List<ChatMessage>, Boolean>>(emptyList<ChatMessage>() to false)
        override val updates = flow
        val sent = mutableListOf<String>()
        var stopCalls = 0
        override fun send(text: String) { sent += text }
        override fun stop() { stopCalls++ }
    }

    private fun msg(id: String, role: Role, text: String) = ChatMessage(id = id, role = role, text = text)

    private fun blockingAudioSource(gate: CountDownLatch) = object : ShadowAudioRecord.AudioRecordSource {
        override fun readInByteArray(audioData: ByteArray, offsetInBytes: Int, sizeInBytes: Int, isBlocking: Boolean): Int {
            gate.await()
            return 0
        }
    }

    @Test fun `push to talk during streaming reply stops old turn and next submit waits for busy to clear`() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = VoicePrefs(app)
        prefs.pushToTalk = true
        prefs.speechOutput = VoiceSpeechOutput.Hermes
        val chat = FakeChatPort()
        val spokenStreams = mutableListOf<MutableList<String>>()
        val finishes = mutableListOf<CompletableDeferred<Boolean>>()
        val backend = object : VoiceBackend {
            override suspend fun transcribe(dataUrl: String) = ""
            override suspend fun speak(text: String) = byteArrayOf()
            override suspend fun openSpeechStream(
                output: VoiceSpeechOutput,
                fallsBackToOnDevice: Boolean,
                onStart: (Int) -> Unit,
                onPcm16: (ByteArray, Int) -> Unit,
                onEncodedAudio: suspend (ByteArray) -> Unit,
                openOnDevice: () -> VoiceSpeechStream,
                hasStartedPlayback: (() -> Boolean)?,
                onDiscardPendingAudio: () -> Boolean,
            ): VoiceSpeechStream {
                val chunks = mutableListOf<String>()
                val done = CompletableDeferred<Boolean>()
                spokenStreams += chunks
                finishes += done
                return object : VoiceSpeechStream {
                    override suspend fun append(text: String) { chunks += text }
                    override suspend fun finish(): Boolean = done.await()
                    override fun cancel() { done.cancel() }
                }
            }
        }
        val controller = VoiceConversationController(app, prefs, { backend }, chat)
        try {
            controller.start()
            controller.submit("First question")
            ShadowLooper.idleMainLooper()
            assertEquals(listOf("First question"), chat.sent)

            // Turn 1 starts streaming; controller enters Speaking while busy is still true.
            val turn1Start = listOf(
                msg("u1", Role.User, "First question"),
                msg("a1", Role.Assistant, "First answer part 1"),
            )
            chat.flow.value = turn1Start to true
            ShadowLooper.idleMainLooper()
            assertEquals(VoiceState.Speaking, controller.state)
            assertEquals(1, spokenStreams.size)

            // User presses push-to-talk while turn 1 is still generating on the server.
            controller.beginPushToTalk()
            ShadowLooper.idleMainLooper()
            assertEquals(1, chat.stopCalls)
            assertEquals(VoiceState.Listening, controller.state)

            // Late deltas from turn 1 must not restart speech.
            val turn1More = listOf(
                msg("u1", Role.User, "First question"),
                msg("a1", Role.Assistant, "First answer part 1 and part 2"),
            )
            chat.flow.value = turn1More to true
            ShadowLooper.idleMainLooper()
            assertEquals(1, spokenStreams.size)

            // User submits utterance 2 while old turn 1 is still settling (busy == true).
            controller.endPushToTalk(send = false)
            controller.submit("Second question")
            ShadowLooper.idleMainLooper()
            // Must NOT send utterance 2 while old turn 1 is still busy.
            assertEquals(listOf("First question"), chat.sent)

            // Old turn 1 finishes (busy flips false): now utterance 2 is sent cleanly after turn 1's rows.
            chat.flow.value = turn1More to false
            ShadowLooper.idleMainLooper()
            assertEquals(listOf("First question", "Second question"), chat.sent)
            assertEquals(VoiceState.Thinking, controller.state)

            // Turn 2 streams and completes with its own answer, not turn 1's.
            val turn2 = turn1More + listOf(
                msg("u2", Role.User, "Second question"),
                msg("a2", Role.Assistant, "Second answer."),
            )
            chat.flow.value = turn2 to true
            ShadowLooper.idleMainLooper()
            chat.flow.value = turn2 to false
            ShadowLooper.idleMainLooper()
            assertEquals(2, spokenStreams.size)
            assertEquals("Second answer.", spokenStreams[1].joinToString(""))
            assertTrue(controller.lastReply == "Second answer.")
        } finally {
            finishes.forEach { it.cancel() }
            controller.release()
        }
    }

    @Test fun `push to talk release before call audio is ready cancels the wait and returns to idle`() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = VoicePrefs(app)
        prefs.pushToTalk = true
        val chat = FakeChatPort()
        val gate = CompletableDeferred<Unit>()
        var awaited = 0
        var nowMs = 1_000L
        val controller = VoiceConversationController(
            context = app,
            prefs = prefs,
            backend = { null },
            chat = chat,
            preferCommunication = { true },
            pendingCallAudio = {
                suspend {
                    awaited++
                    gate.await()
                    true
                }
            },
            now = { nowMs },
        )
        try {
            controller.start()
            controller.beginPushToTalk()
            ShadowLooper.idleMainLooper()
            assertEquals(1, awaited)
            nowMs += 350L

            controller.endPushToTalk(send = true)
            assertEquals(VoiceState.Idle, controller.state)
            assertFalse(controller.isPushToTalkHeld)
            assertFalse(controller.isListeningReady)
            assertEquals(0f, controller.level, 0f)
            assertTrue(chat.sent.isEmpty())

            // The canceled wait completing later must not open the microphone or change state.
            gate.complete(Unit)
            ShadowLooper.idleMainLooper()
            assertEquals(VoiceState.Idle, controller.state)
            assertTrue(chat.sent.isEmpty())
        } finally {
            if (!gate.isCompleted) gate.complete(Unit)
            controller.release()
        }
    }

    @Test
    fun `superseded call audio wait returns to idle without starting the listener`() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = VoicePrefs(app).apply { pushToTalk = true }
        val gate = CompletableDeferred<Boolean>()
        var listenerStarts = 0
        val controller = VoiceConversationController(
            context = app,
            prefs = prefs,
            backend = {
                listenerStarts++
                null
            },
            chat = FakeChatPort(),
            pendingCallAudio = { suspend { gate.await() } },
        )
        try {
            controller.start()
            controller.beginPushToTalk()
            ShadowLooper.idleMainLooper()
            assertEquals(VoiceState.Listening, controller.state)
            gate.complete(false)
            ShadowLooper.idleMainLooper()
            assertEquals(VoiceState.Idle, controller.state)
            assertFalse(controller.isPushToTalkHeld)
            assertFalse(controller.isListeningReady)
            assertEquals(0, listenerStarts)
        } finally {
            controller.release()
        }
    }

    @Test
    @Suppress("DEPRECATION")
    fun `push to talk release after listener starts finishes and transcribes as before`() {
        val app = RuntimeEnvironment.getApplication()
        val feedGate = CountDownLatch(1)
        ShadowAudioRecord.setSource(blockingAudioSource(feedGate))
        val prefs = VoicePrefs(app)
        prefs.pushToTalk = true
        prefs.voiceMessageEngineChoice = DictationEngine.Hermes
        val chat = FakeChatPort()
        val backend = object : VoiceBackend {
            override suspend fun transcribe(dataUrl: String) = "hello"
            override suspend fun speak(text: String) = byteArrayOf()
        }
        var nowMs = 1_000L
        val controller = VoiceConversationController(app, prefs, { backend }, chat, now = { nowMs })
        try {
            controller.start()
            controller.beginPushToTalk()
            ShadowLooper.idleMainLooper()
            assertEquals(VoiceState.Listening, controller.state)
            nowMs += 350L

            controller.endPushToTalk(send = true)
            assertEquals(VoiceState.Transcribing, controller.state)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(301L))

            val deadline = System.currentTimeMillis() + 2_000L
            while (chat.sent.isEmpty() && System.currentTimeMillis() < deadline) {
                ShadowLooper.idleMainLooper()
                Thread.yield()
            }
            assertEquals(listOf("hello"), chat.sent)
        } finally {
            ShadowAudioRecord.clearSource()
            controller.release()
            feedGate.countDown()
        }
    }

    @Test
    @Suppress("DEPRECATION")
    fun `rapid push to talk replaces a pending wait without the old gate disrupting the newer attempt`() {
        val app = RuntimeEnvironment.getApplication()
        val feedGate = CountDownLatch(1)
        ShadowAudioRecord.setSource(blockingAudioSource(feedGate))
        val prefs = VoicePrefs(app)
        prefs.pushToTalk = true
        prefs.voiceMessageEngineChoice = DictationEngine.Hermes
        val chat = FakeChatPort()
        val gates = listOf(CompletableDeferred<Unit>(), CompletableDeferred<Unit>())
        var awaited = 0
        var backendCalls = 0
        val backend = object : VoiceBackend {
            override suspend fun transcribe(dataUrl: String) = ""
            override suspend fun speak(text: String) = byteArrayOf()
        }
        val controller = VoiceConversationController(
            context = app,
            prefs = prefs,
            backend = {
                backendCalls++
                backend
            },
            chat = chat,
            preferCommunication = { true },
            pendingCallAudio = {
                suspend {
                    awaited++
                    gates[awaited - 1].await()
                    true
                }
            },
        )
        try {
            controller.start()
            controller.beginPushToTalk()
            ShadowLooper.idleMainLooper()
            assertEquals(1, awaited)

            // Tapping away cancels the first wait; a new press starts a fresh one.
            controller.endPushToTalk(send = false)
            assertEquals(VoiceState.Idle, controller.state)
            controller.beginPushToTalk()
            ShadowLooper.idleMainLooper()
            assertEquals(2, awaited)
            assertEquals(VoiceState.Listening, controller.state)

            // The old gate completing must not start or replace the newer wait.
            gates[0].complete(Unit)
            ShadowLooper.idleMainLooper()
            assertEquals(0, backendCalls)
            assertEquals(VoiceState.Listening, controller.state)
            assertTrue(controller.isPushToTalkHeld)

            // The newer gate still opens the microphone once.
            gates[1].complete(Unit)
            ShadowLooper.idleMainLooper()
            assertTrue(backendCalls > 0)
            assertEquals(VoiceState.Listening, controller.state)
            controller.endPushToTalk(send = false)
            assertEquals(VoiceState.Idle, controller.state)
        } finally {
            gates.forEach { if (!it.isCompleted) it.complete(Unit) }
            ShadowAudioRecord.clearSource()
            controller.release()
            feedGate.countDown()
        }
    }

    @Test fun `start waits for pending Telecom call audio before listening and cancels cleanly if paused`() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = VoicePrefs(app)
        prefs.pushToTalk = false
        val chat = FakeChatPort()
        val gate = CompletableDeferred<Unit>()
        var awaited = false
        val controller = VoiceConversationController(
            context = app,
            prefs = prefs,
            backend = { null },
            chat = chat,
            preferCommunication = { true },
            pendingCallAudio = {
                suspend {
                    awaited = true
                    gate.await()
                    true
                }
            },
        )
        try {
            controller.start()
            ShadowLooper.idleMainLooper()
            assertTrue(awaited)
            assertEquals(VoiceState.Listening, controller.state)

            // Pausing before audio readiness completes prevents mic start after the gate opens.
            controller.pauseMicrophone()
            assertEquals(VoiceState.Idle, controller.state)
            gate.complete(Unit)
            ShadowLooper.idleMainLooper()
            assertEquals(VoiceState.Idle, controller.state)
        } finally {
            if (!gate.isCompleted) gate.complete(Unit)
            controller.release()
        }
    }
}
