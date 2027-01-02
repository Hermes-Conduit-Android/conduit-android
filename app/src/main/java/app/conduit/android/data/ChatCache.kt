package app.conduit.android.data

import app.conduit.android.proto.BotRosterParse
import app.conduit.android.proto.BotRosterSnapshot
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.MessageReaction
import app.conduit.android.proto.Parse
import app.conduit.android.proto.Role
import app.conduit.android.proto.SessionSummary
import app.conduit.android.proto.ToolStep
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReferenceArray
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okio.ByteString.Companion.encodeUtf8

/**
 * Offline copy of the Chats list and the transcripts opened from it, ported
 * from iOS `OfflineChatCacheStore` (`Conduit/Services/OfflineChatCache.swift`).
 *
 * Everything lives in JSON files under the app's files directory
 * (`filesDir/chat-cache` in production), one scope for each (dashboard,
 * profile) pair — the saved Chats list (`list.json`) included, in the same
 * scope directory as its transcripts — so a cold launch or a reconnect
 * shows the last list and the last chats at once while the dashboard is
 * asked again. The copy is presentation only: a live listing or
 * `session.resume` replaces it, and [saveTranscript] refuses a snapshot
 * older than the one on disk, so a stale phone can't replace newer live
 * rows. The root used to be the (OS-evictable) cache directory; a copy
 * found at [legacyRoot] is migrated to [root] before the first read (see
 * [ChatCacheMigration]), and a failed migration keeps reading the old
 * location rather than losing chats.
 *
 * Bounded like the iOS store: at most [maxSessions] list rows (and every
 * pinned one) and [maxTranscripts] chats / [maxScopeBytes] per scope, plus
 * [maxTotalBytes] across every scope, the least recently saved chats going
 * first. A
 * corrupt file is deleted and reads as missing.
 *
 * Every file is sealed with a key from the Android Keystore ([SealedFiles]);
 * iOS leaves that to its file protection. A copy an older build wrote in
 * plain text still reads, and [sealOldFiles] replaces it.
 */
class ChatCache(
    private val root: File?,
    private val maxSessions: Int = MAX_SESSIONS,
    private val maxTranscripts: Int = MAX_TRANSCRIPTS,
    private val maxScopeBytes: Long = MAX_SCOPE_BYTES,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val maxTotalBytes: Long = MAX_TOTAL_BYTES,
    /** Where an older build kept the copy (`cacheDir/chat-cache`); migrated once, on first use. */
    private val legacyRoot: File? = null,
    /** Null leaves the files readable: for tests, never for the app. */
    key: ChatKey? = null,
    /** Every address the app knows, so a wipe also finds a folder an older build named after another spelling of it. */
    private val knownDashboards: () -> Collection<String> = { emptyList() },
) {
    private val files = SealedFiles(key)

    /** The root reads and writes go to; [legacyRoot] until (unless) the migration lands it. */
    private var effectiveRoot: File? = root

    /** The one-time legacy migration runs at most once per process. */
    @Volatile
    private var migrationAttempted = false

    /**
     * Moves a legacy copy at [legacyRoot] into [root] before the first
     * read or write, on that caller's thread (the threads that already do
     * this cache's file IO). The steady state costs one flag check; the
     * first access of a cold process checks whether the legacy directory
     * still exists, and once it is gone (or was never there) that check
     * is the whole cost. A failed migration falls back to the legacy
     * root for this process and is retried on the next cold start.
     */
    @Synchronized
    private fun ensureMigrated() {
        if (migrationAttempted) return
        migrationAttempted = true
        val legacy = legacyRoot ?: return
        val current = root ?: return
        if (legacy.absolutePath == current.absolutePath) return
        effectiveRoot = if (ChatCacheMigration.migrate(legacy, current)) current else legacy
    }

    /** The Chats list as it was last shown for one (dashboard, profile) scope. */
    data class SavedList(val savedAt: Long, val sessions: List<SessionSummary>)

    /** One saved conversation with its rows. */
    data class SavedTranscript(val sessionId: String, val savedAt: Long, val messages: List<ChatMessage>)

    /** Whether there is a directory to write to (tests may pass none). */
    val enabled: Boolean get() = effectiveRoot != null

    /** Device-local chat notes kept in the same dashboard scopes as this cache. */
    val localNotes: LocalChatNoteStore
        @Synchronized get() = notesStore ?: run { ensureMigrated(); LocalChatNoteStore(effectiveRoot, files = files) }.also { notesStore = it }
    private var notesStore: LocalChatNoteStore? = null

    /** The Passwords & logins lists kept in the same scopes, metadata only. */
    val vaults: KeptVaults
        @Synchronized get() = vaultsStore ?: run { ensureMigrated(); KeptVaults(effectiveRoot, files) }.also { vaultsStore = it }
    private var vaultsStore: KeptVaults? = null

    /** The two stores above write in these folders under locks of their own, always taken after this cache's. */
    private fun betweenChanges(folder: File?, wipe: () -> Unit) = localNotes.between(folder) { vaults.between(wipe) }

    /**
     * Each saved transcript's newest shown message ([SessionSubtitle]),
     * keyed by its file's absolute path, worked out once when the copy is
     * read or written: the Chats list reads these while drawing rows, so
     * a row never re-reads a file per frame (issue #150). A transcript
     * with no copy maps to null, so unopened chats are not re-stat'd on
     * every publish either; [saveTranscript] refreshes the entry.
     */
    private val latestSnippets = mutableMapOf<String, String?>()

    /** Goes up whenever saved chats are wiped; opened chat screens hold the value they opened at. */
    @Volatile
    private var allWipes = 0L
    private val dirWipes = ConcurrentHashMap<String, Long>()

    /**
     * Changes whenever [dashboard]'s saved chats, or every dashboard's, are wiped. A chat screen
     * that opened before then doesn't write its copy back: it belongs to the last account, or to
     * chats the user just deleted. Read without the lock, so opening a chat never waits on a scan.
     */
    fun wipeEpoch(dashboard: String): Long {
        val key = scopeKey(normalizeDashboard(dashboard))
        return allWipes + (dirWipes[key] ?: 0L)
    }

    private val _snippetRevision = MutableStateFlow(0L)

    /**
     * Bumped whenever a saved transcript's newest message may have
     * changed (written, forgotten, wiped, trimmed away). The Chats list
     * collects this and re-derives its subtitles; no poller involved.
     */
    val snippetRevision: StateFlow<Long> = _snippetRevision.asStateFlow()

    // ------------------------------------------------------------------
    // Chats list
    // ------------------------------------------------------------------

    /** The scope's saved list, or null when nothing is saved (or it is unreadable). */
    @Synchronized
    fun loadList(dashboard: String, profile: String): SavedList? {
        ensureMigrated()
        val file = listFile(dashboard, profile) ?: return null
        val obj = readObject(file) ?: return null
        val rows = (obj["sessions"] as? JsonArray) ?: return null
        val sessions = rows.mapNotNull { decodeSession(it) }
        val savedAt = obj.long("saved_at") ?: 0L
        if (sessions.isEmpty() && rows.isNotEmpty()) return null
        return SavedList(savedAt = savedAt, sessions = sessions)
    }

    /** Saves the list shown for the scope: the newest [maxSessions] rows, and any pinned one past them (iOS `SavedChatList.capture`). */
    @Synchronized
    fun saveList(dashboard: String, profile: String, sessions: List<SessionSummary>) {
        ensureMigrated()
        val file = listFile(dashboard, profile) ?: return
        val kept = sessions.take(maxSessions) + sessions.drop(maxSessions).filter { it.pinned }
        val json = buildJsonObject {
            put("version", FORMAT_VERSION)
            put("saved_at", clock())
            put("sessions", JsonArray(kept.map(::encodeSession)))
        }
        files.write(file, json.toString())
    }

    // ------------------------------------------------------------------
    // Bots
    // ------------------------------------------------------------------

    /** The dashboard's last bot roster, or null when none is saved (or it is unreadable). */
    @Synchronized
    fun loadBots(dashboard: String): BotRosterSnapshot? {
        ensureMigrated()
        val file = botsFile(dashboard) ?: return null
        return readObject(file)?.let(BotRosterParse::roster)
    }

    /** Saves the roster Hermes sent, so a cold launch shows the bots before the socket opens. */
    @Synchronized
    fun saveBots(dashboard: String, roster: BotRosterSnapshot) {
        ensureMigrated()
        val raw = roster.raw ?: return
        files.write(botsFile(dashboard) ?: return, raw.toString())
    }

    // ------------------------------------------------------------------
    // Transcripts
    // ------------------------------------------------------------------

    /** One saved conversation, or null when the scope has none (or it is unreadable). */
    @Synchronized
    fun loadTranscript(dashboard: String, profile: String, sessionId: String): SavedTranscript? {
        ensureMigrated()
        if (sessionId.isBlank()) return null
        val file = transcriptFile(dashboard, profile, sessionId) ?: return null
        val (transcript, _) = readSaved(file, sessionId) ?: return null
        latestSnippets[file.absolutePath] = SessionSubtitle.fromMessages(transcript.messages)
        return transcript
    }

    /** The saved copy in [file] when it is for [sessionId]: its messages and its head, from one read. */
    private fun readSaved(file: File, sessionId: String): Pair<SavedTranscript, SavedChat>? {
        val (obj, rows) = readTranscript(file) ?: return null
        if (obj.string("session_id") != sessionId) return null
        val messages = rows.mapNotNull { decodeMessage(it) }
        if (messages.isEmpty() && rows.isNotEmpty()) return null
        return SavedTranscript(sessionId, obj.long("saved_at") ?: 0L, messages) to SavedChat(file, obj)
    }

    /**
     * The newest shown message in this scope's saved copy of a chat, as
     * its one-line snippet (issue #150), or null when the chat was never
     * opened on this device (or its copy holds nothing to show). The
     * first ask reads the copy once; later asks are a map lookup until
     * the copy is saved, forgotten or trimmed.
     */
    @Synchronized
    fun latestSnippet(dashboard: String, profile: String, sessionId: String): String? {
        ensureMigrated()
        if (sessionId.isBlank()) return null
        val file = transcriptFile(dashboard, profile, sessionId) ?: return null
        val key = file.absolutePath
        if (latestSnippets.containsKey(key)) return latestSnippets[key]
        if (file.isFile) {
            val saved = savedSnippet(file)
            if (saved != null) latestSnippets[key] = saved.ifEmpty { null }
            else loadTranscript(dashboard, profile, sessionId) // an older build's copy: remembers the snippet
        }
        return latestSnippets.getOrPut(key) { null }
    }

    /**
     * The snippet a saved copy starts with, read without its rows: the Chats
     * list asks for every chat's at launch, and the copies add up to
     * [maxScopeBytes]. Null when an older build wrote the copy. The key that
     * ends the head can't be part of the snippet, where quotes are escaped.
     */
    private fun savedSnippet(file: File): String? = runCatching {
        if (files.isSealed(file)) return head(file)?.string("snippet")
        val head = CharArray(SNIPPET_HEAD_CHARS).let { String(it, 0, file.reader().use { r -> r.read(it) }) }
        val end = head.indexOf(",\"messages\":")
        if (end < 0) null else (Json.parseToJsonElement(head.substring(0, end) + "}") as JsonObject).string("snippet")
    }.getOrNull()

    /**
     * Saves a conversation's rows. Returns false when the copy on disk is
     * newer (its newest row postdates this snapshot's), so a stale phone
     * never replaces data the dashboard already brought. An unchanged copy
     * is not rewritten inside [UNCHANGED_REWRITE_MS].
     */
    @Synchronized
    fun saveTranscript(
        dashboard: String,
        profile: String,
        sessionId: String,
        messages: List<ChatMessage>,
        savedAt: Long = clock(),
    ): Boolean {
        ensureMigrated()
        if (sessionId.isBlank()) return false
        val storable = storable(messages)
        if (storable.isEmpty()) return false
        val file = transcriptFile(dashboard, profile, sessionId) ?: return false
        if (files.isLocked(file)) return false
        // One read gives both the rows compared and the head kept.
        val saved = readSaved(file, sessionId)
        val existing = saved?.first
        val kept = saved?.second
        if (existing != null) {
            if (isNewer(existing.messages, than = storable)) return false
            // A chat fetched ahead is written again even so: opened, it is the user's to keep.
            if (kept?.fetched != true && existing.messages == storable && savedAt - existing.savedAt < UNCHANGED_REWRITE_MS) return true
        }
        val snippet = SessionSubtitle.fromMessages(storable)
        val head = transcriptHead(sessionId, savedAt, snippet) { kept?.title?.let { put("title", it) } }
        if (!writeTranscript(file, head, JsonArray(storable.map(::encodeMessage)), storable)) {
            if (!file.isFile && latestSnippets.remove(file.absolutePath) != null) {
                _snippetRevision.value += 1
            }
            return false
        }
        latestSnippets[file.absolutePath] = snippet
        trimScope(file.parentFile ?: return true, keep = file)
        trimTotal(keep = file)
        _snippetRevision.value += 1
        return true
    }

    /** Forgets one conversation's saved rows (deleted or archived from this phone). */
    @Synchronized
    fun removeTranscript(dashboard: String, profile: String, sessionId: String) {
        ensureMigrated()
        forget(transcriptFile(dashboard, profile, sessionId) ?: return)
    }

    private fun forget(file: File) {
        file.delete()
        if (latestSnippets.containsKey(file.absolutePath)) {
            latestSnippets.remove(file.absolutePath)
            _snippetRevision.value += 1
        }
    }

    private fun storable(messages: List<ChatMessage>) = messages.filter {
        it.role != Role.Clarify && it.role != Role.InputPrompt && it.role != Role.Connection && !it.pending && it.sendFailedError == null
    }

    private fun isNewer(kept: List<ChatMessage>, than: List<ChatMessage>): Boolean {
        fun newest(rows: List<ChatMessage>) = rows.filterNot { it.id.startsWith("slash-") }.mapNotNull { it.timestamp }.maxOrNull()
        return (newest(kept) ?: return false) > (newest(than) ?: return false) + TIMESTAMP_SLACK
    }

    private fun transcriptHead(
        sessionId: String,
        savedAt: Long,
        snippet: String?,
        more: JsonObjectBuilder.() -> Unit = {},
    ): JsonObject = buildJsonObject {
        put("version", FORMAT_VERSION)
        put("session_id", sessionId)
        put("saved_at", savedAt)
        more()
        put("snippet", snippet.orEmpty()) // before the rows: [savedSnippet]
    }

    /**
     * Sealed, a transcript is three sections: the head the Chats list reads, the words a search
     * reads ([lookThrough]), and the rows. A chat's rows are mostly tool steps and reasoning.
     */
    private fun writeTranscript(file: File, head: JsonObject, rows: JsonArray, messages: List<ChatMessage>): Boolean =
        files.write(file, *transcriptSections(head, rows, messages))

    private fun transcriptSections(head: JsonObject, rows: JsonArray, messages: List<ChatMessage>): Array<String> =
        if (files.seals) arrayOf(head.toString(), encodeWords(messages), rows.toString())
        else arrayOf(JsonObject(head + ("messages" to rows)).toString())

    /** A transcript's head and rows. */
    private fun readTranscript(file: File): Pair<JsonObject, JsonArray>? {
        val sections = readSections(file) ?: return null
        val head = parsed(file, sections.first()) as? JsonObject ?: return null
        val rows = if (sections.size > ROWS_SECTION) parsed(file, sections[ROWS_SECTION]) else head["messages"]
        return head to (rows as? JsonArray ?: return null)
    }

    private fun head(file: File): JsonObject? = runCatching {
        files.read(file, count = 1)?.let { Json.parseToJsonElement(it.first()) as? JsonObject }
    }.getOrNull()

    // ------------------------------------------------------------------
    // Search and offline chats
    // ------------------------------------------------------------------

    /** One saved chat, as its file's head tells it. */
    class SavedChat internal constructor(internal val file: File, head: JsonObject) {
        val sessionId: String = (head["session_id"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val savedAt: Long = (head["saved_at"] as? JsonPrimitive)?.longOrNull ?: 0L
        val title: String? = (head["title"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        /** Fetched ahead by [OfflineChatKeeper] and never opened here. */
        val fetched: Boolean = (head["fetched"] as? JsonPrimitive)?.booleanOrNull == true
        /** Fetched from a chat other people are in. */
        val shared: Boolean = (head["shared"] as? JsonPrimitive)?.booleanOrNull == true
        /** Hermes' time of the last message it had when this was fetched; what the phone's clock said for any other copy. */
        val upTo: Long = (head["host_at"] as? JsonPrimitive)?.longOrNull ?: savedAt
        val bytes: Long = file.length()
        /** For a [fetched] chat, whose file is as old as its last message. */
        val lastMessageAt: Long = file.lastModified()
    }

    /** What was said in one message of a saved chat. */
    data class SavedWords(val messageId: String, val role: Role, val timestamp: Double?, val text: String)

    /**
     * The scope's saved chats, the newest copy first. Files are read without holding the lock, here
     * and in [lookThrough]: a search reads hundreds, and a file is only ever replaced whole.
     */
    fun savedChats(dashboard: String, profile: String): List<SavedChat> {
        ensureMigrated()
        return savedChats(transcriptFiles(scopeDirectory(dashboard, profile) ?: return emptyList()))
    }

    private fun savedChats(files: Array<File>): List<SavedChat> = files
        .sortedByDescending { it.lastModified() }
        .mapNotNull { file -> head(file)?.let { SavedChat(file, it) }?.takeIf { it.sessionId.isNotEmpty() } }

    /**
     * What [look] makes of each saved chat and of what the user and the bot said in it (tool steps,
     * reasoning and notices are left out), the newest copy first. A chat that can't be read is skipped.
     *
     * [mayHold] sees a chat's words as one text first, with a scratch pad of its own, and where it says
     * no [look] gets no messages: taking hundreds of chats apart takes longer than looking at them.
     */
    fun <T : Any> lookThrough(
        dashboard: String,
        profile: String,
        mayHold: (words: CharSequence, scratch: StringBuilder) -> Boolean = { _, _ -> true },
        look: (SavedChat, List<SavedWords>) -> T,
    ): List<T> {
        ensureMigrated()
        val chats = transcriptFiles(scopeDirectory(dashboard, profile) ?: return emptyList()).sortedByDescending { it.lastModified() }
        if (chats.isEmpty()) return emptyList()
        val found = AtomicReferenceArray<T?>(chats.size)
        val next = AtomicInteger()
        val threads = minOf(Runtime.getRuntime().availableProcessors(), MAX_READERS, chats.size)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val readers = List(threads) {
                pool.submit {
                    val buffers = SealedFiles.Buffers()
                    val scratch = StringBuilder()
                    while (true) {
                        val at = next.getAndIncrement()
                        if (at >= chats.size) break
                        found.set(at, chatAndWords(chats[at], buffers) { mayHold(it, scratch) }?.let { (chat, words) -> look(chat, words) })
                    }
                }
            }
            readers.forEach { it.get() }
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        } finally {
            pool.shutdownNow()
        }
        return (0 until chats.size).mapNotNull { found.get(it) }
    }

    private fun chatAndWords(file: File, buffers: SealedFiles.Buffers, mayHold: (CharSequence) -> Boolean): Pair<SavedChat, List<SavedWords>>? {
        var head: JsonObject? = null
        var words: List<SavedWords>? = null
        val isRead = runCatching {
            files.read(file, WORDS_SECTION + 1, buffers) { index, size ->
                val text = buffers.text(size)
                if (index == WORDS_SECTION) words = if (mayHold(text)) decodeWords(text.toString()) else emptyList()
                else head = Json.parseToJsonElement(text.toString()) as? JsonObject
            }
        }.onFailure { if (it is CancellationException) throw it }.getOrDefault(false)
        val chat = SavedChat(file, head?.takeIf { isRead } ?: return null).takeIf { it.sessionId.isNotEmpty() } ?: return null
        // A file an older build wrote is one piece.
        return chat to (words ?: said((head?.get("messages") as? JsonArray).orEmpty().mapNotNull(::decodeMessage)))
    }

    /** The bots whose chats this dashboard keeps here ahead of time; none until the user turns one on. */
    fun offlineChats(dashboard: String): OfflineChats = offlineChatsOrNull(dashboard) ?: OfflineChats()

    /** As [offlineChats], but null while there is a choice that can't be opened. */
    @Synchronized
    fun offlineChatsOrNull(dashboard: String): OfflineChats? {
        ensureMigrated()
        val file = offlineFile(dashboard) ?: return OfflineChats()
        if (!file.isFile) return OfflineChats()
        if (files.isLocked(file)) return null
        // A file that is there but won't open says nothing: don't take it for "off".
        val obj = readObject(file) ?: return null
        return runCatching { offlineJson.decodeFromJsonElement(OfflineChats.serializer(), obj) }.getOrDefault(OfflineChats())
    }

    /** Kept among the chats, so whatever wipes them turns this off too. */
    @Synchronized
    fun setOfflineChats(dashboard: String, chats: OfflineChats): Boolean {
        ensureMigrated()
        return files.write(offlineFile(dashboard) ?: return false, offlineJson.encodeToString(OfflineChats.serializer(), chats))
    }

    enum class Kept { SAVED, UNWANTED, FULL, FAILED }

    /**
     * Saves a chat fetched ahead, unless what the user chose no longer covers it. It pushes out only
     * older chats fetched ahead, never one the user opened, and its file is as old as its last message,
     * so it is among the first to go when the chats the user opens need the room. [isCurrent] is asked
     * under the lock, so nothing is saved for an account that has been switched away from.
     */
    @Synchronized
    fun saveFetched(
        dashboard: String,
        profile: String,
        chat: SessionSummary,
        shared: Boolean,
        messages: List<ChatMessage>,
        isCurrent: () -> Boolean = { true },
    ): Kept {
        if (!isCurrent()) return Kept.UNWANTED
        val bot = offlineChats(dashboard).bots[profile] ?: return Kept.UNWANTED
        if (shared && !bot.groupChats) return Kept.UNWANTED
        val now = clock()
        val saidAt = epochMs(chat.updatedAt)
        val storable = storable(messages)
        val file = transcriptFile(dashboard, profile, chat.id)
        if (storable.isEmpty() || file == null) return Kept.UNWANTED
        if (files.isLocked(file)) return Kept.FAILED
        val existing = readTranscript(file)
        val opened = existing != null && !SavedChat(file, existing.first).fetched
        // The days chosen are for the chats fetched ahead; one the user opened is kept whatever its age.
        if (!opened && (saidAt ?: 0L) < bot.cutoff(now)) return Kept.UNWANTED
        if (existing != null) {
            if (isNewer(existing.second.mapNotNull(::decodeMessage), than = storable)) return Kept.UNWANTED
            // The host may send only part of a long chat: what was read here in full stays.
            if (opened && existing.second.size > storable.size) return Kept.UNWANTED
        }
        val modified = if (opened) file.lastModified() else minOf(now, saidAt ?: now)
        val snippet = SessionSubtitle.fromMessages(storable)
        val head = transcriptHead(chat.id, now, snippet) {
            put("title", chat.title)
            if (!opened) put("fetched", true)
            if (shared) put("shared", true)
            saidAt?.let { put("host_at", it) }
        }
        val rows = JsonArray(storable.map(::encodeMessage))
        if (opened) {
            if (!writeTranscript(file, head, rows, storable)) return Kept.FAILED
        } else {
            // Room is made before the copy is replaced, so a store without room keeps what it had.
            val bytes = files.bytesFor(file, *transcriptSections(head, rows, storable)) ?: return Kept.FAILED
            if (!makeRoom(file, bytes.size.toLong(), modified)) return Kept.FULL
            if (!files.writeBytes(file, bytes)) return Kept.FAILED
        }
        file.setLastModified(modified)
        latestSnippets[file.absolutePath] = snippet
        _snippetRevision.value += 1
        return Kept.SAVED
    }

    /** Forgets the chats fetched ahead that [keep] turns down; one the user opened stays. */
    fun dropFetched(dashboard: String, profile: String, keep: (SavedChat) -> Boolean = { false }) {
        dropFetched(savedChats(dashboard, profile), keep)
    }

    private fun dropFetched(chats: List<SavedChat>, keep: (SavedChat) -> Boolean): Boolean {
        var isDone = true
        for (chat in chats) {
            if (!chat.fetched || keep(chat)) continue
            synchronized(this) {
                // Looked at again under the lock: the user can have opened it meanwhile.
                if (isFetched(chat.file)) {
                    forget(chat.file)
                    if (chat.file.exists()) isDone = false
                }
            }
        }
        return isDone
    }

    private fun isFetched(file: File): Boolean = head(file)?.let { SavedChat(file, it).fetched } == true

    /**
     * Whether [incoming] bytes for [file], which would be as old as [modified], fit in the limits once
     * older chats fetched ahead are gone if that takes it. When it doesn't, nothing is deleted.
     */
    private fun makeRoom(file: File, incoming: Long, modified: Long): Boolean {
        val scope = transcriptFiles(file.parentFile ?: return false)
        val replaced = scope.firstOrNull { it.absolutePath == file.absolutePath }
        val others = scope.filter { it.absolutePath != file.absolutePath }
        var over = others.size + 1 - maxTranscripts
        var bytes = others.sumOf { it.length() } + incoming - maxScopeBytes
        if (maxTotalBytes > 0L) {
            val total = effectiveRoot?.walkTopDown()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L
            bytes = maxOf(bytes, total - (replaced?.length() ?: 0L) + incoming - maxTotalBytes)
        }
        val going = mutableListOf<File>()
        for (older in others.filter { it.lastModified() < modified }.sortedBy { it.lastModified() }) {
            if (over <= 0 && bytes <= 0) break
            if (!isFetched(older)) continue
            going += older
            over -= 1
            bytes -= older.length()
        }
        if (over > 0 || bytes > 0) return false
        going.forEach(::forget)
        return true
    }

    // ------------------------------------------------------------------
    // Sealing what an older build saved
    // ------------------------------------------------------------------

    /**
     * Seals every file an older build left in plain text, one at a time so nothing waits long for the
     * lock. A file is replaced only once its sealed copy is on disk; one that couldn't be is still
     * readable, and is tried again at the next start.
     */
    fun sealOldFiles() {
        if (!files.seals) return
        ensureMigrated()
        val notes = localNotes
        val lists = vaults
        for (file in effectiveRoot?.walkTopDown()?.filter { it.isFile }?.toList().orEmpty()) {
            synchronized(this) {
                files.dropLeftover(file)
                when {
                    !file.isFile || files.isSealed(file) -> Unit
                    file.name.startsWith("chat-") -> sealTranscript(file)
                    notes.isNotes(file) -> notes.seal(file)
                    file.name.startsWith(KeptVaults.FILE_PREFIX) -> lists.seal(file)
                    else -> files.sealInPlace(file)
                }
            }
        }
    }

    private fun sealTranscript(file: File) {
        val modified = file.lastModified()
        val (obj, rows) = readTranscript(file) ?: return
        val messages = rows.mapNotNull(::decodeMessage)
        val head = transcriptHead(obj.string("session_id") ?: return, obj.long("saved_at") ?: 0L, SessionSubtitle.fromMessages(messages))
        if (writeTranscript(file, head, rows, messages)) file.setLastModified(modified)
    }

    // ------------------------------------------------------------------
    // Wipes
    // ------------------------------------------------------------------

    /** Sign Out: nothing cached for any dashboard or profile remains, in either location. */
    @Synchronized
    fun wipeAll() {
        ensureMigrated()
        betweenChanges(folder = null) {
            files.wipe {
                effectiveRoot?.deleteRecursively()
                // A migration that fell back (or a both-exist cleanup that could
                // not finish) must not leave the old location behind a sign-out.
                legacyRoot?.takeIf { it.absolutePath != effectiveRoot?.absolutePath }?.deleteRecursively()
            }
        }
        if (latestSnippets.isNotEmpty()) {
            latestSnippets.clear()
            _snippetRevision.value += 1
        }
        allWipes += 1
    }

    /**
     * Remove Dashboard, or another account signing in at the address: forget every copy for the
     * dashboard, whichever profile, and whatever spelling of the address an older build filed them
     * under. False when something is still there.
     */
    @Synchronized
    fun wipeDashboard(dashboard: String): Boolean {
        ensureMigrated()
        val normalized = normalizeDashboard(dashboard)
        if (normalized.isEmpty()) return true
        val rootDir = effectiveRoot ?: return true
        val legacy = legacyRoot?.takeIf { it.absolutePath != rootDir.absolutePath }
        val keys = dashboardKeys(dashboard)
        var forgot = false
        var isDone = true
        for (key in keys) {
            val dir = File(rootDir, key)
            betweenChanges(dir) {
                dir.deleteRecursively()
                legacy?.let { File(it, key).deleteRecursively() }
            }
            if (dir.exists()) isDone = false
            legacy?.let { if (File(it, key).exists()) isDone = false }
            val prefix = dir.absolutePath + File.separator
            if (latestSnippets.keys.removeAll { it.startsWith(prefix) }) forgot = true
        }
        if (forgot) _snippetRevision.value += 1
        val key = scopeKey(normalized)
        dirWipes[key] = (dirWipes[key] ?: 0L) + 1
        return isDone
    }

    /** The folders [dashboard]'s things can be filed under: the address normalized, and as any saved address spells it. */
    private fun dashboardKeys(dashboard: String): Set<String> {
        val normalized = normalizeDashboard(dashboard)
        val keys = linkedSetOf(scopeKey(normalized))
        if (normalized.isNotEmpty()) {
            (listOf(dashboard) + knownDashboards()).filter { normalizeDashboard(it) == normalized }.mapTo(keys) { scopeKey(it) }
        }
        return keys
    }

    // ------------------------------------------------------------------
    // Files
    // ------------------------------------------------------------------

    private fun listFile(dashboard: String, profile: String): File? =
        File(scopeDirectory(dashboard, profile) ?: return null, LIST_FILE)

    private fun botsFile(dashboard: String): File? {
        if (normalizeDashboard(dashboard).isEmpty()) return null
        return File(dashboardDir(dashboard) ?: return null, BOTS_FILE)
    }

    private fun offlineFile(dashboard: String): File? = botsFile(dashboard)?.resolveSibling(OFFLINE_FILE)

    private fun transcriptFiles(directory: File): Array<File> =
        directory.listFiles(::isTranscript) ?: emptyArray()

    private fun isTranscript(file: File): Boolean = file.isFile && file.name.startsWith("chat-") && file.name.endsWith(".json")

    private fun transcriptFile(dashboard: String, profile: String, sessionId: String): File? =
        File(scopeDirectory(dashboard, profile) ?: return null, "chat-" + scopeKey(sessionId) + ".json")

    private fun scopeDirectory(dashboard: String, profile: String): File? =
        File(dashboardDir(dashboard) ?: return null, scopeKey(profile))

    /**
     * A dashboard's folder, named after its address normalized, whatever case or trailing slash it
     * was saved with. A folder an older build named after the address as typed moves over on first use.
     */
    @Synchronized
    private fun dashboardDir(dashboard: String): File? {
        val base = effectiveRoot ?: return null
        val normalized = normalizeDashboard(dashboard)
        val target = File(base, scopeKey(normalized.ifEmpty { dashboard }))
        val typed = File(base, scopeKey(dashboard))
        if (typed.absolutePath != target.absolutePath && typed.isDirectory) moveTree(typed, target)
        return target
    }

    /** Moves what [from] holds into [to], keeping what [to] already has of the same name. */
    private fun moveTree(from: File, to: File) {
        to.mkdirs()
        for (child in from.listFiles().orEmpty()) {
            val dest = File(to, child.name)
            if (child.isDirectory) {
                moveTree(child, dest)
            } else if (dest.exists()) {
                // Notes are the user's own: both files' notes are kept, the newer file's first. Kept in
                // place until they are, so the next try moves them.
                if (!localNotes.isNotes(child) || localNotes.merge(child, dest)) child.delete()
            } else if (!child.renameTo(dest) && runCatching { child.copyTo(dest, overwrite = false) }.isSuccess) {
                child.delete()
            }
        }
        from.delete()
    }

    private fun readObject(file: File): JsonObject? =
        readSections(file)?.let { parsed(file, it.first()) as? JsonObject }

    // A half-written or corrupt copy is no copy; the next live answer
    // writes a good one.
    private fun readSections(file: File): List<String>? = try {
        files.read(file)
    } catch (e: SealedFiles.Unreadable) {
        file.delete()
        null
    }

    private fun parsed(file: File, text: String): JsonElement? = try {
        Json.parseToJsonElement(text)
    } catch (t: Throwable) {
        file.delete()
        null
    }

    /** Keeps the scope under its chat and byte budget, oldest file first. */
    private fun trimScope(directory: File, keep: File) {
        val files = directory.listFiles { f -> f.isFile && f.name.startsWith("chat-") } ?: return
        var bytes = files.sumOf { it.length() }
        var count = files.size
        if (count <= maxTranscripts && bytes <= maxScopeBytes) return
        for (file in files.sortedBy { it.lastModified() }) {
            if (file == keep) continue
            if (count <= maxTranscripts && bytes <= maxScopeBytes) break
            val length = file.length()
            if (file.delete()) {
                latestSnippets.remove(file.absolutePath)
                count -= 1
                bytes -= length
            }
        }
    }

    /**
     * Keeps the whole store under [maxTotalBytes] across every scope: the
     * per-scope budgets above bound one (dashboard, profile) at a time,
     * but nothing bounded how many scopes accumulated. Whole transcript
     * files go oldest-saved first — complete `.json` files only, never a
     * `.tmp` still being written, and never [keep], the file just saved.
     * Evicting a file forgets its snippet memo with it, so the Chats list
     * stops deriving a subtitle from a copy that is no longer there.
     */
    private fun trimTotal(keep: File) {
        if (maxTotalBytes <= 0L) return
        val base = effectiveRoot ?: return
        val files = base.walkTopDown().filter { it.isFile }.toList()
        var total = files.sumOf { it.length() }
        if (total <= maxTotalBytes) return
        val transcripts = files
            .filter { it.name.startsWith("chat-") && it.name.endsWith(".json") }
            .sortedBy { it.lastModified() }
        for (file in transcripts) {
            if (total <= maxTotalBytes) break
            if (file.absolutePath == keep.absolutePath) continue
            val length = file.length()
            if (file.delete()) {
                latestSnippets.remove(file.absolutePath)
                total -= length
            }
        }
    }

    // ------------------------------------------------------------------
    // JSON shapes
    // ------------------------------------------------------------------

    private fun encodeSession(s: SessionSummary): JsonObject = buildJsonObject {
        put("id", s.id)
        put("title", s.title)
        s.preview?.let { put("preview", it) }
        s.lastMessagePreview?.let { put("last_message_preview", it) }
        s.updatedAt?.let { put("updated_at", it) }
        s.profile?.let { put("profile", it) }
        put("archived", s.archived)
        put("pinned", s.pinned)
        s.model?.let { put("model", it) }
        s.source?.let { put("source", it) }
        s.lineageRootId?.let { put("lineage_root_id", it) }
        if (s.lineageIds.isNotEmpty()) put("lineage_ids", JsonArray(s.lineageIds.map(::JsonPrimitive)))
    }

    private fun decodeSession(element: JsonElement): SessionSummary? {
        val obj = element as? JsonObject ?: return null
        val id = obj.string("id")?.takeIf { it.isNotBlank() } ?: return null
        return SessionSummary(
            id = id,
            title = obj.string("title") ?: "",
            preview = obj.string("preview"),
            lastMessagePreview = obj.string("last_message_preview")?.takeIf { it.isNotBlank() },
            updatedAt = obj.double("updated_at"),
            profile = obj.string("profile")?.takeIf { it.isNotBlank() },
            archived = obj.boolean("archived") ?: false,
            pinned = obj.boolean("pinned") ?: false,
            model = obj.string("model")?.takeIf { it.isNotBlank() },
            source = obj.string("source")?.takeIf { it.isNotBlank() },
            lineageRootId = obj.string("lineage_root_id")?.takeIf { it.isNotBlank() },
            lineageIds = (obj["lineage_ids"] as? JsonArray).orEmpty()
                .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) },
        )
    }

    private fun encodeMessage(m: ChatMessage): JsonObject = buildJsonObject {
        put("id", m.id)
        put("role", when (m.role) {
            Role.User -> "user"
            Role.Assistant -> "assistant"
            Role.System -> "system"
            Role.Clarify -> "clarify"
            Role.InputPrompt -> "input_prompt"
            Role.Connection -> "connection"
        })
        put("text", m.text)
        // Kept so a saved row reads back as what it was: without this a
        // scheduled-job report (or a steer) loses its kind in the copy and
        // the transcript can no longer tell it from an ordinary row.
        m.displayKind?.let { put("display_kind", it) }
        m.detail?.let { put("detail", it) }
        m.reasoning?.let { put("reasoning", it) }
        m.timestamp?.let { put("timestamp", it) }
        m.rowId?.let { put("row_id", it) }
        if (m.reactions.isNotEmpty()) {
            put("reactions", JsonArray(m.reactions.map { r ->
                buildJsonObject {
                    put("emoji", r.emoji)
                    put("author", r.author)
                    r.at?.let { put("at", it) }
                }
            }))
        }
        if (m.tools.isNotEmpty()) {
            put("tools", JsonArray(m.tools.map { t ->
                buildJsonObject {
                    t.id?.let { put("id", it) }
                    put("name", t.name)
                    t.input?.let { put("input", it) }
                    t.output?.let { put("output", it) }
                    put("done", t.done)
                }
            }))
        }
        if (m.attachments.isNotEmpty()) {
            put("attachments", JsonArray(m.attachments.map { a ->
                buildJsonObject {
                    put("id", a.id)
                    put("name", a.name)
                    put("uri", a.uri)
                    put("mime", a.mimeType)
                    put("kind", a.kind.name)
                    a.byteCount?.let { put("bytes", it) }
                    a.preview?.let { put("preview", it) }
                }
            }))
        }
    }

    private fun decodeMessage(element: JsonElement): ChatMessage? {
        val obj = element as? JsonObject ?: return null
        val id = obj.string("id") ?: return null
        val role = when (obj.string("role")) {
            "user" -> Role.User
            "assistant" -> Role.Assistant
            "system" -> Role.System
            else -> return null
        }
        val reactions = (obj["reactions"] as? JsonArray).orEmpty().mapNotNull { entry ->
            val row = entry as? JsonObject ?: return@mapNotNull null
            val emoji = row.string("emoji") ?: return@mapNotNull null
            val author = row.string("author") ?: return@mapNotNull null
            MessageReaction(emoji = emoji, author = author, at = row.double("at"))
        }
        val tools = (obj["tools"] as? JsonArray).orEmpty().mapNotNull { entry ->
            val row = entry as? JsonObject ?: return@mapNotNull null
            ToolStep(
                id = row.string("id"),
                name = row.string("name") ?: return@mapNotNull null,
                input = row.string("input"),
                output = row.string("output"),
                done = row.boolean("done") ?: false,
            )
        }
        val attachments = (obj["attachments"] as? JsonArray).orEmpty().mapNotNull { entry ->
            val row = entry as? JsonObject ?: return@mapNotNull null
            val kind = runCatching { AttachmentKind.valueOf(row.string("kind").orEmpty()) }.getOrNull()
                ?: return@mapNotNull null
            Attachment(
                id = row.string("id") ?: return@mapNotNull null,
                name = row.string("name") ?: return@mapNotNull null,
                uri = row.string("uri") ?: return@mapNotNull null,
                mimeType = row.string("mime") ?: "application/octet-stream",
                kind = kind,
                byteCount = row.long("bytes"),
                preview = row.string("preview"),
            )
        }
        val storedText = obj.string("text") ?: ""
        var decodedRole = role
        var decodedText = storedText
        var decodedKind = obj.string("display_kind")?.takeIf { it.isNotBlank() }
        if (role == Role.User) {
            val stripped = Parse.stripCronJobPreamble(storedText)
            if (stripped != null) {
                // A pre-fix cache holds a cron job's whole scheduler
                // preamble in a user bubble; fold it out on the way back
                // in so the copy heals without waiting for a live resume.
                if (stripped.isBlank()) return null
                decodedRole = Role.System
                decodedText = stripped
                // The healed row is a scheduled-job report, as `Parse`
                // stamps a live one, so the display setting governs it too.
                decodedKind = ChatCronReports.DISPLAY_KIND
            }
        }
        return ChatMessage(
            id = id,
            role = decodedRole,
            text = decodedText,
            reasoning = obj.string("reasoning"),
            tools = tools,
            timestamp = obj.double("timestamp"),
            rowId = obj.long("row_id"),
            reactions = reactions,
            attachments = attachments,
            displayKind = decodedKind,
            detail = obj.string("detail"),
        )
    }

    private fun said(messages: List<ChatMessage>): List<SavedWords> = messages
        .filter { (it.role == Role.User || it.role == Role.Assistant) && it.text.isNotBlank() }
        .map { SavedWords(it.id, it.role, it.timestamp, it.text) }

    /** Not JSON: a search reads megabytes of this, and parsing them took most of its time. */
    private fun encodeWords(messages: List<ChatMessage>): String = buildString {
        for (words in said(messages)) {
            append(words.messageId.replace(FIELD_END, ' ').replace(ROW_END, ' ')).append(FIELD_END)
            append(if (words.role == Role.User) USER else "").append(FIELD_END)
            append(words.timestamp ?: "").append(FIELD_END)
            append(words.text.replace(ROW_END, ' ')).append(ROW_END)
        }
    }

    private fun decodeWords(text: String): List<SavedWords> = buildList {
        var at = 0
        while (at < text.length) {
            val end = text.indexOf(ROW_END, at)
            val role = text.indexOf(FIELD_END, at) + 1
            val time = text.indexOf(FIELD_END, role) + 1
            val said = text.indexOf(FIELD_END, time) + 1
            add(
                SavedWords(
                    messageId = text.substring(at, role - 1),
                    role = if (text.startsWith(USER, role)) Role.User else Role.Assistant,
                    timestamp = text.substring(time, said - 1).toDoubleOrNull(),
                    text = text.substring(said, end),
                ),
            )
            at = end + 1
        }
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.double(key: String): Double? =
        (this[key] as? JsonPrimitive)?.doubleOrNull

    private fun JsonObject.long(key: String): Long? =
        (this[key] as? JsonPrimitive)?.longOrNull

    private fun JsonObject.boolean(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.booleanOrNull

    companion object {
        const val FORMAT_VERSION = 1
        /** The list is written whole after each read: 1,000 rows are about half a megabyte (iOS keeps 200). */
        const val MAX_SESSIONS = 1_000
        /** Fewer than [MAX_SESSIONS], so a kept copy has a row to open it from (iOS keeps 100). */
        const val MAX_TRANSCRIPTS = 500
        /** As iOS. One copy at a time is read into memory, so this is disk alone. */
        const val MAX_SCOPE_BYTES = 64L * 1024 * 1024
        /** Every scope together: eight full ones, a safety net against years of accumulated dashboards. */
        const val MAX_TOTAL_BYTES = 512L * 1024 * 1024
        /** A copy saved again with the same rows within this long keeps its file. */
        const val UNCHANGED_REWRITE_MS = 5 * 60 * 1000L
        /** Clock skew allowed when comparing row times. */
        const val TIMESTAMP_SLACK = 0.5

        /** Enough for the ids and a [SessionSubtitle.MAX_CHARS] snippet with every character escaped. */
        private const val SNIPPET_HEAD_CHARS = 4_096

        private const val LIST_FILE = "list.json"
        private const val BOTS_FILE = "bots.json"
        private const val OFFLINE_FILE = "offline.json"
        /** More threads than this only wait for each other's memory. */
        private const val MAX_READERS = 4
        private const val WORDS_SECTION = 1
        private const val ROWS_SECTION = 2
        private const val FIELD_END = '\u001F'
        private const val ROW_END = '\u001E'
        private const val USER = "user"
        private val offlineJson = Json { ignoreUnknownKeys = true }

        /** Hermes' times are in seconds, but an old row can be in milliseconds. */
        internal fun epochMs(time: Double?): Long? =
            time?.takeIf { it > 0 }?.let { if (it > 1e12) it.toLong() else (it * 1000).toLong() }

        internal fun normalizeDashboard(dashboard: String): String =
            dashboard.trim().trimEnd('/').lowercase()

        /** A filesystem-safe, collision-resistant name for a dashboard, profile or chat id. */
        internal fun scopeKey(value: String): String =
            scopeKeys.getOrPut(value) { value.encodeUtf8().sha256().hex().take(32) }

        /** The names worked out so far: the Chats list needs every row's each time it's drawn up. */
        private val scopeKeys = ConcurrentHashMap<String, String>()

        internal fun writeAtomically(file: File, text: String): Boolean = try {
            file.parentFile?.mkdirs()
            val temp = File(file.parentFile, file.name + ".tmp")
            runCatching {
                temp.writeText(text)
                temp.renameTo(file) || run { file.delete(); temp.renameTo(file) }
            }.getOrDefault(false).also { if (!it) temp.delete() }
        } catch (t: Throwable) {
            false
        }
    }
}

/**
 * The one-time move of the chat copy from the app cache directory
 * (`cacheDir/chat-cache`, OS-evictable) to `filesDir/chat-cache`.
 *
 * Returns true when [current] is the root to use: nothing to move, the
 * move landed, or both directories hold a copy (the new one wins and the
 * old one is deleted best-effort, so a later cold start retries the
 * cleanup). Returns false only when a legacy copy exists and could not
 * be moved intact — the caller then keeps reading the legacy location,
 * so a failed migration can never lose chats. The move is a rename when
 * the filesystem allows it (the usual case: both directories live under
 * the app's private data), else copy to a staging sibling, verify every
 * file's path and length, rename the staging tree into place, and only
 * then delete the legacy tree.
 */
object ChatCacheMigration {

    fun migrate(
        legacy: File,
        current: File,
        rename: (File, File) -> Boolean = { from, to -> from.renameTo(to) },
    ): Boolean {
        if (!legacy.exists()) return true
        if (legacy.absolutePath == current.absolutePath) return true
        // Anything but a directory is not a shape this cache ever wrote;
        // keep reading it where it is rather than guessing.
        if (!legacy.isDirectory) return false
        if (!legacy.hasAnyFile()) return true
        if (current.exists() && !current.isDirectory) return false
        if (current.hasAnyFile()) {
            // Both hold a copy (a downgrade/upgrade bounce, a restored
            // backup): the new location's chats win.
            runCatching { legacy.deleteRecursively() }
            return true
        }
        current.parentFile?.mkdirs()
        // An empty directory at the destination would refuse the rename
        // on some filesystems; it holds nothing, so it can go.
        if (current.isDirectory) current.delete()
        if (runCatching { rename(legacy, current) }.getOrDefault(false)) return true
        return copyVerifyReplace(legacy, current, rename)
    }

    private fun copyVerifyReplace(
        legacy: File,
        current: File,
        rename: (File, File) -> Boolean,
    ): Boolean {
        val staging = File(current.parentFile ?: current, current.name + ".migrating")
        return try {
            staging.deleteRecursively()
            if (!copyTree(legacy, staging) || !sameFiles(legacy, staging)) {
                staging.deleteRecursively()
                false
            } else {
                if (current.exists()) current.delete()
                val landed = runCatching { rename(staging, current) }.getOrDefault(false)
                if (!landed) {
                    staging.deleteRecursively()
                    false
                } else {
                    // Best-effort: a leftover legacy tree is cleaned (and
                    // ignored in favour of the new one) next cold start.
                    runCatching { legacy.deleteRecursively() }
                    true
                }
            }
        } catch (t: Throwable) {
            runCatching { staging.deleteRecursively() }
            false
        }
    }

    private fun copyTree(from: File, to: File): Boolean = try {
        from.walkTopDown().forEach { source ->
            val target = File(to, source.toRelativeString(from))
            if (source.isDirectory) {
                target.mkdirs()
            } else {
                target.parentFile?.mkdirs()
                source.copyTo(target, overwrite = true)
            }
        }
        true
    } catch (t: Throwable) {
        false
    }

    /** Every file under [a] exists under [b] with the same length, and vice versa. */
    private fun sameFiles(a: File, b: File): Boolean {
        fun snapshot(dir: File): Map<String, Long> =
            dir.walkTopDown().filter { it.isFile }
                .associate { it.toRelativeString(dir) to it.length() }
        return snapshot(a) == snapshot(b)
    }

    private fun File.hasAnyFile(): Boolean =
        isFile || (isDirectory && walkTopDown().any { it.isFile })
}
