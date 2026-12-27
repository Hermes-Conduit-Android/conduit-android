package app.conduit.android.ui.cards

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import app.conduit.android.proto.CardChart
import app.conduit.android.proto.CardChartKind
import app.conduit.android.proto.CardChartSeries
import app.conduit.android.proto.CardTable
import app.conduit.android.proto.Cards
import app.conduit.android.proto.ComposedCard
import kotlinx.serialization.json.Json
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Charts and tables inside a composed card, and every chart kind (iOS `RichCardTests+Composed.swift`). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h1200dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CardChartsUiTest {
    @get:Rule val composeRule = createComposeRule()

    @Test fun `a card draws a table and a chart among its elements`() {
        val card = Cards.cards(
            Json.parseToJsonElement(
                """[{"type":"composed","sections":[{"items":[
                {"kind":"table","label":"Payments","table":{"columns":["Card","Paid"],"rows":[["Travel","${'$'}185.50"]]}},
                {"kind":"chart","label":"By week","chart":{"kind":"bar","labels":["1 Dec","8 Dec"],"series":[{"values":[310,275]}],"unit":"AUD"}}]}]}]""",
            ),
        ).single() as ComposedCard
        composeRule.setContent { ComposedCardView(card, FakeRuntime()) }
        for (text in listOf("Payments", "Card", "Travel", "\$185.50", "By week")) composeRule.onNodeWithText(text).assertIsDisplayed()
        composeRule.onNodeWithContentDescription("1 Dec 310 AUD, 8 Dec 275 AUD").assertHeightIsAtLeast(200.dp)
    }

    @Test fun `every kind of chart draws and reads out its values`() {
        val shown = mutableStateOf(CardChartKind.Line)
        val series = listOf(CardChartSeries("A", listOf(3.0, 1.0, 2.0)), CardChartSeries("A", listOf(4.0, 5.0, 6.0)))
        composeRule.setContent { ChartView(CardChart(shown.value, listOf("M", "T", "T"), series, "km")) }
        for (kind in CardChartKind.entries) {
            composeRule.runOnIdle { shown.value = kind }
            composeRule.onNodeWithContentDescription("A: M 3 km, T 1 km, T 2 km; A: M 4 km, T 5 km, T 6 km").assertHeightIsAtLeast(60.dp)
        }
    }

    @Test fun `odd values still draw`() {
        val shown = mutableStateOf(CardChart(CardChartKind.Line, listOf("a"), listOf(CardChartSeries(null, listOf(0.0))), null))
        composeRule.setContent { ChartView(shown.value) }
        val lines = listOf(listOf(0.0, 0.0), listOf(-1e12, 1e12), listOf(-3.0, -3.0), listOf(0.00001, 0.0))
        for (kind in CardChartKind.entries) for (values in lines) {
            val used = if (kind == CardChartKind.Pie || kind == CardChartKind.Donut) values.map { maxOf(it, 0.0) } else values
            composeRule.runOnIdle {
                shown.value = CardChart(kind, listOf("a", "b"), listOf(CardChartSeries(null, used), CardChartSeries(null, used)), null)
            }
            composeRule.waitForIdle()
        }
    }

    @Test fun `a table left with no rows keeps its columns`() {
        val shown = mutableStateOf(CardTable(listOf("Name", "Price"), listOf(listOf("Pro", "\$12"))))
        composeRule.setContent { TableView(shown.value) }
        composeRule.onNodeWithText("Pro").assertExists()
        composeRule.runOnIdle { shown.value = shown.value.copy(rows = emptyList()) }
        composeRule.onNodeWithText("Pro").assertDoesNotExist()
        composeRule.onNodeWithText("Price").assertExists()
    }
}
