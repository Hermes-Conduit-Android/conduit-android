package app.conduit.android.ui.render

import app.conduit.android.data.AgentWidgetSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentWidgetMarkdownTest {

    private val spec = """{"title":"Water","blocks":[{"type":"counter","id":"water","label":"Water","step":1,"value":0}]}"""

    @Test
    fun conduitWidgetFenceBecomesAWidgetSegment() {
        val segments = splitMarkdown("Before\n\n```conduit-widget\n$spec\n```\n\nAfter")
        val widget = segments.filterIsInstance<WidgetSegment>().single()
        assertEquals("Water", widget.spec.title)
        assertTrue(segments.any { it is TextSegment && it.text.contains("Before") })
        assertTrue(segments.any { it is TextSegment && it.text.contains("After") })
    }

    @Test
    fun invalidWidgetFenceStaysText() {
        val segments = splitMarkdown("```conduit-widget\n{not json\n```")
        assertTrue(segments.none { it is WidgetSegment })
        assertTrue(segments.any { it is TextSegment && it.text.contains("conduit-widget") })
    }

    @Test
    fun otherFencesAreUnaffected() {
        val segments = splitMarkdown("```json\n$spec\n```")
        assertTrue(segments.none { it is WidgetSegment })
    }

    @Test
    fun fenceLanguageMatchesTheSpecConstant() {
        assertEquals("conduit-widget", AgentWidgetSpec.FENCE_LANGUAGE)
    }
}
