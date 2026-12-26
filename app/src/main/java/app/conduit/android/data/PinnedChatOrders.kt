package app.conduit.android.data

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import app.conduit.android.proto.SessionSummary

/**
 * The order set with Reorder pinned chats, kept on this phone for each dashboard and profile (iOS
 * `PinnedChatOrder`): Hermes keeps whether a chat is pinned, not where it sits. Chats are named by
 * [SessionSummary.pinId], so a compacted one keeps its place.
 */
class PinnedChatOrders(private val prefs: SharedPreferences) {

    /**
     * The pinned chats [ids] in the saved order. One it doesn't name was pinned since and goes on
     * top; without a saved order they stay as they came.
     */
    fun arrange(dashboardId: String?, profile: String, ids: List<String>, rows: List<SessionSummary>): List<String> {
        val place = saved(key(dashboardId, profile)).withIndex().associate { it.value to it.index }
        if (place.isEmpty()) return ids
        val byId = rows.associateBy { it.id }
        return ids.sortedBy { id -> (byId[id]?.pinIds ?: setOf(id)).mapNotNull(place::get).minOrNull() ?: -1 }
    }

    /** Keeps the order of [shown], every pinned chat the list has. One it doesn't have now keeps its place too. */
    fun save(dashboardId: String?, profile: String, shown: List<SessionSummary>) {
        val key = key(dashboardId, profile)
        val ids = shown.map { it.pinId }.distinct()
        val olderIds = shown.flatMap { it.pinIds } - ids.toSet()
        keep(key, FeedOrder.merge(saved(key) - olderIds.toSet(), ids))
    }

    /**
     * After a live listing: a chat it lists and [pins] no longer holds was unpinned elsewhere, and
     * leaves the order as one unpinned here does. A chat it doesn't list keeps its place, and a listing
     * that marks nothing pinned changes nothing: the list an older host falls back to carries no pins.
     */
    fun dropUnpinned(dashboardId: String?, profile: String, pins: List<String>, rows: List<SessionSummary>) {
        if (rows.none { it.pinned }) return
        val key = key(dashboardId, profile)
        val held = pins.toSet()
        val (pinned, unpinned) = rows.partition { it.id in held }
        keep(key, saved(key) - (unpinned.flatMap { it.pinIds }.toSet() - pinned.flatMap { it.pinIds }.toSet()))
    }

    /** A chat pinned, unpinned or gone leaves the order, so pinning it again puts it on top. */
    fun drop(dashboardId: String?, profile: String, chat: SessionSummary) {
        val key = key(dashboardId, profile)
        keep(key, saved(key) - chat.pinIds)
    }

    private fun saved(key: String): List<String> =
        prefs.getString(key, null)?.split('\n')?.filter { it.isNotEmpty() }.orEmpty()

    private fun keep(key: String, ids: List<String>) {
        if (ids == saved(key)) return
        prefs.edit { if (ids.isEmpty()) remove(key) else putString(key, ids.joinToString("\n")) }
    }

    companion object {
        fun prefs(context: Context): SharedPreferences =
            context.applicationContext.getSharedPreferences("conduit_pinned_chat_order", Context.MODE_PRIVATE)

        /** A removed dashboard takes its orders with it. */
        fun forgetDashboard(prefs: SharedPreferences, dashboardId: String) {
            prefs.edit { prefs.all.keys.filter { it.startsWith("$dashboardId|") }.forEach(::remove) }
        }

        private fun key(dashboardId: String?, profile: String) = "${dashboardId.orEmpty()}|${profile.trim().lowercase()}"
    }
}
