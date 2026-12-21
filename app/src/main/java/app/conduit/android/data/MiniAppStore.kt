package app.conduit.android.data

import android.content.Context
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * On-device storage for mini apps: one JSON file per app under
 * `files/mini-apps/`, since a page can be far bigger than a preference.
 */
object MiniAppStore {
    private const val DIR = "mini-apps"

    private val _revision = MutableStateFlow(0L)

    /** Bumps on every change, so chat cards can re-read. */
    val revision: StateFlow<Long> = _revision.asStateFlow()

    @Synchronized
    fun get(context: Context, id: String): MiniAppRecord? {
        if (!MiniAppParse.isSafeId(id)) return null
        val file = file(context, id).takeIf { it.isFile } ?: return null
        return runCatching { file.readText() }.getOrNull()?.let(MiniAppCodec::decode)?.takeIf { it.id == id }
    }

    /**
     * The id [spec] is stored under on [dashboardId]: its own id, unless
     * another dashboard already owns that id, in which case one derived from
     * both, so the same page on this dashboard always finds the same app.
     */
    @Synchronized
    fun idFor(context: Context, spec: MiniAppSpec, dashboardId: String): String {
        val owner = get(context, spec.id) ?: return spec.id
        return if (owner.dashboardId.equals(dashboardId, ignoreCase = true)) spec.id
        else MiniAppParse.scopedId(spec.id, dashboardId)
    }

    /**
     * Saves [spec] as a new app, or as an update to the app its id names when
     * that app was saved on the same dashboard. A spec naming another
     * dashboard's app is stored under [idFor] instead of taking it over.
     */
    @Synchronized
    fun createOrUpdate(
        context: Context,
        spec: MiniAppSpec,
        dashboardId: String,
        profile: String,
        now: Long = System.currentTimeMillis(),
    ): MiniAppRecord {
        val id = idFor(context, spec, dashboardId)
        val existing = get(context, id)
        val record = existing?.copy(spec = spec.copy(id = id), profile = profile.ifBlank { "default" })
            ?: MiniAppRecord(id, spec.copy(id = id), dashboardId, profile.ifBlank { "default" }, createdAt = now)
        write(context, record)
        return record
    }

    /** Every saved app, newest first. */
    @Synchronized
    fun list(context: Context): List<MiniAppRecord> {
        val dir = File(context.applicationContext.filesDir, DIR)
        val ids = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }.orEmpty().map { it.name.removeSuffix(".json") }
        return ids.mapNotNull { get(context, it) }.sortedByDescending { it.createdAt }
    }

    /** Counts one agent call against today's cap before it is sent. False at the cap. */
    @Synchronized
    fun reserveCall(context: Context, id: String, today: String = AgentWidgetLogic.today()): Boolean {
        val record = get(context, id) ?: return false
        if (!MiniAppLogic.canCall(record, today)) return false
        write(context, MiniAppLogic.recordCall(record, today))
        return true
    }

    /** Records which Hermes chat answered the app's last call. */
    @Synchronized
    fun noteSession(context: Context, id: String, sessionId: String, reused: Boolean) {
        val record = get(context, id) ?: return
        write(context, MiniAppLogic.noteSession(record, sessionId, reused))
    }

    @Synchronized
    fun delete(context: Context, id: String) {
        if (MiniAppParse.isSafeId(id) && file(context, id).delete()) _revision.value++
    }

    private fun write(context: Context, record: MiniAppRecord) {
        val target = file(context, record.id)
        target.parentFile?.mkdirs()
        // Write beside the file, then swap, so a crash mid-write can't leave half a page.
        val temp = File(target.parentFile, "${record.id}.tmp")
        temp.writeText(MiniAppCodec.encode(record))
        if (!temp.renameTo(target)) {
            target.delete()
            temp.renameTo(target)
        }
        _revision.value++
    }

    private fun file(context: Context, id: String) = File(File(context.applicationContext.filesDir, DIR), "$id.json")
}
