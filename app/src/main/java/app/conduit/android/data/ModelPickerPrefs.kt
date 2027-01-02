package app.conduit.android.data

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.Locale

private val WHITESPACE = Regex("\\s+")

/** Device-local provider and model visibility for one dashboard. */
@Serializable
data class ModelVisibility(
    val hiddenProviders: Set<String> = emptySet(),
    val hiddenModels: Set<String> = emptySet(),
) {
    fun isProviderHidden(provider: String): Boolean =
        ProviderInfo.normalized(provider) in hiddenProviders

    fun isModelHidden(provider: String, model: String): Boolean =
        modelKey(provider, model) in hiddenModels

    fun isHidden(provider: String, model: String): Boolean =
        isProviderHidden(provider) || isModelHidden(provider, model)

    /** Hiding a provider keeps its model choices, so unhiding restores them. */
    fun setProviderHidden(provider: String, hidden: Boolean): ModelVisibility {
        val slug = ProviderInfo.normalized(provider)
        return copy(hiddenProviders = if (hidden) hiddenProviders + slug else hiddenProviders - slug)
    }

    fun setModelHidden(provider: String, model: String, hidden: Boolean): ModelVisibility {
        val key = modelKey(provider, model)
        return copy(hiddenModels = if (hidden) hiddenModels + key else hiddenModels - key)
    }

    fun visible(providers: List<ProviderInfo>): List<ProviderInfo> =
        providers.mapNotNull { provider ->
            if (isProviderHidden(provider.name)) return@mapNotNull null
            val models = provider.models.filterNot { isModelHidden(provider.name, it.id) }
            if (models.isEmpty()) null else provider.copy(models = models)
        }

    companion object {
        const val SEPARATOR = "\u001F"

        fun modelKey(provider: String, model: String): String =
            ProviderInfo.normalized(provider) + SEPARATOR + model
    }
}

@Serializable
data class ModelQuickPick(val provider: String, val model: String) {
    fun sameAs(other: ModelQuickPick): Boolean =
        ProviderInfo.normalized(provider) == ProviderInfo.normalized(other.provider) && model == other.model
}

private fun ModelQuickPick.isUsable(): Boolean = provider.isNotBlank() && model.isNotBlank()

/** Pinned and recently switched models for one dashboard. */
@Serializable
data class ModelQuickPicks(
    val pinned: List<ModelQuickPick> = emptyList(),
    val recent: List<ModelQuickPick> = emptyList(),
) {
    fun isPinned(provider: String, model: String): Boolean =
        isPinned(ModelQuickPick(provider, model))

    private fun isPinned(pick: ModelQuickPick): Boolean = pinned.any { it.sameAs(pick) }

    fun togglePin(provider: String, model: String): ModelQuickPicks {
        if (provider.isBlank() || model.isBlank()) return this
        val pick = ModelQuickPick(provider, model)
        return if (isPinned(pick)) {
            copy(pinned = pinned.filterNot { it.sameAs(pick) })
        } else {
            copy(pinned = pinned + pick)
        }
    }

    /** Pins or unpins a catalog row, unpinning every saved spelling of its provider. */
    fun togglePin(provider: ProviderInfo, model: String, providers: List<ProviderInfo>): ModelQuickPicks {
        val saved = pinned.filter { it.model == model && providers.rowNamed(it.provider)?.name == provider.name }
        return if (saved.isEmpty()) togglePin(provider.name, model) else copy(pinned = pinned - saved.toSet())
    }

    fun recordSwitch(to: ModelQuickPick, from: ModelQuickPick?): ModelQuickPicks {
        val toOk = to.isUsable()
        val fromOk = from?.takeIf { it.isUsable() }
        val head = when {
            toOk && fromOk != null && !fromOk.sameAs(to) -> listOf(fromOk, to)
            toOk -> listOf(to)
            fromOk != null -> listOf(fromOk)
            else -> return this
        }
        val kept = recent.filterNot { entry -> head.any { it.sameAs(entry) } }
        return copy(recent = (head + kept).take(RECENT_LIMIT))
    }

    fun recentRows(current: ModelQuickPick?): List<ModelQuickPick> =
        recent
            .filterNot { entry -> pinned.any { it.sameAs(entry) } }
            .filterNot { entry -> current != null && entry.sameAs(current) }
            .take(RECENT_SHOWN)

    companion object {
        /** Kept, so that enough are left once pinned and unlisted ones are taken out (iOS: 8). */
        const val RECENT_LIMIT = 20

        /** Listed above the providers (iOS: 3). */
        const val RECENT_SHOWN = 5
    }
}

fun modelSearchQuery(raw: String): List<String> =
    raw.lowercase(Locale.ROOT).split(WHITESPACE).filter { it.isNotEmpty() }.distinct()

data class ModelSearchMatch(val provider: ProviderInfo, val model: ModelInfo)

/** The catalog rows of the picks [providers] still list. Missing ones stay saved, so they can return. */
fun List<ModelQuickPick>.rowsIn(providers: List<ProviderInfo>): List<ModelSearchMatch> = mapNotNull { pick ->
    val provider = providers.rowNamed(pick.provider)
    provider?.models?.firstOrNull { it.id == pick.model }?.let { ModelSearchMatch(provider, it) }
}.distinctBy { it.provider.name to it.model.id }

fun modelSearchMatches(
    query: String,
    providers: List<ProviderInfo>,
    visibility: ModelVisibility? = null,
    includeHidden: Boolean = true,
): List<ModelSearchMatch> {
    val words = modelSearchQuery(query)
    if (words.isEmpty()) return emptyList()
    val matches = ArrayList<ModelSearchMatch>()
    for (provider in providers) {
        if (!includeHidden && visibility?.isProviderHidden(provider.name) == true) continue
        val providerFields = (listOfNotNull(provider.name, provider.displayName) + provider.aliases)
            .map { it.lowercase(Locale.ROOT) }
        for (model in provider.models) {
            if (!includeHidden && visibility?.isModelHidden(provider.name, model.id) == true) continue
            val fields = listOfNotNull(model.id, model.label)
                .map { it.lowercase(Locale.ROOT) } + providerFields
            if (words.all { word -> fields.any { it.contains(word) } }) {
                matches += ModelSearchMatch(provider, model)
            }
        }
    }
    return matches
}

fun modelSearchTypedID(query: String, providers: List<ProviderInfo>): String? {
    val trimmed = query.trim()
    if (trimmed.isEmpty() || trimmed.any { it == '\n' || it == '\r' }) return null
    val wanted = ProviderInfo.normalized(trimmed)
    val listed = providers.any { provider ->
        provider.models.any { ProviderInfo.normalized(it.id) == wanted }
    }
    return if (listed) null else trimmed
}

fun modelSearchTypedIDProviders(
    query: String,
    providers: List<ProviderInfo>,
    preferred: String?,
): List<ProviderInfo> {
    if (query.isBlank()) return emptyList()
    val withModels = providers.filter { it.models.isNotEmpty() }
    if (withModels.isEmpty() || preferred == null) return withModels
    val at = withModels.indexOfFirst { it.matches(preferred) }
    if (at <= 0) return withModels
    return listOf(withModels[at]) + withModels.filterIndexed { index, _ -> index != at }
}

/** Per-dashboard model chooser preferences stored on this device only. */
object ModelPickerPrefs {
    const val PREFS_NAME = "conduit_model_picker_prefs_v1"

    private val json = Json { ignoreUnknownKeys = true }

    fun bucket(dashboardId: String?): String =
        dashboardId?.trim()?.takeIf { it.isNotEmpty() } ?: "default"

    fun visibilityKey(bucket: String): String = "visibility_$bucket"

    fun quickPicksKey(bucket: String): String = "quick_picks_$bucket"

    fun collapsedKey(bucket: String): String = "collapsed_$bucket"

    fun encodeVisibility(v: ModelVisibility): String = encode(v)

    fun decodeVisibility(raw: String?): ModelVisibility =
        decode(raw) ?: ModelVisibility()

    fun encodeQuickPicks(p: ModelQuickPicks): String = encode(p)

    fun decodeQuickPicks(raw: String?): ModelQuickPicks =
        decode(raw) ?: ModelQuickPicks()

    fun loadVisibility(context: Context, dashboardId: String?): ModelVisibility =
        decodeVisibility(read(context, visibilityKey(bucket(dashboardId))))

    fun saveVisibility(context: Context, dashboardId: String?, visibility: ModelVisibility) {
        write(context, visibilityKey(bucket(dashboardId)), encodeVisibility(visibility))
    }

    fun loadQuickPicks(context: Context, dashboardId: String?): ModelQuickPicks =
        decodeQuickPicks(read(context, quickPicksKey(bucket(dashboardId))))

    fun saveQuickPicks(context: Context, dashboardId: String?, picks: ModelQuickPicks) {
        write(context, quickPicksKey(bucket(dashboardId)), encodeQuickPicks(picks))
    }

    /** Normalized names of the providers folded in the chat's model picker. */
    fun loadCollapsedProviders(context: Context, dashboardId: String?): Set<String> =
        decode<Set<String>>(read(context, collapsedKey(bucket(dashboardId)))) ?: emptySet()

    fun saveCollapsedProviders(context: Context, dashboardId: String?, collapsed: Set<String>) {
        write(context, collapsedKey(bucket(dashboardId)), encode(collapsed))
    }

    fun forgetDashboard(context: Context, dashboardId: String?) {
        val bucket = bucket(dashboardId)
        prefs(context).edit()
            .remove(visibilityKey(bucket))
            .remove(quickPicksKey(bucket))
            .remove(collapsedKey(bucket))
            .apply()
    }

    private inline fun <reified T> encode(value: T): String = json.encodeToString(value)

    private inline fun <reified T> decode(raw: String?): T? =
        raw?.let { runCatching { json.decodeFromString<T>(it) }.getOrNull() }

    private fun read(context: Context, key: String): String? =
        prefs(context).getString(key, null)

    private fun write(context: Context, key: String, value: String) {
        prefs(context).edit().putString(key, value).apply()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
