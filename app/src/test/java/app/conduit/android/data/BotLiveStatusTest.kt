package app.conduit.android.data

import app.conduit.android.proto.GroupDecoders
import app.conduit.android.proto.GroupRoom
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The status pill's rooms and running chats, after iOS SessionLiveStatusIndex / talkingRooms(of:). */
class BotLiveStatusTest {
    private fun json(text: String): JsonElement = Json.parseToJsonElement(text)

    private fun row(id: String, key: String, status: String, scoped: Boolean = true) =
        """{"id":"$id","session_key":"$key","status":"$status"${if (scoped) ""","source":"authority"""" else ""}}"""

    private fun room(id: String, name: String, updated: Double, vararg profiles: String, disbanded: Boolean = false): GroupRoom =
        GroupDecoders.room(
            json(
                """{"room_id":"$id","name":"$name","updated_at":$updated,${if (disbanded) "\"disbanded_at\":1," else ""}
                "members":[${profiles.joinToString(",") { """{"member_id":"$it","profile":"$it","handle":"$it","display_name":"$it"}""" }}]}""",
            ),
        )!!

    @Test
    fun `chats count running and waiting rows of a profile scoped registry`() {
        val rows = BotLiveStatus.rows(json("""{"sessions":[${row("r1", "s1", "working")},${row("r2", "s2", "waiting")},${row("r3", "s3", "starting")},${row("r4", "s4", "idle")},{"status":"working"}]}"""))
        assertEquals(4, rows.size)
        assertEquals(BotLiveChats(waiting = 1, working = 1), BotLiveStatus.chats(rows))
    }

    @Test
    fun `a legacy registry without a source can't be counted as one bot's`() {
        val rows = BotLiveStatus.rows(json("""{"sessions":[${row("r1", "s1", "working", scoped = false)}]}"""))
        assertNull(BotLiveStatus.chats(rows))
        assertEquals(emptyList<BotLiveStatus.Row>(), BotLiveStatus.rows(null))
        assertEquals(BotLiveChats(), BotLiveStatus.chats(emptyList()))
    }

    @Test
    fun `a workstream's chat is left out by either id`() {
        val rows = BotLiveStatus.rows(json("""{"sessions":[${row("r1", "s1", "working")},${row("r2", "s2", "waiting")},${row("r3", "s3", "working")}]}"""))
        assertEquals(BotLiveChats(waiting = 0, working = 1), BotLiveStatus.chats(rows, setOf("s1", "r2")))
    }

    @Test
    fun `talking rooms are the bot's, talking, newest first, not disbanded`() {
        val rooms = listOf(
            room("a", "Old", 1.0, "ann", "bo"),
            room("b", "New", 5.0, "Ann"),
            room("c", "Not mine", 9.0, "bo"),
            room("d", "Gone", 9.5, "ann", disbanded = true),
            room("e", "Quiet", 7.0, "ann"),
        )
        val talking = setOf("a", "b", "c", "d")
        assertEquals(listOf("New", "Old"), BotLiveStatus.talkingRoomNames("ann", rooms, talking))
        assertEquals(emptyList<String>(), BotLiveStatus.talkingRoomNames("ann", rooms, emptySet()))
    }

    @Test
    fun `reading rooms keeps a room through two failed reads then drops it`() = runBlocking {
        var working = true
        var fail = false
        val roomJson = """{"room_id":"a","name":"A","members":[]}"""
        val api = GroupsApi { method, _ ->
            check(method == "groups.state")
            if (fail) throw java.io.IOException("down")
            json("""{"room":$roomJson,"driver_status":{"working":$working}}""")
        }
        val rooms = listOf(room("a", "A", 1.0, "ann"))
        var state = BotLiveStatus.readTalking(api, rooms)
        assertEquals(setOf("a"), state.ids)
        fail = true
        state = BotLiveStatus.readTalking(api, rooms, state)
        assertEquals(setOf("a"), state.ids)
        state = BotLiveStatus.readTalking(api, rooms, state)
        assertEquals(setOf("a"), state.ids)
        state = BotLiveStatus.readTalking(api, rooms, state)
        assertEquals(emptySet<String>(), state.ids)
        fail = false; working = false
        assertEquals(emptySet<String>(), BotLiveStatus.readTalking(api, rooms, state).ids)
    }

    @Test
    fun `pill says rooms and chats once their feeds are read`() {
        assertEquals(BotPortraitStatus.InRooms(listOf("Trip")), BotPortraitStatus.of(null, listOf("Trip"), null))
        assertEquals(BotPortraitStatus.Replying(null), BotPortraitStatus.of(null, emptyList(), BotLiveChats(working = 1)))
        assertEquals(BotPortraitStatus.NeedsYou(2), BotPortraitStatus.of(BotWorkSnapshot(isOn = true, needsYouCount = 1), emptyList(), BotLiveChats(waiting = 1)))
    }

    @Test
    fun `work feed names the workstream chats`() {
        val snap = BotWorkFeed.snapshot(
            Json.parseToJsonElement("""{"ok":true,"policy":"on","counts":{},"work":[
                {"ref":"w1","kind":"workstream","session_id":"s1"},
                {"ref":"w2","kind":"workstream","session_id":"s2","from_call":"phone"},
                {"ref":"a1","kind":"ask_out","session_id":"s3"}],"workstream_sessions":["s9",""]}""") as kotlinx.serialization.json.JsonObject,
        )!!
        assertEquals(setOf("s1", "s9"), snap.workstreamSessionIds)
    }
}
