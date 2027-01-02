package app.conduit.android.data

import android.content.Context

/**
 * The Chats list's open/closed sections (iOS `ChatListSections`, #696). The
 * closed ones are kept on this phone as "lastSevenDays,older", the same set
 * iOS closes on a first launch (`ChatListSection.collapsedByDefault`).
 *
 * The Chats list starts from [load] and writes [save] on every toggle, so a
 * section closed before a relaunch stays closed (iOS
 * `V2ChatsView.collapsedSectionsKey`, kept in `UserDefaults`).
 */
object ChatListSections {
    /** The saved key iOS uses, kept as is so the two names line up. */
    const val KEY = "conduit.v2.collapsedChatSections"

    /** Every section, in the order a saved value names them: iOS `allCases`, then Android's Projects shelf. */
    val KEYS = listOf("pinned", "today", "yesterday", "lastSevenDays", "older", "projects_shelf", "folders")

    /** A first launch shows today's and yesterday's chats and closes the rest. */
    val COLLAPSED_BY_DEFAULT: Set<String> = setOf("lastSevenDays", "older")

    /**
     * The closed sections a stored value names. Nothing stored is the
     * default; an empty string is every section open, and unknown names are
     * dropped (iOS `ChatListSection.collapsed(from:)`).
     */
    fun collapsed(fromStored: String?): Set<String> {
        if (fromStored == null) return COLLAPSED_BY_DEFAULT
        return fromStored.split(",").filter { it in KEYS }.toSet()
    }

    /** What is saved for [collapsed]: the named sections, comma-joined, in [KEYS] order. */
    fun stored(collapsed: Set<String>): String =
        KEYS.filter { it in collapsed }.joinToString(",")

    /** The saved sections, or the default when nothing is stored. */
    fun load(context: Context): Set<String> =
        collapsed(prefs(context).getString(KEY, null))

    /** Keep the sections as they are now. */
    fun save(context: Context, collapsed: Set<String>) {
        prefs(context).edit().putString(KEY, stored(collapsed)).apply()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private const val PREFS_NAME = "conduit_device"
}
