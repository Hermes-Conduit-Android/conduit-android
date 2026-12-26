package app.conduit.android.ui.cards

import android.app.Application
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import app.conduit.android.proto.CardOption
import app.conduit.android.proto.CardOptionFact
import app.conduit.android.proto.ComparisonCard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "w432dp-h936dp-night-400dpi", fontScale = 1.15f)
class ComparisonCardTest {
    @get:Rule val composeRule = createComposeRule()

    private fun option(name: String, recommended: Boolean, vararg facts: Pair<String, String>) = CardOption(
        name = name,
        summary = "用 conduit_show 直接畫，Conduit 自己用原生方式畫在聊天裡。",
        facts = facts.map { CardOptionFact(it.first, it.second) },
        pros = listOf("20 多種卡片：地圖、圖表、時間軸、清單、比較表、步驟和進度"),
        cons = listOf("只在 Conduit 裡才會畫"),
        recommended = recommended,
    )

    private val card = ComparisonCard(
        id = 0,
        title = "哪種卡片好用？",
        live = null,
        source = null,
        options = listOf(
            option(
                "Conduit 原生看板", true,
                "要不要外掛" to "不用，內建",
                "互動" to "打勾清單、按鈕、互動卡、表格和時間軸",
                "這一個標籤長到一行絕對放不下所以要換行" to "iPhone、iPad、Mac、通話畫面",
            ),
            option("Hermes OpenUI 卡片", false, "在這場聊天" to "只顯示 ::hermes-openui 純文字"),
        ),
    )

    private fun bounds(text: String) = composeRule.onNodeWithText(text).getUnclippedBoundsInRoot()

    @Test fun `a fact's label never touches or crowds out its value`() {
        composeRule.setContent { ComparisonCardView(card) }
        card.options.flatMap { it.facts }.forEach { fact ->
            val label = bounds(fact.label)
            val value = bounds(fact.value)
            assertTrue("${fact.label}: ${value.left - label.right}", value.left - label.right >= 5.5.dp)
            assertTrue(fact.label, value.right - value.left > label.right - label.left)
        }
    }

    @Test fun `the next option still shows at the card's edge`() {
        composeRule.setContent { ComparisonCardView(card) }
        val next = bounds("Hermes OpenUI 卡片").left
        assertTrue("$next", next > 300.dp && next < 418.dp)
    }

    @Test fun `a column grows with the text and the phone but never past the card`() {
        assertEquals(312f, comparisonColumnWidth(400.dp, 2, 1f).value, 0.1f)
        // Wide windows keep more than one option in view.
        assertEquals(320f, comparisonColumnWidth(900.dp, 3, 1f).value, 0.1f)
        assertEquals(440f, comparisonColumnWidth(900.dp, 3, 2f).value, 0.1f)
        assertEquals(400f, comparisonColumnWidth(400.dp, 2, 2.1f).value, 0.1f)
        assertEquals(180f, comparisonColumnWidth(180.dp, 2, 1f).value, 0.1f)
    }
}
