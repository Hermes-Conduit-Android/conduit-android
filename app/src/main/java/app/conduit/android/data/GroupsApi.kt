package app.conduit.android.data

import app.conduit.android.net.RpcError
import app.conduit.android.proto.BotProfile
import app.conduit.android.proto.GroupCapabilities
import app.conduit.android.proto.GroupDecoders
import app.conduit.android.proto.GroupDriverStatus
import app.conduit.android.proto.GroupLogPage
import app.conduit.android.proto.GroupPendingApproval
import app.conduit.android.proto.GroupRoom
import app.conduit.android.proto.GroupRoomContext
import app.conduit.android.proto.GroupSendResult
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException

/** One gateway call, unscoped: rooms are gateway-wide, so no `profile` is added. */
fun interface GroupsRpc {
    suspend fun call(method: String, params: JsonObject?): JsonElement
}

/**
 * The hosted Group Chat JSON-RPC calls (iOS `HermesClient` "Group Chats":
 * `groupsCapabilities`, `groupsList`, `groupsCreate`, `groupsState`,
 * `groupsSend`, `groupsLog`, `groupsStop`, `groupsDisband`, `groupsApprove`).
 */
class GroupsApi(private val rpc: GroupsRpc) {

    /** Null when the gateway has no Group Chat (it lacks the method or its foundation). */
    suspend fun capabilities(): GroupCapabilities? {
        val result = try {
            rpc.call("groups.capabilities", null)
        } catch (e: RpcError) {
            if (e.code == METHOD_NOT_FOUND) return null else throw e
        }
        return GroupDecoders.capabilities(result) ?: throw IOException(INVALID)
    }

    /** Rooms hosted by this gateway, most recently changed first. */
    suspend fun list(includeDisbanded: Boolean = false): List<GroupRoom> {
        val result = rpc.call("groups.list", buildJsonObject { put("include_disbanded", includeDisbanded) })
        val rows = (result as? JsonObject)?.get("rooms") as? kotlinx.serialization.json.JsonArray
            ?: throw IOException(INVALID)
        return rows.mapNotNull { GroupDecoders.room(it) }
    }

    /**
     * Creates a room. [roomId] is the client-minted identity and idempotency
     * key, so a retry of an ambiguous create reuses it instead of forking a twin.
     */
    suspend fun create(roomId: String, name: String, bots: List<BotProfile>): GroupRoom {
        val handles = GroupMentions.roomHandles(bots)
            ?: throw IllegalArgumentException(
                tr("Two of these bots would claim the same @handle. Rename one bot's title, then try again."),
            )
        val members = buildJsonArray {
            bots.zip(handles).forEach { (bot, handle) ->
                add(
                    buildJsonObject {
                        put("member_id", bot.name)
                        put("profile", bot.name)
                        put("handle", handle)
                        put("display_name", bot.displayLabel)
                    },
                )
            }
        }
        val result = rpc.call(
            "groups.create",
            buildJsonObject { put("room_id", roomId); put("name", name); put("members", members) },
        )
        return GroupDecoders.room((result as? JsonObject)?.get("room")) ?: throw IOException(INVALID)
    }

    /** A room's authority state and live driver view; tombstones are opted into so a poller can see a disband. */
    suspend fun state(roomId: String, includeDisbanded: Boolean = true): Pair<GroupRoom, GroupDriverStatus?> {
        val result = rpc.call(
            "groups.state",
            buildJsonObject { put("room_id", roomId); put("include_disbanded", includeDisbanded) },
        ) as? JsonObject ?: throw IOException(INVALID)
        val room = GroupDecoders.room(result["room"]) ?: throw IOException(INVALID)
        return room to GroupDecoders.driverStatus(result["driver_status"], result["context"])
    }

    /** One monotonic log delta after [sinceSeq]. */
    suspend fun log(roomId: String, sinceSeq: Int, limit: Int? = null): GroupLogPage {
        val result = rpc.call(
            "groups.log",
            buildJsonObject {
                put("room_id", roomId)
                put("since_seq", sinceSeq)
                put("include_disbanded", false)
                limit?.let { put("limit", it) }
            },
        )
        return GroupDecoders.logPage(result) ?: throw IOException(INVALID)
    }

    /**
     * Appends one `message.user` event. Idempotent by [eventId]: a retry
     * after an ambiguous failure must reuse it. The payload is exactly
     * `{text, thread_id}`; a new message opens a thread of its own.
     */
    suspend fun send(roomId: String, eventId: String, text: String, threadId: String = eventId): GroupSendResult {
        val result = rpc.call(
            "groups.send",
            buildJsonObject {
                put("room_id", roomId)
                put("event_id", eventId)
                put("payload", buildJsonObject { put("text", text); put("thread_id", threadId) })
            },
        ) as? JsonObject ?: throw IOException(INVALID)
        val event = GroupDecoders.event(result["event"]) ?: throw IOException(INVALID)
        return GroupSendResult(
            event = event,
            accepted = (result["accepted"] as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: true,
            driverStarted = (result["driver_started"] as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: false,
        )
    }

    /** Cancels queued or running work in a room; returns how many were cancelled. */
    suspend fun stop(roomId: String): Int {
        val result = rpc.call("groups.stop", buildJsonObject { put("room_id", roomId) })
        return GroupDecoders.wholeNumber((result as? JsonObject)?.get("cancelled")) ?: 0
    }

    /** Permanently tombstones a room. */
    suspend fun disband(roomId: String) {
        rpc.call("groups.disband", buildJsonObject { put("room_id", roomId) })
    }

    /** Renames a room (`groups.rename`, offered only when advertised). */
    suspend fun rename(roomId: String, name: String) {
        rpc.call("groups.rename", buildJsonObject { put("room_id", roomId); put("name", name) })
    }

    /**
     * Saves the room's purpose, shared notes and, when [includeRouting], who
     * answers (`groups.context`, iOS `groupsContext`). Idempotent by
     * [eventId]; returns the settings the host kept.
     */
    suspend fun context(roomId: String, eventId: String, context: GroupRoomContext, includeRouting: Boolean): GroupRoomContext {
        val result = rpc.call(
            "groups.context",
            buildJsonObject {
                put("room_id", roomId)
                put("event_id", eventId)
                put("purpose", context.purpose)
                put("notes", context.notes)
                if (includeRouting) {
                    put("routing", context.routing.wire)
                    put("lead_member_id", context.leadMemberId)
                }
            },
        ) as? JsonObject ?: throw IOException(INVALID)
        return GroupDecoders.context(result["context"]) ?: throw IOException(INVALID)
    }

    /** Gives a discussion paused at its cap another budget of rounds and messages (`groups.continue`). */
    suspend fun continueDiscussion(roomId: String, discussionEventId: String) {
        rpc.call(
            "groups.continue",
            buildJsonObject { put("room_id", roomId); put("discussion_event_id", discussionEventId) },
        )
    }

    /**
     * Answers one member's pending approval. Every field comes from the
     * `pending_actions` row; false when the gateway answered but resolved
     * nothing (the request had settled elsewhere).
     */
    suspend fun approve(roomId: String, approval: GroupPendingApproval, choice: String): Boolean {
        val result = rpc.call(
            "groups.approve",
            buildJsonObject {
                put("room_id", roomId)
                put("member_id", approval.memberId)
                put("task_id", approval.taskId)
                put("execution_generation", approval.executionGeneration)
                put("choice", choice)
                put("request_id", approval.requestId)
            },
        )
        val resolved = ((result as? JsonObject)?.get("result") as? JsonObject)?.get("resolved") ?: return true
        return (GroupDecoders.wholeNumber(resolved) ?: 1) > 0
    }

    private companion object {
        const val METHOD_NOT_FOUND = -32601
        const val INVALID = "Hermes sent a group chat reply Conduit didn't understand. Updating Hermes and Conduit usually fixes this."
    }
}
