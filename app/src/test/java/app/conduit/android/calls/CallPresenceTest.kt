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

    /** The first request hangs for 10 seconds; then a hold for [next] starts, and the old one is ended late. */
    private fun TestScope.handOver(next: String): List<String> {
        val started = mutableListOf<String>()
        val presence = CallPresence(this) { _, profile, seconds ->
            started += "$profile $seconds @$currentTime"
            if (started.size == 1) delay(10_000)
        }
        val old = presence.hold("dash-1", "work")
        advanceTimeBy(1_000)
        val end = presence.hold("dash-1", next)
        runCurrent()
        assertEquals("$next 90 @1000", started.last())
        old()
        advanceTimeBy(20_000)
        end()
        advanceUntilIdle()
        return started
    }

    @Test fun `a new hold for the same place goes out at once and the old one says no more`() = runTest {
        assertEquals(listOf("work 90 @0", "work 90 @1000", "work 0 @21000"), handOver("work"))
    }

    @Test fun `a new hold elsewhere goes out at once and the old one releases itself`() = runTest {
        assertEquals(listOf("work 90 @0", "home 90 @1000", "work 0 @10000", "home 0 @21000"), handOver("home"))
    }

    @Test fun `a place held again after another isn't released by its first hold`() = runTest {
        val started = mutableListOf<String>()
        val presence = CallPresence(this) { _, profile, seconds ->
            started += "$profile $seconds @$currentTime"
            if (started.size == 1) delay(10_000)
        }
        presence.hold("dash-1", "work")
        advanceTimeBy(1_000)
        presence.hold("dash-1", "home")
        advanceTimeBy(1_000)
        val end = presence.hold("dash-1", "work")
        advanceTimeBy(20_000)
        end()
        advanceUntilIdle()
        assertEquals(listOf("work 90 @0", "work 90 @2000", "work 0 @22000"), started.filter { "work" in it })
        assertEquals(listOf("home 90 @1000", "home 0 @2000"), started.filter { "home" in it })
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
