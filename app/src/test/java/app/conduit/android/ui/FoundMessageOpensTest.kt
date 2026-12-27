package app.conduit.android.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import app.conduit.android.ConduitApp
import app.conduit.android.FakeAesSpi
import app.conduit.android.FakeKeyStoreSpi
import app.conduit.android.data.ChatScope
import app.conduit.android.data.Credentials
import app.conduit.android.data.SavedChatSearch
import app.conduit.android.net.AuthMode
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role
import java.io.File
import java.io.IOException
import java.security.Provider
import java.security.Security
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * A message found in a saved chat, opened in the real app, whose cache is sealed. The made-up package
 * gives this class its own copy of the hooks [ConduitApp] sets, as in `ChatCategoriesSignInTest`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ConduitApp::class, qualifiers = "w400dp-h800dp", instrumentedPackages = ["app.conduit.android.foundmessagetest"])
class FoundMessageOpensTest {
    @get:Rule val compose = createComposeRule()
    private val app get() = RuntimeEnvironment.getApplication() as ConduitApp
    private val home = "https://one.example"

    @After fun tearDown() = app.appScope.cancel()

    @Test
    fun `the chat opens at the found message, not at its end`() {
        val messages = List(200) {
            val text = if (it == 90) "The made-up door code is 4812." else "Line number $it."
            ChatMessage("$it", if (it % 2 == 0) Role.User else Role.Assistant, text, timestamp = 1_000.0 + it)
        }
        assertTrue(app.chatCache.saveTranscript(home, "default", "old", messages))
        val onDisk = File(app.filesDir, "chat-cache").walkTopDown().filter { it.isFile }.joinToString { it.readText(Charsets.ISO_8859_1) }
        assertFalse("4812" in onDisk)

        val hit = SavedChatSearch.search(app.chatCache, listOf(ChatScope(home, "default")), "door code")!!.hits.single()
        val connection = FakeConnection().apply {
            saved = Credentials(home, AuthMode.Token("t"), "default")
            resumeError = IOException("offline")
        }
        val viewModel = ChatViewModel.forStored(connection, hit.sessionId, app.chatCache, profile = hit.scope.profile)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            ConduitTheme { ChatScreen(viewModel = viewModel, connection = connection, onBack = {}, openAtMessage = hit.messageId) }
        }
        repeat(20) { compose.mainClock.advanceTimeBy(100) }

        compose.onNodeWithText("The made-up door code is 4812.").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("Line number 199.").fetchSemanticsNodes().size)
    }

    companion object {
        @JvmStatic @BeforeClass fun addKeystore() {
            Security.addProvider(object : Provider("AndroidKeyStore", 1.0, "Keys in memory") {
                init { put("KeyStore.AndroidKeyStore", FakeKeyStoreSpi::class.java.name); put("KeyGenerator.AES", FakeAesSpi::class.java.name) }
            })
        }
        @JvmStatic @AfterClass fun removeKeystore() { Security.removeProvider("AndroidKeyStore") }
    }
}
