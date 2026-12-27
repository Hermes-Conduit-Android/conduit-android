package app.conduit.android.voice

import android.app.Application
import android.content.Intent
import android.media.AudioManager
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ReplyPlaybackTest {
    private val app = RuntimeEnvironment.getApplication()
    private val audio = shadowOf(app.getSystemService(AudioManager::class.java))
    private var starts = 0
    private val replies = ReplyPlayback(app) { starts++ }

    private inner class Voice(val name: String) : ReplyPlayback.Source {
        val calls = mutableListOf<String>()
        override val opens = Intent(name)
        override fun pause() { calls += "pause"; report(ReplyState.Paused) }
        override fun resume(byPerson: Boolean) { calls += "resume $byPerson"; report(ReplyState.Playing) }
        override fun stop() { calls += "stop"; report(ReplyState.None) }
        fun report(state: ReplyState) = replies.report(this, name, state)
    }

    private fun focusChange(change: Int) = audio.lastAudioFocusRequest.listener.onAudioFocusChange(change)

    @Test fun `a reply holds the focus while it sounds, and lets go when it is paused or over`() {
        val voice = Voice("Hermes")
        voice.report(ReplyState.Thinking)
        assertEquals(1, starts); assertNull(audio.lastAudioFocusRequest)
        voice.report(ReplyState.Preparing); voice.report(ReplyState.Playing)
        assertEquals(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT, audio.lastAudioFocusRequest.audioFocusRequest.focusGain)
        assertNull(audio.lastAbandonedAudioFocusRequest)
        replies.pause()
        assertNotNull(audio.lastAbandonedAudioFocusRequest); assertEquals(ReplyState.Paused, replies.now.value.state)
        replies.resume(); replies.stop()
        assertEquals(listOf("pause", "resume true", "stop"), voice.calls)
        assertEquals(ReplyPlayback.Now(), replies.now.value); assertEquals(1, starts)
    }

    @Test fun `a prompt pauses the reply and gives it back, but other music doesn't`() {
        val voice = Voice("Hermes"); voice.report(ReplyState.Playing)
        focusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK); focusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(listOf("pause", "resume false"), voice.calls)
        focusChange(AudioManager.AUDIOFOCUS_LOSS); focusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(listOf("pause", "resume false", "pause"), voice.calls)
    }

    @Test fun `a reply the person paused stays paused after an interruption`() {
        val voice = Voice("Hermes"); voice.report(ReplyState.Playing)
        focusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT); replies.pause(); focusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertFalse(voice.calls.any { it.startsWith("resume") })

        val other = Voice("Read Aloud"); other.report(ReplyState.Paused)
        focusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT); focusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertTrue(other.calls.isEmpty())
    }

    @Test fun `a different paused reply never inherits an interrupted reply's resume`() {
        val voice = Voice("Hermes"); voice.report(ReplyState.Playing)
        focusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        val other = Voice("Read Aloud"); other.report(ReplyState.Paused)
        assertNotNull(audio.lastAbandonedAudioFocusRequest)
        focusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertTrue(other.calls.isEmpty()); assertEquals(ReplyState.Paused, replies.now.value.state)
    }

    @Test fun `during a phone call the reply waits, and refused outright it plays`() {
        audio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_DELAYED)
        val voice = Voice("Hermes"); voice.report(ReplyState.Preparing)
        assertEquals(ReplyState.Paused, replies.now.value.state)
        focusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(listOf("pause", "resume false"), voice.calls); replies.stop()

        audio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        voice.calls.clear(); voice.report(ReplyState.Playing)
        assertTrue(voice.calls.isEmpty()); assertEquals(ReplyState.Playing, replies.now.value.state)
    }

    @Test fun `a reply stopped while it waits for the sound asks for it no longer`() {
        audio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_DELAYED)
        val voice = Voice("Hermes"); voice.report(ReplyState.Preparing); assertNull(audio.lastAbandonedAudioFocusRequest)
        replies.stop(); assertNotNull(audio.lastAbandonedAudioFocusRequest)
    }

    @Test fun `a reply paused by the person during a prompt asks for the sound no longer`() {
        val voice = Voice("Hermes"); voice.report(ReplyState.Playing)
        focusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT); assertNull(audio.lastAbandonedAudioFocusRequest)
        replies.pause(); assertNotNull(audio.lastAbandonedAudioFocusRequest)
    }

    @Test fun `one voice ends the other, but not a reply still on its way`() {
        val assistant = Voice("Hermes"); val reading = Voice("Read Aloud")
        reading.report(ReplyState.Playing); assistant.report(ReplyState.Thinking)
        assertEquals("Read Aloud", replies.now.value.name); assertTrue(reading.calls.isEmpty())
        assistant.report(ReplyState.Preparing)
        assertEquals(listOf("stop"), reading.calls); assertEquals(ReplyPlayback.Now("Hermes", ReplyState.Preparing), replies.now.value)

        assistant.report(ReplyState.Thinking); reading.report(ReplyState.Playing)
        assertTrue(assistant.calls.isEmpty()); assertEquals("Read Aloud", replies.now.value.name)
        reading.report(ReplyState.None); assertEquals("Hermes", replies.now.value.name)
        replies.stopSpeaking(); assertTrue(assistant.calls.isEmpty())
    }

    @Test fun `waiting for the person has no controls, and they come back after it`() {
        val voice = Voice("Hermes")
        voice.report(ReplyState.Thinking); voice.report(ReplyState.NeedsYou)
        assertFalse(replies.now.value.state.hasControls); assertEquals(1, starts)
        voice.report(ReplyState.Thinking); assertEquals(2, starts)
    }
}
