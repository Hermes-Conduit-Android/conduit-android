package app.conduit.android.ui

import android.app.Application
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeRight
import app.conduit.android.data.HermesInboxItem
import app.conduit.android.data.HermesInboxListResponse
import app.conduit.android.data.HermesInboxStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w411dp-h900dp")
class InboxScreenUiTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun readsAsPlainReportsUnderTheirDaysAndStillOpensSwipesAndHoldsAMenu() {
        val now = System.currentTimeMillis() / 1_000.0
        val connection = FakeConnection().apply {
            inboxListResult = HermesInboxListResponse(
                listOf(
                    HermesInboxItem("new", "j1", "Health check", now, "## Results **All services are up.** - Backup ran", unread = true, running = false),
                    HermesInboxItem("old", "j2", "Backup check", now - 86_400, "Backup check: all folders copied", unread = false, running = false),
                    HermesInboxItem("undated", "j3", "Price watch", 0.0, "", unread = false, running = true),
                ),
                unreadCount = 1,
            )
        }
        val opened = mutableListOf<String>()
        val store = HermesInboxStore(connection, CoroutineScope(Dispatchers.Unconfined), { "home" }, { "default" }, { false })
        compose.setContent { ConduitTheme { InboxScreen(store, connected = true, onOpenChat = { id, _ -> opened += id }) } }

        compose.onNodeWithText("Today").assertIsDisplayed()
        compose.onNodeWithText("Yesterday").assertIsDisplayed()
        compose.onNodeWithTag("inbox.row.new")
            .assert(hasText("Results All services are up. - Backup ran"))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Unread"))
        compose.onNodeWithTag("inbox.row.old")
            .assert(hasText("all folders copied"))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Read"))
        compose.onNodeWithTag("inbox.row.undated").assert(hasText("No preview")).assert(hasText("Running"))

        compose.onNodeWithTag("inbox.row.old").performClick()
        assertEquals(listOf("old"), opened)

        compose.onNodeWithTag("inbox.row.new").performTouchInput { swipeRight() }
        compose.waitForIdle()
        assertEquals(listOf("new" to true), connection.inboxMarkReadCalls)
        compose.onNodeWithTag("inbox.row.old").performTouchInput { longClick() }
        compose.onNodeWithText("Mark as Unread").performClick()
        compose.waitForIdle()
        assertEquals(listOf("new" to true, "old" to false), connection.inboxMarkReadCalls)
    }
}
