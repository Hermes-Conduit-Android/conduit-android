package app.conduit.android.calls

import android.app.AlarmManager
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.media.AudioManager
import android.os.ParcelUuid
import android.telecom.CallAudioState
import android.telecom.CallEndpoint
import android.telecom.Connection
import android.telecom.DisconnectCause
import app.conduit.android.MainActivity
import app.conduit.android.data.HermesAutoAnswer
import app.conduit.android.data.HermesCallPrefs
import app.conduit.android.proto.HermesCallRequest
import app.conduit.android.proto.HermesTestCallResult
import java.time.Duration
import java.util.UUID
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class IncomingCallReliabilityTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val calls get() = IncomingCalls(app)
    private val prefs get() = HermesCallPrefs(app)
    private val notifications get() = shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications
    private fun started() = shadowOf(app).nextStartedActivity
    private fun receive(intent: Intent) = CallActionReceiver().onReceive(app, intent)
    private fun ringing() = notifications.single { it.category == Notification.CATEGORY_CALL }
    private fun consume(intent: Intent?) =
        ConduitCallManager.consumeAnsweredCallToken(app, intent?.getStringExtra(IncomingCalls.EXTRA_ANSWER_TOKEN))

    private fun ring(id: String = "call", session: String = "stored") = IncomingCalls.Ring(
        HermesCallRequest(id, HermesCallRequest.Kind.Question, null, listOf(session)),
        "Hermes", session, "default", "dash", null, System.currentTimeMillis(),
    )

    private inline fun withConnection(ring: IncomingCalls.Ring = ring(), block: (ConduitCallConnection) -> Unit) {
        val connection = ConduitCallConnection(app, ring)
        try {
            block(connection)
        } finally {
            connection.endFromVoice()
        }
    }

    @Suppress("DEPRECATION")
    private fun scheduledAlarm(action: String) =
        shadowOf(app.getSystemService(AlarmManager::class.java)).scheduledAlarms
            .last { shadowOf(it.operation).savedIntent.action == action }

    @Suppress("DEPRECATION")
    private fun alarm(action: String = CallActionReceiver.ACTION_AUTO_ANSWER): Intent =
        shadowOf(scheduledAlarm(action).operation).savedIntent

    @Test
    fun `posted full-screen presentation has no authority on fallback Telecom or test rings`() {
        data class Case(val viaTelecom: Boolean, val test: Boolean, val answerAction: String)
        for (case in listOf(
            Case(false, false, IncomingCalls.ACTION_OPEN_ANSWERED_CALL),
            Case(true, false, CallActionReceiver.ACTION_ANSWER),
            Case(false, true, CallActionReceiver.ACTION_TEST_ANSWER),
            Case(true, true, CallActionReceiver.ACTION_ANSWER),
        )) {
            val ring = ring(case.toString(), if (case.test) HermesTestCallResult.TEST_SESSION_ID else "stored")
            calls.showRingingUi(ring, case.viaTelecom)
            val posted = ringing()
            val answer = posted.actions.single { shadowOf(it.actionIntent).savedIntent.action == case.answerAction }.actionIntent
            assertEquals(answer, posted.contentIntent)
            assertNotEquals(answer, posted.fullScreenIntent)
            posted.fullScreenIntent.send()
            val presentation = started()
            assertEquals(MainActivity::class.java.name, presentation.component?.className)
            assertEquals(IncomingCalls.ACTION_SHOW_RING, presentation.action)
            assertNull(presentation.extras)
            assertEquals(posted, ringing())
            val answerIntent = shadowOf(answer).savedIntent
            when {
                case.viaTelecom -> withConnection(ring) { connection ->
                    receive(answerIntent)
                    if (case.test) {
                        assertTrue(connection.finished.value)
                        assertNull(started())
                    } else {
                        assertEquals(connection, consume(started())?.connection)
                    }
                }
                case.test -> {
                    receive(answerIntent)
                    assertNull(started())
                    assertTrue(notifications.isEmpty())
                }
                else -> {
                    answer.send()
                    val launch = started()
                    assertEquals(IncomingCalls.ACTION_OPEN_ANSWERED_CALL, launch.action)
                    assertEquals(ring, consume(launch)?.ring)
                    assertNull(consume(answerIntent))
                }
            }
            calls.cancelRinging(ring)
        }
    }

    @Test
    fun `disabled alarm leaves fallback and Telecom ringing while manual answer still works`() {
        val ring = ring()
        for (telecom in listOf(false, true)) {
            val connection = if (telecom) ConduitCallConnection(app, ring) else null
            try {
                prefs.setAutoAnswer(ring.profile, HermesAutoAnswer.After3)
                calls.showRingingUi(ring, telecom)
                prefs.setAutoAnswer(ring.profile, HermesAutoAnswer.Off)
                prefs.setAutoAnswer("another", HermesAutoAnswer.After3)
                receive(alarm())
                assertNull(started())
                connection?.let { assertEquals(Connection.STATE_RINGING, it.state) }
                val manual = ringing().contentIntent
                if (telecom) receive(shadowOf(manual).savedIntent) else manual.send()
                assertEquals(ring, consume(started())?.ring)
            } finally {
                connection?.endFromVoice()
                calls.cancelRinging(ring)
            }
        }
    }

    @Test
    fun `enabled alarm checks ring identity and stops at timeout or disconnect`() {
        val ring = ring()
        prefs.setAutoAnswer(ring.profile, HermesAutoAnswer.After3)
        calls.showRingingUi(ring)
        val stale = Intent(alarm())
        val oldAnswer = Intent(shadowOf(ringing().contentIntent).savedIntent)
        calls.showRingingUi(ring)
        val current = alarm()
        receive(stale)
        assertNull(started())
        assertNull(consume(oldAnswer))
        prefs.setAutoAnswer(ring.profile, HermesAutoAnswer.After10)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(3))
        receive(current)
        assertNull(started())
        val retry = scheduledAlarm(CallActionReceiver.ACTION_AUTO_ANSWER)
        assertEquals(android.os.SystemClock.elapsedRealtime() + 7_000, retry.triggerAtMs)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(7))
        receive(alarm())
        assertEquals(ring, consume(started())?.ring)
        receive(alarm(CallActionReceiver.ACTION_TIMEOUT))
        receive(current)
        assertNull(started())
        val missed = notifications.single().actions.first().actionIntent
        assertEquals(MainActivity::class.java.name, shadowOf(missed).savedIntent.component?.className)
        assertNull(consume(shadowOf(missed).savedIntent))

        withConnection(ring) { connection ->
            connection.onShowIncomingCallUi()
            ShadowSystemClock.advanceBy(Duration.ofSeconds(10))
            receive(alarm())
            assertEquals(Connection.STATE_ACTIVE, connection.state)
            val launch = started()
            assertNotNull(launch.getStringExtra(IncomingCalls.EXTRA_ANSWER_TOKEN))
            connection.endFromVoice()
            assertNull(consume(launch))
        }
        assertNull(consume(Intent().putExtra(IncomingCalls.EXTRA_ANSWER_TOKEN, "forged")))
    }

    @Test
    fun `failed activity launch ends the answered Telecom call and clears its audio gate`() {
        var launch: Intent? = null
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this

            override fun startActivity(intent: Intent) {
                launch = intent
                throw ActivityNotFoundException("Test launch failure")
            }
        }
        val connection = ConduitCallConnection(context, ring())
        try {
            connection.onShowIncomingCallUi()
            assertNotNull(ringing())
            connection.answerByUser()
            assertNotNull(launch)
            assertEquals(DisconnectCause.ERROR, connection.disconnectCause?.code)
            assertTrue(connection.finished.value)
            assertFalse(ConduitCallManager.hasActiveTelecomCall())
            assertNull(ConduitCallManager.pendingAudioWait())
            assertNull(consume(launch))
            assertTrue(notifications.isEmpty())
        } finally {
            connection.endFromVoice()
        }
    }

    @Test
    fun `call disconnect clears its voice handoff and stale cleanup leaves a replacement`() =
        withConnection { old ->
            val prior = AnsweredCall(old.ring, null, old)
            ConduitCallManager.openVoice(prior)
            assertFalse(ConduitCallManager.openVoice(AnsweredCall(ring("second"), null, null)))
            assertFalse(old.finished.value)
            assertEquals(prior, ConduitCallManager.answeredCall.value)
            old.endFromVoice()
            assertNull(ConduitCallManager.answeredCall.value)
            withConnection(old.ring) { replacement ->
                val current = AnsweredCall(replacement.ring, null, replacement)
                ConduitCallManager.openVoice(current)
                ConduitCallManager.closeVoice(prior)
                assertEquals(current, ConduitCallManager.answeredCall.value)
                assertFalse(replacement.finished.value)
            }
            assertNull(ConduitCallManager.answeredCall.value)
        }

    @Test
    fun `same-call readiness releases promptly or times out once and cancellation leaves it pending`() = runTest {
        withConnection { connection ->
            ConduitCallManager.markAudioPending(connection)
            val cancelled = async(start = CoroutineStart.UNDISPATCHED) { audioWait()() }
            cancelled.cancelAndJoin()
            val settled = async(start = CoroutineStart.UNDISPATCHED) { audioWait()() }
            runCurrent()
            assertFalse(settled.isCompleted)
            ConduitCallManager.markAudioReady(connection)
            assertTrue(settled.await())
            assertNull(ConduitCallManager.pendingAudioWait())

            ConduitCallManager.markAudioPending(connection)
            val timeout = async(start = CoroutineStart.UNDISPATCHED) { audioWait()() }
            advanceTimeBy(1_499L)
            assertFalse(timeout.isCompleted)
            advanceTimeBy(1L)
            runCurrent()
            assertTrue(timeout.await())
            assertNull(ConduitCallManager.pendingAudioWait())
        }
    }

    @Test
    fun `old audio waits and callbacks cannot capture for or release a replacement call`() = runTest {
        val ring = ring()
        withConnection(ring) { old ->
            withConnection(ring) { replacement ->
                ConduitCallManager.markAudioPending(old)
                val oldAttempt = audioWait()
                val waiter = async(start = CoroutineStart.UNDISPATCHED) { oldAttempt() }
                ConduitCallManager.markAudioPending(replacement)
                ConduitCallManager.markAudioReady(old)
                old.endFromVoice()
                assertFalse(waiter.await())
                val newAttempt = audioWait()
                ConduitCallManager.markAudioReady(replacement)
                assertFalse(oldAttempt())
                assertTrue(newAttempt())
            }
        }
    }

    @Test
    fun `endpoint readiness waits through empty lists and accepts speaker or a nonempty no-speaker list`() {
        prefs.startsOnSpeaker = true
        val earpiece = CallEndpoint("Earpiece", CallEndpoint.TYPE_EARPIECE, ParcelUuid(UUID.randomUUID()))
        val speaker = CallEndpoint("Speaker", CallEndpoint.TYPE_SPEAKER, ParcelUuid(UUID.randomUUID()))
        for (available in listOf(false, true)) withConnection { connection ->
            connection.answerByUser()
            connection.onAvailableCallEndpointsChanged(emptyList())
            connection.onCallEndpointChanged(earpiece)
            assertNotNull(ConduitCallManager.pendingAudioWait())
            if (available) {
                connection.onAvailableCallEndpointsChanged(listOf(earpiece, speaker))
                assertNotNull(ConduitCallManager.pendingAudioWait())
                connection.onCallEndpointChanged(speaker)
            } else {
                connection.onAvailableCallEndpointsChanged(listOf(earpiece))
            }
            assertNull(ConduitCallManager.pendingAudioWait())
        }
    }

    @Test
    @Suppress("DEPRECATION")
    @Config(sdk = [33])
    fun `legacy routing waits for Telecom and leaves global audio policy untouched`() {
        val audio = app.getSystemService(AudioManager::class.java)
        val earpiece = CallAudioState.ROUTE_EARPIECE
        val speaker = CallAudioState.ROUTE_SPEAKER
        val routes = earpiece or speaker
        for (wantsSpeaker in listOf(true, false)) withConnection { connection ->
            prefs.startsOnSpeaker = wantsSpeaker
            if (!wantsSpeaker) connection.onCallAudioStateChanged(CallAudioState(false, earpiece, routes))
            connection.answerByUser()
            if (wantsSpeaker) {
                assertNotNull(ConduitCallManager.pendingAudioWait())
                assertEquals(AudioManager.MODE_NORMAL, audio.mode)
                assertFalse(audio.isSpeakerphoneOn)
                connection.onCallAudioStateChanged(CallAudioState(false, earpiece, routes))
                assertNotNull(ConduitCallManager.pendingAudioWait())
                connection.onCallAudioStateChanged(CallAudioState(false, speaker, routes))
            }
            assertNull(ConduitCallManager.pendingAudioWait())
            audio.mode = AudioManager.MODE_IN_CALL
            connection.endFromVoice()
            assertEquals(AudioManager.MODE_IN_CALL, audio.mode)
            audio.mode = AudioManager.MODE_NORMAL
        }
    }

    @Test
    fun `a still ringing Answer survives newer rings and belongs only to its dashboard`() {
        calls.showRingingUi(ring())
        val first = Intent(shadowOf(ringing().contentIntent).savedIntent)
        repeat(16) { calls.showRingingUi(ring("new-$it")) }
        val call = checkNotNull(consume(first))
        assertTrue(call.belongsTo("dash"))
        assertFalse(call.belongsTo("other"))
        assertFalse(AnsweredCall(ring().copy(dashboardId = null), null, null).belongsTo(null))
    }

    private fun audioWait() = checkNotNull(ConduitCallManager.pendingAudioWait())
}
