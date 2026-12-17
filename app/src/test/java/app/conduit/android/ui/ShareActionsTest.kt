package app.conduit.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ShareActionsTest {

    private val actions = ShareActions.all()

    @Test
    fun `empty draft becomes just the prompt`() {
        actions.forEach { action ->
            assertEquals(action.prompt, ShareActions.apply("", action))
        }
    }

    @Test
    fun `draft is trimmed and prefixed with a blank line`() {
        actions.forEach { action ->
            assertEquals(action.prompt + "\n\nhello", ShareActions.apply("  hello  ", action))
        }
    }

    @Test
    fun `applying the same action twice does not double the prompt`() {
        actions.forEach { action ->
            val once = ShareActions.apply("  hello  ", action)
            assertEquals(once, ShareActions.apply(once, action))
        }
    }

    @Test
    fun `the user's words are never dropped`() {
        val original = "  keep these words  "
        actions.forEach { action ->
            assertTrue(ShareActions.apply(original, action).endsWith(original.trim()))
        }
    }

    @Test
    fun `the three actions have distinct ids`() {
        assertEquals(3, actions.size)
        assertEquals(3, actions.map { it.id }.toSet().size)
    }
}
