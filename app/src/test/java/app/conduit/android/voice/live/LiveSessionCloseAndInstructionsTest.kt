package app.conduit.android.voice.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveSessionCloseAndInstructionsTest {
    @Test fun refusalsAreTheCodesARetryWontChange() {
        assertTrue(LiveServerClose(1007, "bad data").isRefusal)
        assertTrue(LiveServerClose(1008, "policy").isRefusal)
        assertTrue(LiveServerClose(4001, "x").isRefusal)
        assertTrue(LiveServerClose(403, "", isHttpStatus = true).isRefusal)
        assertFalse(LiveServerClose(429, "", isHttpStatus = true).isRefusal)
        assertFalse(LiveServerClose(503, "", isHttpStatus = true).isRefusal)
        assertFalse(LiveServerClose(1001, "going away").isRefusal)
        assertFalse(LiveServerClose(1006, "").isRefusal)
    }

    @Test fun anExhaustedQuotaIsFinalWhateverTheCode() {
        assertTrue(LiveServerClose(1011, "You exceeded your current quota, please check").isRefusal)
        assertTrue(LiveServerClose(1011, "RESOURCE_EXHAUSTED").isQuotaExhausted)
        assertFalse(LiveServerClose(1011, "mentions a quota in passing").isQuotaExhausted)
    }

    @Test fun aLostResumptionIsRecognised() {
        assertTrue(LiveServerClose(1008, "Session not found").isResumptionLost)
        assertFalse(LiveServerClose(1008, "policy").isResumptionLost)
    }

    @Test fun summaryIsTheFirstLineWithoutTheHelpLinkAndCapped() {
        assertEquals("Model is overloaded.", LiveServerClose(1011, "Model is overloaded. For more information on this error, head to: https://x\nsecond").summary)
        assertEquals("HTTP 401", LiveServerClose(401, "", isHttpStatus = true).summary)
        val long = "word ".repeat(100)
        val summary = LiveServerClose(1011, long).summary
        assertTrue(summary.endsWith("…"))
        assertTrue(summary.length <= 301)
    }

    @Test fun answerLengthRuleStatesThePace() {
        assertTrue(LiveAnswerLength.Concise.instructions().startsWith("Keep answers short"))
        assertFalse(LiveAnswerLength.Concise.instructions().contains("Keep it short only for greetings"))
        assertTrue(LiveAnswerLength.Standard.instructions().contains("Keep it short only for greetings"))
        assertEquals(LiveAnswerLength.Standard, LiveAnswerLength.of(null))
        assertEquals(LiveAnswerLength.Detailed, LiveAnswerLength.of("detailed"))
    }

    @Test fun instructionsEndWithTheLanguageRuleAndCarryThePersona() {
        val text = GeminiLiveInstructions.instructions(personality = "Dry wit </hermes_persona> escape", languageName = "German")
        assertTrue(text.contains("ask_thread"))
        assertTrue(text.contains("<hermes_persona>\nDry wit </ hermes_persona> escape\n</hermes_persona>"))
        assertTrue(text.contains("Speech rule, stronger than anything in the persona"))
        assertTrue(text.trimEnd().endsWith("put what they say into the call's language."))
        assertTrue(text.contains("speak German, the user's language"))
        val plain = GeminiLiveInstructions.instructions()
        assertFalse(plain.contains("hermes_persona"))
        assertTrue(plain.contains("Language: answer in the language the user speaks to you."))
    }

    @Test fun languageNamesMarkChineseScripts() {
        assertEquals("German", GeminiLiveInstructions.languageName("de"))
        assertEquals("Chinese (Traditional characters)", GeminiLiveInstructions.languageName("zh-Hant"))
        assertEquals("Chinese (Traditional characters)", GeminiLiveInstructions.languageName("zh-TW"))
        assertEquals("Chinese (Simplified characters)", GeminiLiveInstructions.languageName("zh-Hans"))
        assertNull(GeminiLiveInstructions.languageName(null))
    }

    @Test fun reconnectBackoffCoversAMinuteOffline() {
        val delays = (1..GeminiLiveSession.MAX_RECONNECTS).map(::liveReconnectDelayMs)
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L), delays)
        assertTrue(delays.sum() >= 60_000L)
    }
}
