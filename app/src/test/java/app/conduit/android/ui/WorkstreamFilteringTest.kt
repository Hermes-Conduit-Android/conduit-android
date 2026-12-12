package app.conduit.android.ui

import app.conduit.android.data.BotWorkItem
import app.conduit.android.data.BotWorkKind
import app.conduit.android.data.BotWorkPolicy
import app.conduit.android.data.BotWorkSnapshot
import app.conduit.android.data.BotWorkStore
import app.conduit.android.data.Credentials
import app.conduit.android.data.InMemoryCredentialStore
import app.conduit.android.data.ProjectAcrossProfiles
import app.conduit.android.data.SessionManagement
import app.conduit.android.net.AuthMode
import app.conduit.android.proto.ProjectProfileLanes
import app.conduit.android.proto.ProjectSessionLane
import app.conduit.android.proto.SessionSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkstreamFilteringTest {

    private val dispatcher = StandardTestDispatcher()
    private val credentialStore = InMemoryCredentialStore().apply {
        save(Credentials(baseUrl = "https://dash.example", mode = AuthMode.Token("t"), profile = "default"))
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun session(
        id: String,
        title: String = "Chat $id",
        updatedAt: Double = 100.0,
        profile: String = "default",
        pinned: Boolean = false,
        archived: Boolean = false,
        source: String? = null,
    ) = SessionSummary(
        id = id,
        title = title,
        preview = "Preview for $title",
        updatedAt = updatedAt,
        profile = profile,
        archived = archived,
        pinned = pinned,
        source = source,
    )

    private fun workSnapshot(
        profile: String = "furina",
        openSessionId: String = "ws-open-1",
        resolvedSessionId: String = "ws-resolved-2",
        voiceCallSessionId: String = "voice-job-3",
    ): BotWorkSnapshot = BotWorkSnapshot(
        profile = profile,
        policy = BotWorkPolicy.LOOKUPS.wire,
        botName = profile,
        knownSessionIds = setOf(openSessionId, resolvedSessionId),
        items = listOf(
            BotWorkItem(
                ref = "W1",
                kind = BotWorkKind.WORKSTREAM,
                status = "running",
                title = "Open task",
                sessionId = openSessionId,
            ),
            BotWorkItem(
                ref = "W2",
                kind = BotWorkKind.WORKSTREAM,
                status = "done",
                title = "Voice job",
                sessionId = voiceCallSessionId,
                fromCall = "phone",
            ),
        ),
    )

    @Test
    fun `SessionsViewModel filters workstreams reactively while keeping from_call voice jobs`() = runTest {
        val rows = listOf(
            session("chat-1", title = "Normal chat", updatedAt = 200.0),
            session("ws-open-1", title = "Open workstream", updatedAt = 500.0, pinned = true),
            session("ws-resolved-2", title = "Resolved workstream", updatedAt = 400.0),
            session("voice-job-3", title = "Voice call job", updatedAt = 300.0),
        )
        val conn = FakeConnection().apply {
            sessionsResult = rows
            saved = credentialStore.load()
        }
        val workStore = BotWorkStore()
        val vm = SessionsViewModel(conn, credentialStore, botWorkStore = workStore)
        advanceUntilIdle()

        // Before workstreams load, all 4 rows are listed.
        assertEquals(4, vm.state.value.sessions.size)
        val initialSessionsCalls = conn.sessionsCalls

        // Once workstreams land, open & resolved workstreams disappear immediately without re-fetching sessions.
        workStore.setSnapshot(workSnapshot())
        advanceUntilIdle()

        assertEquals(initialSessionsCalls, conn.sessionsCalls)
        assertEquals(listOf("chat-1", "voice-job-3"), vm.state.value.sessions.map { it.id })
        assertTrue(vm.state.value.pinned.isEmpty())
        assertTrue(vm.state.value.pinnedAll.isEmpty())
        assertEquals(listOf("chat-1", "voice-job-3"), vm.state.value.recent.map { it.id })

        // Search excludes unlisted workstreams even when query matches their titles.
        assertTrue(vm.searchSessions("workstream").isEmpty())
        assertEquals(listOf("voice-job-3"), vm.searchSessions("Voice").map { it.id })

        // Auto-resume skips newer workstreams and picks the newest eligible chat (voice-job-3 at t=300).
        assertEquals("voice-job-3", vm.autoResumeCandidate()?.id)

        // Linked/notified workstream opens skip the sessions catalog refresh.
        assertTrue(vm.isWorkstreamSession("ws-open-1"))
        assertTrue(vm.isWorkstreamSession("ws-resolved-2"))
        assertFalse(vm.isWorkstreamSession("voice-job-3"))
        assertTrue(vm.shouldSkipCatalogRefreshForOpen("ws-open-1"))
        assertTrue(vm.shouldSkipCatalogRefreshForOpen("ws-resolved-2"))
        assertFalse(vm.shouldSkipCatalogRefreshForOpen("chat-1"))
    }

    @Test
    fun `SessionManagement helpers exclude workstreams across All Profiles, widgets, search, auto-resume and open-link`() {
        val workStore = BotWorkStore().apply {
            setSnapshot(workSnapshot())
        }
        val workIds = workStore.allWorkstreamSessionIds()
        assertEquals(setOf("ws-open-1", "ws-resolved-2"), workIds)
        assertFalse("voice-job-3" in workIds)

        val rows = listOf(
            session("chat-old", title = "Older chat", updatedAt = 100.0),
            session("chat-new", title = "Newest chat", updatedAt = 250.0),
            session("ws-open-1", title = "Secret workstream", updatedAt = 900.0),
            session("ws-resolved-2", title = "Done workstream", updatedAt = 850.0),
            session("cron-1", title = "Nightly cron", updatedAt = 950.0, source = "cron"),
            session("pulse-1", title = "Pulse", updatedAt = 960.0),
            session("archived-1", title = "Archived", updatedAt = 970.0, archived = true),
            session("bot-canonical", title = "Bot Chat", updatedAt = 980.0),
        )

        // All Profiles filter
        val allProfiles = SessionManagement.filterAllProfiles(
            rows = rows,
            workstreamSessionIds = workIds,
            excludedSessionIds = setOf("bot-canonical"),
        )
        assertEquals(listOf("chat-old", "chat-new", "cron-1", "pulse-1"), allProfiles.map { it.id })

        // Home-screen widget choices
        val widgetChoices = SessionManagement.filterWidgetChoices(rows, workIds)
        assertEquals(listOf("chat-old", "chat-new", "pulse-1", "bot-canonical"), widgetChoices.map { it.id })

        // Search
        assertTrue(SessionManagement.search(rows, "workstream", workIds).isEmpty())
        assertEquals(listOf("chat-new"), SessionManagement.search(rows, "Newest", workIds).map { it.id })

        // Auto-resume newest-chat picker
        val autoResume = SessionManagement.pickAutoResumeSession(
            rows = rows,
            workstreamSessionIds = workIds,
            pulseHomeChatId = "pulse-1",
            pulseHomeProfile = "default",
            excludedSessionIds = setOf("bot-canonical"),
        )
        assertEquals("chat-new", autoResume?.id)

        // Linked / notified session catalog refresh skip
        assertFalse(
            SessionManagement.linkedSessionNeedsCatalogRefresh(
                sessionId = "ws-open-1",
                knownSessionIds = setOf("chat-new"),
                workstreamSessionIds = workIds,
            ),
        )
        assertFalse(
            SessionManagement.linkedSessionNeedsCatalogRefresh(
                sessionId = "chat-new",
                knownSessionIds = setOf("chat-new"),
                workstreamSessionIds = workIds,
            ),
        )
        assertTrue(
            SessionManagement.linkedSessionNeedsCatalogRefresh(
                sessionId = "unknown-chat-99",
                knownSessionIds = setOf("chat-new"),
                workstreamSessionIds = workIds,
            ),
        )
    }

    @Test
    fun `ProjectAcrossProfiles lanes excludes unlisted workstreams`() {
        val workIds = setOf("ws-open-1", "ws-resolved-2")
        val parts = listOf(
            ProjectProfileLanes(
                profile = "default",
                lanes = listOf(
                    ProjectSessionLane(
                        id = "lane-1",
                        title = "Repo",
                        path = "/repo",
                        sessions = listOf(
                            session("chat-1", updatedAt = 100.0, profile = "default"),
                            session("ws-open-1", updatedAt = 500.0, profile = "default"),
                        ),
                    ),
                ),
            ),
            ProjectProfileLanes(
                profile = "furina",
                lanes = listOf(
                    ProjectSessionLane(
                        id = "lane-2",
                        title = "Repo",
                        path = "/repo",
                        sessions = listOf(
                            session("ws-resolved-2", updatedAt = 600.0, profile = "furina"),
                        ),
                    ),
                ),
            ),
        )

        val lanes = ProjectAcrossProfiles.lanes(parts, workstreamSessionIds = workIds)
        assertEquals(1, lanes.size)
        assertEquals(listOf("chat-1"), lanes.single().sessions.map { it.id })
    }
}
