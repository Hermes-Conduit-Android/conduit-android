package app.conduit.android.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.security.MessageDigest

/**
 * Offline disk cache for `GET /api/plugins/conduit_push/workstreams` raw JSON, stored under
 * `filesDir` per `(dashboardId, profile)` using atomic `.tmp` + rename writes (PR #175 style).
 *
 * Backs [BotWorkStore.hydrateFromCache] so workstream strips, panels, and unlisted-session
 * filtering have the last kept snapshot (`isKept = true`) immediately at cold launch or offline.
 */
class BotWorkDiskCache(
    private val root: File?,
    private val dashboardId: () -> String,
) : BotWorkCache {

    /** Whether there is a backing directory to read/write (tests may pass null). */
    val enabled: Boolean get() = root != null

    @Synchronized
    override fun read(profile: String): String? {
        val dashboard = normalizedDashboard(dashboardId()) ?: return null
        val file = snapshotFile(dashboard, profile) ?: return null
        if (!file.isFile) return null
        val text = try {
            file.readText(Charsets.UTF_8)
        } catch (_: Throwable) {
            return null
        }
        if (text.isBlank()) {
            file.delete()
            return null
        }
        // Validate JSON object shape so a corrupt/half-written file is cleaned up and treated as missing.
        val parsed = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()
        if (parsed == null) {
            file.delete()
            return null
        }
        return text
    }

    @Synchronized
    override fun write(profile: String, rawJson: String) {
        if (rawJson.isBlank()) return
        val dashboard = normalizedDashboard(dashboardId()) ?: return
        val file = snapshotFile(dashboard, profile) ?: return
        writeAtomically(file, rawJson)
    }

    /** Removes one bot's cached workstream snapshot for the current dashboard. */
    @Synchronized
    fun remove(profile: String) {
        val dashboard = normalizedDashboard(dashboardId()) ?: return
        snapshotFile(dashboard, profile)?.delete()
    }

    /** Wipes every cached bot snapshot for one dashboard (e.g. Remove Dashboard). */
    @Synchronized
    fun wipeDashboard(dashboard: String) {
        val normalized = normalizedDashboard(dashboard) ?: return
        val base = root ?: return
        File(base, scopeKey(normalized)).deleteRecursively()
    }

    /** Wipes all cached workstream snapshots across all dashboards (e.g. Sign Out / Delete Saved Chats). */
    @Synchronized
    fun wipeAll() {
        root?.deleteRecursively()
    }

    @Synchronized
    override fun clear() {
        wipeAll()
    }

    private fun snapshotFile(normalizedDashboard: String, profile: String): File? {
        val base = root ?: return null
        val normalizedProfile = profile.trim().ifEmpty { DEFAULT_PROFILE }
        val dashboardDir = File(base, scopeKey(normalizedDashboard))
        return File(dashboardDir, "work-${scopeKey(normalizedProfile)}.json")
    }

    private fun normalizedDashboard(raw: String): String? =
        raw.trim().trimEnd('/').lowercase().takeIf { it.isNotEmpty() }

    private fun writeAtomically(file: File, text: String): Boolean = try {
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, file.name + ".tmp")
        runCatching {
            temp.writeText(text, Charsets.UTF_8)
            temp.renameTo(file) || run { file.delete(); temp.renameTo(file) }
        }.getOrDefault(false).also { if (!it) temp.delete() }
    } catch (_: Throwable) {
        false
    }

    private fun scopeKey(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(32)
    }

    companion object {
        const val DIR_NAME = "bot-work-cache"
        private const val DEFAULT_PROFILE = "default"
    }
}
