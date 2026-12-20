package app.conduit.android.push

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** iOS NotificationCopy pulse titles/private line, and opensPulseScreen's tap shape. */
class NotificationCopyTest {

    private fun content(json: String) = Json.parseToJsonElement(json).let {
        it as kotlinx.serialization.json.JsonObject
    }

    @Test
    fun pulseLabelsTitleThemselves() {
        assertEquals(
            "Your morning brief",
            NotificationCopy.preview(content("""{"title_label":"pulse.brief","title":"Host","body":"Body"}""")).title,
        )
        assertEquals(
            "Pulse noticed 3 things",
            NotificationCopy.preview(content("""{"title_label":"pulse.noticed","count":3,"body":"Body"}""")).title,
        )
        assertEquals(
            "Pulse noticed something",
            NotificationCopy.preview(content("""{"title_label":"pulse.noticed","count":1,"body":"Body"}""")).title,
        )
        assertEquals(
            "Pulse · Follow-up",
            NotificationCopy.preview(content("""{"title_label":"pulse.followup","body":"Body"}""")).title,
        )
        // An unknown pulse label keeps the host's title, as iOS's table has none.
        assertEquals(
            "Host",
            NotificationCopy.preview(content("""{"title_label":"pulse.other","title":"Host","body":"Body"}""")).title,
        )
    }

    @Test
    fun aPrivatePulsePushShowsOnlyTheGenericLine() {
        val preview = NotificationCopy.preview(
            content("""{"title_label":"pulse.brief","body":"secret birthday words","private":true}""")
        )
        assertEquals("Your morning brief", preview.title)
        assertEquals("Pulse has something for you.", preview.body)
    }

    private fun replyTap(
        sessionId: String = "home1",
        profile: String? = null,
        reply: String? = null,
        type: String? = "response.ready",
        durableSessionId: String? = null,
        hasDecision: Boolean = false,
        hasCall: Boolean = false,
    ) = PushTap(
        sessionId = sessionId,
        profile = profile,
        reply = reply,
        type = type,
        durableSessionId = durableSessionId,
        hasDecision = hasDecision,
        hasCall = hasCall,
    )

    @Test
    fun aPulseReplyTapMatchesItsHomeChat() {
        assertTrue(replyTap().isPulseHomeReply("home1", "default"))
        assertTrue(replyTap(profile = "conduit-chan").isPulseHomeReply("home1", "Conduit-Chan"))
        // The durable id matches where the runtime id doesn't (iOS checks both).
        assertTrue(replyTap(sessionId = "live9", durableSessionId = "home1").isPulseHomeReply("home1", null))
        // No profile on the tap matches any home profile (iOS).
        assertTrue(replyTap().isPulseHomeReply("home1", "conduit-chan"))
    }

    @Test
    fun repliesDecisionsCallsAndOtherChatsNeverOpenThePulseScreen() {
        assertFalse(replyTap(reply = "words").isPulseHomeReply("home1", null))
        assertFalse(replyTap(hasDecision = true).isPulseHomeReply("home1", null))
        assertFalse(replyTap(hasCall = true).isPulseHomeReply("home1", null))
        assertFalse(replyTap(type = "call.requested").isPulseHomeReply("home1", null))
        assertFalse(replyTap(type = "approval.needed").isPulseHomeReply("home1", null))
        assertFalse(replyTap(sessionId = "other").isPulseHomeReply("home1", null))
        assertFalse(replyTap(profile = "mira").isPulseHomeReply("home1", "conduit-chan"))
        assertFalse(replyTap().isPulseHomeReply(null, null))
    }
}
