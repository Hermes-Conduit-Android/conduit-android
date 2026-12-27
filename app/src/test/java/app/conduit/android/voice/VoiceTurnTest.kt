package app.conduit.android.voice

import app.conduit.android.data.AppStrings
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceTurnTest {
    private fun row(id: String, role: Role, text: String) = ChatMessage(id = id, role = role, text = text)

    @Test fun speechStartsAndEndsAfterTrailingSilence() {
        val d = SpeechDetector()
        // Room tone first.
        repeat(5) { assertEquals(SpeechDetector.Event.None, d.feed(0.01f, 100)) }
        assertEquals(SpeechDetector.Event.SpeechStarted, d.feed(0.3f, 100))
        repeat(6) { assertEquals(SpeechDetector.Event.None, d.feed(0.3f, 100)) }
        // A short pause does not end the turn.
        repeat(8) { assertEquals(SpeechDetector.Event.None, d.feed(0.005f, 100)) }
        assertEquals(SpeechDetector.Event.None, d.feed(0.3f, 100))
        var ended = false
        repeat(20) { if (d.feed(0.005f, 100) == SpeechDetector.Event.SpeechEnded) ended = true }
        assertTrue(ended)
    }

    @Test fun aClickIsNotATurn() {
        val d = SpeechDetector()
        assertEquals(SpeechDetector.Event.SpeechStarted, d.feed(0.5f, 50))
        var ended = false
        repeat(30) { if (d.feed(0.0f, 100) == SpeechDetector.Event.SpeechEnded) ended = true }
        assertTrue(!ended)
        assertTrue(!d.isSpeaking)
    }

    @Test fun silenceTimesOut() {
        val d = SpeechDetector(noSpeechTimeoutMillis = 1_000)
        var last = SpeechDetector.Event.None
        repeat(10) { last = d.feed(0.0f, 100) }
        assertEquals(SpeechDetector.Event.NoSpeech, last)
    }

    @Test fun rmsLevelRejectsSingleSampleClickAndDetectsSteadySpeech() {
        // 100 ms at 16 kHz = 1600 samples = 3200 bytes.
        val click = ByteArray(3_200)
        click[0] = 0xFF.toByte()
        click[1] = 0x7F.toByte() // 32767 single-sample spike
        assertTrue(PcmRecorder.rmsLevel(click, click.size) < SpeechDetector.MINIMUM_START)

        val speech = ByteArray(3_200)
        val amp = 3_000
        for (i in 0 until speech.size step 2) {
            speech[i] = (amp and 0xFF).toByte()
            speech[i + 1] = ((amp shr 8) and 0xFF).toByte()
        }
        assertTrue(PcmRecorder.rmsLevel(speech, speech.size) > SpeechDetector.MINIMUM_START)
    }

    @Test fun replyIsTheAssistantWordsAfterTheSend() {
        val before = listOf(row("1", Role.User, "hi"), row("2", Role.Assistant, "hello"))
        val w = VoiceTurnWatcher(before.size)
        // Not yet busy and no answer: the turn hasn't started.
        assertNull(w.observe(before + row("3", Role.User, "what time is it"), busy = false))
        assertNull(w.observe(before + row("3", Role.User, "what time is it"), busy = true))
        val partial = before + row("3", Role.User, "what time is it") + row("4", Role.Assistant, "It is")
        assertNull(w.observe(partial, busy = true))
        val done = before + row("3", Role.User, "what time is it") + row("4", Role.Assistant, "It is noon.") +
            row("5", Role.Assistant, "  ") + row("6", Role.Assistant, "Anything else?")
        val result = w.observe(done, busy = false) as VoiceTurnWatcher.Result.Reply
        assertEquals("It is noon.\n\nAnything else?", result.text)
    }

    @Test fun aReplyIsGivenOutOnceAsItGrows() {
        val pieces = ReplyPieces()
        assertEquals(
            listOf("Let me", " check.", "", "\n\nIt is noon.", "", " Bye."),
            listOf("Let me", "Let me check.", "Let me check.", "Let me check.\n\nIt is noon.", "It is noon.", "Let me check.\n\nIt is noon. Bye.").map(pieces::next),
        )
    }

    @Test fun wordsAfterARewriteAreGivenOutButTheRewrittenOnesAreNot() {
        fun given(vararg replies: String): List<String> { val pieces = ReplyPieces(); return replies.map(pieces::next) }
        assertEquals(listOf("The answer is 4.", "", " More detail.", " Bye."),
            given("The answer is 4.", "The answer is 5.", "The answer is 5. More detail.", "The answer is 5. More detail. Bye."))
        // Reworded while its last sentence was half written.
        assertEquals(listOf("Let me check. I", " found it."), given("Let me check. I", "Let me check! I found it."))
        assertEquals(listOf("The result is", " 42.", " Bye."), given("The result is", "The result was 42.", "The result was 42. Bye."))
        assertEquals(listOf("The answer is 4", "", " Bye."), given("The answer is 4", "The answer is 5.", "The answer is 5. Bye."))
        // A step's words dropped from the final reply.
        assertEquals(listOf("Let me check.\n\nIt is", " noon."), given("Let me check.\n\nIt is", "It is noon."))
        // A new sentence much like one already given is still new.
        assertEquals(listOf("It is noon.", " It is sunny."), given("It is noon.", "It's noon! It is sunny."))
        assertEquals(listOf("答えは四です。", " 続きです。"), given("答えは四です。", "答えは五です。続きです。"))
        assertEquals(listOf("Let me check.", " Noon."), given("Let me check.", "Noon."))
    }

    @Test fun aTurnThatEndsWithNothingSaidIsEmpty() {
        val w = VoiceTurnWatcher(0)
        assertNull(w.observe(listOf(row("1", Role.User, "x")), busy = true))
        val result = w.observe(listOf(row("1", Role.User, "x")), busy = false) as VoiceTurnWatcher.Result.Reply
        assertEquals("", result.text)
    }

    @Test fun statusCopyIsIosCopy() {
        assertEquals("Listening", VoiceStatusCopy.title(VoiceState.Listening, false, false, "Hermes"))
        assertEquals("Microphone paused", VoiceStatusCopy.title(VoiceState.Listening, true, false, "Hermes"))
        assertEquals("Hermes is speaking", VoiceStatusCopy.title(VoiceState.Speaking, false, true, "Hermes"))
        assertEquals("Tap Interrupt to speak.", VoiceStatusCopy.detail(VoiceState.Speaking, false, true, "Hermes"))
        assertEquals("oops", VoiceStatusCopy.detail(VoiceState.Failed("oops"), false, false, "Hermes"))
        assertEquals("Voice needs attention", VoiceStatusCopy.title(VoiceState.Failed("x"), false, false, "Hermes"))
    }

    @Test fun statusCopyNamesTheBot() {
        assertEquals("Luna is thinking", VoiceStatusCopy.title(VoiceState.Thinking, false, false, "Luna"))
        assertEquals("Luna is speaking", VoiceStatusCopy.title(VoiceState.Speaking, false, false, "Luna"))
        assertEquals("Luna is speaking", VoiceStatusCopy.title(VoiceState.Thinking, false, true, "Luna"))
        assertEquals(
            "Luna is working on it. Your conversation also continues in chat.",
            VoiceStatusCopy.detail(VoiceState.Thinking, false, false, "Luna"),
        )
        assertEquals("Tap Interrupt to speak over Luna.", VoiceStatusCopy.detail(VoiceState.Speaking, false, false, "Luna"))
        assertEquals("$1 50% is thinking", VoiceStatusCopy.title(VoiceState.Thinking, false, false, "$1 50%"))
        // The server gets the recording, whichever bot answers.
        assertEquals("Sending your speech to Hermes.", VoiceStatusCopy.detail(VoiceState.Transcribing, false, false, "Luna"))
    }

    @Test fun aBotsNameKeepsTheTranslation() {
        try {
            fun thinking(translation: String, botName: String): String {
                AppStrings.resolver = { if (it == "Hermes is thinking") translation else null }
                return VoiceStatusCopy.title(VoiceState.Thinking, false, false, botName)
            }
            assertEquals("Lunaが考えています", thinking("Hermesが考えています", "Luna"))
            assertEquals("Luna está pensando", thinking("O Hermes está pensando", "Luna"))
            assertEquals("O Hermes está pensando", thinking("O Hermes está pensando", "Hermes"))
            assertEquals("Sam이(가) 생각하는 중", thinking("Hermes가 생각하는 중", "Sam"))
            assertEquals("Hermes가 생각하는 중", thinking("Hermes가 생각하는 중", "Hermes"))
        } finally {
            AppStrings.resolver = null
        }
    }
}
