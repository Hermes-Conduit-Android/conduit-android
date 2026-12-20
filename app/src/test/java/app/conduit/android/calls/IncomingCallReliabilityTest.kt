package app.conduit.android.calls

import android.app.Activity
import android.app.AlarmManager
import android.app.Application
import android.app.Notification
import android.content.Intent
import android.app.NotificationManager
import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.ParcelUuid
import android.telecom.CallEndpoint
import android.telecom.DisconnectCause
import android.view.WindowManager
import app.conduit.android.data.AppLock
import app.conduit.android.data.Credentials
import app.conduit.android.data.HermesAutoAnswer
import app.conduit.android.net.AuthMode
import app.conduit.android.proto.HermesTestCallResult
import java.util.UUID
import app.conduit.android.data.HermesCallPrefs
import app.conduit.android.proto.HermesCallRequest
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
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

    private val manager get() = context.getSystemService(NotificationManager::class.java)
    private val appShadow get() = shadowOf(RuntimeEnvironment.getApplication())

    private fun ringing(): Notification =
        shadowOf(manager).allNotifications.single { it.category == Notification.CATEGORY_CALL }

    private fun token(intent: Intent?) = intent?.getStringExtra(IncomingCalls.EXTRA_ANSWER_TOKEN)

    @Test
    fun `posted full-screen intent cannot answer fallback Telecom or test calls`() {
        val calls = IncomingCalls(context)
        val cases = listOf(
            Triple(testRing("fallback"), false, IncomingCalls.ACTION_OPEN_ANSWERED_CALL),
            Triple(testRing("telecom"), true, CallActionReceiver.ACTION_ANSWER),
            Triple(testRing("test", HermesTestCallResult.TEST_SESSION_ID), false, CallActionReceiver.ACTION_TEST_ANSWER),
            Triple(testRing("test-telecom", HermesTestCallResult.TEST_SESSION_ID), true, CallActionReceiver.ACTION_ANSWER),
        )
        for ((ring, viaTelecom, action) in cases) {
            calls.showRingingUi(ring, viaTelecom)
            val posted = ringing()
            val answer = posted.actions.single { shadowOf(it.actionIntent).savedIntent.action == action }.actionIntent
            assertEquals(answer, posted.contentIntent)
            assertNotEquals(answer, posted.fullScreenIntent)

            posted.fullScreenIntent.send()
            val presentation = appShadow.nextStartedActivity
            assertEquals(IncomingCalls.ACTION_SHOW_RING, presentation.action)
            assertNull(presentation.extras)
            assertEquals(posted, ringing())

            val answerIntent = shadowOf(answer).savedIntent
            if (action == IncomingCalls.ACTION_OPEN_ANSWERED_CALL) {
                answer.send()
                val launchedAnswer = appShadow.nextStartedActivity
                assertEquals(token(answerIntent), token(launchedAnswer))
                val accepted = ConduitCallManager.consumeAnsweredCallToken(context, token(launchedAnswer))
                assertEquals(ring, accepted?.ring)
                assertNull(ConduitCallManager.consumeAnsweredCallToken(context, token(answerIntent)))
            } else if (viaTelecom) {
                val connection = ConduitCallConnection(context, ring)
                try {
                    CallActionReceiver().onReceive(context, answerIntent)
                    if (ring.isTest) {
                        assertTrue(connection.finished.value)
                        assertNull(appShadow.nextStartedActivity)
                    } else {
                        val accepted = ConduitCallManager.consumeAnsweredCallToken(context, token(appShadow.nextStartedActivity))
                        assertEquals(connection, accepted?.connection)
                    }
                } finally {
                    connection.endFromVoice()
                }
            } else {
                CallActionReceiver().onReceive(context, answerIntent)
                assertNull(appShadow.nextStartedActivity)
                assertTrue(shadowOf(manager).allNotifications.isEmpty())
            }
            calls.cancelRinging(ring)
        }
    }

    @Test
    fun `disabled scheduled auto-answer leaves fallback and Telecom ringing and manual answer still works`() {
        val prefs = HermesCallPrefs(context)
        for (viaTelecom in listOf(false, true)) {
            val ring = testRing("disabled-$viaTelecom")
            val connection = if (viaTelecom) ConduitCallConnection(context, ring) else null
            try {
                prefs.setAutoAnswer(ring.profile, HermesAutoAnswer.After3)
                IncomingCalls(context).showRingingUi(ring, viaTelecom)
                val scheduled = autoAnswerAlarm()
                prefs.setAutoAnswer(ring.profile, HermesAutoAnswer.Off)
                prefs.setAutoAnswer("another-profile", HermesAutoAnswer.After3)
                CallActionReceiver().onReceive(context, scheduled)
                assertNull(appShadow.nextStartedActivity)
                assertNotNull(ringing())
                if (connection != null) assertEquals(android.telecom.Connection.STATE_RINGING, connection.state)

                val manual = ringing().contentIntent
                if (viaTelecom) CallActionReceiver().onReceive(context, shadowOf(manual).savedIntent) else manual.send()
                val accepted = ConduitCallManager.consumeAnsweredCallToken(context, token(appShadow.nextStartedActivity))
                assertEquals(ring, accepted?.ring)
            } finally {
                connection?.endFromVoice()
                IncomingCalls(context).cancelRinging(ring)
            }
        }
    }

    @Test
    fun `enabled timer answers only the current posted ring and cannot answer after timeout`() {
        val ring = testRing()
        val calls = IncomingCalls(context)
        val receiver = CallActionReceiver()
        HermesCallPrefs(context).setAutoAnswer(ring.profile, HermesAutoAnswer.After3)
        calls.showRingingUi(ring)
        val stale = Intent(autoAnswerAlarm())
        val oldAnswer = token(shadowOf(ringing().contentIntent).savedIntent)
        calls.showRingingUi(ring)
        val current = autoAnswerAlarm()
        receiver.onReceive(context, stale)
        assertNull(appShadow.nextStartedActivity)
        assertNull(ConduitCallManager.consumeAnsweredCallToken(context, oldAnswer))
        receiver.onReceive(context, current)
        val answered = ConduitCallManager.consumeAnsweredCallToken(context, token(appShadow.nextStartedActivity))
        assertEquals(ring, answered?.ring)

        receiver.onReceive(context, alarm(CallActionReceiver.ACTION_TIMEOUT))
        receiver.onReceive(context, current)
        assertNull(appShadow.nextStartedActivity)
        assertEquals(Notification.CATEGORY_MISSED_CALL, shadowOf(manager).allNotifications.single().category)
    }

    @Test
    fun `enabled scheduled Telecom answer opens that connection and an ended launch is rejected`() {
        val ring = testRing()
        val connection = ConduitCallConnection(context, ring)
        try {
            HermesCallPrefs(context).setAutoAnswer(ring.profile, HermesAutoAnswer.After3)
            connection.onShowIncomingCallUi()
            CallActionReceiver().onReceive(context, autoAnswerAlarm())
            assertEquals(android.telecom.Connection.STATE_ACTIVE, connection.state)
            val launchToken = token(appShadow.nextStartedActivity)
            assertNotNull(launchToken)
            connection.endFromVoice()
            assertNull(ConduitCallManager.consumeAnsweredCallToken(context, launchToken))
        } finally {
            connection.endFromVoice()
        }
    }

    private fun autoAnswerAlarm() = alarm(CallActionReceiver.ACTION_AUTO_ANSWER)

    @Suppress("DEPRECATION")
    private fun alarm(action: String): Intent =
        shadowOf(context.getSystemService(AlarmManager::class.java)).scheduledAlarms
            .map { shadowOf(it.operation).savedIntent }.last { it.action == action }

    @Test
    fun `a missed-call tap cannot clear a replacement ring with the same notification id`() {
        val ring = testRing()
        val calls = IncomingCalls(context)
        calls.postMissed(ring)
        val missed = shadowOf(manager).allNotifications.single()
        val tap = shadowOf(missed.actions.first().actionIntent).savedIntent
        val id = tap.getIntExtra(IncomingCalls.EXTRA_MISSED_CALL_NOTIFICATION, 0)
        assertEquals(ring.notificationId, id)
        assertNull(token(tap))
        calls.cancelMissed(id)
        assertTrue(shadowOf(manager).allNotifications.isEmpty())

        calls.showRingingUi(ring)
        calls.cancelMissed(id)
        assertNotNull(ringing())
    }

    @Test
    fun `untrusted answer tokens are rejected`() {
        assertNull(ConduitCallManager.consumeAnsweredCallToken(context, null))
        assertNull(ConduitCallManager.consumeAnsweredCallToken(context, ""))
        assertNull(ConduitCallManager.consumeAnsweredCallToken(context, "forged"))
    }

    @Test
    @Config(sdk = [26, 27, 34])
    fun `window display requires a mounted destination App Lock clearance and a resumed call`() {
        val activity = Robolectric.buildActivity(CallWindowActivity::class.java).setup().get()
        val lock = AppLock()
        val display = AnsweredCallDisplay(activity, lock)
        val fallback = AnsweredCall(testRing("fallback"), null, null)

        display.resume()
        activity.assertShowing(false)
        display.show(AnsweredCall(testRing("sessionless", null), null, null))
        activity.assertShowing(false)
        lock.lockIfNeeded(Credentials(baseUrl = "https://example.test", mode = AuthMode.Token("t"), requireBiometric = true))
        display.show(fallback)
        activity.assertShowing(false)
        lock.unlocked()
        display.refresh()
        activity.assertShowing(true)
        display.pause()
        activity.assertShowing(false)
        display.resume()
        activity.assertShowing(true)
        display.clear(fallback)
        activity.assertShowing(false)
    }

    @Test
    fun `disconnect while stopped and stale teardown cannot expose or revoke a replacement call`() {
        val activity = Robolectric.buildActivity(CallWindowActivity::class.java).setup().get()
        val display = AnsweredCallDisplay(activity, AppLock())
        val oldRing = testRing("old-window")
        val oldConnection = ConduitCallConnection(context, oldRing)
        // Reuse the notification id to prove ownership is tied to the connection instance.
        val replacement = ConduitCallConnection(context, oldRing)
        val old = AnsweredCall(oldRing, null, oldConnection)
        val next = AnsweredCall(oldRing, null, replacement)
        try {
            display.resume()
            display.show(old)
            activity.assertShowing(true)
            display.pause()
            oldConnection.endFromVoice()
            assertTrue(ConduitCallManager.hasActiveTelecomCall())
            display.resume()
            activity.assertShowing(false)

            display.show(next)
            display.clear(old)
            activity.assertShowing(true)
            replacement.endFromVoice()
            display.refresh()
            activity.assertShowing(false)
        } finally {
            oldConnection.endFromVoice()
            replacement.endFromVoice()
        }
    }

    class CallWindowActivity : Activity() {
        private var showWhenLocked = false
        private var turnScreenOn = false

        override fun setShowWhenLocked(showWhenLocked: Boolean) {
            this.showWhenLocked = showWhenLocked
        }

        override fun setTurnScreenOn(turnScreenOn: Boolean) {
            this.turnScreenOn = turnScreenOn
        }

        @Suppress("DEPRECATION")
        fun assertShowing(expected: Boolean) {
            if (Build.VERSION.SDK_INT >= 27) {
                assertEquals(expected, showWhenLocked)
                assertEquals(expected, turnScreenOn)
            } else {
                val flags = WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                assertEquals(if (expected) flags else 0, window.attributes.flags and flags)
            }
        }
    }

    @Test
    fun `audio readiness gate waits until marked ready and ignores stale calls`() = runTest {
        val active = ConduitCallConnection(context, testRing("active"))
        val stale = ConduitCallConnection(context, testRing("stale"))
        try {
            ConduitCallManager.markAudioPending(active)
            val waiter = async(start = CoroutineStart.UNDISPATCHED) { audioWait()() }
            ConduitCallManager.clearAudio(stale)
            runCurrent()
            assertFalse(waiter.isCompleted)
            ConduitCallManager.markAudioReady(active)
            assertTrue(waiter.await())
            assertNull(ConduitCallManager.pendingAudioWait())
        } finally {
            active.endFromVoice()
            stale.endFromVoice()
        }
    }

    @Test
    fun `audio readiness times out at the bound and subsequent attempts do not wait again`() = runTest {
        val active = ConduitCallConnection(context, testRing())
        try {
            ConduitCallManager.markAudioPending(active)
            val waiter = async(start = CoroutineStart.UNDISPATCHED) { audioWait()() }
            advanceTimeBy(1_499L)
            assertFalse(waiter.isCompleted)
            advanceTimeBy(1L)
            runCurrent()
            assertTrue(waiter.await())
            assertNull(ConduitCallManager.pendingAudioWait())
        } finally {
            active.endFromVoice()
        }
    }

    @Test
    fun `cancellation leaves the pending call untouched`() = runTest {
        val active = ConduitCallConnection(context, testRing())
        try {
            ConduitCallManager.markAudioPending(active)
            val waiter = async(start = CoroutineStart.UNDISPATCHED) { audioWait()() }
            waiter.cancelAndJoin()
            assertNotNull(ConduitCallManager.pendingAudioWait())
            ConduitCallManager.markAudioReady(active)
            assertNull(ConduitCallManager.pendingAudioWait())
        } finally {
            active.endFromVoice()
        }
    }

    @Test
    fun `superseded wait cannot start capture or clear replacement audio even when replacement is already ready`() = runTest {
        val old = ConduitCallConnection(context, testRing())
        val replacement = ConduitCallConnection(context, old.ring)
        try {
            ConduitCallManager.markAudioPending(old)
            val oldAttempt = audioWait()
            val waiter = async(start = CoroutineStart.UNDISPATCHED) { oldAttempt() }
            ConduitCallManager.markAudioPending(replacement)
            ConduitCallManager.markAudioReady(old)
            assertFalse(waiter.await())
            assertNotNull(ConduitCallManager.pendingAudioWait())

            val newAttempt = audioWait()
            ConduitCallManager.markAudioReady(replacement)
            assertFalse(oldAttempt())
            assertTrue(newAttempt())
        } finally {
            old.endFromVoice()
            replacement.endFromVoice()
        }
    }

    @Test
    @Config(sdk = [34])
    fun `API 34 waits through empty endpoints and releases on speaker or a nonempty list without speaker`() {
        HermesCallPrefs(context).startsOnSpeaker = true
        val earpiece = CallEndpoint("Earpiece", CallEndpoint.TYPE_EARPIECE, ParcelUuid(UUID.randomUUID()))
        val speaker = CallEndpoint("Speaker", CallEndpoint.TYPE_SPEAKER, ParcelUuid(UUID.randomUUID()))
        for (speakerAvailable in listOf(false, true)) {
            val connection = ConduitCallConnection(context, testRing("endpoint-$speakerAvailable"))
            try {
                connection.answerByUser()
                connection.onAvailableCallEndpointsChanged(emptyList())
                connection.onCallEndpointChanged(earpiece)
                assertNotNull(ConduitCallManager.pendingAudioWait())
                if (speakerAvailable) {
                    connection.onAvailableCallEndpointsChanged(listOf(earpiece, speaker))
                    assertNotNull(ConduitCallManager.pendingAudioWait())
                    connection.onCallEndpointChanged(speaker)
                } else {
                    connection.onAvailableCallEndpointsChanged(listOf(earpiece))
                }
                assertNull(ConduitCallManager.pendingAudioWait())
            } finally {
                connection.endFromVoice()
            }
        }
    }

    private fun audioWait(): suspend () -> Boolean = checkNotNull(ConduitCallManager.pendingAudioWait())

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
        assertNull(ConduitCallManager.pendingAudioWait())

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
        assertNull(ConduitCallManager.pendingAudioWait())
        connection.endFromVoice()
    }
}
