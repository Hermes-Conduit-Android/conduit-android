package app.conduit.android.launch

import android.content.Context
import android.content.Intent
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.core.net.toUri
import app.conduit.android.MainActivity
import app.conduit.android.R
import app.conduit.android.data.tr

/**
 * Launcher shortcuts: New Chat, Talk, and long-lived dynamic shortcuts for
 * indexed chats bound to `actions.intent.GET_THING` (titles/labels only).
 * Send to Hermes (`ConduitActionActivity`), Log to Hermes (`LogToHermesReceiver`),
 * and Call a Bot (`CallBotAction`) live in their own entry points; Ask Hermes
 * About Screen's pending-screenshot bridge lives in `ScreenQuestion.kt`.
 */
object AppShortcuts {
    const val CHAT_INDEX_DEBOUNCE_MS = 2_000L
    const val ACTION_GET_THING = "actions.intent.GET_THING"
    const val PARAM_THING_NAME = "thing.name"
    const val EXTRA_THING_NAME = "thingName"
    const val CHAT_ID_PREFIX = "chat_"

    private const val BASE_COUNT = 2
    private const val DEFAULT_MAX_SHORTCUTS = 5
    private const val MAX_CHAT_SHORTCUTS = 10
    private const val MATCH_CHAT_SHORTCUTS =
        ShortcutManagerCompat.FLAG_MATCH_DYNAMIC or ShortcutManagerCompat.FLAG_MATCH_CACHED

    /** Publishes New Chat and Talk while keeping already indexed chats untouched on the launcher. */
    fun publish(context: Context) {
        runCatching {
            val max = maxShortcutCount(context)
            val base = baseShortcuts(context).take(max)
            val maxChats = (max - base.size).coerceAtLeast(0)
            val dynamic = ShortcutManagerCompat.getDynamicShortcuts(context)
            val overflow = dynamic
                .filter { it.id.startsWith(CHAT_ID_PREFIX) }
                .sortedBy { it.rank }
                .drop(maxChats)
                .map { it.id }
            if (overflow.isNotEmpty()) {
                ShortcutManagerCompat.removeDynamicShortcuts(context, overflow)
            }
            val stalePerBot = dynamic.map { it.id }.filter { it.startsWith("talk_") || it.startsWith("call_") }
            if (stalePerBot.isNotEmpty()) {
                ShortcutManagerCompat.removeDynamicShortcuts(context, stalePerBot)
            }
            ShortcutManagerCompat.addDynamicShortcuts(context, base)
        }
    }

    /** How many indexed chat shortcuts fit beside New Chat and Talk. */
    fun maxChatShortcuts(context: Context): Int =
        (maxShortcutCount(context) - BASE_COUNT).coerceIn(0, MAX_CHAT_SHORTCUTS)

    /** Replaces indexed chat shortcuts with [entries], removes stale ids, and keeps New Chat/Talk. */
    fun publishChatShortcuts(context: Context, entries: List<ChatShortcutEntry>) {
        val capped = entries.take(maxChatShortcuts(context))
        val desired = capped.mapTo(HashSet()) { it.id }
        runCatching {
            val stale = ShortcutManagerCompat.getShortcuts(context, MATCH_CHAT_SHORTCUTS)
                .map { it.id }
                .filter { it.startsWith(CHAT_ID_PREFIX) && it !in desired }
            if (stale.isNotEmpty()) {
                ShortcutManagerCompat.removeDynamicShortcuts(context, stale)
                ShortcutManagerCompat.removeLongLivedShortcuts(context, stale)
            }
            ShortcutManagerCompat.setDynamicShortcuts(context, baseShortcuts(context).take(maxShortcutCount(context)))
            for (i in capped.lastIndex downTo 0) {
                ShortcutManagerCompat.pushDynamicShortcut(context, chatShortcut(context, capped[i], BASE_COUNT + i))
            }
        }
    }

    /** Resolves a `GET_THING` `thingName` against published chat shortcuts, failing closed on ambiguity. */
    fun resolvePublishedThingUri(context: Context, thingName: String): String? = runCatching {
        val chats = ShortcutManagerCompat.getShortcuts(context, MATCH_CHAT_SHORTCUTS)
            .filter { it.id.startsWith(CHAT_ID_PREFIX) && !it.intent.dataString.isNullOrBlank() }
        ChatIndex.matchUnique(thingName, chats, partialLabels = { shortcut ->
            sequenceOf(shortcut.shortLabel.toString()) +
                shortcut.extras?.getStringArray("$ACTION_GET_THING/$PARAM_THING_NAME").orEmpty().asSequence()
        })?.intent?.dataString
    }.getOrNull()

    /** Removes every indexed chat shortcut and keeps New Chat and Talk. */
    fun clearChatShortcuts(context: Context) = publishChatShortcuts(context, emptyList())

    /** One long-lived dynamic shortcut for [entry], bound to the GET_THING capability. */
    fun chatShortcut(context: Context, entry: ChatShortcutEntry, rank: Int = BASE_COUNT): ShortcutInfoCompat =
        shortcutBuilder(context, entry.id, entry.shortLabel, entry.longLabel, entry.uri, rank)
            .setLongLived(true)
            .addCapabilityBinding(ACTION_GET_THING, PARAM_THING_NAME, listOf(entry.capabilityValue))
            .build()

    private fun baseShortcuts(context: Context): List<ShortcutInfoCompat> = listOf(
        tr("New Chat").let { shortcutBuilder(context, "new_chat", it, it, WidgetLaunchLink.NEW_CHAT.url, 0).build() },
        tr("Talk").let { shortcutBuilder(context, "talk", it, it, WidgetLaunchLink.TALK.url, 1).build() },
    )

    private fun shortcutBuilder(
        context: Context, id: String, shortLabel: String, longLabel: String, uri: String, rank: Int,
    ): ShortcutInfoCompat.Builder = ShortcutInfoCompat.Builder(context, id)
        .setShortLabel(shortLabel)
        .setLongLabel(longLabel)
        .setRank(rank)
        .setIcon(IconCompat.createWithResource(context, R.mipmap.ic_launcher))
        .setIntent(
            Intent(Intent.ACTION_VIEW, uri.toUri(), context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        )

    private fun maxShortcutCount(context: Context): Int =
        runCatching { ShortcutManagerCompat.getMaxShortcutCountPerActivity(context) }
            .getOrDefault(DEFAULT_MAX_SHORTCUTS)
            .takeIf { it > 0 } ?: DEFAULT_MAX_SHORTCUTS
}
