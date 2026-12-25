package app.conduit.android.data

import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Durable on-device copy of bot pictures, shared by every screen that draws
 * one (the pickers, a chat's header, notifications and Bots Home through [resolve]).
 *
 * On disk, under the store's root (production: `filesDir/bot-pictures`, app
 * private): one raw-bytes file per profile plus a sidecar holding the
 * fetch time in epoch millis and, on a second line, the revision of the
 * picture ([BotPictureRevisions]). The sidecar is written after the bytes, so a
 * crash in between leaves the older timestamp on newer bytes — the copy
 * only revalidates sooner, never poses as fresher than it is. A bot with
 * no picture has no entry; a host without the asset route answers null
 * from the fetch and nothing is stored, so fallback faces keep showing.
 *
 * [resolve] is the one read-through path both callers use: a fresh copy
 * is served without touching the host, a stale one is served at once
 * while [scope] re-reads the host in the background (replacing the bytes
 * on disk and reporting a change through `onRefreshed`), and a missing
 * one, or one whose revision moved, is fetched in line. A failed fetch
 * never loses a copy already on disk. [TTL_MS] is a day: it only matters
 * where the picture's revision isn't known.
 */
class BotPictureStore(
    private val root: File?,
    private val ttlMs: Long = TTL_MS,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {

    /** One stored picture: its bytes, when they were fetched (epoch millis), and its revision when known. */
    class Stored(val bytes: ByteArray, val fetchedAt: Long, val revision: String? = null)

    /** One fetch at a time per bot, so the screens and the notifications share a changed picture's. */
    private val fetching = ConcurrentHashMap<String, Mutex>()

    /** Whether there is a directory to write to (tests may pass none). */
    val enabled: Boolean get() = root != null

    /** The stored picture for [name], or null when none is (readably) kept. */
    @Synchronized
    fun read(name: String): Stored? {
        val bin = binFile(name) ?: return null
        val meta = metaFile(name) ?: return null
        if (!bin.isFile || !meta.isFile) return null
        val lines = try {
            meta.readLines()
        } catch (t: Throwable) {
            emptyList()
        }
        val fetchedAt = lines.firstOrNull()?.trim()?.toLongOrNull()
        val bytes = try {
            if (fetchedAt == null) null else bin.readBytes()
        } catch (t: Throwable) {
            null
        }
        if (fetchedAt == null || bytes == null || bytes.isEmpty()) {
            // Half-written or corrupt: no copy is better than a wrong one.
            bin.delete()
            meta.delete()
            return null
        }
        return Stored(bytes, fetchedAt, lines.getOrNull(1))
    }

    /** Whether the picture [revision] names isn't the copy kept for [name]. */
    fun isOutdated(name: String, revision: String?): Boolean =
        enabled && revision != null && read(name)?.revision != revision

    /** Keeps [bytes] as [name]'s picture [revision], fetched now (or at [fetchedAt]). */
    @Synchronized
    fun put(name: String, bytes: ByteArray, fetchedAt: Long = clock(), revision: String? = null): Boolean {
        if (name.isBlank() || bytes.isEmpty()) return false
        val bin = binFile(name) ?: return false
        val meta = metaFile(name) ?: return false
        return try {
            bin.parentFile?.mkdirs()
            // Bytes first, sidecar second: see the class note on crashes.
            if (!writeAtomically(bin, bytes)) return false
            writeAtomically(meta, listOfNotNull(fetchedAt, revision).joinToString("\n").toByteArray())
        } catch (t: Throwable) {
            false
        }
    }

    /** Forgets [name]'s stored picture (replaced, removed or deleted elsewhere). */
    @Synchronized
    fun remove(name: String) {
        binFile(name)?.delete()
        metaFile(name)?.delete()
        val base = root ?: return
        val key = fileKey(name)
        File(base, "$key.bin.tmp").delete()
        File(base, "$key.meta.tmp").delete()
    }

    /** Whether [stored] is older than the TTL at [now]. */
    fun isStale(stored: Stored, now: Long = clock()): Boolean =
        stored.fetchedAt <= 0L || now - stored.fetchedAt >= ttlMs

    /**
     * The picture bytes for [name] through the store: fresh disk copy at
     * once, stale disk copy at once with a background re-read in [scope]
     * (changed bytes replace the stored copy and are reported through
     * [onRefreshed]), or — with no copy, one that isn't [revision], or when
     * [forceRefresh] says the caller knows better — [fetch] in line, stored
     * on success. A fetch that fails or answers nothing falls back to any
     * copy on disk.
     */
    suspend fun resolve(
        name: String,
        fetch: suspend () -> ByteArray?,
        scope: CoroutineScope,
        forceRefresh: Boolean = false,
        revision: String? = null,
        onRefreshed: suspend (ByteArray) -> Unit = {},
    ): ByteArray? {
        if (name.isBlank()) return null
        suspend fun wanted() = withContext(ioDispatcher) { read(name) }
            ?.takeUnless { forceRefresh || (revision != null && it.revision != revision) }
        wanted()?.let { cached ->
            // Serve a stale copy now; the re-read happens behind it.
            if (isStale(cached)) {
                scope.launch { refreshInBackground(name, cached, fetch, onRefreshed) }
            }
            return cached.bytes
        }
        return fetching.getOrPut(name, ::Mutex).withLock {
            // Another screen may have fetched it while this one waited.
            wanted()?.let { return it.bytes }
            val fresh = fetchQuietly(fetch)?.takeIf { it.isNotEmpty() }
            withContext(ioDispatcher) {
                if (fresh != null) put(name, fresh, revision = revision)
                fresh ?: read(name)?.bytes
            }
        }
    }

    private suspend fun refreshInBackground(
        name: String,
        stale: Stored,
        fetch: suspend () -> ByteArray?,
        onRefreshed: suspend (ByteArray) -> Unit,
    ) {
        val fresh = fetching.getOrPut(name, ::Mutex).withLock {
            // A newer picture may have replaced the stale one while this waited.
            val kept = withContext(ioDispatcher) { read(name) }
            if (kept?.fetchedAt != stale.fetchedAt || kept.revision != stale.revision) return
            val read = fetchQuietly(fetch)?.takeIf { it.isNotEmpty() } ?: return
            withContext(ioDispatcher) { put(name, read, revision = stale.revision) }
            read
        }
        if (fresh.contentEquals(stale.bytes)) return
        try {
            onRefreshed(fresh)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The disk copy is replaced either way; a caller that cannot
            // redraw now picks the new bytes up on its next read.
        }
    }

    private suspend fun fetchQuietly(fetch: suspend () -> ByteArray?): ByteArray? = try {
        fetch()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    private fun binFile(name: String): File? = root?.let { File(it, fileKey(name) + ".bin") }

    private fun metaFile(name: String): File? = root?.let { File(it, fileKey(name) + ".meta") }

    private fun writeAtomically(file: File, bytes: ByteArray): Boolean = try {
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, file.name + ".tmp")
        runCatching {
            temp.writeBytes(bytes)
            temp.renameTo(file) || run { file.delete(); temp.renameTo(file) }
        }.getOrDefault(false).also { if (!it) temp.delete() }
    } catch (t: Throwable) {
        false
    }

    companion object {
        /** How long a stored picture is served without asking the host again. */
        const val TTL_MS = 24L * 60 * 60 * 1000

        /**
         * A filesystem-safe, collision-resistant file name stem for a
         * profile name: the readable part sanitized (anything but a
         * letter, digit or `-_.` becomes `_`, capped) plus a digest
         * suffix, so names that sanitize alike (`a/b`, `a_b`) never share
         * a file.
         */
        fun fileKey(name: String): String {
            val clean = name.trim().map { ch ->
                if (ch.isLetterOrDigit() || ch == '-' || ch == '_' || ch == '.') ch else '_'
            }.joinToString("").take(48).trim('_', '.').ifEmpty { "bot" }
            val digest = MessageDigest.getInstance("SHA-256").digest(name.toByteArray())
            val suffix = digest.joinToString("") { "%02x".format(it) }.take(16)
            return "$clean-$suffix"
        }
    }
}
