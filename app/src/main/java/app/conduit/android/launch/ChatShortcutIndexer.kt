package app.conduit.android.launch

import app.conduit.android.data.Credentials
import app.conduit.android.data.SavedDashboardEntry
import app.conduit.android.data.SessionManagement
import app.conduit.android.proto.BotCanonicalSession
import app.conduit.android.proto.BotProfile
import app.conduit.android.proto.SessionSummary
import app.conduit.android.push.NotificationCopy
import java.net.URLEncoder
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Signed-in dashboard and profile labels used to build chat shortcuts. */
data class ChatIndexContext(val dashboardId: String, val dashboardLabel: String, val profile: String)

/** One indexed chat ready to publish as a long-lived launcher shortcut (titles/labels only). */
data class ChatShortcutEntry(
    val id: String,
    val kind: WidgetConversationKind,
    val profile: String,
    val sessionId: String,
    val shortLabel: String,
    val longLabel: String,
    val capabilityValue: String,
    val uri: String,
)

/**
 * Pure chat-title index: pinned chats first, then recent chats, with up to two
 * slots reserved for bots so high chat volume does not crowd them out.
 * Excludes archived, cron, blank and unroutable rows; never reads message previews.
 */
object ChatIndex {
    private const val SHORT_MAX = 30
    private const val LONG_MAX = 120
    private const val RESERVED_BOT_SLOTS = 2
    private val WHITESPACE = Regex("\\s+")

    /** Signed-in dashboard and profile labels for the chat index, or null when signed out or biometric-locked. */
    fun contextFor(credentials: Credentials?, entry: SavedDashboardEntry?): ChatIndexContext? {
        if (credentials == null || credentials.requireBiometric) return null
        val baseUrl = credentials.baseUrl.ifBlank { entry?.baseUrl.orEmpty() }
        val dashboardId = entry?.id?.trim()?.ifEmpty { null } ?: baseUrl
        val label = entry?.displayName?.trim()?.ifEmpty { null } ?: SavedDashboardEntry.hostOf(baseUrl)
        return ChatIndexContext(dashboardId, label, credentials.profile)
    }

    /** Deterministic `chat_<hash>` id over dashboard, kind, profile and session identity. */
    fun shortcutId(dashboardId: String, kind: WidgetConversationKind, profile: String, sessionId: String): String =
        AppShortcuts.CHAT_ID_PREFIX + hash("${dashboardId.trim().lowercase()}|${kind.raw}|$profile|$sessionId")

    /**
     * `bot_<dashboard hash>_<bot hash>`. Android keeps a person's priority, silence and sound for a bot
     * under this id, so it leaves out the session, which changes under a Bot Chat.
     */
    fun botShortcutId(dashboardId: String, profile: String): String =
        botShortcutPrefix(dashboardId) + hash(profile.trim().lowercase())

    /** What the ids of all of one dashboard's bots start with. */
    fun botShortcutPrefix(dashboardId: String): String = "${AppShortcuts.BOT_ID_PREFIX}${hash(dashboardId.trim().lowercase())}_"

    private fun hash(text: String): String = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
        .take(8).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    fun build(
        context: ChatIndexContext?,
        sessions: List<SessionSummary> = emptyList(),
        pinnedIds: List<String> = emptyList(),
        bots: List<BotProfile> = emptyList(),
        limit: Int = 10,
    ): List<ChatShortcutEntry> {
        val dashboardId = context?.dashboardId?.trim().orEmpty()
        if (context == null || dashboardId.isEmpty() || limit <= 0) return emptyList()
        val workspace = WidgetWorkspaceId(dashboardId, context.profile.trim().ifEmpty { "default" })
        val dashboardLabel = clean(context.dashboardLabel)
        val seen = HashSet<String>()

        fun widgetUri(kind: WidgetConversationKind, profile: String, sessionId: String): String? {
            if (!isSafeRouteId(sessionId)) return null
            val ws = if (kind == WidgetConversationKind.Dashboard) WidgetWorkspaceId(dashboardId, profile) else workspace
            val botName = profile.takeIf { kind == WidgetConversationKind.Bot }
            val ref = WidgetConversationReference(kind, profile, botName, sessionId, isUnverified = false)
            val link = WidgetLaunchLink.create(WidgetLaunchAction.Resume, ws, ref) ?: return null
            return link.url.takeIf { WidgetLaunchLink.parse(it)?.reference?.sessionId == sessionId }
        }

        fun entry(kind: WidgetConversationKind, profile: String, sessionId: String, rawTitle: String, uri: String?): ChatShortcutEntry? {
            if (uri == null) return null
            val title = clean(rawTitle).ifEmpty { return null }
            val id = when (kind) {
                WidgetConversationKind.Bot -> botShortcutId(dashboardId, profile)
                WidgetConversationKind.Dashboard -> shortcutId(dashboardId, kind, profile, sessionId)
            }
            if (!seen.add(id)) return null
            val dashPart = if (dashboardLabel.isNotEmpty()) " · $dashboardLabel" else ""
            val profPart = clean(profile).let { if (it.isNotEmpty()) " — $it" else "" }
            // Android titles a bot's conversation with its long label, so that is only the bot's name.
            val longLabel = clip(if (kind == WidgetConversationKind.Bot) title else "$title$dashPart$profPart", LONG_MAX)
            return ChatShortcutEntry(
                id, kind, profile, sessionId, clip(title, SHORT_MAX), longLabel, clip(title, LONG_MAX), uri,
            )
        }

        fun sessionEntry(row: SessionSummary?): ChatShortcutEntry? {
            if (row == null || !isSafeRouteId(row.id) || row.title.isBlank() || row.archived || SessionManagement.isCron(row)) return null
            val profile = row.profile?.trim()?.ifEmpty { null } ?: workspace.profile
            val uri = widgetUri(WidgetConversationKind.Dashboard, profile, row.id)
                ?: sessionLinkUri(row.id, profile, dashboardId)
            return entry(WidgetConversationKind.Dashboard, profile, row.id, row.title, uri)
        }

        val byId = sessions.associateBy { it.id }
        val sessionEntries = (pinnedIds.asSequence().mapNotNull { byId[it] } + sessions.asSequence())
            .mapNotNull(::sessionEntry)
            .take(limit)
            .toList()

        val botEntries = BotProfile.displayOrder(bots).asSequence()
            .filterNot { it.isHiddenByMeta }
            .mapNotNull { bot ->
                val profile = bot.name.trim().ifEmpty { return@mapNotNull null }
                val sessionId = bot.canonicalSessionId.orEmpty()
                val uri = sessionId.takeIf { it.isNotBlank() }?.let { widgetUri(WidgetConversationKind.Bot, profile, it) }
                    ?: "conduit://bot/${enc(profile)}".takeIf { ConduitBotLink.parse(it)?.profile == profile }
                // An unnamed main bot is called what its notifications call it.
                val name = bot.displayLabel.takeUnless { it.equals("default", ignoreCase = true) } ?: NotificationCopy.mainBotName
                entry(WidgetConversationKind.Bot, profile, sessionId, name, uri)
            }
            .take(limit)
            .toList()

        val reservedBots = minOf(botEntries.size, (limit / 2).coerceAtMost(RESERVED_BOT_SLOTS))
        val keptSessions = sessionEntries.take(limit - reservedBots)
        val keptBots = botEntries.take(limit - keptSessions.size)
        return keptSessions + keptBots
    }

    /** The entry [build] makes for a bot, from the little a notification knows of it. */
    fun botEntry(context: ChatIndexContext?, profile: String, name: String, sessionId: String?): ChatShortcutEntry? {
        val session = sessionId?.let { BotCanonicalSession(it, resolvedId = null, lastActive = null, preview = null) }
        return build(context, bots = listOf(BotProfile(name = profile, displayName = name, canonicalSession = session)), limit = 1).singleOrNull()
    }

    /** Prefers a unique exact match over [exactLabels], then a unique substring match over [partialLabels]; fails closed on ambiguity. */
    internal fun <T> matchUnique(
        query: String,
        items: List<T>,
        partialLabels: (T) -> Sequence<String>,
        exactLabels: (T) -> Sequence<String> = partialLabels,
    ): T? {
        val target = clean(query)
        if (target.isEmpty() || items.isEmpty()) return null
        val exact = items.filter { item -> exactLabels(item).any { clean(it).equals(target, ignoreCase = true) } }
        if (exact.isNotEmpty()) return exact.singleOrNull()
        return items.filter { item -> partialLabels(item).any { clean(it).contains(target, ignoreCase = true) } }.singleOrNull()
    }

    /** Matches a `GET_THING` `thingName` query against indexed [entries], failing closed on ambiguity. */
    fun matchThingName(query: String, entries: List<ChatShortcutEntry>): ChatShortcutEntry? = matchUnique(
        query = query,
        items = entries,
        partialLabels = { sequenceOf(it.capabilityValue, it.shortLabel) },
        exactLabels = {
            if (it.kind == WidgetConversationKind.Bot) sequenceOf(it.capabilityValue, it.shortLabel, it.profile)
            else sequenceOf(it.capabilityValue, it.shortLabel)
        },
    )

    private fun sessionLinkUri(sessionId: String, profile: String, dashboardId: String): String? {
        val base = "conduit://session/${enc(sessionId)}?profile=${enc(profile)}"
        return listOf("$base&dashboard=${enc(dashboardId)}", base).firstOrNull {
            ConduitSessionLink.parse(it)?.let { p -> p.sessionId == sessionId && p.profile == profile } == true
        }
    }

    /** Keeps ids safe for [app.conduit.android.ui.ChatStoredRoute.build], which embeds ids unencoded. */
    private fun isSafeRouteId(value: String): Boolean =
        value.isNotEmpty() && value != "." && value != ".." && value.none { it in "/?#%" || it.isWhitespace() }

    private fun enc(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")
    private fun clean(value: String) = WHITESPACE.replace(value.trim(), " ")
    private fun clip(value: String, max: Int) = if (value.length <= max) value else value.take(max - 1).trimEnd() + "…"
}

/**
 * Debounces chat-index updates (2 s) and publishes long-lived shortcuts; [clear] runs immediately.
 */
class ChatShortcutIndexer(
    private val scope: CoroutineScope,
    private val contextProvider: () -> ChatIndexContext?,
    private val publish: (List<ChatShortcutEntry>) -> Unit,
    private val maxEntriesProvider: () -> Int = { 10 },
    private val debounceMs: Long = AppShortcuts.CHAT_INDEX_DEBOUNCE_MS,
) {
    private val lock = Any()
    private var sessions: List<SessionSummary> = emptyList()
    private var pinnedIds: List<String> = emptyList()
    private var bots: List<BotProfile> = emptyList()
    private var latestEntries: List<ChatShortcutEntry> = emptyList()
    private var job: Job? = null
    private var generation = 0L

    /** Resolves a `GET_THING` `thingName` against the latest indexed entries (or live inputs if unbuilt). */
    fun resolveThingName(query: String): ChatShortcutEntry? {
        val ctx = contextProvider() ?: return null
        val (cached, s, p, b) = synchronized(lock) {
            listOf(latestEntries, sessions, pinnedIds, bots)
        }
        @Suppress("UNCHECKED_CAST")
        val entries = (cached as List<ChatShortcutEntry>).ifEmpty {
            ChatIndex.build(
                context = ctx,
                sessions = s as List<SessionSummary>,
                pinnedIds = p as List<String>,
                bots = b as List<BotProfile>,
                limit = maxEntriesProvider(),
            )
        }
        return ChatIndex.matchThingName(query, entries)
    }

    fun updateSessions(rows: List<SessionSummary>, pinnedIds: List<String>) = update {
        sessions = rows
        this.pinnedIds = pinnedIds
    }

    fun updateBots(roster: List<BotProfile>) = update { bots = roster }

    /** Cancels any pending debounce and clears cached inputs and published chat shortcuts immediately. */
    fun clear() = synchronized(lock) {
        sessions = emptyList()
        pinnedIds = emptyList()
        bots = emptyList()
        cancelAndClearLocked()
    }

    /** Re-checks context availability: clears shortcuts immediately if unavailable, else schedules a debounced publish. */
    fun refresh() {
        if (contextProvider() == null) {
            synchronized(lock) { cancelAndClearLocked() }
        } else {
            update {}
        }
    }

    private fun cancelAndClearLocked() {
        generation++
        job?.cancel()
        job = null
        latestEntries = emptyList()
        publish(emptyList())
    }

    private fun update(mutate: () -> Unit) = synchronized(lock) {
        mutate()
        val gen = ++generation
        job?.cancel()
        job = scope.launch {
            delay(debounceMs)
            val (s, p, b) = synchronized(lock) { Triple(sessions, pinnedIds, bots) }
            val entries = ChatIndex.build(contextProvider(), s, p, b, maxEntriesProvider())
            synchronized(lock) {
                if (gen == generation) {
                    latestEntries = entries
                    publish(entries)
                }
            }
        }
    }
}
