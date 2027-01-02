package app.conduit.android.location

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.math.max
import kotlin.math.min

/*
 * Walking past (iOS `Conduit/Location/PulseSpotWatcher.swift`): the shops
 * Pulse asked this phone to watch. For each watch it searches Maps around
 * where the phone is, keeps the nearest few, and watches them with a second
 * monitor, sized for how the phone moves now (a watch has a walking and a
 * driving circle). Saved places come first: shops get what's left of
 * Android's hundred geofences, at most twenty. The first state of a shop is
 * where the phone already is, not an entry. Shops' coordinates stay on this
 * phone; the host hears only a name when the phone comes near one.
 *
 * Pure Kotlin: the search and the monitor are the two small interfaces
 * below, so unit tests use fakes for them.
 */

/** One shop Maps found, before the watcher keeps the nearest few. */
data class FoundShop(val name: String, val lat: Double, val lon: Double)

/** Asks Maps for [query] around a centre, within about [spanMeters] across. */
interface SpotSearch {
    suspend fun search(query: String, lat: Double, lon: Double, spanMeters: Double): List<FoundShop>
}

/** Watches [spots] with geofences; an empty list watches nothing. */
interface SpotMonitor {
    suspend fun sync(spots: List<PulseSpotState.Spot>)
}

/**
 * The shops Pulse asked this phone to watch (iOS `PulseSpotWatcher`).
 * Work is serialized one change at a time, like iOS's `queue`.
 */
class PulseSpotWatcher(
    initialState: PulseSpotState = PulseSpotState(),
    private val search: SpotSearch,
    private val monitor: SpotMonitor,
    private val save: (PulseSpotState) -> Unit = {},
    private val now: () -> Long = { System.currentTimeMillis() },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    private val lock = Any()

    var state: PulseSpotState = initialState.snapshot()
        private set

    /** How many shops it can watch now (0 while it may not watch any). */
    var room: Int = 0
        private set

    /** The phone came near a shop: the controller takes a fix and sends it. */
    var entered: ((PulseSpotState.Spot, Long) -> Unit)? = null

    /** Private saved places: no shop inside one is watched. */
    var privatePlaces: () -> List<LocationSavedPlace> = { emptyList() }

    private var work: Job? = null

    val watching: Boolean get() = room > 0

    /**
     * Whether shops may be watched (background sharing at Precise, all the
     * time and precise location, not paused — the controller folds that into
     * [enabled]) and how many saved places are watched already. Off,
     * everything is forgotten.
     */
    fun configure(enabled: Boolean, savedPlaces: Int) {
        var cleared = false
        synchronized(lock) {
            room = if (enabled) {
                max(0, min(MAX_SPOTS, CONDITION_LIMIT - min(savedPlaces, CONDITION_LIMIT)))
            } else {
                0
            }
            if (!watching) {
                if (state != PulseSpotState()) {
                    state = PulseSpotState()
                    save(state.snapshot())
                    cleared = true
                }
            } else if (state.spots.size > room) {
                state = state.copy(spots = state.spots.take(room))
                val kept = state.spots.map { it.id }.toSet()
                state = state.copy(inside = state.inside.filterKeys { it in kept })
                save(state.snapshot())
            }
        }
        if (watching || cleared) queue { it.syncMonitor() }
    }

    /**
     * Forgets every watch and shop now (Walking past or Where you are turned
     * off), as a reply listing none would, and empties the monitor even when
     * this process holds no shops.
     */
    fun forget() {
        synchronized(lock) {
            // Room stays as configure left it: turning Walking past back on
            // takes the host's next list without a location reconfigure.
            state = PulseSpotState()
            save(state.snapshot())
        }
        queue { it.syncMonitor() }
    }

    /**
     * The host's list, from the reply to a batch: what's no longer listed
     * stops being watched, and new watches are searched near [near].
     */
    fun replied(watches: List<LocationSpotWatch>, near: LocationRawFix?) {
        var centre: LocationRawFix? = null
        var searchAgain = false
        var syncOnly = false
        synchronized(lock) {
            if (!watching) return
            val live = watches.filter { it.untilMillis > now() }
            if (live == state.watches) {
                // The same list: searched again only when the last search found nothing and is old enough.
                if (live.isNotEmpty() && state.spots.isEmpty() && searchDueLocked()) {
                    centre = near ?: searchCentreLocked()
                    searchAgain = true
                }
                if (!searchAgain) return
            } else {
                val added = live.map { it.id }.toSet() - state.watches.map { it.id }.toSet()
                // The same watch with other words: its shops are searched again.
                val requeried = live.any { watch ->
                    state.watches.any { it.id == watch.id && it.query != watch.query }
                }
                state = state.copy(watches = live)
                dropSpotsWithoutWatchesLocked()
                save(state.snapshot())
                // Whether a watch's circle changed since its shops were searched.
                val resized = state.spots.any { spot ->
                    state.watches.firstOrNull { it.id == spot.watchId }
                        ?.let { it.radius(state.driving) != spot.radius } ?: false
                }
                if (added.isNotEmpty() || requeried || resized) {
                    centre = near ?: searchCentreLocked()
                    searchAgain = true
                } else {
                    syncOnly = true
                }
            }
        }
        if (searchAgain) {
            val nearCentre = centre
            queue { it.searchAgain(nearCentre) }
        } else if (syncOnly) {
            queue { it.syncMonitor() }
        }
    }

    /**
     * A fix from a visit, a significant move or a send: searched again when
     * the phone moved far enough since the last search, or started or
     * stopped driving.
     */
    fun moved(location: LocationRawFix) {
        var due = false
        synchronized(lock) {
            if (!watching || state.watches.isEmpty()) return
            // A fix with no speed (a visit, most significant moves) keeps the mode it had.
            val speed = location.speed?.takeIf { it >= 0 }
            val driving = speed?.let { it >= DRIVING_SPEED } ?: state.driving
            val centre = state.searchCentreLatLon
            val far = centre?.let {
                LocationGeo.distanceMeters(it.first, it.second, location.latitude, location.longitude) >
                    SEARCH_AGAIN_DISTANCE
            } ?: true
            val recent = state.searchedAtMillis?.let { now() - it < MODE_CHANGE_INTERVAL_MS } ?: false
            if ((driving != state.driving && !recent) || (far && searchDueLocked())) {
                state = state.copy(driving = driving)
                due = true
            }
        }
        if (due) queue { it.searchAgain(location) }
    }

    // Searching

    private suspend fun searchAgain(near: LocationRawFix?) {
        expire()
        val snapshot = synchronized(lock) {
            if (!watching || near == null) null else Triple(state.watches, state.driving, room)
        }
        if (snapshot == null || near == null) {
            syncMonitor()
            return
        }
        val (watches, driving, roomLimit) = snapshot
        val privates = privatePlaces()
        val nearest: List<List<PulseSpotState.Spot>> = watches.map { watch ->
            val radius = watch.radius(driving)
            val span = max(MINIMUM_SPAN, radius * 2)
            val items = try {
                search.search(watch.query, near.latitude, near.longitude, span)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // A failed search keeps none of this watch's shops this time, like iOS.
                emptyList()
            }
            val found = items.mapNotNull { shop ->
                val distance = LocationGeo.distanceMeters(
                    near.latitude, near.longitude, shop.lat, shop.lon,
                )
                if (distance > span / 2) return@mapNotNull null
                if (privates.any {
                        it.distanceTo(shop.lat, shop.lon) <= it.radius + radius
                    }
                ) {
                    return@mapNotNull null
                }
                PulseSpotState.Spot(
                    id = "s" + LocationIds.hex(8),
                    watchId = watch.id,
                    name = shop.name,
                    latitude = shop.lat,
                    longitude = shop.lon,
                    radius = radius,
                )
            }
            found.sortedBy {
                LocationGeo.distanceMeters(near.latitude, near.longitude, it.latitude, it.longitude)
            }.take(PER_WATCH)
        }
        synchronized(lock) {
            // A watch dropped while Maps answered (Walking past turned off, or
            // a reply listing fewer) keeps none of its shops.
            if (!watching) return@synchronized
            val current = state.watches.map { it.id }.toSet()
            val kept = nearest.map { found -> found.filter { current.contains(it.watchId) } }
            // Round robin: each watch's nearest first, so one watch can't take the room.
            val spots = mutableListOf<PulseSpotState.Spot>()
            for (rank in 0 until PER_WATCH) {
                for (found in kept) {
                    if (rank < found.size && spots.size < roomLimit && spots.size < room) {
                        spots += found[rank]
                    }
                }
            }
            // A shop already watched keeps its id and what the phone knew of it,
            // each old one claimed once (Maps can list one shop twice).
            val unclaimed = state.spots.toMutableList()
            val claimed = spots.map { spot ->
                val index = unclaimed.indexOfFirst {
                    it.watchId == spot.watchId && it.name == spot.name && it.radius == spot.radius &&
                        it.distanceTo(spot.latitude, spot.longitude) < 50
                }
                if (index >= 0) unclaimed.removeAt(index) else spot
            }
            state = state.copy(
                spots = claimed,
                searchLatitude = near.latitude,
                searchLongitude = near.longitude,
                searchedAtMillis = now(),
            )
            val keptIds = claimed.map { it.id }.toSet()
            state = state.copy(inside = state.inside.filterKeys { it in keptIds })
            save(state.snapshot())
        }
        syncMonitor()
    }

    private fun expire() {
        synchronized(lock) {
            val live = state.watches.filter { it.untilMillis > now() }
            if (live == state.watches) return
            state = state.copy(watches = live)
            dropSpotsWithoutWatchesLocked()
            save(state.snapshot())
        }
    }

    private fun dropSpotsWithoutWatchesLocked() {
        val ids = state.watches.map { it.id }.toSet()
        val spots = state.spots.filter { ids.contains(it.watchId) }
        state = state.copy(spots = spots, inside = state.inside.filterKeys { key -> spots.any { it.id == key } })
    }

    // Monitor

    private suspend fun syncMonitor() {
        expire()
        val spots = synchronized(lock) { state.spots }
        try {
            monitor.sync(spots)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // The monitor keeps what it has: the next sync tries again.
        }
    }

    /**
     * A geofence transition: [entered] true when the phone came inside the
     * shop's circle. The first answer for a shop is where the phone already
     * is, not an entry; only a false-to-true change calls [entered]'s owner.
     */
    fun handle(identifier: String, entered: Boolean, atMillis: Long) {
        var fire: PulseSpotState.Spot? = null
        synchronized(lock) {
            val spot = state.spots.firstOrNull { it.id == identifier } ?: return
            val before = state.inside[identifier]
            if (before == entered) return
            state = state.copy(inside = state.inside + (identifier to entered))
            save(state.snapshot())
            val live = state.watches.any { it.id == spot.watchId && it.untilMillis > now() }
            if (before == false && entered && live) fire = spot
        }
        fire?.let { this.entered?.invoke(it, atMillis) }
    }

    private fun searchDueLocked(): Boolean =
        state.searchedAtMillis?.let { now() - it >= SEARCH_AGAIN_INTERVAL_MS } ?: true

    private fun searchCentreLocked(): LocationRawFix? {
        val lat = state.searchLatitude ?: return null
        val lon = state.searchLongitude ?: return null
        return LocationRawFix(lat, lon, 0.0, state.searchedAtMillis ?: 0)
    }

    /** One change at a time, in order. */
    private fun queue(step: suspend (PulseSpotWatcher) -> Unit) {
        synchronized(lock) {
            val previous = work
            val job = scope.launch {
                previous?.join()
                step(this@PulseSpotWatcher)
            }
            work = job
        }
    }

    /** Waits for the queued work: the tests' way to know a search has landed. */
    suspend fun awaitIdle() {
        while (true) {
            val job = synchronized(lock) { work } ?: return
            job.join()
            if (synchronized(lock) { work } === job) return
        }
    }

    companion object {
        /** Android watches at most this many geofences for an app. */
        const val CONDITION_LIMIT = 100
        /** The most the host takes as `spots_room` (iOS: 10, half its conditions). Six watches of [PER_WATCH] shops fit. */
        const val MAX_SPOTS = 20
        const val PER_WATCH = 3

        /** Searched again after moving this far from the last search, at most this often (or at once when the phone starts or stops driving). */
        const val SEARCH_AGAIN_DISTANCE = 1_000.0
        const val SEARCH_AGAIN_INTERVAL_MS = 30 * 60 * 1000L

        /** A change between walking and driving searches again, but not more often than this. */
        const val MODE_CHANGE_INTERVAL_MS = 5 * 60 * 1000L

        /** Faster than this is driving: the wider circles. */
        const val DRIVING_SPEED = 5.0

        /** A search spans at least this, and twice the circle it's for. */
        const val MINIMUM_SPAN = 2_000.0
    }
}
