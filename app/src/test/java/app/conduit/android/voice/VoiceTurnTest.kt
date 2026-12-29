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

    @Test fun oneDelayedQuietSliceDoesNotEndSpeech() {
        val d = SpeechDetector()
        d.feed(0.03f, 100, 0.9f)
        assertEquals(SpeechDetector.Event.SpeechStarted, d.feed(0.03f, 100, 0.9f))
        assertEquals(SpeechDetector.Event.None, d.feed(0f, 2_000, 0f))
        assertEquals(SpeechDetector.Event.None, d.feed(0.03f, 100, 0.9f))
        assertTrue(d.hearsVoice)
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
        val clickLevel = PcmRecorder.rmsLevel(click, click.size)
        assertTrue(clickLevel < SpeechDetector.CERTAIN_START)
        val d = SpeechDetector()
        assertEquals(SpeechDetector.Event.None, d.feed(clickLevel, 100))
        repeat(20) { assertEquals(SpeechDetector.Event.None, d.feed(0.001f, 100)) }

        val speech = ByteArray(3_200)
        val amp = 3_000
        for (i in 0 until speech.size step 2) {
            speech[i] = (amp and 0xFF).toByte()
            speech[i + 1] = ((amp shr 8) and 0xFF).toByte()
        }
        assertTrue(PcmRecorder.rmsLevel(speech, speech.size) > SpeechDetector.CERTAIN_START)
    }

    /** Levels a phone recorded (x10,000, 100 ms each): 34 s of ordinary talk, held in the hand. */
    private val recordedTalk =
        ("5 25 9 9 8 9 8 8 9 10 10 9 21 26 8 12 16 14 56 104 95 71 56 " +
            "45 40 35 43 119 103 98 63 20 56 51 55 57 52 56 40 118 99 60 60 51 45 35 " +
            "64 137 147 40 36 50 73 54 47 53 49 61 56 47 54 65 60 32 10 8 7 8 9 " +
            "11 10 20 122 146 83 12 20 119 126 113 100 89 83 78 36 22 21 14 9 11 9 10 " +
            "8 20 11 11 12 11 16 14 22 68 67 54 22 90 50 51 126 132 114 51 73 68 32 " +
            "18 69 48 43 56 53 73 22 22 34 38 22 36 38 11 18 11 13 15 38 63 64 52 " +
            "53 61 53 40 40 53 44 47 24 8 11 9 8 8 12 57 145 107 28 118 75 12 112 " +
            "109 83 30 79 27 34 58 54 45 56 106 54 13 16 42 23 10 8 9 8 7 8 9 " +
            "8 12 9 20 31 32 27 79 71 27 111 136 24 129 86 61 58 42 27 30 21 58 57 " +
            "41 42 51 49 14 9 9 10 11 12 10 15 8 8 8 7 9 10 26 85 105 111 100 " +
            "96 101 87 77 72 78 73 60 20 22 52 113 34 71 35 19 53 86 123 106 89 49 28 " +
            "12 13 10 8 8 9 8 9 10 11 10 13 11 34 180 118 81 65 60 46 37 27 8 " +
            "8 8 8 9 8 7 8 12 11 11 11 10 9 28 153 120 35 90 104 67 85 147 84 " +
            "25 69 69 57 38 20 19 20 82 109 121 27 43 37 79 79 97 178 52 29 89 30 158 " +
            "36 73 162 68 166 159 57 106 73 62 123 120 77 107 107 121 77 116 106 69 65 87 72").split(' ').map { it.toInt() / 10_000f }

    private fun dictation() = SpeechDetector(trailingSilenceMillis = 10_000, noSpeechTimeoutMillis = 15_000)

    @Test fun ordinaryTalkIsHeardToTheEnd() {
        // Also at half the volume, and when the first word comes at once.
        for (talk in listOf(recordedTalk, recordedTalk.map { it / 2 }, recordedTalk.drop(18))) {
            val d = dictation()
            val events = talk.map { d.feed(it, 100) }
            assertEquals(1, events.count { it == SpeechDetector.Event.SpeechStarted })
            assertTrue(events.none { it == SpeechDetector.Event.SpeechEnded || it == SpeechDetector.Event.NoSpeech })
            val quiet = List(110) { d.feed(0.001f, 100) }
            assertEquals(1, quiet.count { it == SpeechDetector.Event.SpeechEnded })
        }
    }

    @Test fun aSteadyRoomIsNeitherSpeechNorKeepsATurnOpen() {
        fun fan(i: Int) = if (i % 2 == 0) 0.011f else 0.009f
        val waiting = dictation()
        val heard = List(150) { waiting.feed(fan(it), 100) }
        assertTrue(heard.none { it == SpeechDetector.Event.SpeechStarted })
        assertEquals(SpeechDetector.Event.NoSpeech, heard.last())

        // It comes on while someone is talking.
        val d = dictation()
        recordedTalk.forEach { d.feed(it, 100) }
        assertTrue(List(130) { d.feed(fan(it), 100) }.contains(SpeechDetector.Event.SpeechEnded))
    }

    @Test fun quietSpeechAfterAnImpactEndsInFluctuatingNoiseWithoutLiveWords() {
        val d = SpeechDetector()
        assertEquals(SpeechDetector.Event.None, d.feed(0.5f, 100, 0.2f))
        assertEquals(SpeechDetector.Event.None, d.feed(0.005f, 100, 0.85f))
        assertEquals(SpeechDetector.Event.SpeechStarted, d.feed(0.004f, 100, 0.9f))
        repeat(1_000) {
            val vowel = it % 7 < 4
            assertEquals(SpeechDetector.Event.None, d.feed(0.005f, 100, if (vowel) 0.85f else 0.3f))
            assertEquals(vowel, d.hearsVoice)
        }
        val noise = List(50) {
            d.feed(if (it % 2 == 0) 0.008f else 0.019f, 100, 0.6f).also { assertTrue(!d.hearsVoice) }
        }
        assertEquals(1, noise.count { it == SpeechDetector.Event.SpeechEnded })
    }

    @Test fun faintSyllablesAllowAnExplicitSendButStillTimeOut() {
        val d = SpeechDetector(noSpeechTimeoutMillis = 1_000)
        repeat(3) {
            assertTrue(!d.hasSpeechForSend)
            d.feed(0.001f, 100, 0.7f)
            assertEquals(SpeechDetector.Event.None, d.feed(0.0025f, 100, 0.65f))
            d.feed(0.001f, 100, 0.2f)
        }
        assertTrue(d.hasSpeechForSend)
        assertTrue(!d.hearsVoice)
        assertEquals(SpeechDetector.Event.NoSpeech, d.feed(0.001f, 100, 0.2f))
    }

    @Test fun repeatedBurstsCanStartAWhisperButSteadyNoiseCannot() {
        val d = SpeechDetector()
        repeat(10) { d.feed(0.005f, 100, 0.65f) }
        assertTrue(!d.hasSpeechForSend)
        assertEquals(SpeechDetector.Event.None, d.feed(0.04f, 100, 0.4f))
        assertEquals(SpeechDetector.Event.SpeechStarted, d.feed(0.035f, 100, 0.3f))
        val room = List(40) { d.feed(0.005f, 100, 0.3f) }
        assertEquals(1, room.count { it == SpeechDetector.Event.SpeechEnded })
    }

    @Test fun aSteadyToneIsNotAVoiceButChangingPitchIs() {
        fun slice(changing: Boolean): ByteArray {
            val pcm = java.nio.ByteBuffer.allocate(3_200).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            repeat(1_600) { i ->
                val hz = if (changing) 130 + i / 400 * 47 else 200
                pcm.putShort((300 * kotlin.math.sin(2 * Math.PI * hz * i / 16_000)).toInt().toShort())
            }
            return pcm.array()
        }
        val d = SpeechDetector()
        fun feed(pcm: ByteArray) = d.feed(PcmRecorder.rmsLevel(pcm, pcm.size), 100, PcmRecorder.pitchStrength(pcm, pcm.size))
        repeat(30) { assertEquals(SpeechDetector.Event.None, feed(slice(false))) }
        assertEquals(SpeechDetector.Event.None, feed(slice(true)))
        assertEquals(SpeechDetector.Event.SpeechStarted, feed(slice(true)))
        assertTrue(d.hearsVoice)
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
