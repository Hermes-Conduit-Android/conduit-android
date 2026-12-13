package app.conduit.android.location

import app.conduit.android.data.tr
import app.conduit.android.net.DashboardHttpException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.io.IOException

/** What the app remembers about sending, as iOS `LocationSyncState`. */
data class LocationSyncState(
    val generation: String? = null,
    /** The saved places the host has, as [LocationPrecisionRules.placesDigest]. */
    val placesDigest: String? = null,
    val lastSentMillis: Long? = null,
    val lastFixSentMillis: Long? = null,
    val lastFixSource: LocationFixSource? = null,
    val lastAttemptMillis: Long? = null,
    val pause: SyncPause? = null,
)

/** The host's answer to `/location/status`. */
data class LocationHostStatus(
    val stored: Boolean = false,
    val readsToday: Int = 0,
    val rules: Int = 0,
    val lastSync: String? = null,
    val locateAvailable: Boolean = false,
) {
    companion object {
        fun parse(response: JsonObject): LocationHostStatus = LocationHostStatus(
            stored = (response["stored"] as? JsonPrimitive)?.booleanOrNull ?: false,
            readsToday = (response["reads_24h"] as? JsonPrimitive)?.intOrNull ?: 0,
            rules = (response["rules"] as? JsonPrimitive)?.intOrNull ?: 0,
            lastSync = ((response["device"] as? JsonObject)?.get("last_sync") as? JsonPrimitive)?.contentOrNull,
            locateAvailable = ((response["locate"] as? JsonObject)?.get("available") as? JsonPrimitive)?.booleanOrNull ?: false,
        )
    }
}

/** One time the agent read the location (never the location itself). */
data class LocationRead(
    val at: String,
    val action: String,
    val sessionTitle: String?,
    val platform: String?,
    /** Keeps identical reads apart. */
    val occurrence: Int = 0,
) {
    val id: String get() = "$at|$action|${sessionTitle.orEmpty()}|${platform.orEmpty()}|$occurrence"

    companion object {
        fun parse(response: JsonObject): List<LocationRead> {
            val seen = HashMap<String, Int>()
            return (response["reads"] as? JsonArray).orEmpty().mapNotNull { element ->
                val entry = element as? JsonObject ?: return@mapNotNull null
                val at = (entry["at"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                val read = LocationRead(
                    at = at,
                    action = entry.string("action").orEmpty(),
                    sessionTitle = entry.string("session_title"),
                    platform = entry.string("platform"),
                )
                val base = read.id
                val n = seen[base] ?: 0
                seen[base] = n + 1
                read.copy(occurrence = n)
            }
        }
    }
}

/** A place rule the agent set up ("when I leave Home, Mon-Fri…"). */
data class LocationRule(
    val id: String,
    val what: String,
    /** A saved place's id, or `*` for any saved place. */
    val placeId: String?,
    val placeName: String?,
    /** `arrive`, `leave` or `either`. */
    val event: String,
    val days: String?,
    val hours: String?,
    val calls: Boolean,
    /** `daily` (once a day) or `every` (each time, at least 30 minutes apart). */
    val repeatMode: String?,
    val lastFired: String?,
) {
    val isAnySavedPlace: Boolean get() = placeId == "*"

    companion object {
        fun parse(response: JsonObject): List<LocationRule> =
            (response["rules"] as? JsonArray).orEmpty().mapNotNull { element ->
                val e = element as? JsonObject ?: return@mapNotNull null
                val id = e.string("id") ?: return@mapNotNull null
                LocationRule(
                    id = id,
                    what = e.string("what") ?: e.string("task").orEmpty(),
                    placeId = e.string("place_id"),
                    placeName = e.string("place_name"),
                    event = e.string("event").orEmpty(),
                    days = describe(e["days"]),
                    hours = describe(e["hours"]),
                    calls = (e["call"] as? JsonPrimitive)?.booleanOrNull ?: false,
                    repeatMode = e.string("repeat"),
                    lastFired = e.string("last_fired"),
                )
            }

        /** Days and hours as the host wrote them: a string, or a list. */
        private fun describe(value: Any?): String? = when (value) {
            is JsonArray -> value.takeIf { it.isNotEmpty() }?.joinToString(", ") { (it as? JsonPrimitive)?.content ?: it.toString() }
            is JsonPrimitive -> value.contentOrNull?.takeIf { it.isNotEmpty() }
            else -> null
        }
    }
}

/**
 * Sends sealed location batches to the profile the phone is bound to and reads
 * what Settings > Location shows (iOS `LocationSyncEngine`). Keeps no Android
 * state of its own: the caller stores [state] and the key.
 */
class LocationSyncEngine(
    keys: SealedKeyStore,
    host: HostCall,
    deviceName: String,
    initial: LocationSyncState = LocationSyncState(),
    private val onState: (LocationSyncState) -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val client = SealedHostClient(BASE, LocationCrypto.scheme, keys, host, deviceName)

    /**
     * The shops Pulse wants watched (LocationSpots), from the sealed reply
     * to a batch that carried `spot_entries`. Not called when the host sent
     * none (an older plugin) or it didn't open.
     */
    var onSpotsReply: ((List<LocationSpotWatch>) -> Unit)? = null

    var state: LocationSyncState = initial
        private set

    /** The last failure's words, until a send works. */
    var lastError: String? = null
        private set

    private fun update(change: (LocationSyncState) -> LocationSyncState) {
        state = change(state)
        onState(state)
    }

    /**
     * Sends one batch, agreeing a key first if this phone has none the host knows,
     * and again once if the host says it lost it. The saved places go along when
     * the host's copy is out of date.
     */
    suspend fun send(batch: LocationBatch, config: LocationSharedConfig): SendOutcome {
        update { it.copy(lastAttemptMillis = now()) }
        var out = batch
        return try {
            if (state.placesDigest != LocationPrecisionRules.placesDigest(config.places)) out = out.copy(places = config.places)
            val answer = client.postSealed(deviceId = config.deviceId, batchId = out.batchId) { rekeyed ->
                // A new key starts the host's copy over: the places go along again.
                if (rekeyed) out = out.copy(places = config.places)
                out.plaintext()
            }
            acknowledge(out, answer)
            if (out.spotEntries != null && answer["reply"] != null) {
                val key = client.lastKey
                val opened = key?.let { LocationCrypto.openSpotsReply(answer["reply"], it, out.batchId) }
                if (opened != null) {
                    val reply = runCatching {
                        Json.parseToJsonElement(opened.toString(Charsets.UTF_8)) as? JsonObject
                    }.getOrNull()
                    if (reply != null) {
                        val watches = LocationSpotWatch.parse(reply, LocationHostDates::parse)
                        // The reply says only search words; nothing about it is logged.
                        runCatching { onSpotsReply?.invoke(watches) }
                    }
                }
            }
            SendOutcome.SENT
        } catch (e: SealedRouteMissing) {
            // POST /location/key answered 404: the plugin has no location sync.
            update { it.copy(pause = SyncPause.PluginMissing) }
            SendOutcome.FAILED
        } catch (e: DashboardHttpException) {
            fail(e, config)
        } catch (_: IOException) {
            // No connection or a timeout: nothing is paused, the batch is kept.
            update { it.copy(pause = null) }
            lastError = tr("Couldn't reach the host.")
            SendOutcome.FAILED
        } catch (_: SealingScheme.Failure) {
            update { it.copy(pause = null) }
            lastError = tr("Couldn't agree a location key.")
            SendOutcome.FAILED
        }
    }

    private suspend fun fail(e: DashboardHttpException, config: LocationSharedConfig): SendOutcome {
        val status = e.status
        val detail = e.detail
        when {
            status == 401 || status == 403 -> update { it.copy(pause = SyncPause.SignInRequired) }
            status == 404 && SealedHostClient.pluginOffRemedy(detail) != null ->
                update { it.copy(pause = SyncPause.PluginOff(SealedHostClient.pluginOffRemedy(detail)!!)) }
            status == 404 -> {
                // A bare 404 could be a proxy or a restarting host: the status route tells whether the plugin is gone.
                if (pluginIsMissing(config.deviceId)) {
                    update { it.copy(pause = SyncPause.PluginMissing) }
                } else {
                    update { it.copy(pause = null) }
                    lastError = detail
                }
            }
            status == 409 && HostKeyConflict.isNewerPluginStore(detail) ->
                // A store written by a newer plugin: updating the plugin fixes it. The batch stays to send after.
                update { it.copy(pause = SyncPause.PluginMissing) }
            status == 400 || status == 413 -> {
                update { it.copy(pause = SyncPause.Refused(detail)) }
                return SendOutcome.REFUSED
            }
            status == 409 -> {
                // layer_off and the like: what the batch says doesn't match what's shared. Nothing to retry.
                update { it.copy(pause = null) }
                lastError = detail
                return SendOutcome.REFUSED
            }
            else -> {
                update { it.copy(pause = null) }
                lastError = e.userMessage
            }
        }
        return SendOutcome.FAILED
    }

    private suspend fun pluginIsMissing(deviceId: String): Boolean =
        try {
            client.request("GET", "/status", query = statusQuery(deviceId))
            false
        } catch (e: DashboardHttpException) {
            e.status == 404
        } catch (e: IOException) {
            false
        }

    private fun acknowledge(batch: LocationBatch, answer: JsonObject) {
        val at = now()
        lastError = null
        update { s ->
            var next = s.copy(lastSentMillis = at, pause = null)
            batch.places?.let { next = next.copy(placesDigest = LocationPrecisionRules.placesDigest(it)) }
            batch.fix?.let { next = next.copy(lastFixSentMillis = at, lastFixSource = it.source) }
            (answer["generation"] as? JsonPrimitive)?.contentOrNull?.let { generation ->
                // A new store on the host has none of the places.
                if (next.generation != null && next.generation != generation && batch.places == null) next = next.copy(placesDigest = null)
                next = next.copy(generation = generation)
            }
            next
        }
    }

    // region Reading and deleting

    suspend fun status(deviceId: String): LocationHostStatus =
        LocationHostStatus.parse(client.request("GET", "/status", query = statusQuery(deviceId)))

    suspend fun reads(): List<LocationRead> =
        LocationRead.parse(client.request("GET", "/reads", query = listOf("limit" to "50")))

    suspend fun rules(): List<LocationRule> = LocationRule.parse(client.request("GET", "/rules"))

    suspend fun deleteRule(id: String) {
        client.request("DELETE", "/rules/${SealedHostClient.encode(id)}")
    }

    /**
     * Deletes this phone's location data on the host, or everything the profile has
     * (all devices and place rules). The key goes too: the host forgets it.
     */
    suspend fun wipe(deviceId: String, everything: Boolean) {
        try {
            client.request(
                "POST", "/wipe",
                buildJsonObject { if (everything) put("all", true) else put("device_id", deviceId) },
            )
        } catch (e: DashboardHttpException) {
            // No location sync on this host any more: nothing left to delete. A profile that
            // turned the plugin off deleted nothing: it throws.
            if (!(e.status == 404 && SealedHostClient.pluginOffRemedy(e.detail) == null)) throw e
        }
        forgetHost()
    }

    /** Sharing moved to another destination, or the host's copy was deleted. */
    fun forgetHost() {
        client.forgetHost()
        update { LocationSyncState() }
    }

    // endregion

    companion object {
        const val BASE = "/api/plugins/conduit_push/location"

        /** `/status`, with the device id when the host would take it. */
        fun statusQuery(deviceId: String): List<Pair<String, String>> =
            if (LocationIds.isValidWireId(deviceId)) listOf("device_id" to deviceId) else emptyList()
    }
}
