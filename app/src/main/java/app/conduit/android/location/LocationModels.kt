package app.conduit.android.location

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * Location for Hermes, ported from iOS `Shared/Location/LocationModels.swift`
 * (wire contract designs/location-v1-contract.md). Two opt-in layers: "while
 * I'm talking to Hermes" (a fix when a message is sent or a call runs) and "in
 * the background" (saved places, visits, answers to the agent's locate). Each
 * has its own precision. Everything goes straight from this phone to one Hermes
 * profile on one dashboard, sealed end to end, never through the push relay.
 *
 * Pure Kotlin/JVM: no Android classes, so it is testable off the device. No UI
 * strings here (see LocationSettingsText in the UI layer).
 */

/** How much a fix tells the host. */
enum class LocationPrecision(val wire: String) {
    /** Saved place or "not at a saved place": no coordinates, no area. */
    PLACES("places"),

    /** Neighbourhood, city and country, and a coordinate to about 1 km. */
    AREA("area"),

    /** The coordinate as measured, with its accuracy. */
    PRECISE("precise");

    /** The coarser of the two. */
    fun cappedAt(other: LocationPrecision): LocationPrecision = if (ordinal <= other.ordinal) this else other

    companion object {
        fun fromWire(value: String?): LocationPrecision? = entries.firstOrNull { it.wire == value }
    }
}

enum class LocationPlaceKind(val wire: String) {
    HOME("home"), WORK("work"), GYM("gym"), SCHOOL("school"), OTHER("other");

    companion object {
        fun fromWire(value: String?): LocationPlaceKind? = entries.firstOrNull { it.wire == value }
    }
}

/**
 * A place the user saved. Its center and radius never leave the phone: the host
 * gets the id, name and kind, and distances per fix.
 */
data class LocationSavedPlace(
    val id: String = newId(),
    val name: String,
    val kind: LocationPlaceKind,
    /** Inside a private place the host hears only "at a private place". */
    val isPrivate: Boolean = false,
    val latitude: Double,
    val longitude: Double,
    val radius: Double = DEFAULT_RADIUS,
) {
    /** The name held to what the host takes, the radius to what the slider offers. */
    fun normalized(): LocationSavedPlace =
        copy(name = name.take(MAX_NAME_LENGTH), radius = radius.coerceIn(MIN_RADIUS, MAX_RADIUS))

    fun distanceTo(lat: Double, lon: Double): Double = LocationGeo.distanceMeters(latitude, longitude, lat, lon)

    fun toJson(): JsonObject = JsonObject(
        mapOf(
            "id" to JsonPrimitive(id),
            "name" to JsonPrimitive(name),
            "kind" to JsonPrimitive(kind.wire),
            "isPrivate" to JsonPrimitive(isPrivate),
            "latitude" to JsonPrimitive(latitude),
            "longitude" to JsonPrimitive(longitude),
            "radius" to JsonPrimitive(radius),
        ),
    )

    companion object {
        const val MIN_RADIUS = 100.0
        /** A campus or a village fits (iOS stops at 500 m). The host never hears a radius. */
        const val MAX_RADIUS = 2_000.0
        const val DEFAULT_RADIUS = 150.0

        /** The host's list holds this many (iOS monitors 20 conditions per app; geofences cap at 100 here, the host's list is the same). */
        const val MAX_COUNT = 20
        const val MAX_NAME_LENGTH = 40

        /** `p_` and 12 hex digits: inside the host's `^[A-Za-z0-9_-]{1,40}$`. */
        fun newId(): String = "p_" + LocationIds.hex(6)

        /** Only the coordinate is required: a place without one can't be monitored. */
        fun fromJson(value: JsonElement?): LocationSavedPlace? {
            val obj = value as? JsonObject ?: return null
            val lat = obj.double("latitude") ?: return null
            val lon = obj.double("longitude") ?: return null
            return LocationSavedPlace(
                id = obj.string("id")?.takeIf { it.isNotEmpty() } ?: newId(),
                name = obj.string("name").orEmpty(),
                kind = LocationPlaceKind.fromWire(obj.string("kind")) ?: LocationPlaceKind.OTHER,
                isPrivate = obj.bool("isPrivate") ?: false,
                latitude = lat,
                longitude = lon,
                radius = obj.double("radius") ?: DEFAULT_RADIUS,
            ).normalized()
        }
    }
}

/**
 * What the user chose to share. Sent with every batch (`sharing`), so the host
 * always knows what's on, paused or off.
 */
data class LocationSharingSettings(
    val talking: Boolean = false,
    val talkingPrecision: LocationPrecision = LocationPrecision.PRECISE,
    val background: Boolean = false,
    val backgroundPrecision: LocationPrecision = LocationPrecision.AREA,
    val retentionDays: Int = DEFAULT_RETENTION,
    /** Nothing is sent while this is in the future; [FOREVER] is "until I turn it back on". */
    val pausedUntilMillis: Long? = null,
    /** Whether the host may answer maps lookups itself when this phone can't. */
    val mapsHost: Boolean = true,
    /** Other profiles on this host paired with this phone read what the bound profile gets. */
    val otherProfiles: Boolean = false,
    /** The user set "Other profiles" themselves, so turning sharing on again keeps it. Stays on the phone. */
    val otherProfilesChosen: Boolean = false,
) {
    val isOn: Boolean get() = talking || background

    fun isPaused(nowMillis: Long): Boolean = pausedUntilMillis?.let { it > nowMillis } ?: false

    /** Whether a fix from [source] may be taken and sent now. */
    fun shares(source: LocationFixSource, nowMillis: Long): Boolean =
        !isPaused(nowMillis) && (if (source.isTalking) talking else background)

    fun precisionFor(source: LocationFixSource): LocationPrecision =
        if (source.isTalking) talkingPrecision else backgroundPrecision

    /** The `sharing` object of a batch. */
    fun toWire(nowMillis: Long, zone: ZoneId): JsonObject {
        val paused: JsonElement =
            if (isPaused(nowMillis) && pausedUntilMillis != null) JsonPrimitive(LocationTime.format(pausedUntilMillis, zone)) else JsonNull
        return JsonObject(
            mapOf(
                "talking" to JsonPrimitive(talking),
                "talking_precision" to JsonPrimitive(talkingPrecision.wire),
                "background" to JsonPrimitive(background),
                "background_precision" to JsonPrimitive(backgroundPrecision.wire),
                "retention_days" to JsonPrimitive(if (retentionDays in RETENTION_CHOICES) retentionDays else DEFAULT_RETENTION),
                "paused_until" to paused,
                "time_zone" to JsonPrimitive(zone.id),
                "maps_host" to JsonPrimitive(mapsHost),
                "other_profiles" to JsonPrimitive(otherProfiles),
            ),
        )
    }

    fun toJson(): JsonObject = JsonObject(
        buildMap {
            put("talking", JsonPrimitive(talking))
            put("talkingPrecision", JsonPrimitive(talkingPrecision.wire))
            put("background", JsonPrimitive(background))
            put("backgroundPrecision", JsonPrimitive(backgroundPrecision.wire))
            put("retentionDays", JsonPrimitive(retentionDays))
            pausedUntilMillis?.let { put("pausedUntil", JsonPrimitive(it)) }
            put("mapsHost", JsonPrimitive(mapsHost))
            put("otherProfiles", JsonPrimitive(otherProfiles))
            put("otherProfilesChosen", JsonPrimitive(otherProfilesChosen))
        },
    )

    companion object {
        /** 0 is "Latest only". */
        val RETENTION_CHOICES = listOf(0, 1, 7, 30, 365)
        const val DEFAULT_RETENTION = 7
        const val FOREVER = Long.MAX_VALUE

        /** Missing or unknown values fall back to the defaults. */
        fun fromJson(value: JsonElement?): LocationSharingSettings {
            val obj = value as? JsonObject ?: return LocationSharingSettings()
            val d = LocationSharingSettings()
            return LocationSharingSettings(
                talking = obj.bool("talking") ?: d.talking,
                talkingPrecision = LocationPrecision.fromWire(obj.string("talkingPrecision")) ?: d.talkingPrecision,
                background = obj.bool("background") ?: d.background,
                backgroundPrecision = LocationPrecision.fromWire(obj.string("backgroundPrecision")) ?: d.backgroundPrecision,
                retentionDays = obj.int("retentionDays") ?: d.retentionDays,
                pausedUntilMillis = obj.long("pausedUntil"),
                mapsHost = obj.bool("mapsHost") ?: d.mapsHost,
                otherProfiles = obj.bool("otherProfiles") ?: d.otherProfiles,
                otherProfilesChosen = obj.bool("otherProfilesChosen") ?: d.otherProfilesChosen,
            )
        }
    }
}

/** Why a fix was taken (`fix.source`). */
enum class LocationFixSource(val wire: String) {
    /** Layer 1: a message sent from Conduit, a voice call. */
    MESSAGE("message"), CALL("call"),

    /** Layer 2: a visit, a saved place's arrive/leave, a significant move, Conduit opened. */
    VISIT("visit"), PLACE("place"), SIGNIFICANT("significant"), APP("app"),

    /** The agent's on-demand request. */
    LOCATE("locate");

    val isTalking: Boolean get() = this == MESSAGE || this == CALL
}

/** Where location goes: one profile on one saved dashboard, fixed when the user first turns a layer on. */
data class LocationBinding(val dashboardId: String, val profile: String = "default", val host: String = "") {
    fun toJson(): JsonObject = JsonObject(
        mapOf("dashboardId" to JsonPrimitive(dashboardId), "profile" to JsonPrimitive(profile), "host" to JsonPrimitive(host)),
    )

    companion object {
        fun fromJson(value: JsonElement?): LocationBinding? {
            val obj = value as? JsonObject ?: return null
            val id = obj.string("dashboardId")?.takeIf { it.isNotEmpty() } ?: return null
            return LocationBinding(id, obj.string("profile")?.takeIf { it.isNotEmpty() } ?: "default", obj.string("host").orEmpty())
        }
    }
}

/** Everything the app keeps about location sharing. The saved places' coordinates are here and only here. */
data class LocationSharedConfig(
    val binding: LocationBinding? = null,
    val settings: LocationSharingSettings = LocationSharingSettings(),
    val places: List<LocationSavedPlace> = emptyList(),
    /** This phone's id on the host (`^[A-Za-z0-9_-]{8,64}$`), kept across turning sharing off so the host's copy can still be deleted. */
    val deviceId: String = LocationIds.hex(16),
    /** Whether Android gave only approximate location. */
    val approximateOnly: Boolean = false,
    /** A change the host hasn't had yet (made offline, or the send failed): sent when it is next reachable, even with sharing off. */
    val settingsPending: Boolean = false,
) {
    /** Sharing ends as turning both layers off would, and is unbound; places, precision, retention and the id stay. */
    fun unbound(): LocationSharedConfig = copy(
        binding = null,
        settings = settings.copy(talking = false, background = false, otherProfilesChosen = false),
        settingsPending = false,
    )

    fun toJson(): JsonObject = JsonObject(
        buildMap {
            binding?.let { put("binding", it.toJson()) }
            put("settings", settings.toJson())
            put("places", JsonArray(places.map { it.toJson() }))
            put("deviceId", JsonPrimitive(deviceId))
            put("approximateOnly", JsonPrimitive(approximateOnly))
            put("settingsPending", JsonPrimitive(settingsPending))
        },
    )

    companion object {
        /** Tolerates missing keys; a saved place that can't be read is skipped instead of losing the configuration. */
        fun fromJson(value: JsonElement?): LocationSharedConfig {
            val obj = value as? JsonObject ?: return LocationSharedConfig()
            val binding = LocationBinding.fromJson(obj["binding"])
            var settings = LocationSharingSettings.fromJson(obj["settings"])
            // A binding that can't be read sends nothing, so the layers show off rather than on.
            if (binding == null) settings = settings.copy(talking = false, background = false)
            return LocationSharedConfig(
                binding = binding,
                settings = settings,
                places = (obj["places"] as? JsonArray)?.mapNotNull { LocationSavedPlace.fromJson(it) }.orEmpty(),
                deviceId = obj.string("deviceId")?.takeIf { LocationIds.isValidWireId(it) } ?: LocationIds.hex(16),
                approximateOnly = obj.bool("approximateOnly") ?: false,
                settingsPending = obj.bool("settingsPending") ?: false,
            )
        }
    }
}

/** A saved place's arrive or leave (`events`). */
data class LocationPlaceEvent(
    val id: String = "e_" + LocationIds.hex(12),
    val kind: Kind,
    val placeId: String,
    val atMillis: Long,
    val isPrivate: Boolean,
) {
    enum class Kind(val wire: String) { ARRIVE("arrive"), LEAVE("leave") }

    fun toWire(zone: ZoneId): JsonObject = JsonObject(
        mapOf(
            "id" to JsonPrimitive(id),
            "kind" to JsonPrimitive(kind.wire),
            "place_id" to JsonPrimitive(placeId),
            "at" to JsonPrimitive(LocationTime.format(atMillis, zone)),
            "private" to JsonPrimitive(isPrivate),
        ),
    )
}

/** Neighbourhood, city and country from on-phone reverse geocoding. */
data class LocationArea(
    val name: String? = null,
    val locality: String? = null,
    val region: String? = null,
    val country: String? = null,
    val countryCode: String? = null,
) {
    val isEmpty: Boolean get() = listOf(name, locality, region, country, countryCode).all { it.isNullOrEmpty() }

    fun toWire(): JsonObject {
        // The host counts code points and refuses a whole batch over a long field.
        fun field(v: String): String = v.codePoints().limit(MAX_FIELD_CHARACTERS.toLong()).toArray()
            .let { String(it, 0, it.size) }
        val out = LinkedHashMap<String, JsonElement>()
        name?.takeIf { it.isNotEmpty() }?.let { out["name"] = JsonPrimitive(field(it)) }
        locality?.takeIf { it.isNotEmpty() }?.let { out["locality"] = JsonPrimitive(field(it)) }
        region?.takeIf { it.isNotEmpty() }?.let { out["region"] = JsonPrimitive(field(it)) }
        country?.takeIf { it.isNotEmpty() }?.let { out["country"] = JsonPrimitive(field(it)) }
        // Geocoders differ (some answer "ca"), and the host refuses a whole batch over anything but two capitals.
        countryCode?.trim()?.uppercase(Locale.ROOT)?.takeIf { COUNTRY_CODE.matches(it) }?.let { out["country_code"] = JsonPrimitive(it) }
        return JsonObject(out)
    }

    companion object {
        /** location_store MAX_AREA_CHARS. */
        const val MAX_FIELD_CHARACTERS = 80

        /** location_store _COUNTRY. */
        private val COUNTRY_CODE = Regex("[A-Z]{2}")
    }
}

/** A measured position, before any precision rule. */
data class LocationRawFix(
    val latitude: Double,
    val longitude: Double,
    val accuracy: Double,
    val timestampMillis: Long,
    val speed: Double? = null,
    val course: Double? = null,
)

object LocationGeo {
    private const val EARTH_RADIUS_M = 6_371_000.0

    /** Great-circle (haversine) distance in meters. */
    fun distanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val p1 = Math.toRadians(lat1)
        val p2 = Math.toRadians(lat2)
        val dp = p2 - p1
        val dl = Math.toRadians(lon2 - lon1)
        val a = sin(dp / 2) * sin(dp / 2) + cos(p1) * cos(p2) * sin(dl / 2) * sin(dl / 2)
        return 2 * EARTH_RADIUS_M * asin(sqrt(a))
    }
}

object LocationIds {
    private val random = SecureRandom()

    fun hex(bytes: Int): String {
        val b = ByteArray(bytes)
        random.nextBytes(b)
        return b.joinToString("") { "%02x".format(it) }
    }

    fun batchId(): String = "b_" + hex(12)
    fun fixId(): String = "f_" + hex(12)

    private val WIRE_ID = Regex("^[A-Za-z0-9_-]{8,64}$")

    /** device_id and batch_id: `^[A-Za-z0-9_-]{8,64}$`. */
    fun isValidWireId(value: String): Boolean = WIRE_ID.matches(value)
}

/** Local time with its offset, as the contract writes times (`2026-10-14T08:02:11+01:00`). */
object LocationTime {
    private val PATTERN = "yyyy-MM-dd'T'HH:mm:ssXXX"

    fun format(millis: Long, zone: ZoneId): String =
        DateTimeFormatter.ofPattern(PATTERN).withZone(zone).format(Instant.ofEpochMilli(millis))
}

internal fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
internal fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
internal fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
internal fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
internal fun JsonObject.double(key: String): Double? = (this[key] as? JsonPrimitive)?.doubleOrNull
