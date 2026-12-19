package app.conduit.android.launch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingVoiceLaunchTest {
    private var now = 10_000L
    private val launch = PendingVoiceLaunch(nowMs = { now })

    @Test
    fun requestStampsThirtySecondExpiryAndNormalizesProfile() {
        val request = launch.request(profile = "  work \n", dashboardId = "dash-1")
        assertEquals("work", request.profile)
        assertEquals("dash-1", request.dashboardId)
        assertEquals(now + 30_000L, request.expiresAtMs)
        assertTrue(request.isFresh(now))
        assertTrue(request.isFresh(now + 29_999L))
        assertNull(launch.request(profile = "   ").profile)
        assertNull(launch.request(dashboardId = " ").dashboardId)
    }

    @Test
    fun takeReturnsRequestOnceAndNewestOverwrites() {
        val first = launch.request(profile = "first", dashboardId = "dash-1")
        val second = launch.request(profile = "second", dashboardId = "dash-2")
        assertEquals("second", second.profile)
        assertTrue(first.isFresh(now))
        assertEquals(second, launch.take())
        assertNull(launch.take())
    }

    @Test
    fun clearDropsWaitingRequest() {
        launch.request(profile = "work")
        launch.clear()
        assertNull(launch.take())
    }

    @Test
    fun expiredRequestIsDiscardedAtAndPastDeadline() {
        launch.request(profile = "work")
        now += 29_999L
        assertEquals("work", launch.take()?.profile)

        launch.request(profile = "work")
        now += 30_000L
        assertNull(launch.take())
        assertNull(launch.take())

        launch.request(profile = "work")
        now += 30_001L
        assertNull(launch.take())
    }

    @Test
    fun expiryBoundaryMatchesIosPolicy() {
        val request = PendingVoiceRequest(profile = "work", dashboardId = null, expiresAtMs = 40_000L)
        assertTrue(request.isFresh(39_999L))
        assertFalse(request.isFresh(40_000L))
        assertFalse(request.isFresh(40_001L))
    }

    @Test
    fun takeEnforcesTargetProfileAndDashboardIdWhenProvided() {
        launch.request(profile = "work", dashboardId = "dash-1")
        assertEquals("work", launch.take(profile = "work", dashboardId = "dash-1")?.profile)

        launch.request(profile = "work", dashboardId = "dash-1")
        assertNull(launch.take(profile = "atlas", dashboardId = "dash-1"))
        assertNull(launch.take(profile = "work", dashboardId = "dash-1"))

        launch.request(profile = "work", dashboardId = "dash-1")
        assertNull(launch.take(profile = "work", dashboardId = "dash-2"))

        launch.request()
        assertEquals(null, launch.take(profile = "atlas", dashboardId = "dash-2")!!.profile)
    }

    @Test
    fun sessionIdBindingLeavesRequestPendingForOtherChats() {
        launch.request(profile = "work", dashboardId = "dash-1", sessionId = "stored-7")
        assertFalse(launch.matchesPending(profile = "work", dashboardId = "dash-1", sessionId = "stored-9"))
        assertNull(launch.take(profile = "work", dashboardId = "dash-1", sessionId = "stored-9"))
        assertFalse(launch.matchesPending(profile = "work", dashboardId = "dash-1", sessionId = null))
        assertNull(launch.take(profile = "work", dashboardId = "dash-1", sessionId = null))
        assertFalse(launch.matchesPending(profile = "work", dashboardId = "dash-1", sessionId = "   "))
        assertNull(launch.take(profile = "work", dashboardId = "dash-1", sessionId = "   "))

        assertTrue(launch.matchesPending(profile = "work", dashboardId = "dash-1", sessionId = "stored-7"))
        assertEquals("stored-7", launch.take(profile = "work", dashboardId = "dash-1", sessionId = "stored-7")?.sessionId)
        assertNull(launch.take(profile = "work", dashboardId = "dash-1", sessionId = "stored-7"))
    }

    @Test
    fun takeMatchingAcceptsOriginalOrResolvedSessionIdAndKeepsUnrelatedRequests() {
        launch.request(profile = "work", dashboardId = "dash-1", sessionId = "orig-7")
        assertNull(launch.takeMatching(profile = "work", dashboardId = "dash-1", sessionIds = setOf("other-1", "other-2")))
        assertEquals(
            "orig-7",
            launch.takeMatching(profile = "work", dashboardId = "dash-1", sessionIds = setOf("resolved-7", "live-7", "orig-7"))?.sessionId,
        )

        launch.request(profile = "work", dashboardId = "dash-1")
        assertEquals("work", launch.take(profile = "work", dashboardId = "dash-1", sessionId = null)?.profile)
    }
}
