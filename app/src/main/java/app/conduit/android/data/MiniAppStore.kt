package app.conduit.android.data

import android.content.Context
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * On-device storage for mini apps: one JSON file per app under
 * `files/mini-apps/`, since a page can be far bigger than a preference.
 * Every write is atomic and reports whether it committed; a failed write
 * leaves the last committed record in place.
 */
object MiniAppStore {
    private const val DIR = "mini-apps"

    /** How many derived ids [idFor] tries before giving up on a contested id. */
    private const val MAX_ID_HOPS = 4

    private val _revision = MutableStateFlow(0L)

    /** Bumps on every change, so chat cards, Settings and running apps can re-read. */
    val revision: StateFlow<Long> = _revision.asStateFlow()

    @Synchronized
    fun get(context: Context, id: String): MiniAppRecord? {
        if (!MiniAppParse.isSafeId(id)) return null
        val file = file(context, id).takeIf { it.isFile } ?: return null
        return runCatching { file.readText() }.getOrNull()?.let(MiniAppCodec::decode)?.takeIf { it.id == id }
    }

    /**
     * The id [spec] is stored under on [dashboardId], or null if none is
     * usable. Candidates are the page's own id, then ids derived from it for
     * this dashboard ([MiniAppParse.scopedId], chained). The first candidate
     * this dashboard already owns wins, so a copy is found again even after
     * the original id is freed; otherwise the first free one. A candidate
     * owned by another dashboard is never returned, whether its id came from a
     * page or was derived.
     */
    @Synchronized
    fun idFor(context: Context, spec: MiniAppSpec, dashboardId: String): String? {
        val candidates = generateSequence(spec.id) { MiniAppParse.scopedId(it, dashboardId) }.take(MAX_ID_HOPS).toList()
        val records = candidates.map { get(context, it) }
        candidates.indices.firstOrNull { i -> records[i]?.let { it.dashboardId.equals(dashboardId, ignoreCase = true) } == true }
            ?.let { return candidates[it] }
        return candidates.indices.firstOrNull { records[it] == null }?.let { candidates[it] }
    }

    /**
     * Saves [spec] as a new app, or as an update to this dashboard's app with
     * the same id ([idFor]); another dashboard's app is never touched. Null
     * when no id is usable or the write failed.
     */
    @Synchronized
    fun createOrUpdate(
        context: Context,
        spec: MiniAppSpec,
        dashboardId: String,
        profile: String,
        now: Long = System.currentTimeMillis(),
    ): MiniAppRecord? {
        val id = idFor(context, spec, dashboardId) ?: return null
        val existing = get(context, id)
        if (existing != null && !existing.dashboardId.equals(dashboardId, ignoreCase = true)) return null
        val record = existing?.copy(spec = spec.copy(id = id), profile = profile.ifBlank { "default" })
            ?: MiniAppRecord(
                id, spec.copy(id = id), dashboardId, profile.ifBlank { "default" },
                createdAt = now, instance = MiniAppParse.newInstance(),
            )
        return record.takeIf { write(context, it) }
    }

    /** Every saved app, newest first. */
    @Synchronized
    fun list(context: Context): List<MiniAppRecord> {
        val dir = File(context.applicationContext.filesDir, DIR)
        val ids = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }.orEmpty().map { it.name.removeSuffix(".json") }
        return ids.mapNotNull { get(context, it) }.sortedByDescending { it.createdAt }
    }

    /**
     * Counts one agent call against today's cap before it is sent. True only
     * when the app is still [instance] (not removed or replaced since the page
     * loaded), it's under the cap, and the new count was written.
     */
    @Synchronized
    fun reserveCall(context: Context, id: String, instance: String, today: String = AgentWidgetLogic.today()): Boolean {
        val record = get(context, id)?.takeIf { it.instance == instance } ?: return false
        if (!MiniAppLogic.canCall(record, today)) return false
        return write(context, MiniAppLogic.recordCall(record, today))
    }

    /** Records which Hermes chat answered the app's last call, if the app is still [instance]. */
    @Synchronized
    fun noteSession(context: Context, id: String, instance: String, sessionId: String, reused: Boolean) {
        val record = get(context, id)?.takeIf { it.instance == instance } ?: return
        write(context, MiniAppLogic.noteSession(record, sessionId, reused))
    }

    /** Deletes the app's record. True when it's gone (or was already). */
    @Synchronized
    fun delete(context: Context, id: String): Boolean {
        if (!MiniAppParse.isSafeId(id)) return false
        val file = file(context, id)
        if (!file.exists()) return true
        val gone = file.delete()
        if (gone) _revision.value++
        return gone
    }

    /** Writes beside the file, then atomically replaces it. False (and the old file kept) on any failure. */
    private fun write(context: Context, record: MiniAppRecord): Boolean {
        val target = file(context, record.id)
        val temp = File(target.parentFile, "${record.id}.tmp")
        val committed = try {
            target.parentFile?.mkdirs()
            temp.writeText(MiniAppCodec.encode(record))
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            true
        } catch (_: IOException) {
            false
        } catch (_: UnsupportedOperationException) {
            false
        } catch (_: SecurityException) {
            false
        }
        if (!committed) temp.delete()
        if (committed) _revision.value++
        return committed
    }

    private fun file(context: Context, id: String) = File(File(context.applicationContext.filesDir, DIR), "$id.json")
}
