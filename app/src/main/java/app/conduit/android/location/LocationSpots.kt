package app.conduit.android.location

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/*
 * Walking past (iOS `Shared/Location/LocationSpots.swift`): the kinds of shop
 * Pulse asks this phone to watch, and the shops it came near. The host sends
 * only search words, each with an intent and a circle for walking and one for
 * driving, in the sealed reply to a batch that carried `spot_entries`; the
 * phone searches Maps, watches the nearest few and reports the shop's name,
 * when, and the fix it took then. Never the shop's coordinates.
 *
 * Pure Kotlin/JVM: no Android classes, so it is testable off the device.
 */

/** The host's ISO 8601 dates, with or without fractional seconds (iOS `LocationHostDates`). */
object LocationHostDates {
    fun parse(text: String): Long? {
        val trimmed = text.trim()
        try {
            return OffsetDateTime.parse(trimmed, DateTimeFormatter.ISO_OFFSET_DATE_TIME).toInstant().toEpochMilli()
        } catch (e: DateTimeParseException) {
            // Fall through to Instant's own form ("…Z" with no offset pattern) below.
        }
        return try {
            Instant.parse(trimmed).toEpochMilli()
        } catch (e: DateTimeParseException) {
            null
        }
    }
}

/** A kind of shop to watch, from the host's reply. */
data class LocationSpotWatch(
    /** The host's id ("0.c12"): which profile's watch, and for what. */
    val id: String,
    /** Maps search words ("florist"). */
    val query: String,
    val untilMillis: Long,
    /** "opportunity", "errand" or "arrival". */
    val intent: String,
    val walkRadius: Double,
    val driveRadius: Double,
) {
    fun radius(driving: Boolean): Double = if (driving) driveRadius else walkRadius

    /** The on-phone stored form (see [PulseSpotState.toJson]); not the host's reply shape. */
    fun toStoredJson(): JsonObject = JsonObject(
        buildMap {
            put("id", JsonPrimitive(id))
            put("query", JsonPrimitive(query))
            put("untilMillis", JsonPrimitive(untilMillis))
            put("intent", JsonPrimitive(intent))
            put("walkRadius", JsonPrimitive(walkRadius))
            put("driveRadius", JsonPrimitive(driveRadius))
        },
    )

    companion object {
        val INTENTS: Set<String> = setOf("opportunity", "errand", "arrival")
        /** The most the host lists (`pulse_spots.py` `MAX_WATCHES`). */
        const val MAX_COUNT = 6
        const val MAX_QUERY_LENGTH = 40
        /** What the host's circles can be: it keeps within this anyway. */
        const val RADIUS_MIN = 50.0
        const val RADIUS_MAX = 5_000.0

        /** The host's watch ids: a profile's index, then a card or an item. */
        private val WATCH_ID = Regex("^[0-9]{1,2}\\.[ci][0-9]{1,12}$")

        fun isWatchId(id: String): Boolean = WATCH_ID.matches(id)

        /**
         * The usable watches in a reply's `spots`: one that doesn't parse is
         * dropped, never the rest. [date] reads the host's ISO 8601 dates
         * (the engine passes [LocationHostDates.parse], which also takes fractions).
         */
        fun parse(reply: JsonObject, date: (String) -> Long? = { LocationHostDates.parse(it) }): List<LocationSpotWatch> {
            val spots = reply["spots"] as? JsonArray ?: return emptyList()
            val found = mutableListOf<LocationSpotWatch>()
            for (element in spots.take(MAX_COUNT)) {
                val spot = element as? JsonObject ?: continue
                val id = spot.string("id") ?: continue
                if (!isWatchId(id)) continue
                val query = spot.string("query") ?: continue
                if (query.isEmpty() || query.length > MAX_QUERY_LENGTH) continue
                val untilText = spot.string("until") ?: continue
                val until = date(untilText) ?: continue
                val radius = spot["radius"] as? JsonObject ?: continue
                val walk = radius.double("walk") ?: continue
                val drive = radius.double("drive") ?: continue
                val intent = spot.string("intent")?.takeIf { it in INTENTS } ?: "opportunity"
                found += LocationSpotWatch(
                    id = id,
                    query = query,
                    untilMillis = until,
                    intent = intent,
                    walkRadius = walk.coerceIn(RADIUS_MIN, RADIUS_MAX),
                    driveRadius = drive.coerceIn(RADIUS_MIN, RADIUS_MAX),
                )
            }
            return found
        }

        /** The on-phone stored form; a watch that can't be read is dropped by the caller. */
        fun fromStoredJson(value: JsonElement?): LocationSpotWatch? {
            val obj = value as? JsonObject ?: return null
            val id = obj.string("id")?.takeIf { it.isNotEmpty() } ?: return null
            val query = obj.string("query") ?: return null
            val until = obj.long("untilMillis") ?: return null
            return LocationSpotWatch(
                id = id,
                query = query,
                untilMillis = until,
                intent = obj.string("intent")?.takeIf { it in INTENTS } ?: "opportunity",
                walkRadius = obj.double("walkRadius") ?: return null,
                driveRadius = obj.double("driveRadius") ?: return null,
            )
        }
    }
}

/**
 * A watched shop the phone came within the circle of, as it goes on the
 * wire: the shop's name, when the phone said so, and the fix taken then.
 */
data class LocationSpotEntry(
    val id: String = "s_" + LocationIds.hex(12),
    val spotId: String,
    val name: String,
    val atMillis: Long,
    val fixAtMillis: Long? = null,
    val distance: Double? = null,
    val accuracy: Double? = null,
    val speed: Double? = null,
    val radius: Double,
) {
    fun toJson(zone: ZoneId): JsonObject {
        val out = LinkedHashMap<String, JsonElement>()
        out["id"] = JsonPrimitive(id)
        out["spot_id"] = JsonPrimitive(spotId)
        out["name"] = JsonPrimitive(name.take(MAX_NAME_LENGTH))
        out["at"] = JsonPrimitive(LocationTime.format(atMillis, zone))
        out["radius_m"] = JsonPrimitive(LocationPrecisionRules.roundHalfAway(radius).toLong())
        fixAtMillis?.let { out["fix_at"] = JsonPrimitive(LocationTime.format(it, zone)) }
        distance?.let { out["distance_m"] = JsonPrimitive(LocationPrecisionRules.roundHalfAway(it).toLong()) }
        accuracy?.takeIf { it >= 0 }?.let {
            out["accuracy_m"] = JsonPrimitive(LocationPrecisionRules.roundHalfAway(it).toLong())
        }
        speed?.takeIf { it >= 0 }?.let {
            out["speed_mps"] = JsonPrimitive(LocationPrecisionRules.rounded(it, 1))
        }
        return JsonObject(out)
    }

    /** The wire form at the phone's own zone. */
    fun toJson(): JsonObject = toJson(ZoneId.systemDefault())

    /** The unsent queue's stored form: the millis as measured, not the wire's rounding. */
    fun toStoredJson(): JsonObject = JsonObject(
        buildMap {
            put("id", JsonPrimitive(id))
            put("spotId", JsonPrimitive(spotId))
            put("name", JsonPrimitive(name))
            put("atMillis", JsonPrimitive(atMillis))
            fixAtMillis?.let { put("fixAtMillis", JsonPrimitive(it)) }
            distance?.let { put("distance", JsonPrimitive(it)) }
            accuracy?.let { put("accuracy", JsonPrimitive(it)) }
            speed?.let { put("speed", JsonPrimitive(it)) }
            put("radius", JsonPrimitive(radius))
        },
    )

    companion object {
        const val MAX_NAME_LENGTH = 120

        /** Kept for the next batch at most: the host reads no more of one (`location_store.py` `MAX_SPOT_ENTRIES`). */
        const val MAX_UNSENT = 20

        fun fromStoredJson(value: JsonElement?): LocationSpotEntry? {
            val obj = value as? JsonObject ?: return null
            val id = obj.string("id")?.takeIf { it.isNotEmpty() } ?: return null
            val spotId = obj.string("spotId") ?: return null
            val at = obj.long("atMillis") ?: return null
            val radius = obj.double("radius") ?: return null
            return LocationSpotEntry(
                id = id,
                spotId = spotId,
                name = obj.string("name").orEmpty(),
                atMillis = at,
                fixAtMillis = obj.long("fixAtMillis"),
                distance = obj.double("distance"),
                accuracy = obj.double("accuracy"),
                speed = obj.double("speed"),
                radius = radius,
            )
        }
    }
}

/** What the app's spot watcher ([PulseSpotWatcher]) keeps between launches. */
data class PulseSpotState(
    var watches: List<LocationSpotWatch> = emptyList(),
    var spots: List<Spot> = emptyList(),
    /** Whether the phone was last inside each spot, so a monitor's first answer isn't taken for an entry. */
    var inside: Map<String, Boolean> = emptyMap(),
    var searchLatitude: Double? = null,
    var searchLongitude: Double? = null,
    var searchedAtMillis: Long? = null,
    var driving: Boolean = false,
) {
    data class Spot(
        val id: String,
        val watchId: String,
        val name: String,
        val latitude: Double,
        val longitude: Double,
        val radius: Double,
    ) {
        fun distanceTo(lat: Double, lon: Double): Double = LocationGeo.distanceMeters(latitude, longitude, lat, lon)

        fun toStoredJson(): JsonObject = JsonObject(
            buildMap {
                put("id", JsonPrimitive(id))
                put("watchId", JsonPrimitive(watchId))
                put("name", JsonPrimitive(name))
                put("latitude", JsonPrimitive(latitude))
                put("longitude", JsonPrimitive(longitude))
                put("radius", JsonPrimitive(radius))
            },
        )

        companion object {
            fun fromStoredJson(value: JsonElement?): Spot? {
                val obj = value as? JsonObject ?: return null
                val id = obj.string("id")?.takeIf { it.isNotEmpty() } ?: return null
                val watchId = obj.string("watchId") ?: return null
                val lat = obj.double("latitude") ?: return null
                val lon = obj.double("longitude") ?: return null
                val radius = obj.double("radius") ?: return null
                return Spot(id, watchId, obj.string("name").orEmpty(), lat, lon, radius)
            }
        }
    }

    val searchCentreLatLon: Pair<Double, Double>?
        get() = if (searchLatitude != null && searchLongitude != null) {
            searchLatitude!! to searchLongitude!!
        } else {
            null
        }

    fun toJson(): JsonObject = JsonObject(
        buildMap {
            put("watches", JsonArray(watches.map { it.toStoredJson() }))
            put("spots", JsonArray(spots.map { it.toStoredJson() }))
            put("inside", JsonObject(inside.mapValues { JsonPrimitive(it.value) }))
            searchLatitude?.let { put("searchLatitude", JsonPrimitive(it)) }
            searchLongitude?.let { put("searchLongitude", JsonPrimitive(it)) }
            searchedAtMillis?.let { put("searchedAtMillis", JsonPrimitive(it)) }
            put("driving", JsonPrimitive(driving))
        },
    )

    /** A copy the saver may keep: later changes to this state don't reach it. */
    fun snapshot(): PulseSpotState = copy(
        watches = watches.toList(),
        spots = spots.toList(),
        inside = inside.toMap(),
    )

    companion object {
        /** Tolerates missing keys; an unreadable watch or spot is skipped instead of losing the rest. */
        fun fromJson(value: JsonElement?): PulseSpotState {
            val obj = value as? JsonObject ?: return PulseSpotState()
            val inside = (obj["inside"] as? JsonObject)?.mapNotNull { (key, raw) ->
                (raw as? JsonPrimitive)?.booleanOrNull?.let { key to it }
            }?.toMap().orEmpty()
            return PulseSpotState(
                watches = (obj["watches"] as? JsonArray)?.mapNotNull { LocationSpotWatch.fromStoredJson(it) }.orEmpty(),
                spots = (obj["spots"] as? JsonArray)?.mapNotNull { Spot.fromStoredJson(it) }.orEmpty(),
                inside = inside,
                searchLatitude = obj.double("searchLatitude"),
                searchLongitude = obj.double("searchLongitude"),
                searchedAtMillis = obj.long("searchedAtMillis"),
                driving = obj.bool("driving") ?: false,
            )
        }
    }
}
