package app.conduit.android.proto

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HermesNoticeTest {

    private fun event(type: String, payload: JsonObject, sessionId: String = "live-1"): JsonObject =
        buildJsonObject {
            put("type", type)
            put("session_id", sessionId)
            put("payload", payload)
        }

    @Test
    fun `notification show parses every level and optional fields`() {
        for ((wire, level) in listOf(
            "info" to NoticeLevel.Info,
            "warn" to NoticeLevel.Warn,
            "error" to NoticeLevel.Error,
            "success" to NoticeLevel.Success,
        )) {
            val parsed = Parse.event(
                event(
                    "notification.show",
                    buildJsonObject {
                        put("text", "  Notice text  ")
                        put("key", "  credits.usage  ")
                        put("id", "  n-1  ")
                        put("level", " $wire ")
                        put("detail", "  More detail  ")
                    },
                ),
            )
            val notice = (parsed as StreamEvent.Notice).notice
            assertEquals("Notice text", notice.text)
            assertEquals("credits.usage", notice.key)
            assertEquals("n-1", notice.id)
            assertEquals(level, notice.level)
            assertEquals("More detail", notice.detail)
            assertEquals("$wire", notice.level.wire)
            assertEquals("conduit.notice.$wire", notice.displayKind)
        }
    }

    @Test
    fun `notification show defaults unknown level to info and ignores blank optionals`() {
        val notice = HermesNotice.parsePayload(
            buildJsonObject {
                put("text", "Hello")
                put("level", "bogus")
                put("key", "   ")
                put("id", "")
                put("detail", " ")
            },
        )!!
        assertEquals(NoticeLevel.Info, notice.level)
        assertNull(notice.key)
        assertNull(notice.id)
        assertNull(notice.detail)
    }

    @Test
    fun `notification show without text is ignored`() {
        assertNull(HermesNotice.parsePayload(buildJsonObject { put("level", "warn") }))
        assertNull(HermesNotice.parsePayload(buildJsonObject { put("text", "   ") }))
        assertNull(Parse.event(event("notification.show", buildJsonObject { put("text", "") })))
    }

    @Test
    fun `notification clear parses key and scope`() {
        val account = Parse.event(
            event(
                "notification.clear",
                buildJsonObject {
                    put("key", "  credits.usage  ")
                    put("scope", "account")
                },
            ),
        ) as StreamEvent.NoticeClear
        assertEquals("credits.usage", account.key)
        assertTrue(account.everyChat)

        val chat = Parse.event(
            event(
                "notification.clear",
                buildJsonObject {
                    put("key", "credits.usage")
                    put("scope", "session")
                },
            ),
        ) as StreamEvent.NoticeClear
        assertFalse(chat.everyChat)

        val noScope = Parse.event(
            event("notification.clear", buildJsonObject { put("key", "credits.usage") }),
        ) as StreamEvent.NoticeClear
        assertFalse(noScope.everyChat)

        assertNull(Parse.event(event("notification.clear", buildJsonObject { put("key", "  ") })))
        assertNull(Parse.event(event("notification.clear", buildJsonObject {})))
    }

    @Test
    fun `shownText strips a leading symbol and variation selector`() {
        assertEquals("Low disk", HermesNotice.shownText("\u26A0 Low disk"))
        assertEquals("Low disk", HermesNotice.shownText("\u26A0\uFE0F Low disk"))
        assertEquals("Item", HermesNotice.shownText("\u2022 Item"))
        assertEquals("Done", HermesNotice.shownText("\u2713 Done"))
        assertEquals("Failed", HermesNotice.shownText("\u2715 Failed"))
        assertEquals("Cross", HermesNotice.shownText("\u2717 Cross"))
        assertEquals("Info", HermesNotice.shownText("\u2139 Info"))
        assertEquals("Check", HermesNotice.shownText("\u2714 Check"))
        assertEquals("Blocked", HermesNotice.shownText("\u274C Blocked"))
        assertEquals("Normal text", HermesNotice.shownText("Normal text"))
        assertEquals("\u26A0", HermesNotice.shownText("\u26A0"))
        assertEquals("\u26A0\uFE0F", HermesNotice.shownText("\u26A0\uFE0F"))
        assertEquals("\u2022", HermesNotice.shownText("\u2022"))
    }

    @Test
    fun `row id and display kind round-trip`() {
        assertEquals("slash-notice-chat-1-credits.usage", HermesNotice.rowId("credits.usage", "chat-1"))
        assertEquals(NoticeLevel.Info, HermesNotice.levelFromDisplayKind("conduit.notice.info"))
        assertEquals(NoticeLevel.Warn, HermesNotice.levelFromDisplayKind("conduit.notice.warn"))
        assertEquals(NoticeLevel.Error, HermesNotice.levelFromDisplayKind("conduit.notice.error"))
        assertEquals(NoticeLevel.Success, HermesNotice.levelFromDisplayKind("conduit.notice.success"))
        assertEquals(NoticeLevel.Info, HermesNotice.levelFromDisplayKind("conduit.notice.unknown"))
        assertNull(HermesNotice.levelFromDisplayKind("cron_job"))
        assertNull(HermesNotice.levelFromDisplayKind(null))
    }

    @Test
    fun `parse event tolerates a params frame`() {
        val frame = Json.parseToJsonElement(
            """{"method":"event","params":{"type":"notification.show","session_id":"s1","payload":{"text":"Hi","level":"success"}}}""",
        ) as JsonObject
        val parsed = Parse.event(frame) as StreamEvent.Notice
        assertEquals("s1", parsed.sessionId)
        assertEquals("Hi", parsed.notice.text)
        assertEquals(NoticeLevel.Success, parsed.notice.level)
    }

    @Test
    fun `rowId handles keyed, explicit id, and generated uuid forms`() {
        val keyed = HermesNotice("credits.usage", "n1", "Low", NoticeLevel.Warn, null)
        val withId = HermesNotice(null, "n1", "Once", NoticeLevel.Info, null)
        val generated = HermesNotice(null, null, "Anon", NoticeLevel.Info, null)
        assertEquals("slash-notice-chat-1-credits.usage", keyed.rowId("chat-1"))
        assertEquals("slash-notice-n1", withId.rowId("chat-1"))
        assertTrue(generated.rowId("chat-1").startsWith("slash-notice-"))
        assertTrue(generated.rowId("chat-1") != generated.rowId("chat-1"))
    }

    @Test
    fun `mixed-case level, NBSP mark trimming, and non-string text rejection`() {
        assertEquals(NoticeLevel.Warn, NoticeLevel.fromWire("  WaRn "))
        assertEquals("Low disk", HermesNotice.shownText("\u26A0\u00A0Low disk"))
        assertEquals("\u26A0   ", HermesNotice.shownText("\u26A0   "))
        val nonString = Json.parseToJsonElement(
            """{"type":"notification.show","session_id":"s1","payload":{"text":123}}""",
        ) as JsonObject
        assertNull(Parse.event(nonString))
    }
}
