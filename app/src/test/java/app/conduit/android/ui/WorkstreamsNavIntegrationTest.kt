package app.conduit.android.ui

import app.conduit.android.data.AppLock
import app.conduit.android.data.BotEditorDraft
import app.conduit.android.data.BotWorkApi
import app.conduit.android.data.BotWorkItem
import app.conduit.android.data.BotWorkKind
import app.conduit.android.data.BotWorkPolicy
import app.conduit.android.data.BotWorkSnapshot
import app.conduit.android.data.BotWorkStore
import app.conduit.android.data.BotWorkTransport
import app.conduit.android.data.Credentials
import app.conduit.android.data.InMemoryCredentialStore
import app.conduit.android.net.SocketState
import app.conduit.android.proto.BotCategoryTag
import app.conduit.android.proto.BotChatLookupRow
import app.conduit.android.proto.BotMode
import app.conduit.android.proto.BotProfile
import app.conduit.android.proto.BotRosterSnapshot
import app.conduit.android.proto.ProjectSessionDetail
import app.conduit.android.proto.ProjectSessionLane
import app.conduit.android.proto.ProjectSummary
import app.conduit.android.proto.SessionSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkstreamsNavIntegrationTest {

    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    // --- BotChatOpensWithWork 15s TTL ---

    @Test
    fun `BotChatOpensWithWork stays fresh within 15s TTL and expires at 15s`() {
        val pending = BotChatOpensWithWork(profile = "furina", atMs = 10_000L)

        assertTrue(pending.isFresh(10_000L))
        assertTrue(pending.isFresh(24_999L))
        assertFalse(pending.isFresh(25_000L))
        assertFalse(pending.isFresh(30_000L))
        assertFalse(pending.isFresh(9_999L))
    }

    @Test
    fun `BotChatOpensWithWork matches profile case-insensitively and consumes on match`() {
        val pending = BotChatOpensWithWork(profile = "Furina", atMs = 1_000L)

        val (openOther, kept) = BotChatOpensWithWork.consumeIfMatching(pending, "nahida", nowMs = 5_000L)
        assertFalse(openOther)
        assertEquals(pending, kept)

        val (openMatch, cleared) = BotChatOpensWithWork.consumeIfMatching(kept, "furina", nowMs = 10_000L)
        assertTrue(openMatch)
        assertNull(cleared)

        val (openExpired, clearedExpired) = BotChatOpensWithWork.consumeIfMatching(pending, "furina", nowMs = 16_000L)
        assertFalse(openExpired)
        assertNull(clearedExpired)
    }

    // --- conduit://bot/<profile> resolution ---

    @Test
    fun `matchLinkedBot prefers exact name, then case-insensitive, then unique previous name`() {
        val furina = BotProfile(name = "furina", previousNames = listOf("focalors"))
        val nahida = BotProfile(name = "Nahida", previousNames = listOf("kusanali", "shared-old"))
        val raiden = BotProfile(name = "raiden", previousNames = listOf("shared-old"))
        val roster = listOf(furina, nahida, raiden)

        assertEquals(furina, matchLinkedBot("furina", roster))
        assertEquals(nahida, matchLinkedBot("nahida", roster))
        assertEquals(furina, matchLinkedBot("FOCALORS", roster))
        assertNull(matchLinkedBot("shared-old", roster))
        assertNull(matchLinkedBot("unknown", roster))
    }

    @Test
    fun `resolveLinkedBotChat opens matched bot's canonical chat`() = runBlocking {
        val conn = FakeConnection().apply {
            botRosterResult = BotRosterSnapshot(
                bots = listOf(BotProfile(name = "furina", previousNames = listOf("focalors"))),
            )
            botChatRows = listOf(
                BotChatLookupRow(id = "botchat-furina", title = BotMode.CANONICAL_CHAT_TITLE),
            )
        }

        val resolved = resolveLinkedBotChat(conn, "focalors")
        assertEquals("botchat-furina" to "furina", resolved)
        assertEquals(listOf("furina"), conn.botChatFindCalls)
    }

    // --- ProjectsViewModel workstream lane filtering ---

    @Test
    fun `ProjectsViewModel excludes bot workstreams from project lanes while keeping voice call jobs`() = runBlocking {
        val transport = BotWorkTransport { _, _, _, _, _, _ ->
            Json.parseToJsonElement(
                """
                {
                  "ok": true,
                  "policy": "lookups",
                  "bot": "Furina",
                  "workstream_sessions": ["ws-hidden-1"],
                  "work": [
                    {
                      "ref": "W1",
                      "kind": "workstream",
                      "status": "running",
                      "title": "Background task",
                      "session_id": "ws-hidden-1"
                    },
                    {
                      "ref": "W2",
                      "kind": "workstream",
                      "status": "done",
                      "title": "Voice job",
                      "session_id": "voice-job-1",
                      "from_call": "phone"
                    }
                  ]
                }
                """.trimIndent(),
            ) as JsonObject
        }
        val workStore = BotWorkStore(api = { BotWorkApi(transport) })
        workStore.refresh("furina")

        val project = ProjectSummary(id = "proj-1", title = "Conduit", listedProfile = "furina")
        val conn = FakeConnection().apply {
            saved = Credentials(baseUrl = "https://example.test", mode = null, profile = "furina")
            profilesResult = listOf("furina")
            projectSessionsResult = ProjectSessionDetail(
                id = "proj-1",
                title = "Conduit",
                lanes = listOf(
                    ProjectSessionLane(
                        id = "lane-1",
                        title = "repo",
                        path = "/repo",
                        sessions = listOf(
                            SessionSummary(id = "normal-chat", title = "Normal", preview = null, updatedAt = 3.0, profile = "furina", archived = false),
                            SessionSummary(id = "ws-hidden-1", title = "Hidden WS", preview = null, updatedAt = 2.0, profile = "furina", archived = false),
                            SessionSummary(id = "voice-job-1", title = "Voice Job", preview = null, updatedAt = 1.0, profile = "furina", archived = false),
                        ),
                    ),
                ),
            )
        }

        val vm = ProjectsViewModel(
            connection = conn,
            credentialStore = InMemoryCredentialStore(),
            botWorkStore = workStore,
        )
        val page = vm.loadPage(project)
        val sessionIds = page.lanes().flatMap { lane -> lane.sessions.map { it.id } }

        assertEquals(listOf("normal-chat", "voice-job-1"), sessionIds)
    }

    @Test
    fun `ProjectsViewModel reactively drops workstreams loaded after opening a project page`() = runTest(dispatcher) {
        val workStore = BotWorkStore()
        val project = ProjectSummary(id = "proj-1", title = "Conduit", listedProfile = "furina")
        val conn = FakeConnection().apply {
            saved = Credentials(baseUrl = "https://example.test", mode = null, profile = "furina")
            profilesResult = listOf("furina")
            projectSessionsResult = ProjectSessionDetail(
                id = "proj-1",
                title = "Conduit",
                lanes = listOf(
                    ProjectSessionLane(
                        id = "lane-1",
                        title = "repo",
                        path = "/repo",
                        sessions = listOf(
                            SessionSummary(id = "normal-chat", title = "Normal", preview = null, updatedAt = 3.0, profile = "furina", archived = false),
                            SessionSummary(id = "ws-late-1", title = "Late WS", preview = null, updatedAt = 2.0, profile = "furina", archived = false),
                        ),
                    ),
                ),
            )
        }

        val vm = ProjectsViewModel(
            connection = conn,
            credentialStore = InMemoryCredentialStore(),
            botWorkStore = workStore,
        )
        advanceUntilIdle()

        // Project page opened before BotWorkStore has loaded any snapshots.
        val openedPage = vm.loadPage(project)
        assertEquals(
            listOf("normal-chat", "ws-late-1"),
            openedPage.copy(workstreamSessionIds = vm.state.value.workstreamSessionIds)
                .lanes()
                .flatMap { it.sessions.map { s -> s.id } },
        )

        // Workstream snapshot arrives later -> ProjectsViewModel observes state reactively.
        workStore.setSnapshot(
            BotWorkSnapshot(
                profile = "furina",
                policy = BotWorkPolicy.LOOKUPS.wire,
                knownSessionIds = setOf("ws-late-1"),
                items = listOf(
                    BotWorkItem(ref = "W1", kind = BotWorkKind.WORKSTREAM, status = "running", sessionId = "ws-late-1"),
                ),
            ),
        )
        advanceUntilIdle()

        assertTrue("ws-late-1" in vm.state.value.workstreamSessionIds)
        assertEquals(
            listOf("normal-chat"),
            openedPage.copy(workstreamSessionIds = vm.state.value.workstreamSessionIds)
                .lanes()
                .flatMap { it.sessions.map { s -> s.id } },
        )
    }

    // --- Workstream back navigation decision (no back-stack loop) ---

    @Test
    fun `resolveWorkstreamBackAction pops when Bot Chat is below and replaces otherwise`() {
        // Opened from Bot Chat -> previous back-stack entry is the Bot Chat -> pop cleanly.
        assertEquals(
            WorkstreamBackAction.Pop,
            resolveWorkstreamBackAction(
                targetProfile = "furina",
                botChatId = "botchat-1",
                previousRoute = ChatStoredRoute.PATTERN,
                previousStored = "botchat-1",
                previousProfile = "Furina",
            ),
        )
        assertEquals(
            WorkstreamBackAction.Pop,
            resolveWorkstreamBackAction(
                targetProfile = "furina",
                botChatId = "botchat-1",
                previousRoute = ChatStoredRoute.PATTERN,
                previousStored = "botchat-1",
                previousProfile = null,
            ),
        )

        // Opened from BotOverviewSheet, Needs You, or Push -> previous entry is Sessions -> replace!
        assertEquals(
            WorkstreamBackAction.ReplaceWithBotChat(ChatStoredRoute.build("botchat-1", "furina")),
            resolveWorkstreamBackAction(
                targetProfile = "furina",
                botChatId = "botchat-1",
                previousRoute = "sessions",
                previousStored = null,
                previousProfile = null,
            ),
        )

        // Opened on top of a different chat -> replace so backing out of Bot Chat never re-enters workstream.
        assertEquals(
            WorkstreamBackAction.ReplaceWithBotChat(ChatStoredRoute.build("botchat-1", "furina")),
            resolveWorkstreamBackAction(
                targetProfile = "furina",
                botChatId = "botchat-1",
                previousRoute = ChatStoredRoute.PATTERN,
                previousStored = "other-chat",
                previousProfile = "furina",
            ),
        )

        // Unresolvable Bot Chat or blank profile -> fall back to plain pop.
        assertEquals(
            WorkstreamBackAction.Pop,
            resolveWorkstreamBackAction(
                targetProfile = "furina",
                botChatId = null,
                previousRoute = "sessions",
                previousStored = null,
                previousProfile = null,
            ),
        )
        assertEquals(
            WorkstreamBackAction.Pop,
            resolveWorkstreamBackAction(
                targetProfile = "  ",
                botChatId = "botchat-1",
                previousRoute = "sessions",
                previousStored = null,
                previousProfile = null,
            ),
        )
    }

    // --- BotEditorDraft late-arriving bot seeding ---

    @Test
    fun `seedBotEditorDraftIfNeeded seeds late-arriving bot metadata without clobbering later edits`() {
        val initial = BotEditorDraft()

        // First composition while roster is still loading (bot == null).
        val (stillEmpty, seeded0) = seedBotEditorDraftIfNeeded(initial, bot = null, seededBotName = null)
        assertEquals(initial, stillEmpty)
        assertNull(seeded0)

        // Roster loads -> bot arrives with title, description, color, face, and category.
        val furina = BotProfile(
            name = "furina",
            botTitle = "Furina",
            profileDescription = "Hydro Archon",
            appearanceColor = "#3B82F6",
            starterFace = 4,
            category = BotCategoryTag(id = "work", name = "Work"),
        )
        val (seededDraft, seeded1) = seedBotEditorDraftIfNeeded(stillEmpty, bot = furina, seededBotName = seeded0)
        assertEquals("furina", seeded1)
        assertEquals("Furina", seededDraft.name)
        assertEquals("Hydro Archon", seededDraft.description)
        assertEquals("#3B82F6", seededDraft.color)
        assertEquals(4, seededDraft.face)
        assertEquals("Work", seededDraft.category)

        // User edits name and clears category -> subsequent re-composition / detail reload must NOT re-seed.
        val userEdited = seededDraft.copy(name = "Lady Furina", category = null, color = "#FF0000")
        val (afterEdit, seeded2) = seedBotEditorDraftIfNeeded(userEdited, bot = furina, seededBotName = seeded1)
        assertEquals(userEdited, afterEdit)
        assertEquals("furina", seeded2)
    }

    @Test
    fun botLinkWaitsForTheSocketAndTimesOutWhenOffline() = runTest {
        val conn = FakeConnection().apply {
            state.value = SocketState.Connecting
            botRosterResult = BotRosterSnapshot(bots = listOf(BotProfile(name = "garden")))
            botChatRows = listOf(BotChatLookupRow(id = "plants", title = BotMode.CANONICAL_CHAT_TITLE))
        }
        val chat = async { resolveLinkedBotChat(conn, "garden") { true } }
        runCurrent()
        assertFalse(chat.isCompleted)
        assertTrue(conn.botChatFindCalls.isEmpty())
        conn.state.value = SocketState.Open
        assertEquals("plants" to "garden", chat.await())
        conn.state.value = SocketState.Closed
        assertNull(resolveLinkedBotChat(conn, "garden") { true })
        assertEquals(15_000L, testScheduler.currentTime)
    }

    @Test
    fun botLinkMakesNoChatOnADashboardSwitchedToMeanwhile() = runTest {
        val conn = FakeConnection().apply {
            state.value = SocketState.Open
            botRosterResult = BotRosterSnapshot(bots = listOf(BotProfile(name = "garden")))
            botChatRows = emptyList()
        }
        assertNull(resolveLinkedBotChat(conn, "garden") { conn.botChatFindCalls.isEmpty() })
        assertEquals(1, conn.botChatFindCalls.size)
        assertTrue(conn.botChatCreateCalls.isEmpty())
    }

    @Test
    fun widgetPageWaitsForOpenAndChecksTheDashboardAfterTheWait() = runTest {
        val conn = FakeConnection().apply { state.value = SocketState.Connecting }
        var active = "garden"
        val ready = async { awaitLinkedDashboard(conn) { active == "garden" } }
        runCurrent()
        assertFalse(ready.isCompleted)
        active = "other"
        conn.state.value = SocketState.Open
        assertFalse(ready.await())
        assertTrue(awaitLinkedDashboard(conn) { active == "other" })
    }

    @Test
    fun widgetChatReportsSignOutAndCallsAndWaitsForUnlock() {
        val lock = AppLock()
        val saved = Credentials("https://example.test", app.conduit.android.net.AuthMode.Token("test"), requireBiometric = true)
        assertEquals("Sign in to this widget's dashboard", widgetOpenError(null, false, lock))
        assertEquals("Finish the call before opening this widget", widgetOpenError(saved, true, lock))
        assertNull(widgetOpenError(saved, false, lock))
        assertTrue(lock.locked.value)
        lock.unlocked()
        assertNull(widgetOpenError(saved, false, lock))
        assertFalse(lock.locked.value)
    }
}
