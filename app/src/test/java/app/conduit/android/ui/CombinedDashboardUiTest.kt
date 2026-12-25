package app.conduit.android.ui

import android.app.Application
import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import app.conduit.android.ConduitApp
import app.conduit.android.data.AppStrings
import app.conduit.android.data.BotWorkApi
import app.conduit.android.data.BotWorkStore
import app.conduit.android.data.BotWorkTransport
import app.conduit.android.data.CombinedDashboard
import app.conduit.android.data.Connection
import app.conduit.android.data.DashboardMark
import app.conduit.android.data.DashboardRegistry
import app.conduit.android.data.GroupsApi
import app.conduit.android.data.InMemoryRegistryStorage
import app.conduit.android.data.KeptCredentialStore
import app.conduit.android.data.KeptDashboard
import app.conduit.android.data.NotifierPluginCapabilities
import app.conduit.android.launch.BotLinkBus
import app.conduit.android.launch.ConduitBotLink
import app.conduit.android.launch.ConduitSessionLink
import app.conduit.android.launch.PendingLink
import app.conduit.android.launch.SessionLinkBus
import app.conduit.android.net.SocketState
import app.conduit.android.proto.BotProfile
import app.conduit.android.proto.BotRosterSnapshot
import app.conduit.android.push.InMemoryPushStore
import app.conduit.android.push.MessagingToken
import app.conduit.android.push.PushService
import app.conduit.android.push.RelayClient
import app.conduit.android.push.VisibleChat
import app.conduit.android.ui.cards.replyContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** What a screen of another combined dashboard (#420) does on that dashboard, not on the one on screen. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h1200dp")
class CombinedDashboardUiTest {
    @get:Rule val compose = createComposeRule()

    private val scope = CoroutineScope(Dispatchers.Default)

    /** What the other dashboard's Hermes lists as atlas's work. */
    private var work = """{"ok":true,"policy":"lookups","work":[]}"""
    private val farWork = BotWorkStore(BotWorkApi(BotWorkTransport { _, _, _, _, _, _ -> Json.parseToJsonElement(work) as JsonObject }))
    private val kept = KeptCredentialStore(DashboardRegistry(InMemoryRegistryStorage()), "work").let { store ->
        KeptDashboard("work", "https://work.example", Connection(store, OkHttpClient(), scope), farWork, store, scope)
    }

    @Before fun setUp() {
        AppStrings.resolver = null
    }

    @After fun tearDown() {
        SessionLinkBus.consume()
        BotLinkBus.consume()
        VisibleChat.clearRoom("r1")
        scope.cancel()
    }

    private fun tapLinks(far: KeptDashboard?): List<String> {
        val left = mutableListOf<String>()
        val uris = object : UriHandler {
            override fun openUri(uri: String) { left += uri }
        }
        compose.setContent {
            CompositionLocalProvider(LocalUriHandler provides uris, LocalFarDashboard provides far) {
                MarkdownContent("[chat](conduit://session/abc?profile=atlas)\n\n[bot](conduit://bot/atlas)\n\n[web](https://example.com)")
            }
        }
        for (link in listOf("chat", "bot", "web")) {
            compose.onNodeWithText(link).performTouchInput { down(centerLeft.copy(x = 1f)); up() }
            // A tap waits a moment for a second one.
            compose.mainClock.advanceTimeBy(1_000)
            compose.waitForIdle()
        }
        return left
    }

    @Test fun `a chat or bot link in another dashboard's chat names that dashboard`() {
        val left = tapLinks(kept)
        assertEquals(PendingLink(ConduitSessionLink("abc", "atlas"), "work"), SessionLinkBus.pending.value)
        assertEquals(PendingLink(ConduitBotLink("atlas"), "work"), BotLinkBus.pending.value)
        assertEquals(listOf("https://example.com"), left)
    }

    @Test fun `links on the dashboard on screen go the way they did`() {
        assertEquals(listOf("conduit://session/abc?profile=atlas", "conduit://bot/atlas", "https://example.com"), tapLinks(null))
    }

    @Test fun `a room open on another dashboard hides only that dashboard's notifications`() {
        val push = PushService(
            store = InMemoryPushStore(),
            relay = RelayClient(OkHttpClient()),
            tokens = object : MessagingToken {
                override suspend fun token() = ""
                override suspend fun delete() = Unit
            },
            dashboard = { _, _, _, _, _ -> JsonObject(emptyMap()) },
            deviceName = "Pixel Test",
            baseUrl = { "https://home.example" },
        )
        val link = object : ConduitConnection by FakeConnection() {
            override fun groupsApi() = rooms()
        }
        compose.setContent {
            val host: Context = LocalContext.current
            CompositionLocalProvider(LocalContext provides withPush(host, push), LocalFarDashboard provides kept) {
                GroupChatsScreen(link, onBack = {}, initialRoomId = "r1")
            }
        }
        compose.waitForIdle()
        fun shown(url: String) = VisibleChat.matches(null, null, null, roomId = "r1", dashboardId = push.dashboardIdOf(url))
        assertTrue(shown("https://work.example"))
        assertFalse(shown("https://home.example"))
        assertFalse(shown("https://third.example"))
    }

    private fun withPush(host: Context, push: PushService): Context = replyContext(host).also {
        ConduitApp::class.java.getDeclaredField("pushService").apply { isAccessible = true }.set(it.applicationContext, push)
    }

    private fun rooms() = GroupsApi { method, _ ->
        val room = """{"room_id":"r1","name":"Crew","updated_at":2.0,"members":[]}"""
        Json.parseToJsonElement(
            when (method) {
                "groups.capabilities" -> """{"protocol_version":2,"driver":true,"methods":["groups.list","groups.create",
                    "groups.state","groups.send","groups.log","groups.disband"]}"""
                "groups.list" -> """{"rooms":[$room]}"""
                "groups.state" -> """{"room":$room}"""
                else -> """{"events":[],"latest_seq":0,"has_more":false}"""
            },
        )
    }

    private val listRow = hasText("Atlas") and SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick)

    /** Bots Home with atlas on the other dashboard alone. */
    private fun showBots(onOpenRoom: (String) -> Unit = {}, onOpenFarRoom: (String, String) -> Unit = { _, _ -> }) {
        val here = FakeConnection().apply { botRosterResult = BotRosterSnapshot(emptyList()) }
        val there = FakeConnection().apply {
            state.value = SocketState.Open
            botRosterResult = BotRosterSnapshot(listOf(BotProfile("atlas")))
            pluginCapabilities.value = NotifierPluginCapabilities.reported(setOf(NotifierPluginCapabilities.CAPABILITY_BOT_WORKSTREAMS))
        }
        val farLink = object : ConduitConnection by there {
            override fun groupsApi() = rooms()
        }
        val group = listOf(
            CombinedDashboard(DashboardMark("home", "Home", "H", 0), here),
            CombinedDashboard(DashboardMark("work", "Work", "W", 1), farLink, kept),
        )
        val viewModel = BotsViewModel(here, group = MutableStateFlow(group), botsOf = { BotsViewModel(there) })
        compose.setContent {
            MaterialTheme {
                BotsScreen(
                    viewModel, onOpenChat = { _, _ -> }, connection = here, botWorkStore = BotWorkStore(), group = group,
                    onOpenRoom = onOpenRoom, onOpenFarRoom = onOpenFarRoom,
                )
            }
        }
        compose.waitUntil(5_000) { compose.onAllNodes(hasContentDescription("Open Atlas") or listRow).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun `another dashboard's bot shows the check when its work gets ready`() {
        fun ready(count: Int) = """{"ok":true,"policy":"lookups","counts":{"ready":$count},"work":[]}"""
        work = ready(0)
        runBlocking { farWork.refresh("atlas") }
        showBots()
        compose.mainClock.autoAdvance = false
        work = ready(1)
        runBlocking { farWork.refresh("atlas") }
        compose.mainClock.advanceTimeBy(200)
        assertTrue(
            compose.onAllNodes(hasContentDescription("Ready"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty(),
        )
    }

    @Test fun `an open menu in the list drops Work when it turns out to be off`() {
        RuntimeEnvironment.getApplication().getSharedPreferences("conduit_device", Context.MODE_PRIVATE)
            .edit().putString("conduit.botsHome.layout", BotsLayout.List.name).commit()
        showBots()
        compose.onNode(listRow).performSemanticsAction(SemanticsActions.OnLongClick)
        val item = hasText("Work") and hasAnyAncestor(isPopup())
        compose.onNode(item).assertExists()
        work = """{"ok":true,"policy":"off","work":[]}"""
        runBlocking { farWork.refresh("atlas") }
        compose.waitForIdle()
        compose.onNode(item).assertDoesNotExist()
    }

    @Config(fontScale = 1.8f)
    @Test fun `at large text a waiting bot's count and dashboard go below its name`() {
        compose.setContent { MaterialTheme { WaitingBotRow("Atlas", 2, DashboardMark("work", "Work", "W", 1)) {} } }
        fun bounds(text: String) = compose.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue(bounds("2 waiting").top >= bounds("Atlas").bottom)
    }

    @Test fun `another dashboard's work opens its group room there`() {
        work = """{"ok":true,"policy":"lookups","work":[
            {"ref":"W1","kind":"workstream","status":"stopped","title":"Login bug","room":"r1"}]}"""
        runBlocking { farWork.refresh("atlas") }
        val here = mutableListOf<String>()
        val there = mutableListOf<Pair<String, String>>()
        showBots(onOpenRoom = { here += it }, onOpenFarRoom = { dashboard, room -> there += dashboard to room })
        compose.onNodeWithContentDescription("Open Atlas").performTouchInput { longClick() }
        compose.onNode(hasText("Work") and hasAnyAncestor(isPopup())).performClick()
        // The overview is a window of its own, the one with a Close button.
        val row = hasText("Login bug", substring = true) and hasAnyAncestor(hasAnyDescendant(hasContentDescription("Close")))
        compose.waitUntil(5_000) { compose.onAllNodes(row).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(row).performSemanticsAction(SemanticsActions.OnClick)
        compose.waitUntil(5_000) { compose.onAllNodes(hasText("Open the group chat")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Open the group chat").performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
        assertEquals(listOf("work" to "r1"), there)
        assertEquals(emptyList<String>(), here)
    }
}
