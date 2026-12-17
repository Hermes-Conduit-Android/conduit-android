package app.conduit.android.launch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LaunchLogicTest {
    private val dash = "3f2b8c1e-4d5a-4b6c-8d7e-9f0a1b2c3d4e"
    private val ws = WidgetWorkspaceId(dash, "default")

    @Test fun unscopedLinksParse() {
        assertEquals(WidgetLaunchAction.NewChat, WidgetLaunchLink.parse("conduit://widget/v1/newChat")?.action)
        assertEquals(WidgetLaunchAction.Talk, WidgetLaunchLink.parse("conduit://widget/v1/talk")?.action)
        assertEquals(WidgetLaunchAction.Open, WidgetLaunchLink.parse("conduit://widget/v1/open")?.action)
        assertEquals(WidgetLaunchLink.NEW_CHAT, WidgetLaunchLink.parse(WidgetLaunchLink.NEW_CHAT.url))
    }

    @Test fun rejectsOtherLinks() {
        assertNull(WidgetLaunchLink.parse("conduit://connect?url=x"))
        assertNull(WidgetLaunchLink.parse("conduit://widget/v2/open"))
        assertNull(WidgetLaunchLink.parse("conduit://widget/v1/unknown"))
        assertNull(WidgetLaunchLink.parse("conduit://widget/v1/open?evil=1"))
        assertNull(WidgetLaunchLink.parse("conduit://widget/v1/open?profile=x"))
        assertNull(WidgetLaunchLink.parse("https://widget/v1/open"))
        assertNull(WidgetLaunchLink.parse("conduit://widget/v1/open#frag"))
    }

    @Test fun resumeRoundTrips() {
        val ref = WidgetConversationReference(WidgetConversationKind.Dashboard, "default", null, "sess 1", false)
        val link = WidgetLaunchLink.create(WidgetLaunchAction.Resume, ws, ref)
        assertNotNull(link)
        val back = WidgetLaunchLink.parse(link!!.url)
        assertEquals(link, back)
        assertEquals("sess 1", back!!.reference!!.sessionId)
        assertEquals(ws, back.workspace)
    }

    @Test fun resumeNeedsWorkspaceAndReference() {
        val ref = WidgetConversationReference(WidgetConversationKind.Dashboard, "default", null, "s", false)
        assertNull(WidgetLaunchLink.create(WidgetLaunchAction.Resume, null, ref))
        assertNull(WidgetLaunchLink.create(WidgetLaunchAction.Resume, ws, null))
        // a dashboard chat must belong to the workspace's profile
        assertNull(WidgetLaunchLink.create(WidgetLaunchAction.Resume, ws, ref.copy(scopeProfile = "other")))
        assertNull(WidgetLaunchLink.create(WidgetLaunchAction.Open, ws, ref))
    }

    @Test fun workspaceRequiresUuidDashboard() {
        assertNull(WidgetLaunchLink.create(WidgetLaunchAction.Talk, WidgetWorkspaceId("not-a-uuid", "work")))
    }

    @Test fun botReferenceRules() {
        val ok = WidgetConversationReference(WidgetConversationKind.Bot, "hermes", "hermes", "s", true)
        assertNotNull(WidgetLaunchLink.create(WidgetLaunchAction.Resume, ws, ok))
        assertNull(WidgetLaunchLink.create(WidgetLaunchAction.Resume, ws, ok.copy(botName = "other")))
        assertTrue(WidgetLaunchLink.parse(WidgetLaunchLink.create(WidgetLaunchAction.Resume, ws, ok)!!.url)!!.reference!!.isUnverified)
    }

    @Test fun shareTextAndSubject() {
        val c = ShareDraftBuilder.build("Title", "https://example.com/a", listOf("content://a/1", "content://a/1", " "))
        assertEquals("Title\nhttps://example.com/a", c.text)
        assertEquals(listOf("content://a/1"), c.uris)
        assertEquals("https://x.com Title", ShareDraftBuilder.build("Title", "https://x.com Title", emptyList()).text)
        assertEquals("Only subject", ShareDraftBuilder.build("Only subject", null, emptyList()).text)
    }

    @Test fun shareLimits() {
        val many = (1..14).map { "content://f/$it" }
        val c = ShareDraftBuilder.build(null, null, many)
        assertEquals(10, c.uris.size)
        assertEquals(4, c.droppedFiles)
        val long = "x".repeat(150_000)
        val cut = ShareDraftBuilder.build(null, long, emptyList())
        assertEquals(100_000, cut.text.length)
        assertTrue(cut.textWasCut)
        val emoji = "😀".repeat(100_000)
        val e = ShareDraftLimits.truncated(emoji)
        assertTrue(e.toByteArray(Charsets.UTF_8).size <= 400_000)
        assertTrue(e.isNotEmpty())
    }
}
