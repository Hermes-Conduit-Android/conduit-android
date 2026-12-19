package app.conduit.android.data

import kotlinx.coroutines.CancellationException
import java.util.Locale

/**
 * Provider key-sharing write flows: save a key for every profile (shared) or
 * just this profile, and remove shared or per-profile keys.
 *
 * The initial key add/delete write propagates its failure. Cleanup steps after
 * a write are best-effort: they never undo the saved key, but a failed cleanup
 * makes the call return false.
 */
class ProviderKeySharing(
    private val api: ProviderSettingsApi,
    /** Removable env var names for a provider on a profile (callers derive from ProviderCatalog entries' removableVars). */
    private val envRemovableVars: suspend (profile: String, provider: String) -> List<String> = { _, _ -> emptyList() },
    /** Profiles known to the host (Connection.profiles()); always includes "default". */
    private val profiles: suspend () -> List<String> = { listOf("default") },
) {
    /** Saves a key for all profiles, replacing the old shared and per-profile key rows. */
    suspend fun shareKey(
        profile: String,
        provider: String,
        sharedRows: List<PoolRow>,
        profileRows: List<PoolRow>,
        apiKey: String,
    ): Boolean {
        val invoking = normalizeProfile(profile)
        val before = poolApiKeyIds("default", provider, shared = true)
        api.addPoolKey("default", provider, apiKey, SHARED_KEY_LABEL, shared = true)
        var newId: String? = null
        var ok = bestEffort {
            newId = poolApiKeyIds("default", provider, shared = true).firstOrNull { it !in before }
        }

        val sharedIds = sharedRows.map { it.id }.filter { it != newId }.distinct()
        val mainDeleted = deleteRowsBestEffort("default", provider, sharedIds, shared = true)
        ok = ok && mainDeleted

        if (invoking != "default") {
            val ownIds = ownRowIds(sharedRows, profileRows, exclude = newId)
            val ownDeleted = deleteRowsBestEffort(invoking, provider, ownIds, shared = false)
            ok = ok && ownDeleted
        }

        var others = emptyList<String>()
        val listed = bestEffort {
            others = profiles()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !isDefault(it) && !it.equals(invoking, ignoreCase = true) }
                .distinctBy { it.lowercase(Locale.ROOT) }
        }
        ok = ok && listed
        for (other in others) {
            var deleted = true
            val cleaned = bestEffort {
                val staleIds = poolApiKeyRows(other, provider, shared = false)
                    .filter { it.label == SHARED_KEY_LABEL && it.id != newId }
                    .map { it.id }
                    .distinct()
                deleted = deleteRowsBestEffort(other, provider, staleIds, shared = false)
            }
            ok = ok && cleaned && deleted
        }

        val mainEnvRemoved = removeEnvBestEffort("default", provider)
        ok = ok && mainEnvRemoved
        if (invoking != "default") {
            val ownEnvRemoved = removeEnvBestEffort(invoking, provider)
            ok = ok && ownEnvRemoved
        }
        return ok
    }

    /** Saves a key for this profile only ("Only this profile"); shared rows are untouched. */
    suspend fun overrideKey(
        profile: String,
        provider: String,
        sharedRows: List<PoolRow>,
        profileRows: List<PoolRow>,
        apiKey: String,
    ): Boolean {
        val target = normalizeProfile(profile)
        if (target == "default") {
            return shareKey(target, provider, sharedRows, profileRows, apiKey)
        }
        api.addPoolKey(target, provider, apiKey, OWN_KEY_LABEL, shared = false)
        val oldOwnIds = ownRowIds(sharedRows, profileRows)
        val deleted = deleteRowsBestEffort(target, provider, oldOwnIds, shared = false)
        val envRemoved = removeEnvBestEffort(target, provider)
        return deleted && envRemoved
    }

    /** "Use the shared key": removes this profile's own rows and own env vars. */
    suspend fun unshareKey(
        profile: String,
        provider: String,
        sharedRows: List<PoolRow>,
        profileRows: List<PoolRow>,
    ): Boolean {
        val target = normalizeProfile(profile)
        if (target == "default") return true
        val oldOwnIds = ownRowIds(sharedRows, profileRows)
        val deleted = deleteRowsBestEffort(target, provider, oldOwnIds, shared = false)
        val envRemoved = removeEnvBestEffort(target, provider)
        return deleted && envRemoved
    }

    /** The UI's "Remove this profile's key": same cleanup as [unshareKey]. */
    suspend fun removeOwnKey(
        profile: String,
        provider: String,
        sharedRows: List<PoolRow>,
        profileRows: List<PoolRow>,
    ): Boolean = unshareKey(profile, provider, sharedRows, profileRows)

    /** Deletes the shared key rows and the main profile's removable env vars. */
    suspend fun removeSharedKey(provider: String, sharedRows: List<PoolRow>): Boolean {
        val deleted = deleteRowsBestEffort("default", provider, sharedRows.map { it.id }, shared = true)
        val envRemoved = removeEnvBestEffort("default", provider)
        return deleted && envRemoved
    }

    private suspend fun poolApiKeyRows(profile: String, provider: String, shared: Boolean): List<PoolRow> =
        api.pool(profile, shared = shared)
            .filter { it.provider.equals(provider, ignoreCase = true) }
            .flatMap { it.rows }
            .filter { it.authType.equals("api_key", ignoreCase = true) && !it.isEnvMirror }

    private suspend fun poolApiKeyIds(profile: String, provider: String, shared: Boolean): List<String> =
        poolApiKeyRows(profile, provider, shared).map { it.id }

    private fun ownRowIds(
        sharedRows: List<PoolRow>,
        profileRows: List<PoolRow>,
        exclude: String? = null,
    ): List<String> {
        val sharedIds = sharedRows.mapTo(mutableSetOf()) { it.id }
        return profileRows
            .filter { it.id !in sharedIds && it.id != exclude && !it.isEnvMirror }
            .map { it.id }
            .distinct()
    }

    private suspend fun deleteRowsBestEffort(
        profile: String,
        provider: String,
        ids: Collection<String>,
        shared: Boolean,
    ): Boolean {
        if (ids.isEmpty()) return true
        var deleted = true
        val ran = bestEffort {
            deleted = api.deletePoolRows(profile, provider, ids, shared = shared).isEmpty()
        }
        return ran && deleted
    }

    private suspend fun removeEnvBestEffort(profile: String, provider: String): Boolean {
        var removed = true
        val ran = bestEffort {
            val keys = envRemovableVars(profile, provider)
            if (keys.isNotEmpty()) {
                removed = api.removeEnvVariables(profile, keys).isEmpty()
            }
        }
        return ran && removed
    }

    private suspend fun bestEffort(block: suspend () -> Unit): Boolean = try {
        block()
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        false
    }

    private fun normalizeProfile(raw: String): String {
        val trimmed = raw.trim()
        return if (trimmed.isEmpty() || isDefault(trimmed)) "default" else trimmed
    }

    private fun isDefault(profile: String): Boolean = profile.equals("default", ignoreCase = true)

    private val PoolRow.isEnvMirror: Boolean
        get() = source.startsWith("env:", ignoreCase = true)

    companion object {
        const val SHARED_KEY_LABEL = "Conduit (all profiles)"
        const val OWN_KEY_LABEL = "Conduit (this profile)"
    }
}
