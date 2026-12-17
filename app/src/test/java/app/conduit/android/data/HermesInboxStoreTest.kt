package app.conduit.android.data

import app.conduit.android.net.RpcError
import app.conduit.android.net.SocketState
import app.conduit.android.proto.StreamEvent
import app.conduit.android.ui.FakeConnection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class HermesInboxStoreTest {

    private fun sampleItem(id: String = "s1", unread: Boolean = true, running: Boolean = false) =
        HermesInboxItem(
            sessionId = id,
            jobId = "job-1",
            jobName = "Morning Brief",
            deliveredAtSeconds = 1_765_000_000.0,
            preview = "All clear.",
            unread = unread,
            running = running,
        )

    @Test
    fun coalescesConcurrentRefreshesIntoAtMostOneFollowUp() = runTest {
        val conn = FakeConnection()
        val firstGate = CompletableDeferred<HermesInboxListResponse>()
        var calls = 0
        conn.inboxListHandler = {
            calls++
            if (calls == 1) {
                firstGate.await()
            } else {
                HermesInboxListResponse(listOf(sampleItem(unread = false)), unreadCount = 0)
            }
        }
        val store = HermesInboxStore(
            connection = conn,
            scope = backgroundScope,
            dashboardScope = { "dash-1" },
            activeProfile = { "default" },
            isForeground = { false },
        )
        runCurrent()

        val r1 = launch { store.refresh() }
        runCurrent()
        assertEquals(1, calls)

        // Two overlapping refresh callers collapse into one follow-up fetch.
        val r2 = launch { store.refresh() }
        val r3 = launch { store.refresh() }
        runCurrent()
        assertEquals(1, calls)

        firstGate.complete(HermesInboxListResponse(listOf(sampleItem(unread = true)), unreadCount = 1))
        advanceUntilIdle()
        r1.join()
        r2.join()
        r3.join()

        assertEquals(2, calls)
        assertEquals(0, store.state.value.unreadCount)
    }

    @Test
    fun coalescesBurstSessionsChangedEventsAfterDebounce() = runTest {
        val conn = FakeConnection()
        conn.inboxListResult = HermesInboxListResponse(listOf(sampleItem()), unreadCount = 1)
        val store = HermesInboxStore(
            connection = conn,
            scope = backgroundScope,
            dashboardScope = { "dash-1" },
            activeProfile = { "default" },
            isForeground = { true },
            debounceMs = 1_500L,
            pollIntervalMs = { 600_000L },
        )
        runCurrent()
        val initialCalls = conn.inboxListCalls.size

        // Emit a burst of 5 sessions.changed events within the 1.5s debounce window.
        repeat(5) {
            conn.emitEvent(StreamEvent.SessionsChanged(sessionId = "s$it"))
        }
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(initialCalls, conn.inboxListCalls.size)

        advanceTimeBy(600L)
        runCurrent()
        assertEquals(initialCalls + 1, conn.inboxListCalls.size)
        assertEquals(1, store.state.value.unreadCount)
    }

    @Test
    fun stopsAutomaticRefreshesAndPollingAfterMethodNotFound() = runTest {
        val conn = FakeConnection()
        conn.inboxListError = RpcError(-32601, "Method not found", null, method = "inbox.list")
        val store = HermesInboxStore(
            connection = conn,
            scope = backgroundScope,
            dashboardScope = { "dash-1" },
            activeProfile = { "default" },
            isForeground = { true },
            debounceMs = 500L,
            pollIntervalMs = { 1_000L },
        )
        runCurrent()

        assertTrue(store.state.value.unsupported)
        assertFalse(store.state.value.available)
        val callsAfterUnsupported = conn.inboxListCalls.size
        assertEquals(1, callsAfterUnsupported)

        // Further sessions.changed bursts, reconnects, foreground toggles, and poll intervals do not call inbox.list.
        conn.emitEvent(StreamEvent.SessionsChanged("s1"))
        conn.emitReconnected()
        store.onForegroundChanged(false)
        store.onForegroundChanged(true)
        advanceTimeBy(5_000L)
        runCurrent()

        assertEquals(callsAfterUnsupported, conn.inboxListCalls.size)
    }

    @Test
    fun markReadReturnsChangedUnchangedAndFailedWithRollback() = runTest {
        val conn = FakeConnection()
        conn.inboxListResult = HermesInboxListResponse(listOf(sampleItem(id = "s1", unread = true)), unreadCount = 1)
        val store = HermesInboxStore(
            connection = conn,
            scope = backgroundScope,
            dashboardScope = { "dash-1" },
            activeProfile = { "default" },
            isForeground = { false },
        )
        store.refresh()
        assertEquals(1, store.state.value.unreadCount)

        // Already unread -> marking unread is UNCHANGED with no RPC.
        assertEquals(HermesInboxReadOutcome.UNCHANGED, store.markRead("s1", read = false))
        assertTrue(conn.inboxMarkReadCalls.isEmpty())

        // Mark read succeeds -> CHANGED.
        assertEquals(HermesInboxReadOutcome.CHANGED, store.markRead("s1", read = true))
        assertEquals(listOf("s1" to true), conn.inboxMarkReadCalls)
        assertEquals(0, store.state.value.unreadCount)
        assertFalse(store.state.value.items.single().unread)

        // Mark unread while disconnected -> FAILED with rollback.
        conn.state.value = SocketState.Closed
        assertEquals(HermesInboxReadOutcome.FAILED, store.markRead("s1", read = false))
        assertEquals(0, store.state.value.unreadCount)
        assertFalse(store.state.value.items.single().unread)

        // Mark unread when RPC throws -> FAILED with rollback.
        conn.state.value = SocketState.Open
        conn.inboxMarkReadError = IOException("boom")
        assertEquals(HermesInboxReadOutcome.FAILED, store.markRead("s1", read = false))
        assertEquals(0, store.state.value.unreadCount)
        assertFalse(store.state.value.items.single().unread)

        // Scope switch while markRead is in flight returns UNCHANGED.
        conn.inboxMarkReadError = null
        val gate = CompletableDeferred<Boolean>()
        conn.inboxMarkReadHandler = { _, _ -> gate.await() }
        var outcome: HermesInboxReadOutcome? = null
        val job = launch { outcome = store.markRead("s1", read = false) }
        runCurrent()
        store.resetForDashboardSwitch("dash-2")
        gate.complete(true)
        job.join()
        assertEquals(HermesInboxReadOutcome.UNCHANGED, outcome)
    }

    @Test
    fun staleSnapshotAfterSettledWriteTriggersOneFollowUpFetch() = runTest {
        val conn = FakeConnection()
        conn.inboxListResult = HermesInboxListResponse(listOf(sampleItem(id = "s1", unread = true)), unreadCount = 1)
        val store = HermesInboxStore(
            connection = conn,
            scope = backgroundScope,
            dashboardScope = { "dash-1" },
            activeProfile = { "default" },
            isForeground = { false },
        )
        store.refresh()

        val staleListGate = CompletableDeferred<HermesInboxListResponse>()
        var listAttempt = 0
        conn.inboxListHandler = {
            listAttempt++
            if (listAttempt == 1) {
                staleListGate.await()
            } else {
                HermesInboxListResponse(listOf(sampleItem(id = "s1", unread = false)), unreadCount = 0)
            }
        }

        val refreshJob = launch { store.refresh() }
        runCurrent()
        // While inbox.list is in flight, markRead settles and increments readStateEpoch.
        assertEquals(HermesInboxReadOutcome.CHANGED, store.markRead("s1", read = true))
        assertEquals(0, store.state.value.unreadCount)

        // Stale snapshot claiming unread=true returns: must be dropped and trigger follow-up fetch.
        staleListGate.complete(HermesInboxListResponse(listOf(sampleItem(id = "s1", unread = true)), unreadCount = 1))
        refreshJob.join()

        assertEquals(2, listAttempt)
        assertEquals(0, store.state.value.unreadCount)
        assertFalse(store.state.value.items.single().unread)
    }

    @Test
    fun profileSwitchPreservesAvailabilityCancelsPriorFetchAndPreventsStaleRollbackFailure() = runTest {
        val conn = FakeConnection()
        var currentProfile = "default"
        conn.inboxListResult = HermesInboxListResponse(listOf(sampleItem(id = "s1", unread = true)), unreadCount = 1)
        val store = HermesInboxStore(
            connection = conn,
            scope = backgroundScope,
            dashboardScope = { "dash-1" },
            activeProfile = { currentProfile },
            isForeground = { false },
        )
        store.refresh()
        assertTrue(store.state.value.available)

        // Start a markRead on default, switch to ops and back to default while it fails -> UNCHANGED (generation bumped).
        val failGate = CompletableDeferred<Boolean>()
        conn.inboxMarkReadHandler = { _, _ -> failGate.await() }
        var outcome: HermesInboxReadOutcome? = null
        val markJob = launch { outcome = store.markRead("s1", read = true) }
        runCurrent()

        currentProfile = "ops"
        store.onProfileChanged("ops")
        assertTrue(store.state.value.available)
        assertTrue(store.state.value.items.isEmpty())

        currentProfile = "default"
        store.onProfileChanged("default")
        failGate.completeExceptionally(IOException("stale failure"))
        markJob.join()
        assertEquals(HermesInboxReadOutcome.UNCHANGED, outcome)
    }

    @Test
    fun dashboardSwitchClearsUnsupportedAndSignOutCancelsInFlight() = runTest {
        val conn = FakeConnection()
        var dash = "dash-1"
        conn.inboxListError = RpcError(-32601, "Method not found", null)
        val store = HermesInboxStore(
            connection = conn,
            scope = backgroundScope,
            dashboardScope = { dash },
            activeProfile = { "default" },
            isForeground = { false },
        )
        store.refresh()
        assertTrue(store.state.value.unsupported)

        dash = "dash-2"
        store.resetForDashboardSwitch("dash-2")
        assertEquals(HermesInboxAvailability.UNKNOWN, store.state.value.availability)

        conn.inboxListError = null
        val slowGate = CompletableDeferred<HermesInboxListResponse>()
        conn.inboxListHandler = { slowGate.await() }
        val refreshJob = launch { store.refresh() }
        runCurrent()
        store.resetForSignOut()
        refreshJob.join()
        assertEquals(HermesInboxAvailability.UNKNOWN, store.state.value.availability)
        assertTrue(store.state.value.items.isEmpty())
    }

    @Test
    fun pollingHonorsChangeEventsCadenceForegroundAndSingleFetchOnReconnect() = runTest {
        val conn = FakeConnection()
        conn.sendsChangeEventsOverride = false
        conn.inboxListResult = HermesInboxListResponse(listOf(sampleItem()), unreadCount = 1)
        val store = HermesInboxStore(
            connection = conn,
            scope = backgroundScope,
            dashboardScope = { "dash-1" },
            activeProfile = { "default" },
            isForeground = { true },
        )
        runCurrent()
        assertEquals(1, conn.inboxListCalls.size)

        // Without change_events: polls every 60s; flip sendsChangeEvents before the 60s tick so the next sleep uses 300s.
        conn.sendsChangeEventsOverride = true
        advanceTimeBy(60_000L)
        runCurrent()
        assertEquals(2, conn.inboxListCalls.size)

        // With change_events: polls every 300s (none at +60s, one at +300s).
        advanceTimeBy(60_000L)
        runCurrent()
        assertEquals(2, conn.inboxListCalls.size)
        advanceTimeBy(240_000L)
        runCurrent()
        assertEquals(3, conn.inboxListCalls.size)

        // Reconnect emitting both SocketState.Open and reconnected triggers only one fetch.
        conn.state.value = SocketState.Closed
        runCurrent()
        conn.state.value = SocketState.Open
        conn.emitReconnected()
        runCurrent()
        assertEquals(4, conn.inboxListCalls.size)

        // Backgrounding stops polling and suppresses reconnect refreshes.
        store.onForegroundChanged(false)
        conn.emitReconnected()
        advanceTimeBy(600_000L)
        runCurrent()
        assertEquals(4, conn.inboxListCalls.size)
    }

    @Test
    fun openItemMarksReadOnlyWhenUnread() = runTest {
        val conn = FakeConnection()
        val unread = sampleItem(id = "s-unread", unread = true)
        val read = sampleItem(id = "s-read", unread = false)
        conn.inboxListResult = HermesInboxListResponse(listOf(unread, read), unreadCount = 1)
        val store = HermesInboxStore(
            connection = conn,
            scope = backgroundScope,
            dashboardScope = { "dash-1" },
            activeProfile = { "ops" },
            isForeground = { false },
        )
        store.refresh()

        val opened = mutableListOf<Pair<String, String?>>()
        store.openItem(read) { id, profile -> opened += id to profile }
        runCurrent()
        assertEquals(listOf("s-read" to "ops"), opened)
        assertTrue(conn.inboxMarkReadCalls.isEmpty())

        store.openItem(unread) { id, profile -> opened += id to profile }
        runCurrent()
        assertEquals(listOf("s-read" to "ops", "s-unread" to "ops"), opened)
        assertEquals(listOf("s-unread" to true), conn.inboxMarkReadCalls)
    }
}
