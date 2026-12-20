package app.conduit.android.calls

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.media.AudioManager
import android.telecom.DisconnectCause
import app.conduit.android.data.HermesCallPrefs
import app.conduit.android.proto.HermesCallRequest
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class IncomingCallReliabilityTest {

    private val context: Context
        get() = RuntimeEnvironment.getApplication()

    private fun testRing(
        id: String = "call_1",
        sessionId: String? = "stored-1",
    ) = IncomingCalls.Ring(
        call = HermesCallRequest(
            id = id,
            kind = HermesCallRequest.Kind.Question,
            title = "Test call",
            sessionIds = listOfNotNull(sessionId, "live-1"),
            reason = "Testing incoming call reliability.",
        ),
        botName = "Phoebie",
        sessionId = sessionId,
        profile = "default",
        dashboardId = "dash-1",
        line = "Incoming call",
        sentAtMillis = System.currentTimeMillis(),
    )

    @Test
    fun `notification fallback answer intent starts voice`() {
        val ring = testRing()
        IncomingCalls(context).showRingingUi(ring, viaTelecom = false)
        val manager = context.getSystemService(NotificationManager::class.java)
        val posted = shadowOf(manager).allNotifications.firstOrNull { it.category == android.app.Notification.CATEGORY_CALL }
        assertNotNull("Expected ringing call notification", posted)
        val savedIntent = shadowOf(posted!!.contentIntent).savedIntent
        assertTrue(savedIntent.getBooleanExtra(IncomingCalls.EXTRA_START_VOICE, false))
        assertEquals(ring.notificationId, savedIntent.getIntExtra(IncomingCalls.EXTRA_ANSWERED_CALL_NOTIFICATION, 0))
        val token = savedIntent.getStringExtra(IncomingCalls.EXTRA_ANSWER_TOKEN)
        assertNotNull(token)
        assertFalse(ConduitCallManager.consumeAnsweredCallToken(token, ring.notificationId + 1))
        val freshToken = ConduitCallManager.issueAnsweredCallToken(ring.notificationId)
        assertTrue(ConduitCallManager.consumeAnsweredCallToken(freshToken, ring.notificationId))
        assertFalse(ConduitCallManager.consumeAnsweredCallToken(freshToken, ring.notificationId))
    }

    @Test
    fun `untrusted answer tokens are rejected`() {
        assertFalse(ConduitCallManager.consumeAnsweredCallToken(null, 123))
        assertFalse(ConduitCallManager.consumeAnsweredCallToken("", 123))
        assertFalse(ConduitCallManager.consumeAnsweredCallToken("forged", 123))
        assertFalse(ConduitCallManager.consumeAnsweredCallToken("forged", null))
    }

    @Test
    fun `CallVoiceStart takeMatching matches alternate session ids and preserves null callId`() {
        CallVoiceStart.put("live-alt-42", null)
        assertNull(CallVoiceStart.takeMatching(listOf("other-id")))

        val taken = CallVoiceStart.takeMatching(listOf("stored-main", "live-alt-42"))
        assertNotNull(taken)
        assertNull(taken!!.callId)
        assertNull(CallVoiceStart.takeMatching(listOf("live-alt-42")))
    }

    @Test
    fun `audio readiness gate waits until marked ready and ignores stale call ids`() = runBlocking {
        ConduitCallManager.markAudioPending(101)
        assertTrue(ConduitCallManager.isAudioPending())

        // Clearing a different call must not release the pending call.
        ConduitCallManager.clearAudio(202)
        assertTrue(ConduitCallManager.isAudioPending())

        val waiter = async { ConduitCallManager.awaitAudioReady(timeoutMs = 2_000L) }
        ConduitCallManager.markAudioReady(101)
        assertTrue(waiter.await())
        assertFalse(ConduitCallManager.isAudioPending())
    }

    @Test
    fun `audio readiness gate times out cleanly and clears only the timed-out call`() = runBlocking {
        ConduitCallManager.markAudioPending(303)
        try {
            assertFalse(ConduitCallManager.awaitAudioReady(timeoutMs = 50L))
            assertFalse(ConduitCallManager.isAudioPending())

            // A repeated listen after the timeout returns immediately instead of waiting again.
            assertTrue(ConduitCallManager.awaitAudioReady(timeoutMs = 50L))

            // A late callback for the timed-out call cannot clear a newer call's gate.
            ConduitCallManager.markAudioPending(404)
            ConduitCallManager.markAudioReady(303)
            assertTrue(ConduitCallManager.isAudioPending())
        } finally {
            ConduitCallManager.clearAudio(303)
            ConduitCallManager.clearAudio(404)
        }
        assertFalse(ConduitCallManager.isAudioPending())
    }

    @Test
    fun `audio readiness wait cancellation leaves the pending call untouched`() = runBlocking {
        ConduitCallManager.markAudioPending(505)
        try {
            val waiter = async(start = CoroutineStart.UNDISPATCHED) {
                ConduitCallManager.awaitAudioReady(timeoutMs = 5_000L)
            }
            waiter.cancelAndJoin()
            assertTrue(ConduitCallManager.isAudioPending())

            ConduitCallManager.markAudioReady(505)
            assertFalse(ConduitCallManager.isAudioPending())
        } finally {
            ConduitCallManager.clearAudio(505)
        }
    }

    @Test
    fun `superseded audio readiness wait does not clear the newer call`() = runBlocking {
        ConduitCallManager.markAudioPending(606)
        try {
            val waiter = async(start = CoroutineStart.UNDISPATCHED) {
                ConduitCallManager.awaitAudioReady(timeoutMs = 5_000L)
            }
            ConduitCallManager.markAudioPending(707)
            assertFalse(waiter.await())
            assertTrue(ConduitCallManager.isAudioPending())

            ConduitCallManager.markAudioReady(606)
            assertTrue(ConduitCallManager.isAudioPending())
            ConduitCallManager.markAudioReady(707)
            assertFalse(ConduitCallManager.isAudioPending())
        } finally {
            ConduitCallManager.clearAudio(606)
            ConduitCallManager.clearAudio(707)
        }
    }

    @Test
    @Suppress("DEPRECATION")
    fun `pre-API-34 speaker fallback restores AudioManager mode and speakerphone on finish`() {
        val prefs = HermesCallPrefs(context)
        prefs.startsOnSpeaker = true
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audio.mode = AudioManager.MODE_NORMAL
        audio.isSpeakerphoneOn = false

        val ring = testRing(id = "call_restore_mode")
        val connection = ConduitCallConnection(context, ring)
        assertTrue(ConduitCallManager.hasActiveTelecomCall())

        connection.answerByUser()
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audio.mode)
        assertTrue(audio.isSpeakerphoneOn)
        assertFalse(ConduitCallManager.isAudioPending())

        connection.endFromVoice()
        assertEquals(AudioManager.MODE_NORMAL, audio.mode)
        assertFalse(audio.isSpeakerphoneOn)
        assertFalse(ConduitCallManager.hasActiveTelecomCall())
        assertEquals(DisconnectCause.LOCAL, connection.disconnectCause?.code)
    }

    @Test
    @Suppress("DEPRECATION")
    fun `pre-API-34 cleanup does not overwrite MODE_IN_CALL owned by another call`() {
        val prefs = HermesCallPrefs(context)
        prefs.startsOnSpeaker = true
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audio.mode = AudioManager.MODE_NORMAL
        audio.isSpeakerphoneOn = false

        val connection = ConduitCallConnection(context, testRing(id = "call_other_owns_mode"))
        connection.answerByUser()
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audio.mode)

        // Simulate a GSM call taking over audio mode before this VoIP call ends.
        audio.mode = AudioManager.MODE_IN_CALL
        connection.endFromVoice()
        assertEquals(AudioManager.MODE_IN_CALL, audio.mode)
    }

    @Test
    @Suppress("DEPRECATION")
    fun `answering with startsOnSpeaker off marks audio ready immediately when Telecom already reported state`() {
        val prefs = HermesCallPrefs(context)
        prefs.startsOnSpeaker = false
        val connection = ConduitCallConnection(context, testRing(id = "call_already_settled"))
        connection.onCallAudioStateChanged(
            android.telecom.CallAudioState(false, android.telecom.CallAudioState.ROUTE_EARPIECE, android.telecom.CallAudioState.ROUTE_EARPIECE),
        )
        connection.answerByUser()
        assertFalse(ConduitCallManager.isAudioPending())
        connection.endFromVoice()
    }
}
