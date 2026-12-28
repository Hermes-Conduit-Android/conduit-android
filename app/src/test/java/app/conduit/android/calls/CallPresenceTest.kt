package app.conduit.android.calls

import android.app.Application
import app.conduit.android.proto.HermesCallRequest
import app.conduit.android.proto.HermesTestCallResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The host is told a call is on (iOS `beginHermesCallPresence` / `endHermesCallPresence`). */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CallPresenceTest {
    private val sent = mutableListOf<String>()
    private var takes = 0L
    private var fails = false

    private fun TestScope.presence() = CallPresence(this) { dashboard, profile, seconds ->
        delay(takes)
        sent += "$dashboard $profile $seconds @$currentTime"
        if (fails) throw java.io.IOException("no route")
    }

    private fun ring(session: String = "stored-1", profile: String? = "work") = IncomingCalls.Ring(
        call = HermesCallRequest("call_12345678", null, null, listOf(session)),
        botName = "Hermes", sessionId = session, profile = profile, dashboardId = "dash-1", line = null, sentAtMillis = null,
    )

    @Test fun `held at once, renewed every 30 seconds, released at the end`() = runTest {
        val end = presence().hold(ring())
        runCurrent()
        assertEquals(listOf("dash-1 work 90 @0"), sent)
        advanceTimeBy(65_000)
        end()
        advanceUntilIdle()
        assertEquals(listOf("dash-1 work 90 @0", "dash-1 work 90 @30000", "dash-1 work 90 @60000", "dash-1 work 0 @65000"), sent)
    }

    @Test fun `the release goes after a renewal still on its way`() = runTest {
        takes = 5_000
        val end = presence().hold("dash-1", "work")
        advanceTimeBy(1_000)
        end()
        advanceUntilIdle()
        assertEquals(listOf("dash-1 work 90 @5000", "dash-1 work 0 @10000"), sent)
    }

    @Test fun `the next call's hold lands after the last one's release`() = runTest {
        takes = 1_000
        val presence = presence()
        presence.hold("dash-1", "work")()
        val end = presence.hold("dash-1", "home")
        advanceTimeBy(10_000)
        end()
        advanceUntilIdle()
        assertEquals(listOf("work 90", "work 0", "home 90", "home 0"), sent.map { it.substringAfter(' ').substringBefore(" @") })
    }

    @Test fun `a first hold the host didn't take is retried soon, then renewed as usual`() = runTest {
        fails = true
        val end = presence().hold("dash-1", "work")
        advanceTimeBy(3_000)
        fails = false
        advanceTimeBy(32_000)
        end()
        advanceUntilIdle()
        assertEquals(listOf("90 @0", "90 @2000", "90 @4000", "90 @34000", "0 @35000"), sent.map { it.removePrefix("dash-1 work ") })
    }

    @Test fun `a host that never takes it is asked quickly for 30 seconds only`() = runTest {
        fails = true
        val end = presence().hold("dash-1", "work")
        advanceTimeBy(100_000)
        end()
        advanceUntilIdle()
        val times = sent.map { it.substringAfter('@').toLong() }
        assertEquals((0L..30_000L step 2_000L).toList() + listOf(60_000L, 90_000L, 100_000L), times)
    }

    @Test fun `a request that times out is a failure to retry, and the release still goes`() = runTest {
        takes = 60_000
        val end = presence().hold("dash-1", "work")
        advanceTimeBy(21_000)
        takes = 0
        advanceTimeBy(2_000)
        end()
        advanceUntilIdle()
        assertEquals(listOf("dash-1 work 90 @22000", "dash-1 work 0 @23000"), sent)
    }

    @Test fun `a timeout of the request's own is no cancellation either`() = runTest {
        var tries = 0
        val end = CallPresence(this) { _, _, seconds ->
            tries++
            if (seconds > 0) withTimeout(1_000) { delay(5_000) }
        }.hold("dash-1", "work")
        advanceTimeBy(4_000)
        end()
        advanceUntilIdle()
        assertEquals(3, tries)
    }

    @Test fun `a test call says nothing, and a call without a profile is the default one's`() = runTest {
        val presence = presence()
        presence.hold(ring(HermesTestCallResult.TEST_SESSION_ID))()
        advanceUntilIdle()
        assertEquals(emptyList<String>(), sent)
        presence.hold(ring(profile = null))()
        advanceUntilIdle()
        assertEquals(listOf("dash-1 default 90 @0", "dash-1 default 0 @0"), sent)
    }
}
