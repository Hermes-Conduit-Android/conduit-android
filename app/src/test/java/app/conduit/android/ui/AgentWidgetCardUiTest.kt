package app.conduit.android.ui

import android.app.Application
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.conduit.android.data.AgentWidgetParse
import app.conduit.android.data.AgentWidgetStore
import app.conduit.android.ui.cards.AgentWidgetCard
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h640dp")
class AgentWidgetCardUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val context: Context get() = RuntimeEnvironment.getApplication()

    private val spec = AgentWidgetParse.parse(
        """{"title":"Water","blocks":[{"type":"text","id":"status","label":"Status","value":"Up"}]}""",
    )!!

    @Before
    fun reset() {
        context.getSharedPreferences("conduit_agent_widgets", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun aCardRecreatedAfterAnEditStillFindsItsWidget() {
        var shown by mutableStateOf(true)
        composeRule.setContent {
            if (shown) AgentWidgetCard(spec, cardKey = "msg-1:0", dashboardId = "dash")
        }
        composeRule.onNodeWithText("Add to home screen").performClick()
        composeRule.waitForIdle()
        val saved = AgentWidgetStore.all(context).single()
        // The user edits the widget on its page: the stored spec no longer matches the card's.
        AgentWidgetStore.updateSpec(context, saved.id, spec.copy(title = "Water tracker"))
        // Show less then Show more drops the card from composition and draws it again.
        composeRule.runOnUiThread { shown = false }
        composeRule.waitForIdle()
        composeRule.runOnUiThread { shown = true }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Update widget").assertIsDisplayed()
        assertEquals(1, AgentWidgetStore.all(context).size)
    }

    @Test
    fun cardsInDifferentChatsSaveSeparateWidgets() {
        val steps = spec.copy(title = "Steps")
        composeRule.setContent {
            androidx.compose.foundation.layout.Column {
                AgentWidgetCard(spec, cardKey = "chat-1:0:prose:0", dashboardId = "dash")
                AgentWidgetCard(steps, cardKey = "chat-2:0:prose:0", dashboardId = "dash")
            }
        }
        composeRule.onAllNodesWithText("Add to home screen")[0].performClick()
        composeRule.waitForIdle()
        composeRule.onAllNodesWithText("Add to home screen")[0].performClick()
        composeRule.waitForIdle()
        assertEquals(setOf("Water", "Steps"), AgentWidgetStore.all(context).map { it.spec.title }.toSet())
    }
}
