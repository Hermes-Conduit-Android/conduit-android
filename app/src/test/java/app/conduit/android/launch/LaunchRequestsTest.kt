package app.conduit.android.launch

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LaunchRequestsTest {

    @After
    fun tearDown() {
        ShareDraftBus.take()
        WidgetLaunchBus.consume()
    }

    @Test
    fun shareDraftBusDeliversEachDraftOnce() {
        assertNull(ShareDraftBus.pending.value)
        assertNull(ShareDraftBus.take())

        val draft = ShareDraft(
            text = "Shared note",
            attachments = emptyList(),
            problems = listOf("One file skipped"),
        )
        ShareDraftBus.set(draft)
        assertEquals(draft, ShareDraftBus.pending.value)
        assertEquals(draft, ShareDraftBus.take())
        assertNull(ShareDraftBus.pending.value)
        assertNull(ShareDraftBus.take())
    }

    @Test
    fun aDraftForOneProfileAndDashboardGoesToNoOther() {
        val any = ShareDraft("Shared note", emptyList())
        assertTrue(any.isFor("default", "home"))
        assertTrue(any.isFor("work", null))
        val report = any.copy(profile = "work", dashboard = "home")
        assertTrue(report.isFor("work", "home"))
        assertFalse(report.isFor("default", "home"))
        assertFalse(report.isFor("work", "other"))
        assertFalse(report.isFor("work", null))
    }

    @Test
    fun widgetLaunchBusHoldsAndConsumesPendingLink() {
        assertNull(WidgetLaunchBus.pending.value)

        WidgetLaunchBus.set(WidgetLaunchLink.NEW_CHAT)
        assertEquals(WidgetLaunchLink.NEW_CHAT, WidgetLaunchBus.pending.value)

        WidgetLaunchBus.set(WidgetLaunchLink.TALK)
        assertEquals(WidgetLaunchLink.TALK, WidgetLaunchBus.pending.value)

        WidgetLaunchBus.consume()
        assertNull(WidgetLaunchBus.pending.value)
    }
}
