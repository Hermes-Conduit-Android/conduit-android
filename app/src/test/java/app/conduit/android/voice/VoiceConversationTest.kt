package app.conduit.android.voice

import android.app.Application
import app.conduit.android.data.VoiceBackend
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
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
            isCallAudioPending = { true },
            awaitCallAudio = {
                awaited = true
                gate.await()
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
