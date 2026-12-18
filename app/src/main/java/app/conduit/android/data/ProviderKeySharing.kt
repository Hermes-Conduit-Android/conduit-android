package app.conduit.android.data

import kotlinx.coroutines.CancellationException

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
        val before = poolApiKeyIds("default", provider, shared = true)
        api.addPoolKey("default", provider, apiKey, SHARED_KEY_LABEL, shared = true)
        val newId = poolApiKeyIds("default", provider, shared = true).firstOrNull { it !in before }
        val replaced = (sharedRows.map { it.id } + profileRows.map { it.id })
            .filter { it != newId }
            .distinct()

        var ok = true
        val mainDeleted = deleteRowsBestEffort("default", provider, replaced, shared = true)
        ok = ok && mainDeleted
        val invoking = profile.trim()
        if (invoking != "default" && invoking.isNotBlank()) {
            val ownDeleted = deleteRowsBestEffort(invoking, provider, replaced, shared = false)
            ok = ok && ownDeleted
        }
        val others = profiles()
            .map { it.trim() }
            .filter { it.isNotBlank() && it != "default" && it != invoking }
            .distinct()
        for (other in others) {
            val otherDeleted = deleteRowsBestEffort(other, provider, replaced, shared = false)
            ok = ok && otherDeleted
        }
        val mainEnvRemoved = removeEnvBestEffort("default", provider)
        ok = ok && mainEnvRemoved
        if (invoking != "default") {
            val ownEnvRemoved = removeEnvBestEffort(profile, provider)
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
        if (profile.trim() == "default") {
            return shareKey(profile, provider, sharedRows, profileRows, apiKey)
        }
        api.addPoolKey(profile, provider, apiKey, OWN_KEY_LABEL, shared = false)
        val oldOwnIds = ownRowIds(sharedRows, profileRows)
        val deleted = deleteRowsBestEffort(profile, provider, oldOwnIds, shared = false)
        val envRemoved = removeEnvBestEffort(profile, provider)
        return deleted && envRemoved
    }

    /** "Use the shared key": removes this profile's own rows and own env vars. */
    suspend fun unshareKey(
        profile: String,
        provider: String,
        sharedRows: List<PoolRow>,
        profileRows: List<PoolRow>,
    ): Boolean {
        if (profile.trim() == "default") return true
        val oldOwnIds = ownRowIds(sharedRows, profileRows)
        val deleted = deleteRowsBestEffort(profile, provider, oldOwnIds, shared = false)
        val envRemoved = removeEnvBestEffort(profile, provider)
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

    private suspend fun poolApiKeyIds(profile: String, provider: String, shared: Boolean): List<String> =
        api.pool(profile, shared = shared)
            .filter { it.provider == provider }
            .flatMap { it.rows }
            .filter { it.authType == "api_key" }
            .map { it.id }

    private fun ownRowIds(sharedRows: List<PoolRow>, profileRows: List<PoolRow>): List<String> {
        val sharedIds = sharedRows.mapTo(mutableSetOf()) { it.id }
        return profileRows.map { it.id }.filter { it !in sharedIds }.distinct()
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

    companion object {
        const val SHARED_KEY_LABEL = "Conduit (all profiles)"
        const val OWN_KEY_LABEL = "Conduit (this profile)"
    }
}
