package app.conduit.android.launch

import app.conduit.android.proto.BotProfile
import app.conduit.android.proto.SessionSummary
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatShortcutIndexerTest {
    private val context = ChatIndexContext("3f2b8c1e-4d5a-4b6c-8d7e-9f0a1b2c3d4e", "Home", "default")

    private fun session(id: String, title: String) = SessionSummary(
        id = id,
        title = title,
        preview = "SECRET_PREVIEW",
        updatedAt = 1.0,
        profile = "default",
        archived = false,
    )

    @Test
    fun rapidUpdatesCoalesceIntoSinglePublishAfterTwoSeconds() = runTest {
        val published = mutableListOf<List<ChatShortcutEntry>>()
        val indexer = ChatShortcutIndexer(
            scope = this,
            contextProvider = { context },
            publish = { published += it },
            debounceMs = 2_000L,
        )

        indexer.updateSessions(listOf(session("1", "One")), emptyList())
        advanceTimeBy(1_000)
        runCurrent()
        indexer.updateSessions(listOf(session("2", "Two")), emptyList())
        indexer.updateBots(listOf(BotProfile(name = "hermes", botTitle = "Hermes")))
        advanceTimeBy(1_999)
        runCurrent()
        assertTrue(published.isEmpty())

        advanceTimeBy(1)
        runCurrent()
        assertEquals(1, published.size)
        assertEquals(setOf("Two", "Hermes"), published.single().map { it.shortLabel }.toSet())
    }

    @Test
    fun clearPublishesEmptyImmediatelyAndCancelsPendingUpdate() = runTest {
        val published = mutableListOf<List<ChatShortcutEntry>>()
        val indexer = ChatShortcutIndexer(
            scope = this,
            contextProvider = { context },
            publish = { published += it },
            debounceMs = 2_000L,
        )

        indexer.updateSessions(listOf(session("1", "One")), emptyList())
        runCurrent()
        indexer.clear()
        assertEquals(1, published.size)
        assertTrue(published.single().isEmpty())

        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(1, published.size)
    }

    @Test
    fun dashboardSwitchClearsPreviousSessionsAndSignedOutContextPublishesEmpty() = runTest {
        var currentContext: ChatIndexContext? = context
        val published = mutableListOf<List<ChatShortcutEntry>>()
        val indexer = ChatShortcutIndexer(
            scope = this,
            contextProvider = { currentContext },
            publish = { published += it },
            debounceMs = 2_000L,
        )

        indexer.updateSessions(listOf(session("old-1", "Old Chat")), emptyList())
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(listOf("Old Chat"), published.last().map { it.shortLabel })

        // Switching dashboards clears stale sessions so new dashboard bots don't mix with old sessions.
        currentContext = ChatIndexContext("9f8e7d6c-5b4a-4321-8765-43210fedcba9", "Work", "default")
        indexer.clear()
        assertTrue(published.last().isEmpty())

        indexer.updateBots(listOf(BotProfile(name = "workbot", botTitle = "WorkBot")))
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(listOf("WorkBot"), published.last().map { it.shortLabel })

        // Signing out makes any pending publish emit empty.
        currentContext = null
        indexer.updateSessions(listOf(session("s2", "Should Not Publish")), emptyList())
        advanceTimeBy(2_000)
        runCurrent()
        assertTrue(published.last().isEmpty())
    }

    @Test
    fun refreshClearsImmediatelyWhenContextDisappearsAndRepublishesWhenRestored() = runTest {
        var currentContext: ChatIndexContext? = context
        val published = mutableListOf<List<ChatShortcutEntry>>()
        val indexer = ChatShortcutIndexer(
            scope = this,
            contextProvider = { currentContext },
            publish = { published += it },
            debounceMs = 2_000L,
        )

        indexer.updateSessions(listOf(session("s1", "Trip")), emptyList())
        indexer.updateBots(listOf(BotProfile(name = "hermes", botTitle = "Hermes")))
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(setOf("Trip", "Hermes"), published.last().map { it.shortLabel }.toSet())

        // Enabling biometric lock clears immediately and cancels any pending debounce.
        indexer.updateSessions(listOf(session("s1", "Trip"), session("s2", "Notes")), emptyList())
        currentContext = null
        indexer.refresh()
        assertTrue(published.last().isEmpty())
        val countAfterLock = published.size
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(countAfterLock, published.size)

        // Disabling biometric lock republishes cached chats and bots after debounce.
        currentContext = context
        indexer.refresh()
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(setOf("Trip", "Notes", "Hermes"), published.last().map { it.shortLabel }.toSet())
    }
}
