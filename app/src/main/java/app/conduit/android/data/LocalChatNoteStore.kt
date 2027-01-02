package app.conduit.android.data

import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.HermesNotice
import app.conduit.android.proto.Role
import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Device-local chat note (a Hermes notice), scoped per dashboard [profile] and durable [sessionId]. */
@Serializable
data class LocalChatNote(
    val id: String,
    val profile: String,
    val sessionId: String,
    val timestamp: Double,
    val content: String,
    val displayKind: String? = null,
    val detail: String? = null,
)

/**
 * Device-local notes kept at `filesDir/chat-cache/<dashboardScope>/local-notes.json`,
 * beside the offline chat copy and wiped with it, bounded to [maxNotes] records and [maxBytes] encoded bytes.
 */
class LocalChatNoteStore(
    private val root: File?,
    private val maxNotes: Int = MAX_NOTES,
    private val maxBytes: Int = MAX_BYTES,
    private val files: SealedFiles = SealedFiles(),
) {
    /** Changes to a file that couldn't be opened or written, made once it can be. */
    private val waiting = mutableMapOf<File, MutableList<(MutableList<LocalChatNote>) -> List<LocalChatNote>>>()

    @Synchronized
    fun load(dashboard: String): List<LocalChatNote> {
        val file = notesFile(dashboard) ?: return emptyList()
        catchUp(file)
        return read(file).orEmpty()
    }

    /** The notes in [file]; null when the file is there but couldn't be read now. */
    private fun read(file: File): List<LocalChatNote>? {
        if (!file.isFile) return emptyList()
        return runCatching { files.read(file)?.let { json.decodeFromString<List<LocalChatNote>>(it.first()) } }
            .onFailure { file.delete() }
            .getOrNull()
    }

    @Synchronized
    fun upsert(dashboard: String, note: LocalChatNote) = edit(dashboard) { records ->
        val prev = records.indexOfFirst { it.id == note.id }.takeIf { it >= 0 }?.let(records::removeAt)
        records += if (prev != null) note.copy(timestamp = prev.timestamp) else note
        trim(records)
    }

    @Synchronized
    fun remove(dashboard: String, noteId: String) = edit(dashboard) { it.filter { n -> n.id != noteId } }

    @Synchronized
    fun removeByKey(dashboard: String, key: String, chatIds: Set<String>?, everyChat: Boolean) = edit(dashboard) {
        it.filterNot { n -> n.id == HermesNotice.rowId(key, n.sessionId) && (everyChat || n.sessionId in chatIds.orEmpty()) }
    }

    /** Places saved notes chronologically among [history] without reordering or duplicating rows. */
    @Synchronized
    fun mergeInto(
        dashboard: String,
        profile: String,
        ownSessionIds: Set<String>,
        history: List<ChatMessage>,
    ): List<ChatMessage> {
        val records = load(dashboard).filter { it.profile == profile && it.sessionId in ownSessionIds }
        if (records.isEmpty()) return history
        val shownIds = history.mapTo(HashSet()) { it.id }
        val systemTexts = history.filter { it.role == Role.System }.mapTo(HashSet()) { it.text }
        val notes = records
            .filterNot { it.id in shownIds || it.content in systemTexts }
            .map { ChatMessage(it.id, Role.System, it.content, timestamp = it.timestamp, displayKind = it.displayKind, detail = it.detail) }
        return placeNotes(notes, history)
    }

    @Synchronized
    fun wipeDashboard(dashboard: String) {
        val file = notesFile(dashboard) ?: return
        waiting.remove(file)
        deleteAndPrune(file)
    }

    @Synchronized
    fun wipeAll() {
        waiting.clear()
        root?.takeIf { it.isDirectory }?.walkTopDown()
            ?.filter { it.isFile && it.name == FILE_NAME }
            ?.toList()
            ?.forEach(::deleteAndPrune)
    }

    /** Runs [wipe] of [folder] with no change half made or waiting, which would put old notes back after it. */
    @Synchronized
    internal fun between(folder: File?, wipe: () -> Unit) {
        waiting.keys.removeAll { folder == null || it.startsWith(folder) }
        wipe()
    }

    internal fun isNotes(file: File): Boolean = file.name == FILE_NAME

    /** Seals a notes file an older build left readable; under this store's lock, so no change made meanwhile is undone. */
    @Synchronized
    internal fun seal(file: File) {
        files.sealInPlace(file)
    }

    private fun trim(records: List<LocalChatNote>): List<LocalChatNote> {
        val capped = records.takeLast(maxNotes.coerceAtLeast(1))
        val byteLimit = maxBytes.coerceAtLeast(1)
        var total = 2 // JSON array brackets "[]"
        var start = capped.size
        for (i in capped.lastIndex downTo 0) {
            val encodedSize = json.encodeToString(capped[i]).toByteArray().size
            val size = if (start < capped.size) encodedSize + 1 else encodedSize
            if (start < capped.size && total + size > byteLimit) break
            total += size
            start = i
        }
        return capped.subList(start, capped.size)
    }

    private fun edit(dashboard: String, update: (MutableList<LocalChatNote>) -> List<LocalChatNote>) {
        val file = notesFile(dashboard) ?: return
        catchUp(file)
        // Behind those still waiting, so they are made in the order they came. One that couldn't be saved waits too.
        val isMade = file !in waiting && !files.isLocked(file) && change(file, update)
        if (!isMade) waiting.getOrPut(file) { mutableListOf() } += update
    }

    private fun catchUp(file: File) {
        if (files.isLocked(file)) return
        val updates = waiting[file] ?: return
        // One that can't be written now, on a full disk, is tried again.
        val isDone = change(file) { records -> updates.fold(records) { now, update -> update(now).toMutableList() } }
        if (isDone) waiting.remove(file)
    }

    /** False when what changed couldn't be saved. */
    private fun change(file: File, update: (MutableList<LocalChatNote>) -> List<LocalChatNote>): Boolean {
        // A file that is there but won't open now is not empty: writing over it would lose its notes.
        val current = read(file) ?: return false
        val next = update(current.toMutableList())
        if (next == current) return true
        if (next.isNotEmpty()) return files.write(file, json.encodeToString(next))
        deleteAndPrune(file)
        return !file.exists()
    }

    /**
     * Copies the notes of [from] into [into], keeping both, then deletes [from] once they are safely
     * there. False when they can't be read or written now, leaving [from] where it is.
     */
    @Synchronized
    internal fun merge(from: File, into: File): Boolean {
        if (from.absolutePath == into.absolutePath || !from.isFile) return true
        val older = read(from) ?: return false
        if (older.isEmpty()) {
            from.delete()
            return true
        }
        catchUp(into)
        val isMerged = change(into) { current ->
            val have = current.mapTo(HashSet()) { it.id }
            (current + older.filter { it.id !in have }).sortedBy { it.timestamp }
        }
        if (isMerged) from.delete()
        return isMerged
    }

    /** Where an older build left the notes of [dashboard] as typed, before the address was normalized. */
    private fun typedNotesFile(dashboard: String): File? {
        val folder = root ?: return null
        val normalized = ChatCache.normalizeDashboard(dashboard)
        if (normalized.isEmpty() || ChatCache.scopeKey(dashboard) == ChatCache.scopeKey(normalized)) return null
        return File(File(folder, ChatCache.scopeKey(dashboard)), FILE_NAME)
    }

    private fun notesFile(dashboard: String): File? {
        val key = ChatCache.normalizeDashboard(dashboard).ifEmpty { return null }
        val target = root?.let { File(File(it, ChatCache.scopeKey(key)), FILE_NAME) } ?: return null
        // Move an older build's notes over, merging if notes are here too.
        typedNotesFile(dashboard)?.takeIf { it.isFile }?.let { merge(it, target) }
        return target
    }

    private fun deleteAndPrune(file: File) {
        file.delete()
        file.parentFile?.takeIf { it.isDirectory && it.listFiles().isNullOrEmpty() }?.delete()
    }

    companion object {
        /** Per dashboard (iOS: 200 and 256 KB). The file is read and written whole, so it stays small. */
        const val MAX_NOTES = 1_000
        const val MAX_BYTES = 1024 * 1024
        private const val FILE_NAME = "local-notes.json"
        private val json = Json { ignoreUnknownKeys = true }

        /** Interleaves [notes] into [history] by timestamp without reordering history; non-positive times never anchor. */
        internal fun placeNotes(notes: List<ChatMessage>, history: List<ChatMessage>): List<ChatMessage> {
            if (notes.isEmpty()) return history
            val ordered = notes.sortedBy { it.timestamp ?: Double.POSITIVE_INFINITY }
            return buildList(history.size + ordered.size) {
                var i = 0
                for (row in history) {
                    val ts = row.timestamp
                    if (ts != null && ts > 0) {
                        while (i < ordered.size && (ordered[i].timestamp ?: Double.POSITIVE_INFINITY) < ts) add(ordered[i++])
                    }
                    add(row)
                }
                while (i < ordered.size) add(ordered[i++])
            }
        }
    }
}
