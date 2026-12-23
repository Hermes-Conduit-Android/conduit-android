package app.conduit.android.ui

import android.app.Application
import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import app.conduit.android.data.AppStrings
import app.conduit.android.data.ChatIds
import app.conduit.android.data.ModelInfo
import app.conduit.android.data.ModelPickerPrefs
import app.conduit.android.data.ModelQuickPick
import app.conduit.android.data.ModelQuickPicks
import app.conduit.android.data.ModelSwitchOutcome
import app.conduit.android.data.ProfileModelDefaults
import app.conduit.android.data.ProviderInfo
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Pinned, recent and folded models in the chat's model picker. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h800dp")
class ChatModelPickerSheetUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var context: Context
    private val conn = FakeConnection()
    private var open by mutableStateOf(true)

    @Before
    fun setUp() {
        AppStrings.resolver = null
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences(ModelPickerPrefs.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() {
        AppStrings.resolver = null
    }

    /** Models are "Alpha 1", "Alpha 2"… with ids "alpha-1", "alpha-2"…; "Alpha 1" is in use. */
    private fun provider(title: String, count: Int) = ProviderInfo(
        name = title.lowercase(),
        displayName = title,
        models = (1..count).map { ModelInfo("${title.lowercase()}-$it", "$title $it", false) },
    )

    private fun mount(vararg providers: ProviderInfo) {
        conn.modelDefaultsResult = ProfileModelDefaults(providers.toList(), "alpha-1", "alpha", "medium")
        val viewModel = ChatViewModel(
            conn,
            ChatIds("live", "stored"),
            ioDispatcher = Dispatchers.Unconfined,
            onNotificationEvent = { event ->
                if (event is ChatNotificationEvent.ModelSwitched) recordModelSwitch(context, event)
            },
        )
        composeRule.setContent {
            MaterialTheme(typography = ConduitTypography) {
                // No dashboard id on either side: both use the default bucket.
                if (open) ChatModelPickerSheet(viewModel, dashboardId = null, onDismiss = { open = false })
            }
        }
        composeRule.waitUntil(10_000) { viewModel.modelState.value.providers.isNotEmpty() }
        composeRule.waitForIdle()
    }

    private fun loadPicks(dashboardId: String? = null) = ModelPickerPrefs.loadQuickPicks(context, dashboardId)

    private fun savePicks(picks: ModelQuickPicks, dashboardId: String? = null) =
        ModelPickerPrefs.saveQuickPicks(context, dashboardId, picks)

    private fun scrollTo(matcher: SemanticsMatcher): SemanticsNodeInteraction {
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(matcher)
        return composeRule.onAllNodes(matcher).onFirst()
    }

    private fun header(title: String, state: String) = hasText(title) and hasStateDescription(state)

    @Test
    fun `pinning only pins, and tapping the row switches`() {
        mount(provider("Alpha", 2), provider("Beta", 2))

        scrollTo(hasContentDescription("Pin Beta 2, Beta")).performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(ModelQuickPick("beta", "beta-2")), loadPicks().pinned)
        assertTrue(conn.setSessionModelCalls.isEmpty())
        scrollTo(hasText("Pinned")).assertExists()
        scrollTo(hasContentDescription("Unpin Beta 2, Beta")).assertExists()

        scrollTo(hasText("Beta 2")).performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("beta-2"), conn.setSessionModelCalls.map { it.model })
    }

    @Test
    fun `a folded provider stays folded on reopening, and search still finds its models`() {
        mount(provider("Alpha", 2), provider("Beta", 2))
        scrollTo(header("Beta", "Expanded")).performClick()
        composeRule.waitForIdle()

        open = false
        composeRule.waitForIdle()
        open = true
        composeRule.waitForIdle()
        scrollTo(header("Beta", "Collapsed")).assertExists()
        composeRule.onAllNodesWithText("Beta 2").assertCountEquals(0)

        composeRule.onNode(hasSetTextAction()).performTextInput("2 beta")
        composeRule.waitForIdle()
        scrollTo(hasText("Beta 2")).assertExists()
        assertEquals(setOf("beta"), ModelPickerPrefs.loadCollapsedProviders(context, null))
    }

    @Test
    fun `a folded provider marks the model in use`() {
        ModelPickerPrefs.saveCollapsedProviders(context, null, setOf("alpha", "beta"))
        mount(provider("Alpha", 2), provider("Beta", 2))

        scrollTo(header("Alpha", "Collapsed") and hasContentDescription("Active model")).assertExists()
        composeRule.onAllNodes(header("Beta", "Collapsed") and hasContentDescription("Active model")).assertCountEquals(0)
    }

    @Test
    fun `a lone provider does not fold`() {
        ModelPickerPrefs.saveCollapsedProviders(context, null, setOf("alpha"))
        mount(provider("Alpha", 2))

        scrollTo(hasText("Alpha 2")).assertExists()
        composeRule.onAllNodes(hasStateDescription("Collapsed")).assertCountEquals(0)
        composeRule.onAllNodes(hasStateDescription("Expanded")).assertCountEquals(0)
    }

    @Test
    fun `recent stays hidden with eight models or fewer`() {
        savePicks(ModelQuickPicks(pinned = listOf(ModelQuickPick("beta", "beta-1")), recent = listOf(ModelQuickPick("beta", "beta-2"))))
        mount(provider("Alpha", 4), provider("Beta", 4))

        scrollTo(hasText("Pinned")).assertExists()
        composeRule.onAllNodesWithText("Recent").assertCountEquals(0)
    }

    @Test
    fun `a deferred switch updates recent in the open sheet`() {
        conn.setSessionModelResult = ModelSwitchOutcome("beta-2", deferred = true)
        mount(provider("Alpha", 5), provider("Beta", 4))
        composeRule.onAllNodesWithText("Recent").assertCountEquals(0)

        scrollTo(hasText("Beta 2")).performClick()
        composeRule.waitForIdle()
        assertTrue(open)
        scrollTo(hasText("Recent")).assertExists()
        // The model switched to is in use, so only the one left is listed, naming its provider.
        scrollTo(hasText("Alpha 1") and hasText("Alpha")).assertExists()
        composeRule.onAllNodes(hasText("Beta 2") and hasText("Beta")).assertCountEquals(0)
    }

    @Test
    fun `recent shows three models, without the pinned and the one in use`() {
        val recent = listOf("alpha-1", "alpha-2", "alpha-3", "alpha-4", "alpha-5", "alpha-6")
        savePicks(ModelQuickPicks(listOf(ModelQuickPick("alpha", "alpha-2")), recent.map { ModelQuickPick("alpha", it) }))
        ModelPickerPrefs.saveCollapsedProviders(context, null, setOf("alpha", "beta"))
        mount(provider("Alpha", 6), provider("Beta", 3))

        // Only pinned and recent rows name their provider next to the model.
        fun listed(title: String) = composeRule.onAllNodes(hasText(title) and hasText("Alpha")).fetchSemanticsNodes().size
        scrollTo(hasText("Alpha 5"))
        assertEquals(listOf(0, 1, 1, 1, 1, 0), (1..6).map { listed("Alpha $it") })
    }

    @Test
    fun `an accepted switch is saved for its dashboard`() {
        val app = RuntimeEnvironment.getApplication()
        val to = ModelQuickPick("beta", "beta-1")
        val from = ModelQuickPick("alpha", "alpha-1")
        recordModelSwitch(app, ChatNotificationEvent.ModelSwitched("dash", to, from))
        assertEquals(listOf(from, to), loadPicks("dash").recent)
        assertEquals(ModelQuickPicks(), loadPicks("other"))
    }
}
