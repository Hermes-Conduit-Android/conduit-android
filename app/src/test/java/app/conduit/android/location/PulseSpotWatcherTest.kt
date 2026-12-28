package app.conduit.android.location

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Walking past's watcher (iOS `PulseSpotWatcher`): room, searching, the first state and entries. */
class PulseSpotWatcherTest {

    private class FakeSearch(var results: Map<String, List<FoundShop>> = emptyMap()) : SpotSearch {
        val queries = mutableListOf<String>()

        override suspend fun search(query: String, lat: Double, lon: Double, spanMeters: Double): List<FoundShop> {
            queries += query
            return results[query].orEmpty()
        }
    }

    private class FakeMonitor : SpotMonitor {
        var synced: List<PulseSpotState.Spot> = emptyList()
        var syncs = 0

        override suspend fun sync(spots: List<PulseSpotState.Spot>) {
            syncs++
            synced = spots
        }
    }

    private var nowMillis = 1_760_430_000_000L
    private val saved = mutableListOf<PulseSpotState>()

    private fun watcher(
        search: SpotSearch = FakeSearch(),
        monitor: SpotMonitor = FakeMonitor(),
        state: PulseSpotState = PulseSpotState(),
    ): PulseSpotWatcher = PulseSpotWatcher(
        initialState = state,
        search = search,
        monitor = monitor,
        save = { saved += it },
        now = { nowMillis },
        scope = CoroutineScope(Dispatchers.Unconfined),
    )

    private fun watch(id: String, query: String, walk: Double = 750.0, untilMillis: Long = nowMillis + 3_600_000L) =
        LocationSpotWatch(id, query, untilMillis, "opportunity", walk, 3_000.0)

    private fun fix(lat: Double = 51.5, lon: Double = -0.12, speed: Double? = 1.0) =
        LocationRawFix(lat, lon, 10.0, nowMillis, speed = speed)

    /** Shops north of the centre by [meters] (a degree of latitude is about 111 km). */
    private fun shopsNorth(vararg meters: Double): List<FoundShop> =
        meters.mapIndexed { index, north ->
            FoundShop("shop$index", 51.5 + north / 111_320.0, -0.12)
        }

    @Test fun `shops get what is left of android's hundred geofences, at most twenty`() = runBlocking {
        val watcher = watcher()
        watcher.configure(enabled = true, savedPlaces = 3)
        assertEquals(20, watcher.room)
        watcher.configure(enabled = true, savedPlaces = 95)
        assertEquals(5, watcher.room)
        watcher.configure(enabled = true, savedPlaces = 100)
        assertEquals(0, watcher.room)
        assertFalse(watcher.watching)
        watcher.configure(enabled = true, savedPlaces = 250)
        assertEquals(0, watcher.room)
        watcher.configure(enabled = false, savedPlaces = 0)
        assertEquals(0, watcher.room)
        assertFalse(watcher.watching)
        watcher.awaitIdle()
    }

    @Test fun `searching keeps each watch's nearest three, round robin`() = runBlocking {
        // Farthest first, so the sort by distance is what orders them.
        val search = FakeSearch(
            mapOf(
                "florist" to shopsNorth(900.0, 100.0, 500.0, 300.0),
                "pharmacy" to shopsNorth(800.0, 200.0, 400.0, 600.0),
            ),
        )
        val monitor = FakeMonitor()
        val watcher = watcher(search, monitor)
        watcher.configure(enabled = true, savedPlaces = 0)
        watcher.replied(listOf(watch("0.c1", "florist"), watch("0.c2", "pharmacy")), fix())
        watcher.awaitIdle()
        assertEquals(listOf("florist", "pharmacy"), search.queries.toSet().toList())
        assertEquals(6, watcher.state.spots.size)
        // The nearest of each first, then the next: shop indices by their distances.
        assertEquals(
            listOf("shop1", "shop1", "shop3", "shop2", "shop2", "shop3"),
            watcher.state.spots.map { it.name },
        )
        assertEquals(listOf("0.c1", "0.c2", "0.c1", "0.c2", "0.c1", "0.c2"), watcher.state.spots.map { it.watchId })
        assertEquals(watcher.state.spots, monitor.synced)
    }

    @Test fun `the host's six watches all keep their nearest three`() = runBlocking {
        val kinds = (1..LocationSpotWatch.MAX_COUNT).map { "kind$it" }
        val watcher = watcher(FakeSearch(kinds.associateWith { shopsNorth(100.0, 300.0, 500.0, 700.0) }), FakeMonitor())
        watcher.configure(enabled = true, savedPlaces = LocationSavedPlace.MAX_COUNT)
        watcher.replied(kinds.mapIndexed { index, kind -> watch("0.c$index", kind) }, fix())
        watcher.awaitIdle()
        assertEquals(List(6) { 3 }, watcher.state.spots.groupBy { it.watchId }.values.map { it.size })
    }

    @Test fun `room caps the round robin, not one watch`() = runBlocking {
        val search = FakeSearch(
            mapOf(
                "florist" to shopsNorth(100.0, 300.0, 500.0),
                "pharmacy" to shopsNorth(200.0, 400.0, 600.0),
            ),
        )
        val watcher = watcher(search, FakeMonitor())
        watcher.configure(enabled = true, savedPlaces = 97) // room 3
        assertEquals(3, watcher.room)
        watcher.replied(listOf(watch("0.c1", "florist"), watch("0.c2", "pharmacy")), fix())
        watcher.awaitIdle()
        assertEquals(listOf("0.c1", "0.c2", "0.c1"), watcher.state.spots.map { it.watchId })
    }

    @Test fun `no shop inside a private place is watched`() = runBlocking {
        val secret = LocationSavedPlace(
            id = "p_secret", name = "Clinic", kind = LocationPlaceKind.OTHER, isPrivate = true,
            latitude = 51.5 + 300.0 / 111_320.0, longitude = -0.12, radius = 100.0,
        )
        val search = FakeSearch(
            mapOf(
                "florist" to listOf(
                    FoundShop("inside", secret.latitude, secret.longitude),
                    FoundShop("outside", 51.5, -0.12),
                ),
            ),
        )
        val watcher = watcher(search, FakeMonitor())
        watcher.privatePlaces = { listOf(secret) }
        watcher.configure(enabled = true, savedPlaces = 0)
        watcher.replied(listOf(watch("0.c1", "florist", walk = 100.0)), fix())
        watcher.awaitIdle()
        assertEquals(listOf("outside"), watcher.state.spots.map { it.name })
    }

    @Test fun `the first state of a shop is where the phone is, and an entry fires once`() = runBlocking {
        val now = nowMillis
        val state = PulseSpotState(
            watches = listOf(watch("0.c12", "florist", untilMillis = now + 3_600_000L)),
            spots = listOf(
                PulseSpotState.Spot("s1", "0.c12", "Bloom & Co", 51.53, -0.07, 750.0),
            ),
        )
        val watcher = watcher(state = state)
        val entered = mutableListOf<Pair<String, Long>>()
        watcher.entered = { spot, at -> entered += (spot.name to at) }
        watcher.configure(enabled = true, savedPlaces = 0)
        watcher.awaitIdle()

        watcher.handle("s1", true, now)
        assertTrue("already inside when it started watching", entered.isEmpty())
        watcher.handle("s1", true, now + 30_000L)
        assertTrue(entered.isEmpty())
        watcher.handle("s1", false, now + 60_000L)
        watcher.handle("s1", true, now + 120_000L)
        assertEquals(listOf("Bloom & Co"), entered.map { it.first })
        assertEquals(now + 120_000L, entered[0].second)
        assertEquals(mapOf("s1" to true), saved.lastOrNull()?.inside ?: watcher.state.inside)
        // A shop no longer watched is no entry.
        watcher.handle("s9", true, now)
        assertEquals(1, entered.size)
        // Neither is one whose watch ran out.
        nowMillis = now + 7_200_000L
        watcher.handle("s1", false, now + 7_000_000L)
        watcher.handle("s1", true, now + 7_100_000L)
        assertEquals(1, entered.size)
    }

    @Test fun `an expired watch is dropped and disabling clears everything`() = runBlocking {
        val search = FakeSearch(mapOf("florist" to shopsNorth(100.0)))
        val monitor = FakeMonitor()
        val watcher = watcher(search, monitor)
        watcher.configure(enabled = true, savedPlaces = 0)
        watcher.replied(listOf(watch("0.c1", "florist")), fix())
        watcher.awaitIdle()
        assertEquals(1, watcher.state.spots.size)
        assertEquals(1, watcher.state.watches.size)

        // The watch runs out: the next sync drops it and its shops.
        nowMillis += 7_200_000L
        watcher.configure(enabled = true, savedPlaces = 0)
        watcher.awaitIdle()
        assertTrue(watcher.state.watches.isEmpty())
        assertTrue(watcher.state.spots.isEmpty())
        assertTrue(monitor.synced.isEmpty())

        // Watching again, then off: everything is forgotten and the monitor emptied.
        watcher.replied(listOf(watch("0.c1", "florist", untilMillis = nowMillis + 3_600_000L)), fix())
        watcher.awaitIdle()
        assertEquals(1, watcher.state.spots.size)
        watcher.configure(enabled = false, savedPlaces = 0)
        watcher.awaitIdle()
        assertEquals(PulseSpotState(), watcher.state)
        assertTrue(monitor.synced.isEmpty())
        assertFalse(watcher.watching)
    }

    @Test fun `a replied list of none watches nothing`() = runBlocking {
        val search = FakeSearch(mapOf("florist" to shopsNorth(100.0)))
        val monitor = FakeMonitor()
        val watcher = watcher(search, monitor)
        watcher.configure(enabled = true, savedPlaces = 0)
        watcher.replied(listOf(watch("0.c1", "florist")), fix())
        watcher.awaitIdle()
        assertEquals(1, watcher.state.spots.size)
        watcher.replied(emptyList(), null)
        watcher.awaitIdle()
        assertTrue(watcher.state.watches.isEmpty())
        assertTrue(watcher.state.spots.isEmpty())
        assertTrue(monitor.synced.isEmpty())
    }

    @Test fun `moving far searches again`() = runBlocking {
        val search = FakeSearch(mapOf("florist" to shopsNorth(100.0)))
        val watcher = watcher(search, FakeMonitor())
        watcher.configure(enabled = true, savedPlaces = 0)
        watcher.replied(listOf(watch("0.c1", "florist")), fix())
        watcher.awaitIdle()
        assertEquals(1, search.queries.size)
        // Still near the last search: no new search.
        watcher.moved(fix(lat = 51.501))
        watcher.awaitIdle()
        assertEquals(1, search.queries.size)
        // Over half an hour later and a kilometre away: searched again.
        nowMillis += PulseSpotWatcher.SEARCH_AGAIN_INTERVAL_MS + 1_000L
        watcher.moved(fix(lat = 51.52))
        watcher.awaitIdle()
        assertEquals(2, search.queries.size)
    }
}
