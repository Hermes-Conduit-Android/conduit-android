package app.conduit.android.ui

import android.app.Application
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.conduit.android.data.FeedsState
import app.conduit.android.data.HermesInboxState
import app.conduit.android.data.PulseCard
import app.conduit.android.ui.theme.AppearanceSettings
import app.conduit.android.ui.theme.V2Tab
import app.conduit.android.ui.theme.V2Tab.*
import coil3.ImageLoader
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h800dp")
class PlacesOrderUiTest {
    @get:Rule val compose = createComposeRule()
    private val app = RuntimeEnvironment.getApplication()
    private val loader = ImageLoader.Builder(app).build()

    @After fun cleanUp() {
        AppearanceSettings.setPlaceOrder(app, V2Tab.optional)
        loader.shutdown()
    }

    private fun show(available: List<V2Tab>, state: PlacesState = PlacesState()) {
        compose.setContent {
            ConduitTheme {
                PlacesContent(state, available, HermesInboxState(), 0, loader, {}, FeedsState(), emptySet(), {}) {}
            }
        }
    }

    @Test fun oneSectionHasNoReorderButton() {
        show(listOf(ARTIFACTS))
        compose.onNodeWithText("Artifacts").assertIsDisplayed()
        compose.onNodeWithContentDescription("Reorder").assertDoesNotExist()
    }

    @Test fun savedOrderSurvivesNewContentSplittingAnEmptyCard() {
        app.getSharedPreferences("conduit.appearance", Application.MODE_PRIVATE).edit()
            .putString("conduit.v2.places", "pages,unknown,pulse,pulse,artifacts,inbox").apply()
        AppearanceSettings.load(app)
        val state = PlacesState()
        show(V2Tab.optional, state)
        fun checkOrder() {
            val titles = listOf("Pulse", "Artifacts", "Inbox", "Live Pages")
            val displayed = titles.sortedBy { compose.onNodeWithText(it).fetchSemanticsNode().positionInRoot.y }
            assertEquals(listOf("Live Pages", "Pulse", "Artifacts", "Inbox"), displayed)
        }
        checkOrder()
        compose.runOnIdle { state.cards = listOf(PulseCard(1, title = "New card")) }
        compose.onNodeWithText("New card").assertIsDisplayed()
        checkOrder()
    }

    @Test fun talkBackMovesVisibleSectionsAndResetRestoresTheStartingOrder() {
        show(listOf(PULSE, INBOX, PAGES))
        compose.onNodeWithContentDescription("Reorder").performClick()
        compose.onNodeWithContentDescription("Artifacts").assertDoesNotExist()
        compose.onNodeWithText("Reset to automatic order").assertDoesNotExist()
        fun moves() = compose.onNodeWithContentDescription("Live Pages")
            .fetchSemanticsNode().config[SemanticsActions.CustomActions]
        assertEquals(listOf("Move to top", "Move up"), moves().map { it.label })
        val toTop = moves().first { it.label == "Move to top" }
        compose.runOnUiThread { toTop.action() }
        compose.runOnIdle { AppearanceSettings.load(app) }
        assertEquals(listOf(PAGES, ARTIFACTS, PULSE, INBOX), AppearanceSettings.placeOrder)
        assertEquals(listOf("Move down", "Move to bottom"), moves().map { it.label })
        compose.onNodeWithText("Reset to automatic order").performClick()
        assertEquals(listOf("Move to top", "Move up"), moves().map { it.label })
    }
}
