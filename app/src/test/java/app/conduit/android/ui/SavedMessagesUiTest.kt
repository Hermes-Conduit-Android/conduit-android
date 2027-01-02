package app.conduit.android.ui

import android.app.Application
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.conduit.android.data.AppStrings
import app.conduit.android.data.ChatCache
import app.conduit.android.data.ChatScope
import app.conduit.android.data.OfflineBot
import app.conduit.android.data.OfflineChatKeeper
import app.conduit.android.data.OfflineChats
import app.conduit.android.data.SavedChatHit
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Search in saved messages, the chat it opens, and Settings > Offline chats. Every code here is made up. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w400dp-h1200dp")
class SavedMessagesUiTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val folder = TemporaryFolder()
    private val home = "https://one.example"
    private val cache by lazy { ChatCache(File(folder.root, "chat-cache")) }
    private val scope = CoroutineScope(Dispatchers.Default)

    @Before fun setUp() { AppStrings.resolver = null }
    @After fun tearDown() { scope.cancel() }

    private fun save(messages: List<ChatMessage>) = cache.saveTranscript(home, "default", "old", messages)
    private fun shows(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()

    private fun search(query: String, opened: (SavedChatHit) -> Unit = {}) {
        compose.setContent {
            ConduitTheme {
                val results by savedMessages(cache, listOf(ChatScope(home, "default")), query)
                LazyColumn(contentPadding = PaddingValues()) {
                    results?.let { savedMessageItems(SavedSearch(it, { "Hermes" }, opened)) }
                }
            }
        }
    }

    @Test
    fun `a match shows its line, who said it and how old the copy is, and opens`() {
        save(listOf(ChatMessage("7", Role.User, "The door code is 4812", timestamp = 1_700_000_000.0)))
        var opened: SavedChatHit? = null
        search("door") { opened = it }
        compose.waitUntil(5_000) { shows("The door code is 4812") }
        compose.onNodeWithText("Saved chats searched: 1. Last saved: just now.").assertIsDisplayed()
        compose.onNodeWithText("You · Hermes · Saved just now").assertIsDisplayed()
        compose.onNodeWithText("The door code is 4812").performClick()
        assertEquals("old" to "7", opened!!.sessionId to opened!!.messageId)
    }

    @Test
    fun `no match says nothing was found on this phone`() {
        save(listOf(ChatMessage("7", Role.User, "The door code is 4812", timestamp = 1.0)))
        search("garage")
        compose.waitUntil(5_000) { shows("Nothing found on this phone") }
        compose.onNodeWithText("Saved chats searched: 1.", substring = true).assertIsDisplayed()
    }

    @Test
    fun `with no saved chats the search says so`() {
        search("garage")
        compose.waitUntil(5_000) { shows("No chats are saved on this phone yet.") }
    }

    @Test
    fun `a found message is handed to its own chat, once`() {
        ChatMessageHandoff.put("old", "7")
        assertEquals("7", ChatMessageHandoff.take("old"))
        assertNull(ChatMessageHandoff.take("old"))
        ChatMessageHandoff.put("old", "7")
        assertNull(ChatMessageHandoff.take("another"))
        assertNull(ChatMessageHandoff.take("old"))
    }

    @Test
    fun `every bot starts off, and turning one on keeps group chats out`() {
        val keeper = OfflineChatKeeper(cache, scope, { null }, { null }, { false }) // signed out, so nothing is fetched
        compose.setContent {
            ConduitTheme { OfflineChatsScreen(home, listOf("default" to "Hermes", "atlas" to "Atlas"), cache, keeper, onBack = {}) }
        }
        compose.waitUntil(5_000) { shows("Atlas") }
        assertEquals(2, compose.onAllNodesWithText("Off").fetchSemanticsNodes().size)
        assertEquals(false, shows("Include group chats"))

        compose.onNodeWithText("Atlas").performClick()
        compose.onNodeWithText("Last 30 days").performClick()

        compose.waitUntil(5_000) { cache.offlineChats(home).bots.isNotEmpty() }
        assertEquals(OfflineChats(wifiOnly = true, bots = mapOf("atlas" to OfflineBot(30, groupChats = false))), cache.offlineChats(home))
        compose.onNodeWithContentDescription("Toggle Include group chats").assertIsOff()
    }

    @Test
    fun `what was found for other words never shows under new ones`() {
        save(listOf(ChatMessage("7", Role.User, "The door code is 4812", timestamp = 1.0)))
        var query by mutableStateOf("door")
        val drawn = mutableListOf<Pair<String, Int?>>()
        compose.setContent {
            ConduitTheme {
                val results by savedMessages(cache, listOf(ChatScope(home, "default")), query)
                drawn += query to results?.hits?.size
                LazyColumn(contentPadding = PaddingValues()) { savedMessageItems(SavedSearch(results, { "Hermes" }, {})) }
            }
        }
        compose.waitUntil(5_000) { shows("The door code is 4812") }
        compose.runOnUiThread { query = "garage" }
        compose.waitUntil(5_000) { shows("Nothing found on this phone") }
        assertEquals(listOf("door" to null, "door" to 1, "garage" to null, "garage" to 0), drawn.distinct())
        assertEquals(false, shows("The door code is 4812"))
    }
}
