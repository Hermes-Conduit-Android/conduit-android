package app.conduit.android.ui.cards

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertHeightIsEqualTo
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
import app.conduit.android.ui.theme.ConduitColors
import kotlinx.serialization.json.Json
import org.junit.Assert.assertTrue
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

    @Test fun `a narrow pie has its names under it`() {
        val shown = mutableStateOf(160.dp)
        val pie = CardChart(CardChartKind.Pie, listOf("Rent", "Food"), listOf(CardChartSeries(null, listOf(3.0, 1.0))), null)
        composeRule.setContent { Box(Modifier.width(shown.value)) { ChartView(pie) } }
        composeRule.onNodeWithContentDescription("Rent 3, Food 1").assertHeightIsAtLeast(180.dp)
        composeRule.runOnIdle { shown.value = 320.dp }
        composeRule.onNodeWithContentDescription("Rent 3, Food 1").assertHeightIsEqualTo(150.dp)
    }

    @Test fun `a chart keeps room for its bars and lines in a narrow cell`() {
        val shown = mutableStateOf(CardChartKind.Bar)
        val series = listOf(CardChartSeries(null, listOf(987654321012.0, 987654321012.0)))
        lateinit var view: View
        composeRule.setContent {
            view = LocalView.current
            Box(Modifier.width(75.dp)) { ChartView(CardChart(shown.value, listOf("a", "b"), series, null)) }
        }
        for (kind in listOf(CardChartKind.Bar, CardChartKind.Line)) {
            composeRule.runOnIdle { shown.value = kind }
            val across = composeRule.runOnIdle {
                val picture = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
                (0 until picture.width).filter { x -> (0 until picture.height).any { y -> picture.getPixel(x, y) == ConduitColors.Accent.toArgb() } }
            }
            // Right of the axis numbers, and wide enough to read.
            assertTrue("$kind", across.first() >= 20 && across.last() - across.first() >= 20)
        }
    }

    @Test fun `a tiny value is never read out as nothing`() {
        composeRule.setContent {
            ChartView(CardChart(CardChartKind.Bar, listOf("a", "b"), listOf(CardChartSeries(null, listOf(1e-20, 0.00001))), null))
        }
        composeRule.onNodeWithContentDescription("a 1E-20, b 0.00001").assertExists()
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
