package app.conduit.android.push

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatOnScreenSyncTest {
    private data class RecordedCall(val profile: String, val sessionIds: List<String>, val holdSeconds: Int)

    @Test
    fun releasesEverySupersededHoldWhenOverlayClosesAfterBaseStopped() = runTest {
        val gate = CompletableDeferred<Unit>()
        val calls = mutableListOf<RecordedCall>()
        var blockNext = false
        val dashboard = DashboardRequest { _, _, profile, _, body ->
            val obj = body as JsonObject
            calls += RecordedCall(
                profile = profile.orEmpty(),
                sessionIds = obj["session_ids"]!!.jsonArray.map { it.jsonPrimitive.content },
                holdSeconds = obj["hold_s"]!!.jsonPrimitive.int,
            )
            if (blockNext) {
                blockNext = false
                gate.await()
            }
            JsonObject(emptyMap())
        }
        val sync = ChatOnScreenSync(dashboard, isSignedIn = { true }, scope = backgroundScope)

        sync.show("default", listOf("base-1"))
        runCurrent()
        assertEquals(listOf(RecordedCall("default", listOf("base-1"), 90)), calls)

        // Hold base-1's release in flight, transition through two overlays, then stop base & overlay.
        blockNext = true
        val overlayOwner = Any()
        sync.showOverlay(overlayOwner, "work", listOf("overlay-1"))
        runCurrent()
        val overlayOwner2 = Any()
        sync.showOverlay(overlayOwner2, "ops", listOf("overlay-2"))
        sync.clear()
        sync.clearOverlay(overlayOwner2)
        runCurrent()

        gate.complete(Unit)
        runCurrent()

        val releases = calls.filter { it.holdSeconds == 0 }.map { it.profile to it.sessionIds }
        assertTrue("Expected base-1 to be released, got $calls", ("default" to listOf("base-1")) in releases)
        assertTrue("Expected overlay-1 to be released, got $calls", ("work" to listOf("overlay-1")) in releases)
        assertTrue("Expected overlay-2 to be released, got $calls", ("ops" to listOf("overlay-2")) in releases)
    }

    @Test
    fun overlayReturningToBaseReleasesOnlyOverlayAndRenewsBase() = runTest {
        val calls = mutableListOf<RecordedCall>()
        val dashboard = DashboardRequest { _, _, profile, _, body ->
            val obj = body as JsonObject
            calls += RecordedCall(
                profile = profile.orEmpty(),
                sessionIds = obj["session_ids"]!!.jsonArray.map { it.jsonPrimitive.content },
                holdSeconds = obj["hold_s"]!!.jsonPrimitive.int,
            )
            JsonObject(emptyMap())
        }
        val sync = ChatOnScreenSync(dashboard, isSignedIn = { true }, scope = backgroundScope)
        val owner = Any()
        sync.show("default", listOf("base-1"))
        sync.showOverlay(owner, "work", listOf("overlay-1"))
        sync.clearOverlay(owner)
        runCurrent()

        assertEquals(emptyList<RecordedCall>(), calls.filter { it.holdSeconds == 0 && it.sessionIds == listOf("base-1") })
        assertTrue(calls.any { it.holdSeconds == 0 && it.sessionIds == listOf("overlay-1") })
        assertTrue(calls.any { it.holdSeconds == 90 && it.sessionIds == listOf("base-1") })
    }

    @Test
    fun resetForDashboardChangeDropsPendingReleases() = runTest {
        val calls = mutableListOf<RecordedCall>()
        val dashboard = DashboardRequest { _, _, profile, _, body ->
            val obj = body as JsonObject
            calls += RecordedCall(
                profile = profile.orEmpty(),
                sessionIds = obj["session_ids"]!!.jsonArray.map { it.jsonPrimitive.content },
                holdSeconds = obj["hold_s"]!!.jsonPrimitive.int,
            )
            JsonObject(emptyMap())
        }
        val sync = ChatOnScreenSync(dashboard, isSignedIn = { true }, scope = backgroundScope)
        sync.show("default", listOf("base-1"))
        sync.clear()
        sync.resetForDashboardChange()
        runCurrent()

        assertTrue("Expected reset to drop queued releases, got $calls", calls.isEmpty())
    }
}
