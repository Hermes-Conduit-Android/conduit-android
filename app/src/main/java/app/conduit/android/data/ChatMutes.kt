package app.conduit.android.data

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import java.util.Locale

/** Muted chats, per profile, as the notifier plugin keeps them (iOS `ChatMutes.swift`). */
data class ChatMutes(
    val dashboardId: String? = null,
    val mutesByProfile: Map<String, List<Mute>> = emptyMap(),
    val readProfiles: Set<String> = emptySet(),
) {
    data class Mute(
        val ids: Set<String>,
        /** Epoch millis when it ends; null = until unmuted. */
        val until: Long?,
    ) {
        fun isActive(nowMs: Long): Boolean = until == null || until > nowMs
    }

    /** How long a mute lasts, as the row's menu offers it. */
    enum class Duration(val seconds: Int?) {
        FIFTEEN_MINUTES(15 * 60),
        ONE_HOUR(60 * 60),
        ONE_DAY(24 * 60 * 60),
        UNTIL_UNMUTED(null),
    }

    /** The chat's active mute, matched by any of [sessionIds] and lasting at [nowMs]. */
    fun muteFor(sessionIds: Collection<String>, profile: String, nowMs: Long): Mute? {
        val mutes = mutesByProfile[profile] ?: return null
        return mutes.firstOrNull { mute ->
            mute.isActive(nowMs) && mute.ids.any { it in sessionIds }
        }
    }

    /** Whether a read of [dashboardId] put [profile]'s mutes here. */
    fun hasRead(profile: String, dashboardId: String?): Boolean =
        this.dashboardId == dashboardId && readProfiles.contains(profile.lowercase(Locale.ROOT))

    /** When the next timed mute lasting at [nowMs] ends; null when none does. */
    fun nextEnd(nowMs: Long): Long? =
        mutesByProfile.values.flatten().mapNotNull { it.until }.filter { it > nowMs }.minOrNull()

    /** Without the mutes that ended by [nowMs]; empty profiles go too. */
    fun droppingEnded(nowMs: Long): ChatMutes {
        val lasting = mutesByProfile.mapNotNull { (profile, mutes) ->
            mutes.filter { it.isActive(nowMs) }.takeIf { it.isNotEmpty() }?.let { profile to it }
        }.toMap()
        return copy(mutesByProfile = lasting)
    }

    /** A profile's mutes as its plugin read them; another dashboard's are dropped first. */
    fun replacing(mutes: List<Mute>, profile: String, dashboardId: String?): ChatMutes {
        val base = if (this.dashboardId == dashboardId) this else ChatMutes(dashboardId = dashboardId)
        val byProfile = base.mutesByProfile.toMutableMap()
        if (mutes.isEmpty()) byProfile.remove(profile) else byProfile[profile] = mutes
        return base.copy(
            mutesByProfile = byProfile,
            readProfiles = base.readProfiles + profile.lowercase(Locale.ROOT),
        )
    }

    /** The chat muted for [duration], or unmuted when [duration] is null. */
    fun setting(sessionIds: Collection<String>, duration: Duration?, profile: String, nowMs: Long): ChatMutes {
        val ids = sessionIds.toSet()
        val kept = (mutesByProfile[profile] ?: emptyList()).filter { mute ->
            mute.isActive(nowMs) && mute.ids.none { it in ids }
        }
        val mutes = if (duration != null) {
            kept + Mute(ids, duration.seconds?.let { nowMs + it * 1000L })
        } else {
            kept
        }
        val byProfile = mutesByProfile.toMutableMap()
        if (mutes.isEmpty()) byProfile.remove(profile) else byProfile[profile] = mutes
        return copy(mutesByProfile = byProfile)
    }

    companion object {
        const val CAPABILITY = "chat-mute"
        const val PATH = "/api/plugins/conduit_push/notifications/muted-chats"
        const val MAX_IDS = 16

        /** The ids a mute is sent under: the chat's own, capped at [MAX_IDS]. */
        fun idsFor(session: app.conduit.android.proto.SessionSummary): List<String> =
            listOf(session.id.trim()).filter { it.isNotEmpty() }.distinct().take(MAX_IDS)

        /**
         * The PUT's body. [muteSeconds] null mutes until unmuted (JSON null),
         * a number mutes for that many seconds, and 0 unmutes the chat.
         */
        fun body(sessionIds: Collection<String>, muteSeconds: Int?): JsonObject = buildJsonObject {
            put("session_ids", JsonArray(sessionIds.distinct().take(MAX_IDS).map { JsonPrimitive(it) }))
            put("mute_s", muteSeconds?.let { JsonPrimitive(it) } ?: JsonNull)
        }

        /** Reads the route's `chats` rows against the device clock; null when the answer is not one. */
        fun mutesFrom(answer: JsonObject, nowMs: Long): List<Mute>? {
            val rows = answer["chats"] as? JsonArray ?: return null
            return rows.mapNotNull { element ->
                val row = element as? JsonObject ?: return@mapNotNull null
                val ids = (row["session_ids"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.contentOrNull }
                    .orEmpty()
                if (ids.isEmpty()) return@mapNotNull null
                val remaining = row["remaining_s"]
                if (remaining == null || remaining is JsonNull) {
                    Mute(ids.toSet(), until = null)
                } else {
                    val seconds = (remaining as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull
                        ?: return@mapNotNull null
                    Mute(ids.toSet(), until = nowMs + (seconds * 1000).toLong())
                }
            }
        }
    }
}
