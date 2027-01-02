package app.conduit.android.data

import app.conduit.android.net.DashboardHttpException
import app.conduit.android.proto.Parse
import app.conduit.android.proto.SessionSummary
import app.conduit.android.push.DashboardRequest
import app.conduit.android.ui.ChatStoredRoute
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/** What one dashboard keeps on this phone ahead of time (Settings > Offline chats). */
@Serializable
data class OfflineChats(
    val wifiOnly: Boolean = true,
    /** The bots turned on, by profile. */
    val bots: Map<String, OfflineBot> = emptyMap(),
)

@Serializable
data class OfflineBot(
    /** Chats with a message in the last this many days are kept. */
    val days: Int,
    /** Also chats other people or their bots are in. */
    val groupChats: Boolean = false,
) {
    /** Chats with no message since are too old at [now]. */
    fun cutoff(now: Long): Long = now - days * 24 * 60 * 60 * 1000L
}

/**
 * Keeps the chats of the bots the user chose on this phone, those never opened too, so
 * [SavedChatSearch] finds them with no connection. Only the dashboard on screen is read.
 *
 * It is gentle on the host: one request at a time, with a pause as long as the last answer took. What
 * is saved already is the only progress kept, so a run that is cut off goes on from there.
 */
class OfflineChatKeeper(
    private val cache: ChatCache,
    private val scope: CoroutineScope,
    /** The signed-in dashboard's address; null while signed out or locked. */
    private val dashboard: () -> String?,
    /** Requests that fail once another dashboard, or none, is signed in. */
    private val requests: (dashboard: String) -> DashboardRequest?,
    private val isOnline: (wifiOnly: Boolean) -> Boolean,
    private val onScheduleChanged: () -> Unit = {},
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val pause: suspend (Long) -> Unit = { delay(it) },
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    /** The run under way: which bot, and how many of the chats it lacks are saved. */
    data class Progress(val profile: String, val saved: Int, val total: Int)

    enum class Outcome { DONE, TRY_LATER }

    private val _progress = MutableStateFlow<Progress?>(null)
    val progress: StateFlow<Progress?> = _progress.asStateFlow()

    /** Bots with more chats in their days than there is room for. */
    private val _full = MutableStateFlow<Set<String>>(emptySet())
    val full: StateFlow<Set<String>> = _full.asStateFlow()

    private val running = Mutex()
    private val choosing = Mutex()
    /** Goes up when another account signs in at an address: what a run before that still gets is the last one's. */
    private val accounts = AtomicInteger()
    private var job: Job? = null
    /** The dashboard of the last run that finished, and when. */
    @Volatile private var lastDone: Pair<String, Long>? = null

    /** Whether any bot of the signed-in dashboard is on; null while that can't be told. */
    fun isOn(): Boolean? {
        val chats = cache.offlineChatsOrNull(dashboard() ?: return false) ?: return null
        return chats.bots.isNotEmpty()
    }

    fun wifiOnly(): Boolean = dashboard()?.let { cache.offlineChats(it).wifiOnly } != false

    /** Saves a choice from the settings screen, forgets what it no longer covers and fetches what it adds. False when it couldn't be saved. */
    suspend fun choose(dashboard: String, chats: OfflineChats): Boolean = withContext(NonCancellable) {
        val account = accounts.get()
        // In the order they were made, or the first of two quick choices could be the one that stays.
        choosing.withLock {
            val saved = withContext(dispatcher) {
                // Another account signed in meanwhile: its cleanup wins over a choice made before it.
                if (accounts.get() != account) {
                    false
                } else {
                    val before = cache.offlineChats(dashboard).bots.keys
                    val ok = cache.setOfflineChats(dashboard, chats)
                    if (ok) {
                        (before + chats.bots.keys).forEach { profile -> dropUncovered(dashboard, profile, chats.bots[profile]) }
                        onScheduleChanged()
                        start(now = true)
                    }
                    ok
                }
            }
            saved
        }
    }

    /**
     * Another account signs in at the same address: forget everything the last one had here, the
     * chats it opened too, and every bot choice. False when something couldn't be deleted. No key is
     * needed, so a missing key never stops a sign-in.
     */
    suspend fun forget(address: String): Boolean = withContext(dispatcher) {
        // Before the cleanup, so a chat on its way is either saved in time to be cleaned up or not at all.
        accounts.incrementAndGet()
        // No choice of the last account, still being saved, may land after the wipe.
        choosing.withLock {
            val wiped = cache.wipeDashboard(address)
            // Again, for a run that started meanwhile with the last choice; any after this finds every bot off.
            accounts.incrementAndGet()
            if (wiped) {
                _progress.value = null
                _full.value = emptySet()
                lastDone = null
                onScheduleChanged()
            }
            wiped
        }
    }

    /** Runs in the app's own scope; unless [now], not again soon after a run that finished. */
    @Synchronized
    fun start(now: Boolean = false) {
        val before = job
        if (!now && before?.isActive == true) return
        job = scope.launch {
            before?.cancelAndJoin()
            run(skipRecent = !now)
        }
    }

    /** One pass over every bot that is on. */
    suspend fun run(skipRecent: Boolean = false): Outcome = running.withLock {
        withContext(dispatcher) {
            val account = accounts.get()
            val dashboard = dashboard() ?: return@withContext Outcome.DONE
            val last = lastDone
            if (skipRecent && last?.first == dashboard && clock() - last.second in 0 until MIN_GAP_MS) return@withContext Outcome.DONE
            val chats = cache.offlineChatsOrNull(dashboard) ?: return@withContext Outcome.TRY_LATER
            if (chats.bots.isEmpty()) return@withContext Outcome.DONE
            val request = requests(dashboard) ?: return@withContext Outcome.TRY_LATER
            try {
                val host = Host(dashboard, request, account)
                _full.value = emptySet()
                chats.bots.forEach { (profile, bot) ->
                    try {
                        fetch(host, profile, bot)
                    } catch (e: DashboardHttpException) {
                        // A busy host is a reason to wait; one that won't list a single bot's chats is not.
                        if (e.status in BUSY) throw e
                    }
                }
                if (host.isCurrent()) lastDone = dashboard to clock()
                Outcome.DONE
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // No connection, a busy host, another dashboard or an answer that makes no sense: the next run goes on from here.
                Outcome.TRY_LATER
            } finally {
                _progress.value = null
            }
        }
    }

    private inner class Host(val dashboard: String, private val request: DashboardRequest, private val account: Int) {
        private var rest = 0L

        fun isCurrent(): Boolean = accounts.get() == account

        suspend fun get(path: String, profile: String, query: List<Pair<String, String>>): JsonObject {
            if (rest > 0) pause(rest)
            // Locked or signed out meanwhile.
            if (this@OfflineChatKeeper.dashboard() != dashboard) throw IOException("the dashboard is closed")
            if (!isOnline(cache.offlineChats(dashboard).wifiOnly)) throw IOException("not on an allowed network")
            // Requests leave the default profile out, and the host then answers for all of them, or for its own.
            val named = if (profile == ChatStoredRoute.DEFAULT_PROFILE) listOf("profile" to profile) else emptyList()
            val asked = clock()
            return request.request("GET", path, profile, named + query, null)
                .also {
                    rest = (clock() - asked).coerceIn(MIN_REST_MS, MAX_REST_MS)
                    if (!isCurrent()) throw IOException("another account signed in")
                }
        }
    }

    private class Listed(val chat: SessionSummary, val shared: Boolean) {
        val saidAt: Long = ChatCache.epochMs(chat.updatedAt) ?: 0L
    }

    private suspend fun fetch(host: Host, profile: String, bot: OfflineBot) {
        val (listed, complete) = list(host, profile, bot.cutoff(clock()))
        val wanted = listed.filter { bot.groupChats || !it.shared }
        val ids = wanted.mapTo(HashSet()) { it.chat.id }
        dropUncovered(host.dashboard, profile, bot, host::isCurrent)
        // Deleted, archived or compacted into another chat on the host, so not kept here either.
        if (complete) cache.dropFetched(host.dashboard, profile) { it.sessionId in ids || !host.isCurrent() }

        val copies = cache.savedChats(host.dashboard, profile).associate { it.sessionId to it.upTo }
        val missing = wanted.filter { (copies[it.chat.id] ?: -1L) < it.saidAt }.sortedByDescending { it.saidAt }
        _full.value -= profile
        var refused = 0
        var isFull = false
        missing.forEachIndexed { index, next ->
            // The ones after it are older still, so they don't fit either; a copy that is here is still brought up to date.
            if (isFull && next.chat.id !in copies) return@forEachIndexed
            _progress.value = Progress(profile, index, missing.size)
            val messages = try {
                // A message sent while the pages were read moves them, so one row can come twice.
                Parse.transcript(rows(host, profile, next.chat.id)).distinctBy { it.id }
            } catch (e: DashboardHttpException) {
                // Deleted since the list was read, or a chat the host can't read: the others still can be.
                refused += 1
                if (e.status in BUSY || refused == MAX_REFUSED) throw e
                return@forEachIndexed
            }
            when (cache.saveFetched(host.dashboard, profile, next.chat, next.shared, messages, host::isCurrent)) {
                ChatCache.Kept.SAVED, ChatCache.Kept.UNWANTED -> Unit
                ChatCache.Kept.FULL -> {
                    _full.value += profile
                    isFull = true
                }
                ChatCache.Kept.FAILED -> throw IOException("the copy couldn't be saved")
            }
        }
    }

    /** The chats with a message since [cutoff], newest first, and whether that is all of them. */
    private suspend fun list(host: Host, profile: String, cutoff: Long): Pair<List<Listed>, Boolean> {
        val listed = LinkedHashMap<String, Listed>()
        repeat(MAX_LIST_PAGES) { page ->
            val answer = host.get(
                SESSIONS_PATH,
                profile,
                Connection.SESSION_LIST_CHAT_QUERY + listOf("limit" to "$LIST_PAGE", "offset" to "${page * LIST_PAGE}"),
            )
            val raw = (answer["sessions"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
            // A store the host couldn't read answers with no chats: a failure, not an empty list.
            if (raw.isEmpty() && (answer["errors"] as? JsonArray).orEmpty().isNotEmpty()) throw IOException("the host couldn't list chats")
            val shared = raw.filter(::isShared).mapTo(HashSet()) { it.text("id") }
            val rows = Parse.dashboardSessions(answer, profile)
            val recent = rows.filter { (ChatCache.epochMs(it.updatedAt) ?: 0L) >= cutoff }
            recent.forEach { listed[it.id] = Listed(it, shared = it.id in shared) }
            // Pinned chats come first whatever their age, so only an old chat that isn't pinned is the end.
            // A row without a time can't say where the cutoff falls: the next pages can.
            // A page can also be short because an older host drops rows after cutting it.
            val total = (answer["total"] as? JsonPrimitive)?.intOrNull ?: 0
            // A page with no rows only ends the list when the host says it has no more.
            val last = if (raw.isEmpty()) {
                total <= page * LIST_PAGE
            } else {
                raw.size < LIST_PAGE && total <= (page + 1) * LIST_PAGE
            }
            val past = rows.any { row -> !row.pinned && ChatCache.epochMs(row.updatedAt)?.let { it < cutoff } == true }
            if (last || past) return listed.values.toList() to true
        }
        return listed.values.toList() to false
    }

    /** A chat's rows, oldest first. */
    private suspend fun rows(host: Host, profile: String, sessionId: String): JsonArray {
        val path = "/api/sessions/${URLEncoder.encode(sessionId, "UTF-8").replace("+", "%20")}/messages"
        val pages = ArrayDeque<JsonArray>()
        repeat(MAX_CHAT_PAGES) {
            val answer = host.get(
                path,
                profile,
                listOf(
                    "limit" to "$CHAT_PAGE",
                    "offset" to "${pages.sumOf { it.size }}",
                    "order" to "latest",
                    "include_compacted" to "true",
                    // Pictures stay on the host, and a tool's answer is cut to a line.
                    "inline_images" to "false",
                    "tool_preview_chars" to "200",
                ),
            )
            val rows = (answer["messages"] ?: answer["data"] ?: answer["_array"]) as? JsonArray
                ?: throw IOException("the host sent no messages")
            // An older host sends the whole chat, or its start, whatever was asked.
            if ((answer["pagination"] as? JsonObject)?.text("order") != "latest") return rows
            pages.addFirst(rows)
            if (rows.size < CHAT_PAGE) return JsonArray(pages.flatten())
        }
        return JsonArray(pages.flatten())
    }

    private fun dropUncovered(dashboard: String, profile: String, bot: OfflineBot?, isCurrent: () -> Boolean = { true }) {
        val cutoff = bot?.cutoff(clock())
        cache.dropFetched(dashboard, profile) { chat ->
            // A fetched chat's file is as old as its last message.
            !isCurrent() || cutoff != null && chat.lastMessageAt >= cutoff && (bot.groupChats || !chat.shared)
        }
    }

    companion object {
        /** The choices Settings offers. */
        val DAYS = listOf(7, 30, 90, 365)

        private const val SESSIONS_PATH = "/api/profiles/sessions"
        private const val LIST_PAGE = 100
        /** 2,000 chats, more than there is room for. */
        private const val MAX_LIST_PAGES = 20
        private const val CHAT_PAGE = 200
        /** The newest 4,000 rows of a chat. */
        private const val MAX_CHAT_PAGES = 20
        const val MIN_REST_MS = 500L
        private const val MAX_REST_MS = 30_000L
        private const val MIN_GAP_MS = 60 * 60 * 1000L
        /** The host asks for time, or something before it does. */
        private val BUSY = setOf(429, 502, 503, 504)
        /** As many chats refused in one run mean the host is in trouble, not the chats. */
        private const val MAX_REFUSED = 5

        private val PRIVATE_CHATS = setOf("", "dm", "direct", "private")

        /** Whether other people, or their bots, are in the chat a listing [row] names. */
        internal fun isShared(row: JsonObject): Boolean =
            row.text("chat_type").orEmpty().lowercase() !in PRIVATE_CHATS ||
                SessionSource.of(row.text("source")) == SessionSource.A2A ||
                row.text("source") == "bot_room"

        private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull?.trim()
    }
}
