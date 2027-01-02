package app.conduit.android.data

import app.conduit.android.health.HealthDataSource
import app.conduit.android.health.HealthGrain
import app.conduit.android.health.HealthMetric
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlin.math.roundToLong
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

enum class WidgetTotal(val key: String, val metric: HealthMetric, val label: () -> String) {
    STEPS("steps", HealthMetric.STEPS, { tr("Steps") }),
    DISTANCE("distance", HealthMetric.DISTANCE_WALKING_RUNNING, { tr("Walking and running distance") }),
    ENERGY("calories_burned", HealthMetric.ACTIVE_ENERGY, { tr("Active calories burned") }),
    FLOORS("floors", HealthMetric.FLIGHTS_CLIMBED, { tr("Floors climbed") }),
    FOOD("calories_eaten", HealthMetric.DIETARY_ENERGY, { tr("Calories eaten") }),
    WATER("water", HealthMetric.DIETARY_WATER, { tr("Water") }),
    PROTEIN("protein", HealthMetric.DIETARY_PROTEIN, { tr("Protein") }),
    CARBS("carbs", HealthMetric.DIETARY_CARBOHYDRATES, { tr("Carbohydrates") }),
    FAT("fat", HealthMetric.DIETARY_FAT, { tr("Fat") }),
    CAFFEINE("caffeine", HealthMetric.DIETARY_CAFFEINE, { tr("Caffeine") }),
    ;

    /** Phones and watches record activity twice. Food and drink come from one app at a time. */
    val byApp get() = this in listOf(STEPS, DISTANCE, ENERGY, FLOORS)
}

/** Local display state only. The binding and actions never see this object. */
@Serializable
data class AgentWidgetHealth(
    val day: String,
    val zone: String,
    val attempted: Long,
    val totals: Map<String, Reading>,
    val denied: Boolean,
) {
    @Serializable
    data class Reading(val value: Double?, val at: Long)

    val lastRead get() = totals.values.maxOfOrNull { it.at } ?: 0L

    fun due(minutes: Int, now: Long, local: ZoneId) =
        !current(now, local) || lastRead == 0L || now < lastRead ||
            now - lastRead >= minutes * 60_000L - AgentWidgetLogic.REFRESH_SLACK_MS

    fun current(now: Long, local: ZoneId) = zone == local.id && day == AgentWidgetLogic.today(now, local)

    fun display(now: Long, local: ZoneId = ZoneId.systemDefault(), clock: java.text.DateFormat? = null) = buildJsonObject {
        if (!current(now, local)) return@buildJsonObject
        for ((name, reading) in totals) {
            val value = reading.value
            when {
                value == null -> put(name, JsonNull)
                name in listOf("protein", "carbs", "fat") -> put(name, (value * 10).roundToLong() / 10.0)
                else -> put(name, value.roundToLong())
            }
        }
        totals.values.minOfOrNull { it.at }?.takeIf { it < attempted }?.let {
            put("as_of", clock?.format(java.util.Date(it))
                ?: Instant.ofEpochMilli(it).atZone(local).format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)))
        }
    }

    companion object {
        suspend fun read(
            record: AgentWidgetRecord, granted: Set<WidgetTotal>?, source: HealthDataSource?,
            now: Long, zone: ZoneId,
        ): AgentWidgetHealth {
            val day = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
            val start = day.atStartOfDay(zone).toInstant().toEpochMilli()
            // Some providers prorate a single all-day record for shorter windows.
            val end = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            val previous = record.state.health
            val old = previous?.takeIf { it.current(now, zone) }
            val totals = old?.totals.orEmpty().toMutableMap()
            val requested = record.spec.health
            val denied = granted?.isEmpty() == true
            for (total in requested) {
                val key = total.key
                if (granted != null && total !in granted) {
                    totals.remove(key)
                    continue
                }
                if (source == null) continue
                try {
                    val app = record.spec.healthApps[total]
                    val sum = if (app != null) source.appTotal(total.metric, now, zone, app)
                        else source.buckets(total.metric, HealthGrain.DAY, start, end, zone).firstOrNull()?.sum
                    totals[key] = Reading(sum?.takeIf(Double::isFinite), now)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Keep today's last reading on failure. Never copy a provider error into widget state.
                }
            }
            return AgentWidgetHealth(day.toString(), zone.id, now, totals, denied)
        }
    }
}
