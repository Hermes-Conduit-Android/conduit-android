package app.conduit.android.assistant

import android.app.Application
import android.graphics.Bitmap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AssistantContextStoreTest {
    private fun bitmap(): Bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
    private val screen = AssistantScreenContext("Browser", "https://example.com", "Text", false)

    @Test
    fun `session expires after 30 seconds and rejects stale deliveries`() {
        var now = 1_000L
        val store = AssistantContextStore(nowMs = { now })
        store.beginSession("t1", expectAssist = true, expectScreenshot = true)
        assertEquals("t1", store.current()?.token)
        assertFalse(store.current()!!.complete)
        now += 29_999L
        assertTrue(store.deliverAssist("t1", screen))
        assertFalse(store.current()!!.complete)
        assertTrue(store.deliverScreenshot("t1", null))
        assertTrue(store.isComplete("t1"))
        now += 1L
        assertNull(store.current())
        assertNull(store.state.value)
        assertFalse(store.deliverAssist("t1", screen))
        assertFalse(store.isComplete("t1"))
        assertEquals(30_000L, AssistantContextStore.DEFAULT_TTL_MS)
    }

    @Test
    fun `token mismatch is ignored and screenshot recycled`() {
        val store = AssistantContextStore(nowMs = { 0L })
        store.beginSession("wanted", expectAssist = false, expectScreenshot = true)
        val stale = bitmap()
        assertFalse(store.deliverAssist("other", screen))
        assertFalse(store.deliverScreenshot("other", stale))
        assertTrue(stale.isRecycled)
        assertNull(store.forToken("other")?.screenshot)
        assertNull(store.current()?.screen)
    }

    @Test
    fun `copyScreenshot returns an independent software copy`() {
        val store = AssistantContextStore(nowMs = { 0L })
        store.beginSession("t", expectAssist = false, expectScreenshot = true)
        val original = bitmap()
        assertTrue(store.deliverScreenshot("t", original))
        val copy = store.copyScreenshot("t")
        assertTrue(copy != null && copy !== original)
        assertEquals(original.width, copy!!.width)
        assertTrue(store.deliverScreenshot("t", null))
        assertTrue(original.isRecycled)
        assertFalse(copy.isRecycled)
        copy.recycle()
    }

    @Test
    fun `single slot replacement and clear recycle held screenshots`() {
        val store = AssistantContextStore(nowMs = { 0L })
        store.beginSession("one", expectAssist = false, expectScreenshot = true)
        val first = bitmap()
        assertTrue(store.deliverScreenshot("one", first))
        assertSame(first, store.forToken("one")?.screenshot)
        store.beginSession("two", expectAssist = true, expectScreenshot = false)
        assertTrue(first.isRecycled)
        assertNull(store.forToken("one"))
        assertEquals("two", store.current()?.token)
        assertTrue(store.deliverAssist("two", screen))
        assertEquals("Text", store.forToken("two")?.screen?.text)
        assertTrue(store.isComplete("two"))
        val second = bitmap()
        store.beginSession("three", expectAssist = false, expectScreenshot = true)
        assertTrue(store.deliverScreenshot("three", second))
        store.clear()
        assertTrue(second.isRecycled)
        assertNull(store.current())
        assertNull(store.state.value)
    }

    @Test
    fun `extendSession keeps an active overlay snapshot alive past 30 seconds until cleared`() {
        var now = 1_000L
        val store = AssistantContextStore(nowMs = { now })
        store.beginSession("live", expectAssist = true, expectScreenshot = true)
        val shot = bitmap()
        assertTrue(store.deliverAssist("live", screen))
        assertTrue(store.deliverScreenshot("live", shot))
        now += 10_000L
        assertTrue(store.extendSession("live"))
        now += 45_000L
        assertEquals("Text", store.forToken("live")?.screen?.text)
        assertSame(shot, store.forToken("live")?.screenshot)
        store.clear()
        assertTrue(shot.isRecycled)
        assertNull(store.forToken("live"))
    }

    @Test
    fun `deliverAssist preserves earlier real content and lets focused content upgrade it`() {
        val store = AssistantContextStore(nowMs = { 0L })
        store.beginSession("multi", expectAssist = true, expectScreenshot = false)
        assertTrue(store.deliverAssist("multi", screen, markDone = false))
        assertFalse(store.isComplete("multi"))
        assertTrue(store.deliverAssist("multi", null, markDone = true))
        assertEquals("Text", store.forToken("multi")?.screen?.text)
        assertTrue(store.isComplete("multi"))
        val focused = AssistantScreenContext("Docs", "https://docs.example", "Focused text", false)
        assertTrue(store.deliverAssist("multi", focused, markDone = true))
        assertEquals("Focused text", store.forToken("multi")?.screen?.text)
    }

    @Test
    fun `extractScreenContext keeps valid browser webUri even without an AssistStructure`() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val extracted = extractScreenContext(context, structure = null, extraUrl = "https://example.com/article")
        assertEquals("https://example.com/article", extracted?.url)
        assertTrue(extracted?.hasContent == true)
        assertNull(extractScreenContext(context, structure = null, extraUrl = "javascript:alert(1)"))
    }
}
