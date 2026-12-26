package app.conduit.android.assistant

import android.app.Application
import app.conduit.android.voice.ReplySpeaker
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

internal class FakeSpeaker(private val handedOver: ReplySpeaker? = null) : AssistantReplySpeaker {
    data class Call(val text: String, val useHermes: Boolean, val rate: Float)
    val calls = mutableListOf<Call>(); var stopCount = 0; var shutdownCount = 0; var pauseCount = 0; var resumeCount = 0
    var onResume: () -> Unit = {}
    /** Off, sound starts only with [startSound], as when a Hermes voice is still being made. */
    var startsAtOnce = true
    private var onStart: (() -> Unit)? = null
    private var onEnd: ((ReplySpeaker.Outcome) -> Unit)? = null

    /** The last call still takes words. */
    var takesWords = false; private set

    override fun begin(useHermes: Boolean, rate: Float, onStart: () -> Unit, onEnd: (ReplySpeaker.Outcome) -> Unit): AssistantReplySpeaker.Words {
        finish(ReplySpeaker.Outcome.Stopped) // As ReplySpeaker, a new reply ends the last one first.
        val mine = calls.size
        calls += Call("", useHermes, rate); this.onEnd = onEnd; this.onStart = onStart; takesWords = true
        if (startsAtOnce) startSound()
        return object : AssistantReplySpeaker.Words {
            override fun append(text: String) { if (takesWords) calls[mine] = calls[mine].copy(text = calls[mine].text + text) }
            override fun finish() { if (mine == calls.lastIndex) takesWords = false }
        }
    }
    fun startSound() { val cb = onStart; onStart = null; cb?.invoke() }
    override fun pause() { pauseCount++ }
    override fun resume() { resumeCount++; onResume() }
    override fun stop() { stopCount++; finish(ReplySpeaker.Outcome.Stopped) }
    override fun shutdown() { shutdownCount++ }
    override fun handoff(adopt: (ReplySpeaker) -> Boolean) = handedOver != null && adopt(handedOver)
    fun finish(outcome: ReplySpeaker.Outcome = ReplySpeaker.Outcome.Finished) { val cb = onEnd; onEnd = null; cb?.invoke(outcome) }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AssistantSpeechTest {
    private val real = ReplySpeaker(RuntimeEnvironment.getApplication()) { null }

    @Test fun `a new reply replaces the last without reporting it ended`() {
        val speaker = FakeSpeaker(); val speech = AssistantSpeech(speaker); val ended = mutableListOf<ReplySpeaker.Outcome>()
        speech.onEnd = { ended += it }
        speech.speak("One", useHermes = true, rate = 1f); speech.pause()
        speech.speak("Two", useHermes = true, rate = 1f)
        assertEquals(AssistantSpeech.State.Playing, speech.state); assertTrue(ended.isEmpty())
        speaker.finish()
        assertFalse(speech.isHeld); assertEquals(listOf<ReplySpeaker.Outcome>(ReplySpeaker.Outcome.Finished), ended)
    }

    @Test fun `words written after a pause in writing follow the ones before, paused if those were`() {
        val speaker = FakeSpeaker(); val speech = AssistantSpeech(speaker); val ended = mutableListOf<ReplySpeaker.Outcome>()
        speech.onEnd = { ended += it }
        val reply = speech.speak("One.", useHermes = true, rate = 1f, isWhole = false)
        reply.append(" Two."); reply.pauseWriting(); assertFalse(speaker.takesWords)
        reply.append(" Three."); assertEquals(listOf("One. Two."), speaker.calls.map { it.text })
        speech.pause(); speaker.finish()
        assertEquals(listOf("One. Two.", " Three."), speaker.calls.map { it.text }); assertTrue(ended.isEmpty())
        assertEquals(AssistantSpeech.State.Paused, speech.state); assertEquals(2, speaker.pauseCount)
        reply.finish(); assertFalse(speaker.takesWords)
        speech.resume(); speaker.finish(); assertFalse(speech.isHeld); assertEquals(1, ended.size)
    }

    @Test fun `words read to the end leave no reply held until more are written`() {
        val speaker = FakeSpeaker(); val speech = AssistantSpeech(speaker); var begun = 0
        speech.onBegin = { begun++ }
        val reply = speech.speak("One.", useHermes = true, rate = 1f, isWhole = false)
        reply.pauseWriting(); speaker.finish(); assertFalse(speech.isHeld); assertFalse(reply.isHeld)
        reply.append(" Two."); assertTrue(reply.isHeld); assertEquals(2, begun)
        speech.stop(); reply.append(" Three."); reply.finish()
        assertFalse(speech.isHeld); assertEquals(listOf("One.", " Two."), speaker.calls.map { it.text })
    }

    @Test fun `a reply handed over half written is told to finish`() {
        val speaker = FakeSpeaker(handedOver = real); val speech = AssistantSpeech(speaker)
        val reply = speech.speak("Here is", useHermes = true, rate = 1f, isWhole = false); reply.append(" your note.")
        assertTrue(speech.handoff { _, text, _ -> text == "Here is your note." })
        reply.append(" Late."); reply.finish()
        assertFalse(speaker.takesWords); assertEquals(listOf("Here is your note."), speaker.calls.map { it.text })
    }

    @Test fun `a reply is being prepared until its sound starts, also across a pause`() {
        val speaker = FakeSpeaker().apply { startsAtOnce = false }; val speech = AssistantSpeech(speaker)
        speech.speak("One", useHermes = true, rate = 1f)
        assertEquals(AssistantSpeech.State.Preparing, speech.state); assertTrue(speech.isHeld)
        speech.togglePause(); assertEquals(AssistantSpeech.State.Paused, speech.state); assertEquals(1, speaker.pauseCount)
        speech.togglePause(); assertEquals(AssistantSpeech.State.Preparing, speech.state); assertEquals(1, speaker.resumeCount)
        speaker.startSound(); assertEquals(AssistantSpeech.State.Playing, speech.state)
        speech.pause(); speech.resume(); assertEquals(AssistantSpeech.State.Playing, speech.state)
    }

    @Test fun `sound that starts just after a pause leaves the reply paused`() {
        val speaker = FakeSpeaker().apply { startsAtOnce = false }; val speech = AssistantSpeech(speaker)
        speech.speak("One", useHermes = true, rate = 1f); speech.pause(); speaker.startSound()
        assertEquals(AssistantSpeech.State.Paused, speech.state)
        speech.resume(); assertEquals(AssistantSpeech.State.Playing, speech.state)
    }

    @Test fun `a voice that fails as it resumes leaves no reply held`() {
        val speaker = FakeSpeaker(); val speech = AssistantSpeech(speaker)
        speech.speak("One", useHermes = false, rate = 1f); speech.pause()
        speaker.onResume = { speaker.finish(ReplySpeaker.Outcome.Failed("no voice")) }
        speech.resume(); assertFalse(speech.isHeld)
    }

    @Test fun `pause and resume do nothing without a reply`() {
        val speaker = FakeSpeaker(); val speech = AssistantSpeech(speaker)
        speech.togglePause(); speech.pause(); speech.resume(); speech.stop()
        assertEquals(AssistantSpeech.State.None, speech.state)
        assertEquals(listOf(0, 0, 0), listOf(speaker.pauseCount, speaker.resumeCount, speaker.stopCount))
    }

    @Test fun `a handed over reply is no longer the overlay's to stop pause or replace`() {
        val speaker = FakeSpeaker(handedOver = real); val speech = AssistantSpeech(speaker)
        assertFalse(speech.handoff { _, _, _ -> true })

        speech.speak("Here is your note.", useHermes = true, rate = 1f, messageId = "a1"); speech.pause()
        assertFalse(speech.handoff { _, _, _ -> false }); assertEquals(AssistantSpeech.State.Paused, speech.state)

        var adopted: Triple<String?, String, ReplySpeaker>? = null
        assertTrue(speech.handoff { id, text, sp -> adopted = Triple(id, text, sp); true })
        assertEquals(Triple("a1", "Here is your note.", real), adopted); assertFalse(speech.isHeld)

        speech.togglePause(); speech.stop(); speech.speak("Late", useHermes = true, rate = 1f); speech.shutdown()
        assertEquals(listOf(0, 0, 0), listOf(speaker.resumeCount, speaker.stopCount, speaker.shutdownCount)); assertEquals(1, speaker.calls.size)
    }

    @Test fun `whoever takes a reply over may stop the old owner without ending it`() {
        val speaker = FakeSpeaker(handedOver = real); val speech = AssistantSpeech(speaker)
        speech.speak("Here is your note.", useHermes = true, rate = 1f)
        assertTrue(speech.handoff { _, _, _ -> speech.stop(); true })
        assertEquals(0, speaker.stopCount)
    }

    @Test fun `shutdown releases a speaker that was not handed over`() {
        val speaker = FakeSpeaker(); AssistantSpeech(speaker).shutdown(); assertEquals(1, speaker.shutdownCount)
    }
}
