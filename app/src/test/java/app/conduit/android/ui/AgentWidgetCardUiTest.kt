package app.conduit.android.ui

import android.app.Application
import android.appwidget.AppWidgetManager
import android.content.Context
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.app.ActivityOptionsCompat
import androidx.core.view.descendants
import app.conduit.android.R
import app.conduit.android.data.AgentWidgetParse
import app.conduit.android.data.AgentWidgetStore
import app.conduit.android.data.AgentWidgetTap
import app.conduit.android.data.choiceWidget
import app.conduit.android.data.todayWidget
import app.conduit.android.launch.AgentWidgetOpenBus
import app.conduit.android.launch.AgentWidgetProvider
import app.conduit.android.ui.cards.AgentWidgetCard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h640dp")
class AgentWidgetCardUiTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val context: Context get() = RuntimeEnvironment.getApplication()

    private fun previewText() = composeRule.runOnIdle {
        val root = composeRule.activity.window.decorView.findViewById<android.view.ViewGroup>(R.id.widget_agent_root)
        root.descendants.filterIsInstance<TextView>().filter { it.getGlobalVisibleRect(android.graphics.Rect()) }
            .associateBy { it.text.toString() }
    }

    private val spec = AgentWidgetParse.parse(
        """{"title":"Water","blocks":[{"type":"text","id":"status","label":"Status","value":"Up"}]}""",
    )!!

    @Before
    fun reset() {
        context.getSharedPreferences("conduit_agent_widgets", Context.MODE_PRIVATE).edit().clear().commit()
        shadowOf(AppWidgetManager.getInstance(context)).setRequestPinAppWidgetSupported(true)
    }

    @Test
    fun aLauncherThatCannotPinDoesNotOfferAnotherCopy() {
        shadowOf(AppWidgetManager.getInstance(context)).setRequestPinAppWidgetSupported(false)
        val saved = AgentWidgetStore.createOrUpdate(context, spec, "dash", "default")
        AgentWidgetStore.bind(context, 42, saved.id)
        composeRule.setContent { AgentWidgetCard(saved.spec, dashboardId = "dash") }
        composeRule.onNodeWithText("Edit").assertExists()
        composeRule.onNodeWithText("Add another").assertDoesNotExist()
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
        composeRule.onNodeWithText("Edit").assertIsDisplayed()
        // Saved, but not on the home screen yet.
        composeRule.onNodeWithText("Add to home screen").performClick()
        composeRule.waitForIdle()
        assertEquals(1, AgentWidgetStore.all(context).size)
    }

    /** The card is drawn for the "default" profile here, as no one is signed in. */
    @Test
    fun aCardPreviewsOnlyItsOwnProfilesAnswer() {
        val weight = AgentWidgetParse.parse(
            """{"title":"$.name","binding":{"kind":"cron","job":"weight"},"data":{"name":"Weight","kg":"–"},"blocks":[
                {"type":"stat","id":"kg","value":"$.kg"},
                {"type":"text","id":"note","value":"No note","binding":{"kind":"pulse"}}]}""",
        )!!
        val saved = AgentWidgetStore.createOrUpdate(context, weight, "dash", "ada")
        val answered = saved.state.copy(
            data = AgentWidgetParse.data("""{"name":"Ada's weight","kg":"73.2"}"""),
            values = mapOf("note" to "Ada's note"),
        )
        AgentWidgetStore.updateState(context, saved.id) { answered }
        composeRule.setContent { AgentWidgetCard(weight, dashboardId = "dash") }
        for (own in listOf("Weight", "–", "No note")) composeRule.onNodeWithText(own).assertIsDisplayed()
        for (other in listOf("Ada's weight", "73.2", "Ada's note")) composeRule.onNodeWithText(other).assertDoesNotExist()
        // Saved for the card's own profile, the same answer does show.
        AgentWidgetStore.update(context, saved.id) { it.copy(profile = "default") }
        composeRule.waitForIdle()
        for (own in listOf("Ada's weight", "73.2", "Ada's note")) composeRule.onNodeWithText(own).assertIsDisplayed()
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
        composeRule.onAllNodesWithText("Add to home screen")[1].performClick()
        composeRule.waitForIdle()
        assertEquals(setOf("Water", "Steps"), AgentWidgetStore.all(context).map { it.spec.title }.toSet())
    }

    @Test
    fun pagePermissionsAreVisibleEvenWithoutPreviewItems() {
        composeRule.setContent { AgentWidgetCard(todayWidget.copy(data = null), dashboardId = "dash") }
        composeRule.onNodeWithText("Reads Live Page \"today\"", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("Button \"Done\" saves to Live Page \"today\"", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("Add to home screen").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w720dp-h1024dp")
    fun widgetScreenNamesThePageAndPreviewsAnItem() {
        val record = AgentWidgetStore.createOrUpdate(context, todayWidget, "dash", "default")
        composeRule.setContent { AgentWidgetScreen(record.id) {} }
        assertTrue("Book dentist" in previewText())
        composeRule.onNodeWithText("Button \"Done\" saves to Live Page \"today\"", substring = true).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w720dp-h1600dp")
    fun theRefreshingLineAlwaysEnds() {
        val record = AgentWidgetStore.createOrUpdate(context, todayWidget, "dash", "default")
        composeRule.setContent { AgentWidgetScreen(record.id) {} }
        fun refresh() {
            composeRule.onNodeWithText("Refresh now").performClick()
            composeRule.onNodeWithText("Refreshing…").assertExists()
        }
        refresh()
        composeRule.mainClock.advanceTimeBy(121_000)
        composeRule.onNodeWithText("Refreshing…").assertDoesNotExist()
        // No dashboard is signed in here.
        composeRule.onNodeWithText("Switch to this widget's dashboard to refresh it.").assertExists()

        refresh()
        AgentWidgetStore.update(context, record.id) { it.copy(nonce = "replaced") }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Refreshing…").assertDoesNotExist()
    }

    @Test
    fun itemChoicesPreviewTheirWordingAndDiscloseThePage() {
        composeRule.setContent { AgentWidgetCard(choiceWidget, dashboardId = "dash") }
        val buttons = previewText()
        assertTrue(buttons.keys.containsAll(listOf("Tuesday", "Thursday", "Yes", "No")))
        assertFalse(buttons.keys.any { "$.yes" in it })
        composeRule.onNodeWithText("$.yes", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("Item buttons can save to Live Page \"today\"", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("Add to home screen").assertIsDisplayed()
    }

    @Test
    fun picturePermissionsNameEveryFileOncePerFolder() {
        val files = (1..9).associate { "scene$it" to "/art/$it.png" }
        val widget = spec.copy(pictures = files + ("sky" to "~/sky.png"))
        val line = "Reads 9 pictures from the dashboard folder \"/art/\": " + (1..9).joinToString { "$it.png" }
        assertEquals(listOf(line, "Reads dashboard picture \"~/sky.png\""), permissions(widget))
        composeRule.setContent { AgentWidgetCard(widget, dashboardId = "dash") }
        composeRule.onNodeWithText(line, substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("Add to home screen").assertIsDisplayed()
    }

    @Test
    fun cardNamesPicturesBeforeReadingThem() {
        val spec = todayWidget.copy(pictures = mapOf("dim" to "~/art/dim.png"), picture = "dim")
        composeRule.setContent { AgentWidgetCard(spec, dashboardId = "dash") }
        composeRule.onNodeWithText("Reads dashboard picture \"~/art/dim.png\"", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("Preview picture").assertIsDisplayed().performClick()
        composeRule.waitUntil {
            composeRule.onAllNodesWithText("Try again").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Couldn't load picture").assertIsDisplayed()
        composeRule.onNodeWithText("Try again").performClick()
    }

    @Test
    fun previewAsksForEveryIconWhateverTheHealthTotalsAre() {
        val spec = AgentWidgetParse.parse("""{"title":"Day","health":["steps"],"pictures":{"dial":"~/art/dial.png"},"blocks":[
            {"type":"text","value":"Ready"},
            {"type":"stat","value":"$.health.steps","show_if":"$.health.steps","icon":{"picture":"dial","value":0}}]}""")!!
        composeRule.setContent { AgentWidgetCard(spec, dashboardId = "dash") }
        composeRule.onNodeWithText("Preview picture").assertExists()
    }

    @Test
    fun previewShowsChatAndItemCaptions() {
        composeRule.setContent { AgentWidgetCard(todayWidget.copy(chat = true), dashboardId = "dash") }
        assertTrue("Morning" in previewText())
        val chat = composeRule.activity.window.decorView.findViewById<android.view.View>(R.id.widget_agent_chat)
        assertTrue(chat.getGlobalVisibleRect(android.graphics.Rect()))
        assertEquals("Open Bot Chat", chat.contentDescription)
    }

    @Test
    @Config(sdk = [28])
    fun healthDisclosureDistinguishesCaloriesAndStillAllowsAddingWithoutHealthConnect() {
        val totals = AgentWidgetParse.parse("""{"title":"Today","health":["calories_burned","calories_eaten"],
            "blocks":[{"type":"stat","value":"$.health.calories_burned","empty":"No data"}]}""")!!
        composeRule.setContent { AgentWidgetCard(totals, dashboardId = "dash") }
        composeRule.onNodeWithText("active calories burned, calories eaten", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("The widget never sends these totals anywhere.", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText(healthNotice(context)!!).assertIsDisplayed()
        composeRule.onNodeWithText("Add to home screen").performClick()
        composeRule.onNodeWithText("Edit").assertIsDisplayed()
        val id = shadowOf(AppWidgetManager.getInstance(context))
            .createWidget(AgentWidgetProvider::class.java, R.layout.widget_agent)
        assertEquals(totals.health, AgentWidgetStore.recordForAppWidget(context, id)!!.spec.health)
    }

    @Test
    fun tapChangesAreDisclosedAndEditOpensSettings() {
        val saved = AgentWidgetStore.createOrUpdate(context, spec.copy(tap = AgentWidgetTap.Chat), "dash", "default")
        AgentWidgetStore.bind(context, 42, saved.id)
        val next = saved.spec.copy(tap = AgentWidgetTap.Page("today"))
        val main = org.robolectric.Robolectric.buildActivity(app.conduit.android.MainActivity::class.java).get()
        AgentWidgetOpenBus.consume()
        composeRule.setContent {
            CompositionLocalProvider(LocalActivity provides main) { AgentWidgetCard(next, dashboardId = "dash") }
        }
        composeRule.onNodeWithText("Tap opens Live Page \"today\"", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("On your home screen. Tap Edit to change it.").assertIsDisplayed()
        composeRule.onNodeWithText("Edit").assertIsDisplayed().performClick()
        assertEquals(saved.id, AgentWidgetOpenBus.pending.value)
        AgentWidgetOpenBus.consume()
        assertEquals(AgentWidgetTap.Chat, AgentWidgetStore.get(context, saved.id)!!.spec.tap)
        val before = AgentWidgetStore.all(context)
        composeRule.onNodeWithText("Add another").performClick()
        // No pin callback. The proposal must not replace the saved widget.
        assertEquals(before, AgentWidgetStore.all(context))
        val lines = permissions(todayWidget.copy(tap = AgentWidgetTap.Page("daily")))
        assertEquals("Tap opens Live Page \"daily\"", lines.first())
        assertEquals("Reads Live Page \"today\"", lines[1])
        assertEquals(listOf("Tap opens Bot Chat"), permissions(saved.spec))
        assertEquals(listOf("Tap opens widget settings"), permissions(spec, saved.spec))
        val link = "https://events.example.com/today"
        assertEquals(listOf("Tap opens $link"), permissions(spec.copy(tap = AgentWidgetTap.Open(link))))
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp")
    fun editOutsideTheMainWindowLaunchesWidgetSettings() {
        val saved = AgentWidgetStore.createOrUpdate(context, spec, "dash", "default")
        AgentWidgetStore.bind(context, 42, saved.id)
        composeRule.setContent {
            CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(1f, 1.5f)) {
                AgentWidgetCard(saved.spec, dashboardId = "dash")
            }
        }
        for (label in listOf("Update widget", "Edit", "Add another")) {
            composeRule.onNodeWithText(label).assertIsDisplayed()
        }
        composeRule.onNodeWithText("Edit").performClick()
        assertEquals("conduit://widget-agent/${saved.id}", shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity.dataString)
    }

    @Test
    fun refusedPermissionOffersSettingsAndDismisses() {
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                    dispatchResult(requestCode, emptySet<String>())
                }
            }
        }
        val totals = spec.copy(health = setOf(app.conduit.android.data.WidgetTotal.STEPS))
        assertEquals(false, totals.needsHealthAccess(totals.readPermissions()))
        assertEquals(true, totals.needsHealthAccess(emptySet()))
        val saved = AgentWidgetStore.createOrUpdate(context, totals, "dash", "default")
        var show by mutableStateOf(true)
        composeRule.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                androidx.compose.material3.Text("Home")
                if (show) AgentWidgetHealthDialog(saved) { show = false }
            }
        }
        composeRule.onNodeWithText("Allow reading totals").performClick()
        composeRule.onNodeWithText("Open Health Connect").assertIsDisplayed()
        composeRule.onNodeWithText("Done").performClick()
        composeRule.onNodeWithText("Home").assertIsDisplayed()
        composeRule.onNodeWithText("Widget health access").assertDoesNotExist()
        assertEquals(true, "health sharing" in backgroundDisclosure(true))
        assertEquals(false, "health sharing" in backgroundDisclosure(false))
    }

    @Test
    fun plainPreviewUsesTheCardInset() {
        composeRule.setContent { AgentWidgetCard(spec, dashboardId = "dash") }
        fun left(text: String) = composeRule.onNodeWithText(text).fetchSemanticsNode().boundsInRoot.left
        assertEquals(left("What this widget does:"), left("Up"))
        val status = composeRule.onNodeWithText("Status").fetchSemanticsNode().boundsInRoot
        val value = composeRule.onNodeWithText("Up").fetchSemanticsNode().boundsInRoot
        val permissions = composeRule.onNodeWithText("What this widget does:").fetchSemanticsNode().boundsInRoot
        assertEquals(2f * context.resources.displayMetrics.density, value.top - status.bottom, 1f)
        assertEquals(8f * context.resources.displayMetrics.density, permissions.top - value.bottom, 1f)
    }

    @Test
    fun previewUsesButtonInkForInputsAndLimitsItemText() {
        val preview = AgentWidgetParse.parse("""{"title":"Today","colors":{"button":"#FFFFFF"},
            "data":{"items":[{"title":"Book dentist"}]},"blocks":[
            {"type":"repeat","items":"$.items","text":"$.title"},
            {"type":"input","placeholder":"Ask here"}]}""")!!
        composeRule.setContent { AgentWidgetCard(preview, dashboardId = "dash") }
        val text = previewText()
        assertEquals(2, text.getValue("Book dentist").maxLines)
        assertEquals(android.graphics.Color.BLACK, text.getValue("Ask here").currentTextColor)
    }

    @Test
    fun cardWarnsWhenBlocksAreDropped() {
        val blocks = (1..21).joinToString { """{"type":"text","value":"Note $it"}""" }
        val many = AgentWidgetParse.parse("""{"title":"Day","blocks":[$blocks]}""")!!
        assertEquals(20, many.blocks.size)
        composeRule.setContent { AgentWidgetCard(many, dashboardId = "dash") }
        composeRule.onNodeWithText("Only the first 20 blocks are shown").assertExists()
    }
}
