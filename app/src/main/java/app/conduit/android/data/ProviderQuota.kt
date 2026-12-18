package app.conduit.android.data

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.OffsetDateTime
import java.util.Locale
import kotlin.math.roundToLong

private fun Long?.isExpired(nowMs: Long): Boolean = this != null && this <= nowMs

/** One quota window of a provider (iOS `ProviderQuotaWindow`). */
data class QuotaWindow(
    val label: String?,
    val usedPercent: Double,
    val resetsAtEpochMs: Long?,
    val scope: String?,
) {
    val left: Double = ((100.0 - usedPercent) / 100.0).coerceIn(0.0, 1.0)

    /** Null once the window's reset has passed. */
    fun current(nowMs: Long): QuotaWindow? =
        if (resetsAtEpochMs.isExpired(nowMs)) null else this
}

enum class QuotaAccountState(val wire: String) {
    READY("ready"),
    LIMITED("limited"),
    UNKNOWN("unknown"),
    UNAVAILABLE("unavailable");

    companion object {
        fun fromWire(value: String?): QuotaAccountState =
            entries.firstOrNull { it.wire == value?.trim()?.lowercase(Locale.ROOT) } ?: UNKNOWN
    }
}

/** One account of a multi-account provider quota. */
data class QuotaAccount(
    val id: String,
    val label: String?,
    val windows: List<QuotaWindow>,
    val state: QuotaAccountState,
    val resetsAtEpochMs: Long?,
) {
    /** Once a limited account's reset has passed it becomes unknown with no reset; windows are kept. */
    fun current(nowMs: Long): QuotaAccount =
        if (state == QuotaAccountState.LIMITED && resetsAtEpochMs.isExpired(nowMs)) {
            copy(state = QuotaAccountState.UNKNOWN, resetsAtEpochMs = null)
        } else this
}

/** A provider-level rate limit: the whole account or single models. */
sealed interface ProviderRateLimit {
    data class Account(val resetsAtEpochMs: Long?) : ProviderRateLimit
    data class Models(val models: Map<String, Long?>) : ProviderRateLimit
}

data class ProviderQuotaSummary(val left: Double?, val resetsAtEpochMs: Long?) {
    enum class Alert { LOW, OUT }

    val isLimited: Boolean get() = left == null || left <= 0.0

    val alert: Alert?
        get() = when {
            isLimited -> Alert.OUT
            left != null && left < ProviderQuota.LOW_THRESHOLD -> Alert.LOW
            else -> null
        }
}

/** Provider quota from one row of `/api/model/options` (iOS `ProviderQuota`). */
data class ProviderQuota(
    val windows: List<QuotaWindow> = emptyList(),
    val accounts: List<QuotaAccount> = emptyList(),
    val limit: ProviderRateLimit? = null,
) {
    /** Quota with expired windows dropped, expired accounts reset, and expired limits dropped. */
    fun current(nowMs: Long): ProviderQuota = copy(
        windows = windows.mapNotNull { it.current(nowMs) },
        accounts = accounts.map { it.current(nowMs) },
        limit = when (val limit = limit) {
            is ProviderRateLimit.Account ->
                limit.takeUnless { it.resetsAtEpochMs.isExpired(nowMs) }
            is ProviderRateLimit.Models -> {
                val models = limit.models.filterValues { !it.isExpired(nowMs) }
                models.takeIf { it.isNotEmpty() }?.let { limit.copy(models = it) }
            }
            null -> null
        },
    )

    /**
     * [left] is a 0..1 fraction of allowance remaining; null means limited or blocked.
     */
    fun summary(nowMs: Long): ProviderQuotaSummary? {
        val quota = current(nowMs)
        val limit = quota.limit
        if (limit is ProviderRateLimit.Account) return ProviderQuotaSummary(left = null, resetsAtEpochMs = limit.resetsAtEpochMs)

        val accounts = quota.accounts.filter { it.state != QuotaAccountState.UNAVAILABLE }
        if (accounts.isNotEmpty()) {
            val best = accounts.mapNotNull { account ->
                if (account.state != QuotaAccountState.READY && account.state != QuotaAccountState.UNKNOWN) return@mapNotNull null
                account.windows.mapNotNull { it.current(nowMs) }.summaryWindow() ?: return@mapNotNull null
            }.minWithOrNull(accountOrder)
            if (best != null) return ProviderQuotaSummary(best.left, best.resetsAtEpochMs)
            if (accounts.all { it.state == QuotaAccountState.LIMITED }) {
                val earliest = accounts.mapNotNull { it.resetsAtEpochMs }.minOrNull()
                return ProviderQuotaSummary(left = null, resetsAtEpochMs = earliest)
            }
        }

        val tightest = quota.windows.summaryWindow() ?: return null
        return ProviderQuotaSummary(tightest.left, tightest.resetsAtEpochMs)
    }

    /** Every future reset epoch (ms) from windows and limits, distinct and sorted. */
    fun pendingResets(afterMs: Long): List<Long> {
        val quota = current(afterMs)
        val resets = mutableListOf<Long>()
        quota.windows.mapNotNullTo(resets) { it.resetsAtEpochMs }
        quota.accounts.filter { it.state != QuotaAccountState.UNAVAILABLE }.forEach { account ->
            account.resetsAtEpochMs?.let { resets += it }
            account.windows.mapNotNullTo(resets) { it.resetsAtEpochMs }
        }
        when (val limit = quota.limit) {
            is ProviderRateLimit.Account -> limit.resetsAtEpochMs?.let { resets += it }
            is ProviderRateLimit.Models -> limit.models.values.filterNotNullTo(resets)
            null -> Unit
        }
        return resets.filter { it > afterMs }.distinct().sorted()
    }

    companion object {
        const val LOW_THRESHOLD = 0.2

        private val MODEL_SCOPES = setOf("model", "models")

        /**
         * Parse one provider row of `/api/model/options`: `usage.windows`,
         * `usage.accounts`, and a `limit` with `scope: "account"` or
         * `scope: "models"`. Lenient: bad entries are dropped rather than
         * thrown. Null without usable quota data.
         */
        fun fromRow(row: JsonObject): ProviderQuota? {
            val usage = row["usage"] as? JsonObject
            val windows = parseWindows(usage?.get("windows"))
            val accounts = parseAccounts(usage?.get("accounts"))
            val limit = parseLimit(row["limit"] as? JsonObject)
            if (windows.isEmpty() && accounts.isEmpty() && limit == null) return null
            return ProviderQuota(windows = windows, accounts = accounts, limit = limit)
        }

        private fun parseWindows(element: JsonElement?): List<QuotaWindow> =
            (element as? JsonArray).orEmpty().mapNotNull { item ->
                val obj = item as? JsonObject ?: return@mapNotNull null
                val used = obj["used_percent"].numberOrNull() ?: return@mapNotNull null
                QuotaWindow(
                    label = obj["label"].textOrNull(),
                    usedPercent = used,
                    resetsAtEpochMs = parseEpochMs(obj["resets_at"]),
                    scope = obj["scope"].textOrNull(),
                )
            }

        private fun parseAccounts(element: JsonElement?): List<QuotaAccount> =
            (element as? JsonArray).orEmpty().mapNotNull { item ->
                val obj = item as? JsonObject ?: return@mapNotNull null
                val id = obj["id"].textOrNull() ?: return@mapNotNull null
                QuotaAccount(
                    id = id,
                    label = obj["label"].textOrNull(),
                    windows = parseWindows(obj["windows"]),
                    state = QuotaAccountState.fromWire(obj["state"].textOrNull()),
                    resetsAtEpochMs = parseEpochMs(obj["resets_at"]),
                )
            }

        private fun parseLimit(limit: JsonObject?): ProviderRateLimit? {
            if (limit == null) return null
            return when (limit["scope"].textOrNull()) {
                "account" -> ProviderRateLimit.Account(parseEpochMs(limit["resets_at"]))
                "models" -> {
                    val models = (limit["models"] as? JsonObject).orEmpty().mapNotNull { (id, value) ->
                        val key = id.trim()
                        if (key.isEmpty()) null else key to parseEpochMs(value)
                    }.toMap()
                    if (models.isEmpty()) null else ProviderRateLimit.Models(models)
                }
                else -> null
            }
        }

        private fun parseEpochMs(element: JsonElement?): Long? {
            val primitive = element as? JsonPrimitive ?: return null
            val text = primitive.content.trim()
            val number = text.toDoubleOrNull()
            if (number != null) {
                if (!number.isFinite() || number <= 0.0) return null
                val isSeconds = number < 10_000_000_000.0
                val limit = if (isSeconds) 1_000_000_000_000.0 else 1_000_000_000_000_000.0
                if (number > limit) return null
                return if (isSeconds) (number * 1000.0).roundToLong() else number.roundToLong()
            }
            if (!primitive.isString) return null
            return runCatching { OffsetDateTime.parse(text).toInstant().toEpochMilli() }.getOrNull()
        }

        private fun JsonElement?.textOrNull(): String? =
            (this as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }

        private fun JsonElement?.numberOrNull(): Double? =
            (this as? JsonPrimitive)?.content?.trim()?.toDoubleOrNull()?.takeIf { it.isFinite() }

        private fun List<QuotaWindow>.summaryWindow(): QuotaWindow? {
            val nonModel = filterNot { window ->
                window.scope?.trim()?.lowercase(Locale.ROOT) in MODEL_SCOPES
            }
            return (if (nonModel.isNotEmpty()) nonModel else this).tightest()
        }

        private fun List<QuotaWindow>.tightest(): QuotaWindow? = minWithOrNull(tightestOrder)

        private val tightestOrder: Comparator<QuotaWindow> =
            compareBy<QuotaWindow> { it.left }.thenBy { window ->
                window.resetsAtEpochMs ?: Long.MAX_VALUE
            }

        private val accountOrder: Comparator<QuotaWindow> =
            compareByDescending<QuotaWindow> { it.left }.thenBy { window ->
                window.resetsAtEpochMs ?: Long.MAX_VALUE
            }
    }
}
