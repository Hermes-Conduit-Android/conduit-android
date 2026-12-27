package app.conduit.android.ui

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.dp
import app.conduit.android.data.AppStrings
import app.conduit.android.data.BotWorkStore
import app.conduit.android.data.CombinedDashboard
import app.conduit.android.data.Connection
import app.conduit.android.data.DashboardMark
import app.conduit.android.data.DashboardRegistry
import app.conduit.android.data.InMemoryRegistryStorage
import app.conduit.android.data.KeptCredentialStore
import app.conduit.android.data.KeptDashboard
import app.conduit.android.net.RpcError
import app.conduit.android.proto.BotChatLookupRow
import app.conduit.android.proto.BotProfile
import app.conduit.android.proto.BotRosterSnapshot
import app.conduit.android.proto.SessionSummary
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** With one bot showing, Bots Home lists a few of its chats to pick up again (issue #436). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h1200dp")
class BotsHomeChatsUiTest {
    @get:Rule val compose = createComposeRule()

    private val opened = mutableListOf<Pair<String, String?>>()
    private var showedAll = 0
    private var refreshed = 0

    @Before fun setUp() {
        AppStrings.resolver = null
    }

    private fun chat(id: String, title: String, profile: String? = "atlas") =
        SessionSummary(id, title, preview = "About $title", updatedAt = null, profile = profile, archived = false)

    private val garden = SessionsUiState(
        currentProfile = "atlas",
        homeChats = listOf(chat("c1", "Garden plans"), chat("c2", "Book club")),
    )

    private fun show(chats: SessionsUiState, vararg bots: BotProfile = arrayOf(BotProfile("atlas"))) {
        val connection = FakeConnection().apply { botRosterResult = BotRosterSnapshot(bots.toList()) }
        show(chats, connection, BotsViewModel(connection))
    }

    private fun show(chats: SessionsUiState, connection: FakeConnection, viewModel: BotsViewModel) {
        compose.setContent {
            MaterialTheme {
                BotsScreen(
                    viewModel,
                    onOpenChat = { id, profile -> opened += id to profile },
                    connection = connection,
                    chats = chats,
                    onShowAllChats = { showedAll++ },
                    onRefreshChats = { refreshed++ },
                )
            }
        }
    }

    private fun bounds(text: String) = compose.onNodeWithText(text, useUnmergedTree = true).getUnclippedBoundsInRoot()

    @Test fun `a tap opens the chat and Show All opens Chats`() {
        show(garden, BotProfile("atlas"), BotProfile("mira", isHiddenByMeta = true))
        compose.onNodeWithText("About Garden plans", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Book club", useUnmergedTree = true).performClick()
        assertEquals(listOf<Pair<String, String?>>("c2" to "atlas"), opened)

        compose.onNodeWithText("Show All").assertHeightIsAtLeast(44.dp).performClick()
        assertEquals(1, showedAll)
    }

    @Test fun `a pinned chat keeps its Done mark`() {
        show(garden.copy(pinnedIds = listOf("c1"), doneIds = setOf("c1")))
        compose.onNodeWithContentDescription("Pinned", useUnmergedTree = true).assertExists()
        compose.onNodeWithContentDescription("Done", useUnmergedTree = true).assertExists()
    }

    @Test fun `a pull to refresh reads the chats again`() {
        show(garden)
        compose.onNodeWithText("Garden plans", useUnmergedTree = true).performTouchInput { swipeDown(endY = 600f) }
        compose.waitForIdle()
        assertEquals(1, refreshed)
    }

    @Test fun `no chats leave no empty section`() {
        show(garden.copy(homeChats = emptyList()))
        compose.onNodeWithText("Ask Atlas…", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Chats").assertDoesNotExist()
    }

    @Test fun `another profile's chats stay off this bot's page, even while Chats switches to it`() {
        show(garden.copy(homeChats = listOf(chat("c1", "Garden plans", profile = "mira"))))
        compose.onNodeWithText("Ask Atlas…", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Garden plans").assertDoesNotExist()
    }

    @Test fun `a lone bot of another combined dashboard shows none of this one's chats`() {
        val here = FakeConnection().apply { botRosterResult = BotRosterSnapshot(emptyList()) }
        val there = FakeConnection().apply { botRosterResult = BotRosterSnapshot(listOf(BotProfile("atlas"))) }
        val scope = CoroutineScope(Dispatchers.Default)
        val store = KeptCredentialStore(DashboardRegistry(InMemoryRegistryStorage()), "work")
        val kept = KeptDashboard("work", "https://work.example", Connection(store, OkHttpClient(), scope), BotWorkStore(), store, scope)
        val group = listOf(
            CombinedDashboard(DashboardMark("home", "Home", "H", 0), here),
            CombinedDashboard(DashboardMark("work", "Work", "W", 1), there, kept),
        )
        try {
            show(garden, here, BotsViewModel(here, group = MutableStateFlow(group), botsOf = { BotsViewModel(there) }))
            compose.onNodeWithText("Ask Atlas…", useUnmergedTree = true).assertExists()
            compose.onNodeWithText("Garden plans").assertDoesNotExist()
        } finally {
            scope.cancel()
        }
    }

    @Test fun `another dashboard's bots show where the one on screen has no Bot Mode`() {
        val here = FakeConnection().apply { botRosterError = RpcError(-32601, "no such method", null) }
        val there = FakeConnection().apply {
            botRosterResult = BotRosterSnapshot(listOf(BotProfile("atlas")))
            botChatRows = listOf(BotChatLookupRow("s1", title = "Bot Chat"))
        }
        val scope = CoroutineScope(Dispatchers.Default)
        val store = KeptCredentialStore(DashboardRegistry(InMemoryRegistryStorage()), "work")
        val kept = KeptDashboard("work", "https://work.example", Connection(store, OkHttpClient(), scope), BotWorkStore(), store, scope)
        val group = listOf(
            CombinedDashboard(DashboardMark("home", "Home", "H", 0), here),
            CombinedDashboard(DashboardMark("work", "Work", "W", 1), there, kept),
        )
        val sent = mutableListOf<String>()
        val far = mutableListOf<String>()
        try {
            val viewModel = BotsViewModel(
                here, group = MutableStateFlow(group),
                botsOf = { BotsViewModel(there, sendToChat = { chat, text -> sent += "$chat: $text" }) },
            )
            compose.setContent {
                MaterialTheme {
                    BotsScreen(
                        viewModel, onOpenChat = { id, _ -> opened += id to null }, connection = here, group = group,
                        onOpenFarChat = { dashboard, id, profile -> far += "$dashboard $id $profile" },
                    )
                }
            }
            compose.onNodeWithText("Bot Mode unavailable").assertDoesNotExist()
            compose.onNode(hasSetTextAction()).performTextInput("Move dinner")
            compose.onNodeWithContentDescription("Send", useUnmergedTree = true).performClick()
            compose.waitForIdle()
            assertEquals(listOf("work s1 atlas"), far)
            assertEquals(listOf("s1: Move dinner"), sent)
            assertTrue(opened.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test fun `an older host's rows name no profile and count as the listed one's`() {
        show(garden.copy(homeChats = listOf(chat("c1", "Garden plans", profile = null))))
        compose.onNodeWithText("Garden plans", useUnmergedTree = true).assertExists()
    }

    @Test fun `two bots keep their page`() {
        show(garden, BotProfile("atlas"), BotProfile("mira"))
        compose.onNodeWithText("Mira", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Garden plans").assertDoesNotExist()
    }

    @Test fun `a phone lists them under the Ask field`() {
        show(garden)
        assertTrue(bounds("Garden plans").top > bounds("Ask Atlas…").bottom)
    }

    @Config(qualifiers = "w673dp-h841dp")
    @Test fun `an unfolded phone lists them beside the bot`() {
        // A word too long for its column doesn't push the chats back under the bot.
        show(garden.copy(homeChats = garden.homeChats + chat("c3", "a".repeat(200))))
        assertTrue(bounds("Garden plans").left > bounds("Ask Atlas…").right)
        assertTrue(bounds("Garden plans").top < bounds("Ask Atlas…").bottom)
    }

    @Config(qualifiers = "w673dp-h841dp", fontScale = 1.5f)
    @Test fun `large text keeps one column`() {
        show(garden)
        assertTrue(bounds("Garden plans").top > bounds("Ask Atlas…").bottom)
    }
}
