package app.conduit.android.data

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlin.math.truncate

/** One scheduled-job result from Hermes' `inbox.list` RPC (iOS `HermesInboxItem`). */
data class HermesInboxItem(
    val sessionId: String,
    val jobId: String,
    val jobName: String,
    val deliveredAtSeconds: Double,
    val preview: String,
    val unread: Boolean,
    val running: Boolean,
) {
    val displayName: String get() = jobName.trim().ifEmpty { jobId.trim().ifEmpty { sessionId } }
    val trimmedPreview: String get() = preview.trim()
}

/** Decoded payload of Hermes' `inbox.list` RPC. */
data class HermesInboxListResponse(val items: List<HermesInboxItem>, val unreadCount: Int) {
    companion object {
        const val DEFAULT_LIMIT = 200
    }
}

/** Decoders for Hermes' `inbox.list` and `inbox.read` JSON-RPC results. */
object HermesInboxParse {

    fun decodeList(element: JsonElement): HermesInboxListResponse {
        val obj = element as? JsonObject ?: return HermesInboxListResponse(emptyList(), 0)
        val items = (obj["items"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.let(::decodeItem) }
        val unread = exactInt(obj["unread_count"])?.coerceAtLeast(0) ?: items.count { it.unread }
        return HermesInboxListResponse(items, unread)
    }

    fun decodeReadResult(element: JsonElement, requestedRead: Boolean): Boolean =
        (element as? JsonObject)?.bool("unread") ?: !requestedRead

    private fun decodeItem(obj: JsonObject): HermesInboxItem? {
        val sessionId = obj.str("session_id")?.trim().orEmpty().ifEmpty { return null }
        val jobId = obj.str("job_id").orEmpty()
        return HermesInboxItem(
            sessionId = sessionId,
            jobId = jobId,
            jobName = obj.str("job_name") ?: jobId,
            deliveredAtSeconds = (obj["delivered_at"] as? JsonPrimitive)
                ?.takeIf { !it.isString }?.doubleOrNull?.takeIf { it.isFinite() } ?: 0.0,
            preview = obj.str("preview").orEmpty(),
            unread = obj.bool("unread") ?: false,
            running = obj.bool("running") ?: false,
        )
    }

    private fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.bool(key: String) = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull

    private fun exactInt(element: JsonElement?): Int? {
        val p = (element as? JsonPrimitive)?.takeIf { !it.isString } ?: return null
        p.longOrNull?.let { return if (it in Int.MIN_VALUE..Int.MAX_VALUE) it.toInt() else null }
        val d = p.doubleOrNull ?: return null
        return if (d.isFinite() && d == truncate(d) && d in Int.MIN_VALUE.toDouble()..Int.MAX_VALUE.toDouble()) d.toInt() else null
    }
}

/** Identifies one optimistic read/unread write so overlapping toggles cannot settle each other. */
data class HermesInboxWriteToken(internal val id: Int)

enum class HermesInboxAvailability { UNKNOWN, AVAILABLE, UNSUPPORTED }

enum class HermesInboxReadOutcome { CHANGED, UNCHANGED, FAILED }

/**
 * Pure, scope-isolated state for the active dashboard's Hermes scheduled-job Inbox
 * (mirrors iOS `HermesInboxState`).
 */
data class HermesInboxState(
    val scope: String = "",
    val availability: HermesInboxAvailability = HermesInboxAvailability.UNKNOWN,
    val loaded: Boolean = false,
    val loadError: String? = null,
    val refreshError: String? = null,
    val items: List<HermesInboxItem> = emptyList(),
    val unreadCount: Int = 0,
    val readStateEpoch: Int = 0,
    val pendingWrites: Map<String, Boolean> = emptyMap(),
    val pendingBaselines: Map<String, Boolean> = emptyMap(),
    val pendingWriteTokens: Map<String, HermesInboxWriteToken> = emptyMap(),
    private val nextWriteTokenId: Int = 0,
) {
    val available: Boolean get() = availability == HermesInboxAvailability.AVAILABLE
    val unsupported: Boolean get() = availability == HermesInboxAvailability.UNSUPPORTED

    fun enterScope(nextScope: String, resetAvailability: Boolean = false): HermesInboxState {
        val nextAvailability = if (resetAvailability) HermesInboxAvailability.UNKNOWN else availability
        if (scope == nextScope) return if (nextAvailability == availability) this else copy(availability = nextAvailability)
        return cleared(scope = nextScope, availability = nextAvailability)
    }

    fun resetForSignOut(): HermesInboxState = cleared(availability = HermesInboxAvailability.UNKNOWN)

    fun settledSnapshot(): HermesInboxState {
        if (pendingBaselines.isEmpty() && pendingWrites.isEmpty() && pendingWriteTokens.isEmpty()) return this
        return pendingBaselines.entries
            .fold(this) { acc, (id, baseline) -> acc.withItemUnread(id, baseline) }
            .copy(pendingWrites = emptyMap(), pendingBaselines = emptyMap(), pendingWriteTokens = emptyMap())
    }

    fun applyList(
        response: HermesInboxListResponse,
        inScope: String,
        fetchedAtEpoch: Int? = null,
    ): Pair<HermesInboxState, Boolean> {
        if (scope != inScope || (fetchedAtEpoch != null && fetchedAtEpoch != readStateEpoch)) return this to false
        var adjustedUnread = response.unreadCount
        val writes = pendingWrites.toMutableMap()
        val baselines = pendingBaselines.toMutableMap()
        val tokens = pendingWriteTokens.toMutableMap()
        val merged = response.items.map { item ->
            val desired = writes[item.sessionId] ?: return@map item
            if (item.unread == desired) {
                writes.remove(item.sessionId)
                baselines.remove(item.sessionId)
                tokens.remove(item.sessionId)
                item
            } else {
                adjustedUnread += if (desired) 1 else -1
                item.copy(unread = desired)
            }
        }
        return copy(
            availability = HermesInboxAvailability.AVAILABLE,
            loaded = true,
            loadError = null,
            refreshError = null,
            items = merged,
            unreadCount = adjustedUnread.coerceAtLeast(0),
            pendingWrites = writes,
            pendingBaselines = baselines,
            pendingWriteTokens = tokens,
        ) to true
    }

    fun applyUnsupported(inScope: String): HermesInboxState =
        if (scope == inScope) cleared(availability = HermesInboxAvailability.UNSUPPORTED) else this

    fun applyError(message: String, inScope: String): HermesInboxState = when {
        scope != inScope -> this
        !loaded -> copy(loadError = message)
        else -> copy(refreshError = message)
    }

    fun beginOptimisticRead(
        sessionId: String,
        read: Boolean,
        inScope: String,
    ): Pair<HermesInboxState, HermesInboxWriteToken?> {
        if (scope != inScope) return this to null
        val desiredUnread = !read
        val item = items.firstOrNull { it.sessionId == sessionId } ?: return this to null
        if (item.unread == desiredUnread) return this to null
        val token = HermesInboxWriteToken(nextWriteTokenId + 1)
        val baselines = if (sessionId in pendingWrites) pendingBaselines else pendingBaselines + (sessionId to item.unread)
        return withItemUnread(sessionId, desiredUnread).copy(
            pendingWrites = pendingWrites + (sessionId to desiredUnread),
            pendingBaselines = baselines,
            pendingWriteTokens = pendingWriteTokens + (sessionId to token),
            nextWriteTokenId = token.id,
        ) to token
    }

    fun confirmOptimisticRead(
        sessionId: String,
        unread: Boolean,
        token: HermesInboxWriteToken,
        inScope: String,
    ): HermesInboxState {
        if (scope != inScope) return this
        if (pendingWriteTokens[sessionId] != token) {
            return if (sessionId in pendingWrites) {
                copy(pendingBaselines = pendingBaselines + (sessionId to unread))
            } else {
                withItemUnread(sessionId, unread).copy(readStateEpoch = readStateEpoch + 1)
            }
        }
        return withoutPending(sessionId)
            .withItemUnread(sessionId, unread)
            .copy(readStateEpoch = readStateEpoch + 1)
    }

    fun rollbackOptimisticRead(
        sessionId: String,
        read: Boolean,
        token: HermesInboxWriteToken,
        inScope: String,
    ): HermesInboxState {
        if (scope != inScope || pendingWriteTokens[sessionId] != token) return this
        val baseline = pendingBaselines[sessionId] ?: read
        val next = withoutPending(sessionId).copy(readStateEpoch = readStateEpoch + 1)
        val current = next.items.firstOrNull { it.sessionId == sessionId }
        return if (current != null && current.unread == !read) next.withItemUnread(sessionId, baseline) else next
    }

    fun isRunningSession(sessionId: String?): Boolean =
        !sessionId.isNullOrEmpty() && items.any { it.sessionId == sessionId && it.running }

    private fun cleared(scope: String = this.scope, availability: HermesInboxAvailability = this.availability) = copy(
        scope = scope,
        availability = availability,
        loaded = false,
        loadError = null,
        refreshError = null,
        items = emptyList(),
        unreadCount = 0,
        pendingWrites = emptyMap(),
        pendingBaselines = emptyMap(),
        pendingWriteTokens = emptyMap(),
    )

    private fun withoutPending(sessionId: String) = copy(
        pendingWrites = pendingWrites - sessionId,
        pendingBaselines = pendingBaselines - sessionId,
        pendingWriteTokens = pendingWriteTokens - sessionId,
    )

    private fun withItemUnread(sessionId: String, unread: Boolean): HermesInboxState {
        val index = items.indexOfFirst { it.sessionId == sessionId }
        if (index < 0 || items[index].unread == unread) return this
        return copy(
            items = items.toMutableList().apply { this[index] = this[index].copy(unread = unread) },
            unreadCount = (unreadCount + if (unread) 1 else -1).coerceAtLeast(0),
        )
    }

    companion object {
        fun scopeKey(dashboardId: String?, profile: String): String =
            "${dashboardId.orEmpty()}\u0000${profile.trim().ifEmpty { "default" }}"
    }
}
