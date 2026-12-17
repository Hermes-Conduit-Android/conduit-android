package app.conduit.android.data

import app.conduit.android.ui.theme.V2Tab
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure JVM unit tests for [HermesInboxState] and [HermesInboxParse] (mirrors iOS `HermesInboxTests`). */
class HermesInboxTest {

    private fun item(
        id: String = "s1",
        jobId: String = "j1",
        jobName: String = "Brief",
        deliveredAt: Double = 100.0,
        preview: String = "Summary",
        unread: Boolean = true,
        running: Boolean = false,
    ) = HermesInboxItem(
        sessionId = id,
        jobId = jobId,
        jobName = jobName,
        deliveredAtSeconds = deliveredAt,
        preview = preview,
        unread = unread,
        running = running,
    )

    @Test
    fun decodesInboxListResponse() {
        val payload = Json.parseToJsonElement(
            """
            {
              "items": [
                {
                  "session_id": "local-run-1",
                  "job_id": "job-1",
                  "job_name": "Release Brief",
                  "delivered_at": 1765000000.5,
                  "preview": "All checks passed.",
                  "unread": true,
                  "running": false
                },
                {
                  "session_id": "local-run-2",
                  "job_id": "job-2",
                  "job_name": "",
                  "delivered_at": 1765000100,
                  "preview": "  Working...  ",
                  "unread": false,
                  "running": true
                },
                {
                  "session_id": "local-run-3",
                  "job_id": "",
                  "job_name": "   "
                },
                {
                  "session_id": "   ",
                  "job_id": "ignored"
                }
              ],
              "unread_count": 1
            }
            """.trimIndent(),
        )

        val response = HermesInboxParse.decodeList(payload)
        assertEquals(1, response.unreadCount)
        assertEquals(3, response.items.size)

        assertEquals("local-run-1", response.items[0].sessionId)
        assertEquals("Release Brief", response.items[0].displayName)
        assertEquals(1_765_000_000.5, response.items[0].deliveredAtSeconds, 0.001)
        assertEquals("All checks passed.", response.items[0].trimmedPreview)
        assertTrue(response.items[0].unread)
        assertFalse(response.items[0].running)

        assertEquals("local-run-2", response.items[1].sessionId)
        assertEquals("job-2", response.items[1].displayName)
        assertEquals(1_765_000_100.0, response.items[1].deliveredAtSeconds, 0.001)
        assertEquals("Working...", response.items[1].trimmedPreview)
        assertFalse(response.items[1].unread)
        assertTrue(response.items[1].running)

        assertEquals("local-run-3", response.items[2].displayName)

        // Missing or overflowing unread_count falls back to counting unread items.
        val overflow = Json.parseToJsonElement(
            """{"items":[{"session_id":"a","unread":true},{"session_id":"b","unread":false}],"unread_count":999999999999999}""",
        )
        assertEquals(1, HermesInboxParse.decodeList(overflow).unreadCount)

        // decodeReadResult honors server boolean or falls back to !requestedRead.
        assertFalse(HermesInboxParse.decodeReadResult(Json.parseToJsonElement("""{"unread":false}"""), requestedRead = false))
        assertTrue(HermesInboxParse.decodeReadResult(Json.parseToJsonElement("""{}"""), requestedRead = false))
    }

    @Test
    fun optimisticReadSurvivesStaleListAndRollsBackOnFailure() {
        val scope = HermesInboxState.scopeKey("dash-1", "default")
        var state = HermesInboxState().enterScope(scope)

        val item1 = item(id = "s1", jobId = "j1", jobName = "Brief", deliveredAt = 100.0, preview = "Summary", unread = true, running = false)
        val item2 = item(id = "s2", jobId = "j2", jobName = "Build", deliveredAt = 200.0, preview = "Running", unread = true, running = true)
        state = state.applyList(HermesInboxListResponse(listOf(item2, item1), unreadCount = 2), inScope = scope).first
        assertTrue(state.available)
        assertTrue(state.loaded)
        assertEquals(2, state.unreadCount)
        assertTrue(state.isRunningSession("s2"))
        assertFalse(state.isRunningSession("s1"))

        val (afterBegin, token) = state.beginOptimisticRead("s1", read = true, inScope = scope)
        assertNotNull(token)
        state = afterBegin
        assertEquals(1, state.unreadCount)
        assertFalse(state.items.first { it.sessionId == "s1" }.unread)

        // Stale inbox.list still reporting s1 unread must not overwrite the optimistic write.
        state = state.applyList(HermesInboxListResponse(listOf(item2, item1), unreadCount = 2), inScope = scope).first
        assertEquals(1, state.unreadCount)
        assertFalse(state.items.first { it.sessionId == "s1" }.unread)

        // Failure rolls back s1 to unread.
        state = state.rollbackOptimisticRead("s1", read = true, token = token!!, inScope = scope)
        assertEquals(2, state.unreadCount)
        assertTrue(state.items.first { it.sessionId == "s1" }.unread)
    }

    @Test
    fun overlappingTogglesRestoreServerUnreadState() {
        val scope = HermesInboxState.scopeKey("dash-1", "default")
        var state = HermesInboxState().enterScope(scope)
        state = state.applyList(HermesInboxListResponse(listOf(item()), unreadCount = 1), inScope = scope).first

        val (s1, readToken) = state.beginOptimisticRead("s1", read = true, inScope = scope)
        val (s2, unreadToken) = s1.beginOptimisticRead("s1", read = false, inScope = scope)
        state = s2
        assertEquals(1, state.unreadCount)

        // Superseded first answer settles nothing.
        state = state.rollbackOptimisticRead("s1", read = true, token = readToken!!, inScope = scope)
        assertEquals(1, state.unreadCount)

        // Newest failure restores Hermes' baseline (unread) without inflating the count.
        state = state.rollbackOptimisticRead("s1", read = false, token = unreadToken!!, inScope = scope)
        assertEquals(1, state.unreadCount)
        assertTrue(state.items.first { it.sessionId == "s1" }.unread)
        assertTrue(state.pendingWrites.isEmpty())
    }

    @Test
    fun newerFailureLeavesOlderSuccessAuthoritative() {
        val scope = HermesInboxState.scopeKey("dash-1", "default")
        var state = HermesInboxState().enterScope(scope)
        state = state.applyList(HermesInboxListResponse(listOf(item()), unreadCount = 1), inScope = scope).first

        val (s1, readToken) = state.beginOptimisticRead("s1", read = true, inScope = scope)
        val (s2, unreadToken) = s1.beginOptimisticRead("s1", read = false, inScope = scope)

        state = s2.rollbackOptimisticRead("s1", read = false, token = unreadToken!!, inScope = scope)
        assertEquals(1, state.unreadCount)
        assertTrue(state.items.first { it.sessionId == "s1" }.unread)

        state = state.confirmOptimisticRead("s1", unread = false, token = readToken!!, inScope = scope)
        assertEquals(0, state.unreadCount)
        assertFalse(state.items.first { it.sessionId == "s1" }.unread)
    }

    @Test
    fun olderConfirmationCannotSettleNewerToggle() {
        val scope = HermesInboxState.scopeKey("dash-1", "default")
        var state = HermesInboxState().enterScope(scope)
        state = state.applyList(HermesInboxListResponse(listOf(item()), unreadCount = 1), inScope = scope).first

        val (s1, readToken) = state.beginOptimisticRead("s1", read = true, inScope = scope)
        val (s2, unreadToken) = s1.beginOptimisticRead("s1", read = false, inScope = scope)

        state = s2.confirmOptimisticRead("s1", unread = false, token = readToken!!, inScope = scope)
        assertEquals(true, state.pendingWrites["s1"])
        assertEquals(1, state.unreadCount)

        state = state.rollbackOptimisticRead("s1", read = false, token = unreadToken!!, inScope = scope)
        assertEquals(0, state.unreadCount)
        assertFalse(state.items.first { it.sessionId == "s1" }.unread)
    }

    @Test
    fun scopeSwitchAndUnsupportedServerResetState() {
        val scopeA = HermesInboxState.scopeKey("dash-a", "default")
        val scopeA2 = HermesInboxState.scopeKey("dash-a", "ops")
        val scopeB = HermesInboxState.scopeKey("dash-b", "default")

        var state = HermesInboxState().enterScope(scopeA)
        state = state.applyList(HermesInboxListResponse(listOf(item()), unreadCount = 1), inScope = scopeA).first
        assertTrue(state.available)
        assertEquals(1, state.items.size)

        // Profile switch on same dashboard preserves availability, clears rows.
        state = state.enterScope(scopeA2, resetAvailability = false)
        assertTrue(state.available)
        assertFalse(state.loaded)
        assertTrue(state.items.isEmpty())

        // Stale response from previous scope is ignored.
        val (ignored, applied) = state.applyList(HermesInboxListResponse(listOf(item()), unreadCount = 1), inScope = scopeA)
        assertFalse(applied)
        assertTrue(ignored.items.isEmpty())

        // Dashboard switch resets availability to UNKNOWN.
        state = state.enterScope(scopeB, resetAvailability = true)
        assertEquals(HermesInboxAvailability.UNKNOWN, state.availability)
        assertFalse(state.available)

        // Error before first load sets loadError; after loaded, keeps items and sets refreshError.
        state = state.applyError("Network error", inScope = scopeB)
        assertEquals("Network error", state.loadError)

        state = state.applyList(HermesInboxListResponse(listOf(item()), unreadCount = 1), inScope = scopeB).first
        assertNull(state.loadError)
        state = state.applyError("Transient", inScope = scopeB)
        assertNull(state.loadError)
        assertEquals("Transient", state.refreshError)
        assertEquals(1, state.items.size)

        // -32601 unsupported server hides Inbox and clears rows/counts/pending writes.
        state = state.applyUnsupported(inScope = scopeB)
        assertTrue(state.unsupported)
        assertFalse(state.available)
        assertTrue(state.items.isEmpty())
        assertEquals(0, state.unreadCount)
    }

    @Test
    fun signOutClearsRowsPendingWritesAndAvailability() {
        val scope = HermesInboxState.scopeKey("dash-1", "default")
        var state = HermesInboxState().enterScope(scope)
        state = state.applyList(HermesInboxListResponse(listOf(item()), unreadCount = 1), inScope = scope).first
        state = state.applyError("Transient", inScope = scope)
        val (withPending, token) = state.beginOptimisticRead("s1", read = true, inScope = scope)
        assertNotNull(token)
        assertEquals(1, withPending.pendingWrites.size)

        val reset = withPending.resetForSignOut()
        assertTrue(reset.items.isEmpty())
        assertEquals(0, reset.unreadCount)
        assertTrue(reset.pendingWrites.isEmpty())
        assertTrue(reset.pendingBaselines.isEmpty())
        assertTrue(reset.pendingWriteTokens.isEmpty())
        assertFalse(reset.loaded)
        assertNull(reset.loadError)
        assertNull(reset.refreshError)
        assertEquals(HermesInboxAvailability.UNKNOWN, reset.availability)
        assertFalse(reset.available)
    }

    @Test
    fun listReadStartedBeforeSettledWriteIsDropped() {
        val scope = HermesInboxState.scopeKey("dash-1", "default")
        var state = HermesInboxState().enterScope(scope)
        state = state.applyList(HermesInboxListResponse(listOf(item()), unreadCount = 1), inScope = scope).first
        val fetchedAtEpoch = state.readStateEpoch

        val (afterBegin, token) = state.beginOptimisticRead("s1", read = true, inScope = scope)
        state = afterBegin.confirmOptimisticRead("s1", unread = false, token = token!!, inScope = scope)

        val stale = HermesInboxListResponse(listOf(item()), unreadCount = 1)
        val (afterStale, staleApplied) = state.applyList(stale, inScope = scope, fetchedAtEpoch = fetchedAtEpoch)
        assertFalse(staleApplied)
        assertFalse(afterStale.items.first { it.sessionId == "s1" }.unread)

        val (afterFresh, freshApplied) = afterStale.applyList(stale, inScope = scope, fetchedAtEpoch = afterStale.readStateEpoch)
        assertTrue(freshApplied)
        assertTrue(afterFresh.items.first { it.sessionId == "s1" }.unread)
    }

    @Test
    fun failedRefreshKeepsRowsAndShowsRefreshErrorUntilSuccess() {
        val scope = HermesInboxState.scopeKey("dash-1", "default")
        // Non-empty loaded inbox
        var state = HermesInboxState().enterScope(scope)
        state = state.applyList(HermesInboxListResponse(listOf(item()), unreadCount = 1), inScope = scope).first
        state = state.applyError("Network error", inScope = scope)
        assertEquals("Network error", state.refreshError)
        assertNull(state.loadError)
        assertEquals(1, state.items.size)
        state = state.applyList(HermesInboxListResponse(listOf(item()), unreadCount = 1), inScope = scope).first
        assertNull(state.refreshError)

        // Empty loaded inbox
        var empty = HermesInboxState().enterScope(scope)
        empty = empty.applyList(HermesInboxListResponse(emptyList(), unreadCount = 0), inScope = scope).first
        assertTrue(empty.loaded)
        empty = empty.applyError("Network error", inScope = scope)
        assertEquals("Network error", empty.refreshError)
        empty = empty.applyList(HermesInboxListResponse(emptyList(), unreadCount = 0), inScope = scope).first
        assertNull(empty.refreshError)
    }

    @Test
    fun settledSnapshotRestoresPendingBaselines() {
        val scope = HermesInboxState.scopeKey("dash-1", "default")
        var state = HermesInboxState().enterScope(scope)
        state = state.applyList(HermesInboxListResponse(listOf(item()), unreadCount = 1), inScope = scope).first
        state = state.beginOptimisticRead("s1", read = true, inScope = scope).first
        assertEquals(0, state.unreadCount)

        val kept = state.settledSnapshot()
        assertEquals(1, kept.unreadCount)
        assertTrue(kept.items.first { it.sessionId == "s1" }.unread)
        assertTrue(kept.pendingWrites.isEmpty())
        assertTrue(kept.pendingBaselines.isEmpty())
        assertTrue(kept.pendingWriteTokens.isEmpty())
        // Live state remains optimistic.
        assertEquals(0, state.unreadCount)
    }

    @Test
    fun inboxTabMetadataMatchesOptionalPageTab() {
        assertTrue(V2Tab.INBOX.isPage)
        assertTrue(V2Tab.INBOX in V2Tab.optional)
        assertTrue(V2Tab.INBOX in V2Tab.allTabs)
        assertEquals(V2Tab.INBOX, V2Tab.fromToken("inbox"))
    }
}
