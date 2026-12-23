package app.conduit.android.voice

import app.conduit.android.voice.live.DirectLiveProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VoiceModeTest {

    @Test
    fun resolvesEveryKnownKeyAndFallsBackToClassic() {
        for (mode in VoiceMode.entries) {
            assertEquals(mode, VoiceMode.of(mode.key))
        }
        assertEquals(VoiceMode.Classic, VoiceMode.of(null))
        assertEquals(VoiceMode.Classic, VoiceMode.of(""))
        assertEquals(VoiceMode.Classic, VoiceMode.of("unknown-provider"))
    }

    @Test
    fun mapsDirectLiveProvidersOnlyForDirectModes() {
        assertNull(VoiceMode.Classic.liveProvider)
        assertNull(VoiceMode.LocalLive.liveProvider)
        assertNull(VoiceMode.GptLive.liveProvider)
        assertEquals(DirectLiveProvider.Gemini, VoiceMode.GeminiLive.liveProvider)
        assertEquals(DirectLiveProvider.Qwen, VoiceMode.QwenLive.liveProvider)
        assertEquals(DirectLiveProvider.Grok, VoiceMode.GrokLive.liveProvider)
    }
}
