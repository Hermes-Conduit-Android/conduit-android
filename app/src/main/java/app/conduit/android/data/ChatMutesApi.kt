package app.conduit.android.data

import kotlinx.serialization.json.JsonObject

/**
 * The notifier plugin's muted-chats route (iOS `AppState+ChatMute.swift`).
 * A [set] with no duration unmutes the chat (`mute_s` 0). Failures propagate;
 * the caller decides what to show. Pure Kotlin: the caller supplies the request.
 */
class ChatMutesApi(
    private val request: suspend (method: String, path: String, body: JsonObject?) -> JsonObject,
    private val profile: () -> String,
) {
    /** GET the profile's mutes, read against the device clock; null on a non-answer. */
    suspend fun read(nowMs: Long = System.currentTimeMillis()): List<ChatMutes.Mute>? =
        ChatMutes.mutesFrom(request("GET", ChatMutes.PATH, null), nowMs)

    /**
     * PUT a mute for [duration], or unmute when [duration] is null. Returns
     * the host's mutes read against the device clock; null on a non-answer.
     */
    suspend fun set(
        ids: Collection<String>,
        duration: ChatMutes.Duration?,
        nowMs: Long = System.currentTimeMillis(),
    ): List<ChatMutes.Mute>? {
        val seconds = if (duration == null) 0 else duration.seconds
        val body = ChatMutes.body(ids, seconds)
        return ChatMutes.mutesFrom(request("PUT", ChatMutes.PATH, body), nowMs)
    }
}
