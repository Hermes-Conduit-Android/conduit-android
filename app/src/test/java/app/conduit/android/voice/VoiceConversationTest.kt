package app.conduit.android.voice

import android.app.Application
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Looper
import android.speech.RecognizerIntent
import app.conduit.android.data.VoiceBackend
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.HermesCallOpening
import app.conduit.android.proto.HermesCallRequest
import app.conduit.android.proto.Role
import java.time.Duration
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.AudioDeviceInfoBuilder
import org.robolectric.shadows.ShadowAudioRecord
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowSpeechRecognizer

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

    private val app get() = RuntimeEnvironment.getApplication()
    private val prefs by lazy { VoicePrefs(app).apply { pushToTalk = true } }
    private val chat = FakeChatPort()
    private var nowMs = 1_000L
    private var feedGate: CountDownLatch? = null
    private var controller: VoiceConversationController? = null

    private fun voice(
        backend: () -> VoiceBackend? = { null },
        pendingAudio: () -> (suspend () -> Boolean)? = { null },
        opening: HermesCallOpening? = null,
    ) = VoiceConversationController(app, prefs, backend, chat, pendingCallAudio = pendingAudio, callOpening = opening, now = { nowMs })
        .also { controller = it }

    @After
    @Suppress("DEPRECATION")
    fun releaseVoice() {
        if (feedGate != null) ShadowAudioRecord.clearSource()
        controller?.release()
        feedGate?.countDown()
    }

    @Suppress("DEPRECATION")
    private fun useBlockingMic() {
        val gate = CountDownLatch(1)
        feedGate = gate
        ShadowAudioRecord.setSource(blockingAudioSource(gate))
        prefs.voiceMessageEngineChoice = DictationEngine.Hermes
    }

    @Test fun `Classic holds call audio between turns and restores it on close`() {
        val audio = app.getSystemService(AudioManager::class.java)
        val before = audio.mode
        val call = voice()
        call.start()
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audio.mode)
        call.close()
        assertEquals(before, audio.mode)
    }

    @Suppress("DEPRECATION")
    @Test fun `Hermes listens through the call microphone while Classic holds call audio`() {
        prefs.pushToTalk = false
        prefs.voiceMessageEngineChoice = DictationEngine.Hermes
        val gate = CountDownLatch(1)
        feedGate = gate
        val sources = java.util.concurrent.LinkedBlockingQueue<Int>()
        ShadowAudioRecord.setSourceProvider { record ->
            sources += record.audioSource
            blockingAudioSource(gate)
        }
        val backend = object : VoiceBackend {
            override suspend fun transcribe(dataUrl: String) = ""
            override suspend fun speak(text: String) = byteArrayOf()
        }
        val call = voice(backend = { backend })
        call.start()
        assertEquals(MediaRecorder.AudioSource.VOICE_COMMUNICATION, sources.poll(5, java.util.concurrent.TimeUnit.SECONDS))
    }

    @Test fun `capture failure gives back audio and answered calls never take it`() {
        val audio = app.getSystemService(AudioManager::class.java)
        val before = audio.mode
        val answered = VoiceConversationController(app, prefs, { null }, chat, answeredCall = true)
        answered.start()
        assertEquals(before, audio.mode)
        answered.release()
        prefs.voiceMessageEngineChoice = DictationEngine.Hermes
        val call = voice()
        call.start()
        call.beginPushToTalk()
        assertTrue(call.state is VoiceState.Failed)
        assertEquals(before, audio.mode)
    }

    @Test fun `trying again after a failure keeps the earpiece`() {
        useBlockingMic()
        val audio = app.getSystemService(AudioManager::class.java)
        val speaker = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER).build()
        val ear = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE).build()
        shadowOf(audio).setAvailableCommunicationDevices(listOf(speaker, ear))
        var backend: VoiceBackend? = null
        val call = voice(backend = { backend })
        call.start()
        call.toggleSpeaker()
        assertEquals(ear, audio.communicationDevice)
        call.beginPushToTalk()
        assertTrue(call.state is VoiceState.Failed)
        assertEquals(null, audio.communicationDevice)
        backend = object : VoiceBackend {
            override suspend fun transcribe(dataUrl: String) = ""
            override suspend fun speak(text: String) = byteArrayOf()
        }
        call.listen()
        assertEquals(VoiceState.Listening, call.state)
        assertEquals(ear, audio.communicationDevice)
        assertEquals(false, call.speakerOn)
    }

    /** Hermes' speech, held until [spoken] says how it ended. */
    private inner class Speech : VoiceBackend {
        val said = StringBuilder()
        val spoken = CompletableDeferred<Boolean>()
        override suspend fun transcribe(dataUrl: String) = ""
        /** The stream is cancelled as it opens, which nobody in the call asked for. */
        var cancelled = false
        /** Whether the words reach the phone's player, so that they sound. */
        var plays = false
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
            if (cancelled) throw kotlinx.coroutines.CancellationException()
            return object : VoiceSpeechStream {
                override suspend fun append(text: String) { said.append(text) }
                override suspend fun finish(): Boolean {
                    if (plays) onEncodedAudio(byteArrayOf(1, 2, 3, 4))
                    return spoken.await()
                }
                override fun cancel() = Unit
            }
        }
    }

    @Test fun `speech that stops unasked leaves the call listening, and the brief still to say`() {
        val speech = Speech().apply { cancelled = true }
        val call = answered(speech)
        await { call.state == VoiceState.Listening }
        assertFalse(rang.said)
    }

    @Test fun `the brief isn't said before it sounds`() {
        val speech = Speech()
        answered(speech)
        await { speech.said.isNotEmpty() }
        assertFalse(rang.said)
    }

    @Test fun `the brief is said once it sounds`() {
        org.robolectric.shadows.ShadowMediaPlayer.setMediaInfoProvider {
            org.robolectric.shadows.ShadowMediaPlayer.MediaInfo(10_000, 0)
        }
        try {
            answered(Speech().apply { plays = true })
            await { rang.said }
        } finally {
            org.robolectric.shadows.ShadowMediaPlayer.resetStaticState()
        }
    }

    private val rang = HermesCallOpening(HermesCallRequest.Kind.Done, "Check the server", null, null)

    private fun answered(speech: Speech, pushToTalk: Boolean = false, pendingAudio: () -> (suspend () -> Boolean)? = { null }): VoiceConversationController {
        useBlockingMic()
        prefs.pushToTalk = pushToTalk
        prefs.speechOutput = VoiceSpeechOutput.Hermes
        return voice(backend = { speech }, pendingAudio = pendingAudio, opening = rang).also {
            it.start()
            ShadowLooper.idleMainLooper()
        }
    }

    /** Waits for speech, which runs off the main thread, to get to [met]. */
    private fun await(met: () -> Boolean) {
        val end = System.nanoTime() + 5_000_000_000L
        while (!met() && System.nanoTime() < end) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(5)
        }
        assertTrue(met())
    }

    @Test fun `an answered call is told why it rang before it listens, on the call's audio`() {
        val speech = Speech()
        val audio = CompletableDeferred<Boolean>()
        val call = answered(speech, pendingAudio = { if (audio.isCompleted) null else ({ audio.await() }) })
        assertEquals(VoiceState.Speaking, call.state)
        Thread.sleep(50)
        assertEquals("", speech.said.toString())
        audio.complete(true)
        await { speech.said.isNotEmpty() }
        assertTrue("Check the server" in speech.said)
        assertEquals(VoiceState.Speaking, call.state)
        speech.spoken.complete(true)
        await { call.state == VoiceState.Listening }
    }

    @Test fun `push to talk waits for a press after the brief`() {
        val speech = Speech()
        val call = answered(speech, pushToTalk = true)
        await { speech.said.isNotEmpty() }
        speech.spoken.complete(true)
        await { call.state == VoiceState.Idle }
    }

    @Test fun `muting, interrupting or a failed speech engine leave the call listening`() {
        for (end in listOf<(VoiceConversationController, Speech) -> Unit>(
            { call, _ -> call.muteOutput(true) },
            { call, _ -> call.interrupt() },
            { _, speech -> speech.spoken.completeExceptionally(java.io.IOException("no speech")) },
        )) {
            val speech = Speech()
            rang.said = false
            val call = answered(speech)
            await { speech.said.isNotEmpty() }
            end(call, speech)
            await { call.state == VoiceState.Listening }
            call.release()
        }
    }

    @Test fun `ending the call during the brief stops it`() {
        val speech = Speech()
        val call = answered(speech)
        await { speech.said.isNotEmpty() }
        call.close()
        speech.spoken.complete(true)
        ShadowLooper.idleMainLooper()
        assertEquals(VoiceState.Idle, call.state)
        assertFalse(call.isActive)
    }

    private fun msg(id: String, role: Role, text: String) = ChatMessage(id = id, role = role, text = text)

    private fun blockingAudioSource(gate: CountDownLatch) = object : ShadowAudioRecord.AudioRecordSource {
        override fun readInByteArray(audioData: ByteArray, offsetInBytes: Int, sizeInBytes: Int, isBlocking: Boolean): Int {
            gate.await()
            return 0
        }
    }

    @Test fun `push to talk during streaming reply stops old turn and next submit waits for busy to clear`() {
        prefs.speechOutput = VoiceSpeechOutput.Hermes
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
        val controller = voice(backend = { backend })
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
        }
    }

    @Test fun `push to talk release before call audio is ready cancels the wait and returns to idle`() {
        val gate = CompletableDeferred<Boolean>()
        var awaited = 0
        val voice = voice(pendingAudio = {
            suspend {
                awaited++
                gate.await()
            }
        })
        voice.start()
        voice.beginPushToTalk()
        ShadowLooper.idleMainLooper()
        assertEquals(1, awaited)
        nowMs += 350L

        voice.endPushToTalk(send = true)
        assertEquals(VoiceState.Idle, voice.state)
        assertFalse(voice.isPushToTalkHeld)
        assertFalse(voice.isListeningReady)
        assertEquals(0f, voice.level, 0f)
        assertTrue(chat.sent.isEmpty())

        gate.complete(true)
        ShadowLooper.idleMainLooper()
        assertEquals(VoiceState.Idle, voice.state)
        assertTrue(chat.sent.isEmpty())
    }

    @Test fun `push to talk released during the audio wait does not finish an older hands-free listener`() {
        useBlockingMic()
        val gate = CompletableDeferred<Boolean>()
        var wantsWait = false
        val backend = object : VoiceBackend {
            override suspend fun transcribe(dataUrl: String) = "old speech"
            override suspend fun speak(text: String) = byteArrayOf()
        }
        val voice = voice(
            backend = { backend },
            pendingAudio = { if (wantsWait) suspend { gate.await() } else null },
        )
        voice.start()
        voice.listen()
        wantsWait = true
        voice.beginPushToTalk()
        ShadowLooper.idleMainLooper()
        assertEquals(VoiceState.Listening, voice.state)
        nowMs += 350L

        voice.endPushToTalk(send = true)
        gate.complete(true)
        ShadowLooper.idleMainLooper()
        assertEquals(VoiceState.Idle, voice.state)
        assertFalse(voice.isPushToTalkHeld)
        assertFalse(voice.isListeningReady)
        assertTrue(chat.sent.isEmpty())
    }

    @Test fun `superseded call audio wait returns to idle without starting the listener`() {
        val gate = CompletableDeferred<Boolean>()
        var listenerStarts = 0
        val voice = voice(
            backend = {
                listenerStarts++
                null
            },
            pendingAudio = { suspend { gate.await() } },
        )
        voice.start()
        voice.beginPushToTalk()
        ShadowLooper.idleMainLooper()
        assertEquals(VoiceState.Listening, voice.state)
        gate.complete(false)
        ShadowLooper.idleMainLooper()
        assertEquals(VoiceState.Idle, voice.state)
        assertFalse(voice.isPushToTalkHeld)
        assertFalse(voice.isListeningReady)
        assertEquals(0, listenerStarts)
    }

    @Test fun `push to talk release after listener starts finishes and transcribes as before`() {
        useBlockingMic()
        val audio = app.getSystemService(AudioManager::class.java)
        val speaker = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER).build()
        val ear = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE).build()
        shadowOf(audio).setAvailableCommunicationDevices(listOf(speaker, ear))
        val backend = object : VoiceBackend {
            override suspend fun transcribe(dataUrl: String) = "hello"
            override suspend fun speak(text: String) = byteArrayOf()
        }
        val voice = voice(backend = { backend })
        voice.start()
        voice.beginPushToTalk()
        ShadowLooper.idleMainLooper()
        assertEquals(VoiceState.Listening, voice.state)
        assertEquals(speaker, audio.communicationDevice)
        voice.toggleSpeaker()
        assertEquals(ear, audio.communicationDevice)
        voice.toggleSpeaker()
        assertEquals(speaker, audio.communicationDevice)
        assertTrue(voice.isListeningReady)
        nowMs += 350L
        voice.endPushToTalk(send = true)
        assertEquals(VoiceState.Transcribing, voice.state)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(301L))

        val deadline = System.currentTimeMillis() + 2_000L
        while (chat.sent.isEmpty() && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.yield()
        }
        assertEquals(listOf("hello"), chat.sent)
    }

    @Test fun `rapid push to talk replaces a pending wait without the old gate disrupting the newer attempt`() {
        useBlockingMic()
        val gates = List(2) { CompletableDeferred<Boolean>() }
        var awaited = 0
        var backendCalls = 0
        val backend = object : VoiceBackend {
            override suspend fun transcribe(dataUrl: String) = ""
            override suspend fun speak(text: String) = byteArrayOf()
        }
        val voice = voice(
            backend = {
                backendCalls++
                backend
            },
            pendingAudio = { suspend { gates[awaited++].await() } },
        )
        voice.start()
        voice.beginPushToTalk()
        ShadowLooper.idleMainLooper()
        assertEquals(1, awaited)

        voice.endPushToTalk(send = false)
        assertEquals(VoiceState.Idle, voice.state)
        voice.beginPushToTalk()
        ShadowLooper.idleMainLooper()
        assertEquals(2, awaited)
        assertEquals(VoiceState.Listening, voice.state)

        gates[0].complete(true)
        ShadowLooper.idleMainLooper()
        assertEquals(0, backendCalls)
        assertEquals(VoiceState.Listening, voice.state)
        assertTrue(voice.isPushToTalkHeld)

        gates[1].complete(true)
        ShadowLooper.idleMainLooper()
        assertTrue(backendCalls > 0)
        assertEquals(VoiceState.Listening, voice.state)
        voice.endPushToTalk(send = false)
        assertEquals(VoiceState.Idle, voice.state)
    }

    @Test fun `hands-free turns listen with the chosen pause`() {
        ShadowSpeechRecognizer.setIsOnDeviceRecognitionAvailable(true)
        prefs.pushToTalk = false
        prefs.turnPause = TurnPause.Longest
        voice().start()
        ShadowLooper.idleMainLooper()
        val asked = shadowOf(ShadowSpeechRecognizer.getLatestSpeechRecognizer()).lastRecognizerIntent
        assertEquals(6_000, asked.getIntExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 0))
    }

    @Test fun `start waits for pending Telecom call audio before listening and cancels cleanly if paused`() {
        prefs.pushToTalk = false
        val gate = CompletableDeferred<Boolean>()
        var awaited = false
        val voice = voice(pendingAudio = {
            suspend {
                awaited = true
                gate.await()
            }
        })
        voice.start()
        ShadowLooper.idleMainLooper()
        assertTrue(awaited)
        assertEquals(VoiceState.Listening, voice.state)

        voice.pauseMicrophone()
        assertEquals(VoiceState.Idle, voice.state)
        gate.complete(true)
        ShadowLooper.idleMainLooper()
        assertEquals(VoiceState.Idle, voice.state)
    }
}
