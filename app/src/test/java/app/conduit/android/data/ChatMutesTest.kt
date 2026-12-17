package app.conduit.android.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatMutesTest {
    private val now = 1_000_000L

    @Test
    fun `setting a duration mutes the chat until it ends`() {
        val mutes = ChatMutes().setting(
            listOf("s1"),
            ChatMutes.Duration.FIFTEEN_MINUTES,
            "default",
            now,
        )
        val mute = mutes.muteFor(listOf("s1"), "default", now)
        assertNotNull(mute)
        assertEquals(now + 15 * 60 * 1000L, mute!!.until)
        assertNotNull(mutes.muteFor(listOf("s1"), "default", now + 15 * 60 * 1000L - 1))
        assertNull(mutes.muteFor(listOf("s1"), "default", now + 15 * 60 * 1000L))
        assertNull(mutes.muteFor(listOf("s1"), "default", now + 15 * 60 * 1000L + 1))
    }

    @Test
    fun `until unmuted keeps the mute with a null until`() {
        val mutes = ChatMutes().setting(
            listOf("s1"),
            ChatMutes.Duration.UNTIL_UNMUTED,
            "default",
            now,
        )
        val mute = mutes.muteFor(listOf("s1"), "default", now)
        assertNotNull(mute)
        assertNull(mute!!.until)
        assertTrue(mute.isActive(Long.MAX_VALUE))
        assertNotNull(mutes.muteFor(listOf("s1"), "default", Long.MAX_VALUE))
    }

    @Test
    fun `unmuting removes only that chat's mute`() {
        val muted = ChatMutes()
            .setting(listOf("s1"), ChatMutes.Duration.ONE_HOUR, "default", now)
            .setting(listOf("s2"), ChatMutes.Duration.ONE_HOUR, "default", now)
        val unmuted = muted.setting(listOf("s1"), null, "default", now)
        assertNull(unmuted.muteFor(listOf("s1"), "default", now))
        assertNotNull(unmuted.muteFor(listOf("s2"), "default", now))
    }

    @Test
    fun `ids are capped at 16`() {
        val ids = (1..20).map { "s$it" }
        val body = ChatMutes.body(ids, 60)
        val sent = body["session_ids"]!!.jsonArray
        assertEquals(16, sent.size)
        assertEquals(ids.take(16), sent.map { (it as JsonPrimitive).content })
        assertEquals(16, ChatMutes.MAX_IDS)
    }

    @Test
    fun `body carries mute_s as seconds, null, and 0`() {
        val timed = Json.parseToJsonElement(ChatMutes.body(listOf("s1"), 3600).toString()).jsonObject
        assertEquals(3600, (timed["mute_s"] as JsonPrimitive).int)

        val untilUnmuted = Json.parseToJsonElement(ChatMutes.body(listOf("s1"), null).toString()).jsonObject
        assertTrue(untilUnmuted["mute_s"] is JsonNull)

        val unmuted = Json.parseToJsonElement(ChatMutes.body(listOf("s1"), 0).toString()).jsonObject
        assertEquals(0, (unmuted["mute_s"] as JsonPrimitive).int)
    }

    @Test
    fun `mutesFrom reads remaining_s against the device clock and treats null as until unmuted`() {
        val answer = buildJsonObject {
            put(
                "chats",
                JsonArray(
                    listOf(
                        buildJsonObject {
                            put("session_ids", JsonArray(listOf(JsonPrimitive("a"), JsonPrimitive("b"))))
                            put("remaining_s", 60)
                        },
                        buildJsonObject {
                            put("session_ids", JsonArray(listOf(JsonPrimitive("c"))))
                            put("remaining_s", JsonNull)
                        },
                        buildJsonObject {
                            put("session_ids", JsonArray(emptyList()))
                            put("remaining_s", 30)
                        },
                        buildJsonObject {
                            put("session_ids", JsonArray(listOf(JsonPrimitive("d"))))
                        },
                    ),
                ),
            )
        }
        val mutes = ChatMutes.mutesFrom(answer, now)!!
        assertEquals(3, mutes.size)
        assertEquals(setOf("a", "b"), mutes[0].ids)
        assertEquals(now + 60_000L, mutes[0].until)
        assertEquals(setOf("c"), mutes[1].ids)
        assertNull(mutes[1].until)
        assertEquals(setOf("d"), mutes[2].ids)
        assertNull(mutes[2].until)
        assertNull(ChatMutes.mutesFrom(JsonObject(emptyMap()), now))
    }

    @Test
    fun `a read from another dashboard replaces the old mutes`() {
        val first = ChatMutes().replacing(
            listOf(ChatMutes.Mute(setOf("a"), until = null)),
            "default",
            "dash-1",
        )
        assertTrue(first.hasRead("DEFAULT", "dash-1"))
        assertNotNull(first.muteFor(listOf("a"), "default", now))

        val second = first.replacing(
            listOf(ChatMutes.Mute(setOf("b"), until = null)),
            "default",
            "dash-2",
        )
        assertEquals("dash-2", second.dashboardId)
        assertNull(second.muteFor(listOf("a"), "default", now))
        assertNotNull(second.muteFor(listOf("b"), "default", now))
        assertTrue(second.hasRead("default", "dash-2"))
        assertFalse(second.hasRead("default", "dash-1"))
    }

    @Test
    fun `droppingEnded removes only ended mutes`() {
        val mutes = ChatMutes(
            mutesByProfile = mapOf(
                "default" to listOf(
                    ChatMutes.Mute(setOf("ended"), until = now),
                    ChatMutes.Mute(setOf("active"), until = now + 1000),
                    ChatMutes.Mute(setOf("forever"), until = null),
                ),
                "other" to listOf(
                    ChatMutes.Mute(setOf("gone"), until = now - 1),
                ),
            ),
        ).droppingEnded(now)
        assertEquals(setOf("default"), mutes.mutesByProfile.keys)
        assertEquals(setOf("active", "forever"), mutes.mutesByProfile["default"]!!.flatMap { it.ids }.toSet())
    }
}
