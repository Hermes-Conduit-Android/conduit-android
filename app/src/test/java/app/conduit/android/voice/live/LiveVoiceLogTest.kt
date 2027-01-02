package app.conduit.android.voice.live

import app.conduit.android.data.DiagLog
import java.util.Base64
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LiveVoiceLogTest {
    @Before fun setUp() = DiagLog.clear()
    @After fun tearDown() = DiagLog.clear()

    @Test fun liveStepsAreRedactedAndIncludedInTheShareableSnapshot() {
        LiveVoiceLog.event("qwen", "offer v=0\r\no=- 1 2 IN IP4 10.0.0.1\r\na=fingerprint:sha-256 deadbeef")
        LiveVoiceLog.event("qwen", "token=st-secret Authorization: Bearer abc")
        val audio = Base64.getEncoder().encodeToString(ByteArray(200) { 7 })
        LiveVoiceLog.event("qwen", "audio $audio")
        LiveVoiceLog.event("qwen", "speech started")

        val entries = DiagLog.entries.value
        assertEquals(4, entries.size)
        assertTrue(entries.all { it.tag == "live" })
        val text = entries.joinToString("\n") { it.message }
        assertTrue(text.contains("speech started"))
        assertTrue(text.contains("[redacted sdp]"))
        assertTrue(text.contains("token=[redacted]"))
        assertTrue(text.contains("Bearer [redacted]"))
        assertFalse(text.contains("v=0"))
        assertFalse(text.contains("fingerprint"))
        assertFalse(text.contains("10.0.0.1"))
        assertFalse(text.contains("st-secret"))
        assertFalse(text.contains("abc"))
        assertFalse(text.contains(audio))
        assertTrue(DiagLog.formatSnapshot("H\n", now = 10_000L).contains(" live: "))
    }
}
