package app.conduit.android.launch

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import androidx.core.app.Person
import androidx.core.content.LocusIdCompat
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

    /** A bot's shortcut, which its Android conversation is built on (see [publishBotConversation]). */
    const val BOT_ID_PREFIX = "bot_"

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
                .filter { isIndexed(it.id) }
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

    /**
     * Replaces indexed chat shortcuts with [entries], removes stale ids, and keeps New Chat/Talk.
     * A bot that drops off the list only leaves the launcher: removing its long-lived shortcut would
     * make Android forget the conversation's settings, so that is left to [removeBotConversations].
     */
    fun publishChatShortcuts(
        context: Context,
        entries: List<ChatShortcutEntry>,
        botPhoto: (profile: String) -> Bitmap? = { null },
    ) {
        val capped = entries.take(maxChatShortcuts(context))
        val desired = capped.mapTo(HashSet()) { it.id }
        runCatching {
            val stale = ShortcutManagerCompat.getShortcuts(context, MATCH_CHAT_SHORTCUTS)
                .map { it.id }
                .filter { it.startsWith(CHAT_ID_PREFIX) && it !in desired }
            removeLongLived(context, stale)
            ShortcutManagerCompat.setDynamicShortcuts(context, baseShortcuts(context).take(maxShortcutCount(context)))
            for (i in capped.lastIndex downTo 0) {
                val entry = capped[i]
                ShortcutManagerCompat.pushDynamicShortcut(context, chatShortcut(context, entry, BASE_COUNT + i, botPhoto(entry.profile)))
            }
        }
    }

    /**
     * Publishes the bot [entry] and returns the shortcut that makes its notification an Android
     * conversation, or null before Android 11, which has none.
     */
    fun publishBotConversation(context: Context, entry: ChatShortcutEntry, photo: Bitmap?): ShortcutInfoCompat? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return runCatching {
            chatShortcut(context, entry, photo = photo).takeIf { ShortcutManagerCompat.pushDynamicShortcut(context, it) }
        }.getOrNull()
    }

    /** Ends the bot conversations whose id [isGone] picks. Android forgets the settings made for them. */
    fun removeBotConversations(context: Context, isGone: (id: String) -> Boolean) {
        runCatching {
            val gone = ShortcutManagerCompat.getShortcuts(context, MATCH_CHAT_SHORTCUTS)
                .map { it.id }
                .filter { it.startsWith(BOT_ID_PREFIX) && isGone(it) }
            removeLongLived(context, gone)
        }
    }

    private fun removeLongLived(context: Context, ids: List<String>) {
        if (ids.isEmpty()) return
        ShortcutManagerCompat.removeDynamicShortcuts(context, ids)
        ShortcutManagerCompat.removeLongLivedShortcuts(context, ids)
    }

    private fun isIndexed(id: String) = id.startsWith(CHAT_ID_PREFIX) || id.startsWith(BOT_ID_PREFIX)

    /** Resolves a `GET_THING` `thingName` against published chat shortcuts, failing closed on ambiguity. */
    fun resolvePublishedThingUri(context: Context, thingName: String): String? = runCatching {
        // Dynamic only: Android also keeps bot conversations that have left the launcher.
        val chats = ShortcutManagerCompat.getDynamicShortcuts(context)
            .filter { isIndexed(it.id) && !it.intent.dataString.isNullOrBlank() }
        ChatIndex.matchUnique(thingName, chats, partialLabels = { shortcut ->
            sequenceOf(shortcut.shortLabel.toString()) +
                shortcut.extras?.getStringArray("$ACTION_GET_THING/$PARAM_THING_NAME").orEmpty().asSequence()
        })?.intent?.dataString
    }.getOrNull()

    /** Removes every indexed chat shortcut and keeps New Chat and Talk. */
    fun clearChatShortcuts(context: Context) = publishChatShortcuts(context, emptyList())

    /** One long-lived dynamic shortcut for [entry], bound to the GET_THING capability; a bot's shows its [photo]. */
    fun chatShortcut(
        context: Context, entry: ChatShortcutEntry, rank: Int = BASE_COUNT, photo: Bitmap? = null,
    ): ShortcutInfoCompat {
        val builder = shortcutBuilder(context, entry.id, entry.shortLabel, entry.longLabel, entry.uri, rank)
            .setLongLived(true)
            .addCapabilityBinding(ACTION_GET_THING, PARAM_THING_NAME, listOf(entry.capabilityValue))
        if (entry.kind == WidgetConversationKind.Bot) {
            // No setBot(true): Android 12+ doesn't treat a shortcut with only bots in it as a conversation.
            builder.setPerson(Person.Builder().setName(entry.shortLabel).setKey(entry.id).build())
                .setLocusId(LocusIdCompat(entry.id))
            photo?.let { builder.setIcon(IconCompat.createWithBitmap(it)) }
        }
        return builder.build()
    }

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
