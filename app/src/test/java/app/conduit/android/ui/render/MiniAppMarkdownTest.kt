package app.conduit.android.ui.render

import app.conduit.android.data.MiniAppSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MiniAppMarkdownTest {
    @Test
    fun conduitAppFenceBecomesAMiniAppSegment() {
        val segments = splitMarkdown("Here you go\n\n```conduit-app\n<title>Timer</title><p>hi</p>\n```\n\nEnjoy")
        val app = segments.filterIsInstance<MiniAppSegment>().single()
        assertEquals("Timer", app.spec.title)
        assertTrue(segments.any { it is TextSegment && it.text.contains("Here you go") })
        assertTrue(segments.any { it is TextSegment && it.text.contains("Enjoy") })
    }

    @Test
    fun aFenceWithoutHtmlStaysText() {
        val segments = splitMarkdown("```conduit-app\nnot a page\n```")
        assertTrue(segments.none { it is MiniAppSegment })
        assertTrue(segments.any { it is TextSegment && it.text.contains("conduit-app") })
    }

    @Test
    fun htmlFencesAreUnaffected() {
        assertTrue(splitMarkdown("```html\n<p>hi</p>\n```").none { it is MiniAppSegment })
        assertEquals("conduit-app", MiniAppSpec.FENCE_LANGUAGE)
    }
}
