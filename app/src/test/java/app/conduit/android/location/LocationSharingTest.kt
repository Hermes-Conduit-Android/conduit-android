package app.conduit.android.location

import app.conduit.android.net.DashboardHttpException
import app.conduit.android.push.NotificationE2E
import com.google.crypto.tink.subtle.ChaCha20Poly1305
import com.google.crypto.tink.subtle.Hkdf
import com.google.crypto.tink.subtle.X25519
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import java.time.ZoneId
import java.util.Locale

/** A host that agrees keys and opens batches the way the plugin's location store does. */
private class FakeHost(val scheme: SealingScheme = LocationCrypto.scheme) {
    val hostPrivate = X25519.generatePrivateKey()
    val hostPublic = X25519.publicFromPrivate(hostPrivate)
    var key: SealingScheme.SessionKey? = null
    val calls = ArrayList<Triple<String, String, JsonObject?>>()
    val opened = ArrayList<JsonObject>()
    var failNextIngestWith: DashboardHttpException? = null
    var keyRequests = 0

    val call = HostCall { method, path, query, body ->
        calls.add(Triple(method, path + (if (query.isEmpty()) "" else "?" + query.joinToString("&") { "${it.first}=${it.second}" }), body))
        when {
            path.endsWith("/key") -> {
                keyRequests++
                val devicePublic = NotificationE2E.base64UrlDecoded(body!!["public_key"]!!.jsonPrimitive.content)!!
                val deviceId = body["device_id"]!!.jsonPrimitive.content
                val kid = scheme.keyId(devicePublic, hostPublic)
                val shared = X25519.computeSharedSecret(hostPrivate, devicePublic)
                // The host side of the same derivation.
                val info = "conduit-location-v1 ingest device-to-host".toByteArray() + "\n$deviceId\n".toByteArray() + devicePublic + hostPublic
                key = SealingScheme.SessionKey(kid, Hkdf.computeHkdf("HmacSha256", shared, "conduit-location-v1".toByteArray(), info, 32), deviceId)
                JsonObject(
                    mapOf(
                        "host_public_key" to JsonPrimitive(NotificationE2E.base64Url(hostPublic)),
                        "kid" to JsonPrimitive(kid),
                        "generation" to JsonPrimitive("gen1"),
                    ),
                )
            }
            path.endsWith("/ingest") -> {
                failNextIngestWith?.let { failNextIngestWith = null; throw it }
                val plain = scheme.open(body!!, key!!) ?: throw DashboardHttpException(409, "bad_seal")
                opened.add(Json.parseToJsonElement(plain.toString(Charsets.UTF_8)).jsonObject)
                JsonObject(mapOf("ok" to JsonPrimitive(true), "generation" to JsonPrimitive("gen1")))
            }
            else -> JsonObject(emptyMap())
        }
    }
}

private class MemoryKeys : SealedKeyStore {
    var key: SealingScheme.SessionKey? = null
    override fun load() = key
    override fun save(key: SealingScheme.SessionKey): Boolean { this.key = key; return true }
    override fun clear() { key = null }
}

class LocationSharingTest {
    private val utc = ZoneId.of("UTC")
    private val home = LocationSavedPlace(id = "p_home", name = "Home", kind = LocationPlaceKind.HOME, latitude = 51.5007, longitude = -0.1246)
    private val secret = LocationSavedPlace(id = "p_secret", name = "Clinic", kind = LocationPlaceKind.OTHER, isPrivate = true, latitude = 51.51, longitude = -0.14)
    private val atHome = LocationRawFix(51.50072, -0.12462, 12.0, 1_760_000_000_000L, speed = 1.234, course = 90.4)

    private fun fix(raw: LocationRawFix = atHome, area: LocationArea? = LocationArea(locality = "London", countryCode = "GB")) =
        LocationFixRecord(id = "f_test", source = LocationFixSource.MESSAGE, raw = raw, area = area)

    private fun json(precision: LocationPrecision, places: List<LocationSavedPlace> = listOf(home, secret), approximate: Boolean = false, f: LocationFixRecord = fix()) =
        LocationPrecisionRules.fixJson(f, precision, places, approximate, utc)

    @Test fun `places precision names only the saved place`() {
        val j = json(LocationPrecision.PLACES)
        assertEquals("p_home", j["place_id"]!!.jsonPrimitive.content)
        assertNull(j["lat"]); assertNull(j["area"]); assertNull(j["distances_m"]); assertNull(j["accuracy_m"])
        assertEquals("places", j["precision"]!!.jsonPrimitive.content)
    }

    @Test fun `area precision rounds the coordinate and distances and floors accuracy`() {
        val j = json(LocationPrecision.AREA)
        assertEquals(51.5, j["lat"]!!.jsonPrimitive.doubleOrNull!!, 0.0)
        assertEquals(-0.12, j["lon"]!!.jsonPrimitive.doubleOrNull!!, 0.0)
        assertEquals("1000", j["accuracy_m"]!!.jsonPrimitive.content)
        assertEquals("London", j["area"]!!.jsonObject["locality"]!!.jsonPrimitive.content)
        // Distances to non-private places only, in 100 m steps.
        val d = j["distances_m"]!!.jsonObject
        assertEquals(setOf("p_home"), d.keys)
        assertEquals(0, d["p_home"]!!.jsonPrimitive.content.toLong() % 100)
        assertNull(j["speed_mps"])
    }

    @Test fun `a country code goes as two capitals or not at all`() {
        fun sent(code: String?) = LocationArea(locality = "Québec", countryCode = code).toWire()["country_code"]?.jsonPrimitive?.content
        for (code in listOf("CA", "ca", " Ca ")) assertEquals("CA", sent(code))
        for (code in listOf(null, "", " ", "CAN", "C", "1A", "Canada", "ÉÀ")) assertNull(code, sent(code))
        // The rest of the area still goes.
        assertEquals(setOf("locality"), LocationArea(locality = "Québec", countryCode = "CAN").toWire().keys)
        // Turkish capitalises i as İ, which the host would refuse.
        val before = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag("tr-TR"))
        try { assertEquals("IN", sent("in")) } finally { Locale.setDefault(before) }
    }

    @Test fun `precise precision sends the measurement with speed and course`() {
        val j = json(LocationPrecision.PRECISE)
        assertEquals(51.50072, j["lat"]!!.jsonPrimitive.doubleOrNull!!, 0.0)
        assertEquals("12", j["accuracy_m"]!!.jsonPrimitive.content)
        assertEquals(1.2, j["speed_mps"]!!.jsonPrimitive.doubleOrNull!!, 0.0)
        assertEquals(90.0, j["course"]!!.jsonPrimitive.doubleOrNull!!, 0.0)
        assertEquals(0, j["distances_m"]!!.jsonObject["p_home"]!!.jsonPrimitive.content.toLong() % 10)
    }

    @Test fun `inside a private place only its id goes at every precision`() {
        val raw = LocationRawFix(51.5101, -0.1401, 800.0, 1_760_000_000_000L)
        for (p in LocationPrecision.entries) {
            val j = json(p, f = fix(raw))
            assertEquals("p_secret", j["place_id"]!!.jsonPrimitive.content)
            assertEquals(setOf("id", "at", "source", "precision", "place_id"), j.keys)
        }
    }

    @Test fun `an approximate only fix is capped at area and names no place`() {
        val j = json(LocationPrecision.PRECISE, approximate = true)
        assertEquals("area", j["precision"]!!.jsonPrimitive.content)
        assertNull(j["place_id"]); assertNull(j["speed_mps"])
    }

    @Test fun `a rough fix names no ordinary place`() {
        val rough = atHome.copy(accuracy = 900.0)
        assertNull(json(LocationPrecision.PLACES, f = fix(rough))["place_id"])
    }

    @Test fun `places list hides a private place's name and kind`() {
        val list = LocationPrecisionRules.placesJson(listOf(home, secret))
        val s = (list[1] as JsonObject)
        assertEquals("Private place", s["name"]!!.jsonPrimitive.content)
        assertEquals("other", s["kind"]!!.jsonPrimitive.content)
        assertEquals("Home", (list[0] as JsonObject)["name"]!!.jsonPrimitive.content)
        assertFalse(LocationPrecisionRules.placesDigest(listOf(home, secret)).contains("Clinic"))
    }

    @Test fun `halves round away from zero like swift`() {
        assertEquals(3.0, LocationPrecisionRules.roundHalfAway(2.5), 0.0)
        assertEquals(-3.0, LocationPrecisionRules.roundHalfAway(-2.5), 0.0)
        assertEquals(-0.13, LocationPrecisionRules.rounded(-0.125, 2), 1e-12)
    }

    @Test fun `times carry the local offset`() {
        assertEquals("1970-01-01T01:00:00+01:00", LocationTime.format(0, ZoneId.of("Europe/London")))
        assertEquals("1970-01-01T00:00:00Z", LocationTime.format(0, utc))
    }

    @Test fun `settings gate a layer and a pause`() {
        val s = LocationSharingSettings(talking = true, pausedUntilMillis = 2000)
        assertTrue(s.shares(LocationFixSource.MESSAGE, 1000).not())
        assertTrue(s.shares(LocationFixSource.MESSAGE, 3000))
        assertFalse(s.shares(LocationFixSource.VISIT, 3000))
        assertEquals(LocationPrecision.PRECISE, s.precisionFor(LocationFixSource.CALL))
        assertEquals(LocationPrecision.AREA, s.precisionFor(LocationFixSource.VISIT))
        val wire = s.toWire(1000, utc)
        assertEquals("1970-01-01T00:00:02Z", wire["paused_until"]!!.jsonPrimitive.content)
        assertTrue(s.toWire(3000, utc)["paused_until"] is kotlinx.serialization.json.JsonNull)
    }

    @Test fun `config survives a round trip and drops an unreadable place`() {
        val config = LocationSharedConfig(
            binding = LocationBinding("d1", "work", "hermes.local"),
            settings = LocationSharingSettings(talking = true, retentionDays = 30, pausedUntilMillis = LocationSharingSettings.FOREVER),
            places = listOf(home, secret),
        )
        val back = LocationSharedConfig.fromJson(Json.parseToJsonElement(config.toJson().toString()))
        assertEquals(config, back)
        val broken = JsonObject(config.toJson() + ("places" to JsonArray(listOf(home.toJson(), JsonObject(mapOf("name" to JsonPrimitive("no coordinate")))))))
        assertEquals(listOf(home), LocationSharedConfig.fromJson(broken).places)
        // A binding that can't be read turns the layers off.
        val noBinding = JsonObject(config.toJson() - "binding")
        assertFalse(LocationSharedConfig.fromJson(noBinding).settings.talking)
    }

    @Test fun `place bounds are held`() {
        val p = LocationSavedPlace(name = "x".repeat(90), kind = LocationPlaceKind.GYM, latitude = 1.0, longitude = 2.0, radius = 5000.0).normalized()
        assertEquals(40, p.name.length); assertEquals(2_000.0, p.radius, 0.0)
        assertEquals(100.0, p.copy(radius = 5.0).normalized().radius, 0.0)
        // A campus keeps its size when the saved places are read again.
        val campus = p.copy(radius = 1_200.0)
        assertEquals(campus, LocationSavedPlace.fromJson(campus.toJson()))
        assertTrue(Regex("^p_[0-9a-f]{12}$").matches(LocationSavedPlace.newId()))
        assertTrue(LocationIds.isValidWireId(LocationIds.batchId()))
    }

    @Test fun `key ids are the sha256 prefix with the location label`() {
        val a = ByteArray(32) { 1 }; val b = ByteArray(32) { 2 }
        val expected = MessageDigest.getInstance("SHA-256").digest("conduit-location-kid\n".toByteArray() + a + b)
            .joinToString("") { "%02x".format(it) }.take(32)
        assertEquals(expected, LocationCrypto.scheme.keyId(a, b))
        assertTrue(HealthCrypto.scheme.keyId(a, b) != expected)
    }

    @Test fun `a sealed batch opens on the host and the aad binds the batch id`() = runBlocking {
        val host = FakeHost()
        val engine = LocationSyncEngine(MemoryKeys(), host.call, "Pixel")
        val config = LocationSharedConfig(binding = LocationBinding("d1"), settings = LocationSharingSettings(talking = true), places = listOf(home))
        val batch = LocationBatch(sentAtMillis = 1_760_000_000_000L, settings = config.settings, zone = utc, knownPlaces = config.places, fix = fix())
        assertEquals(SendOutcome.SENT, engine.send(batch, config))
        val got = host.opened.single()
        assertEquals(batch.batchId, got["batch_id"]!!.jsonPrimitive.content)
        assertEquals("f_test", got["fix"]!!.jsonObject["id"]!!.jsonPrimitive.content)
        assertNotNull(got["places"])
        assertTrue(got["sharing"]!!.jsonObject["talking"]!!.jsonPrimitive.content == "true")
        assertEquals(JsonArray(emptyList()), got["sharing"]!!.jsonObject["voice_readers"])
        assertNull(got["sharing"]!!.jsonObject["features"])
        // A second batch reuses the key and leaves the unchanged places out.
        assertEquals(SendOutcome.SENT, engine.send(batch.copy(batchId = LocationIds.batchId()), config))
        assertEquals(1, host.keyRequests)
        assertNull(host.opened[1]["places"])
        // Tampering with the batch id breaks the seal.
        val envelope = host.calls.last().third!!
        val wrong = JsonObject(envelope + ("batch_id" to JsonPrimitive("b_other")))
        assertNull(host.scheme.open(wrong, host.key!!))
    }

    @Test fun `the host losing the key agrees a new one once and resends the places`() = runBlocking {
        val host = FakeHost()
        val engine = LocationSyncEngine(MemoryKeys(), host.call, "Pixel")
        val config = LocationSharedConfig(binding = LocationBinding("d1"), settings = LocationSharingSettings(background = true), places = listOf(home))
        val batch = LocationBatch(sentAtMillis = 0, settings = config.settings, zone = utc, fix = fix())
        assertEquals(SendOutcome.SENT, engine.send(batch, config))
        host.failNextIngestWith = DashboardHttpException(409, "This device's location key isn't on this profile; set it up again")
        assertEquals(SendOutcome.SENT, engine.send(batch.copy(batchId = LocationIds.batchId()), config))
        assertEquals(2, host.keyRequests)
        assertNotNull(host.opened.last()["places"])
    }

    @Test fun `host failures map to pauses and outcomes`() = runBlocking {
        fun outcome(status: Int, detail: String): Pair<SendOutcome, SyncPause?> {
            val host = FakeHost()
            val engine = LocationSyncEngine(MemoryKeys(), host.call, "Pixel")
            host.failNextIngestWith = DashboardHttpException(status, detail)
            val config = LocationSharedConfig(binding = LocationBinding("d1"), settings = LocationSharingSettings(talking = true))
            val o = runBlocking { engine.send(LocationBatch(sentAtMillis = 0, settings = config.settings, zone = utc), config) }
            return o to engine.state.pause
        }
        assertEquals(SendOutcome.FAILED to SyncPause.SignInRequired, outcome(401, "no"))
        assertEquals(SendOutcome.REFUSED to SyncPause.Refused("too big"), outcome(413, "too big"))
        assertEquals(SendOutcome.FAILED to SyncPause.PluginMissing, outcome(409, "This location store was written by a newer plugin; update the plugin"))
        val layerOff = outcome(409, "layer_off")
        assertEquals(SendOutcome.REFUSED, layerOff.first); assertNull(layerOff.second)
        assertEquals(SendOutcome.FAILED, outcome(500, "boom").first)
    }

    @Test fun `status reads and the wipe forget the key`() = runBlocking {
        val host = FakeHost()
        val keys = MemoryKeys()
        val engine = LocationSyncEngine(keys, host.call, "Pixel")
        val config = LocationSharedConfig(binding = LocationBinding("d1"), settings = LocationSharingSettings(talking = true))
        engine.send(LocationBatch(sentAtMillis = 0, settings = config.settings, zone = utc), config)
        assertNotNull(keys.key)
        engine.wipe(config.deviceId, everything = false)
        assertNull(keys.key)
        assertEquals("/api/plugins/conduit_push/location/wipe", host.calls.last().second)
        assertEquals(config.deviceId, host.calls.last().third!!["device_id"]!!.jsonPrimitive.content)
        assertEquals(LocationSyncState(), engine.state)
    }

    @Test fun `host answers parse`() {
        val status = LocationHostStatus.parse(Json.parseToJsonElement("""{"stored":true,"reads_24h":3,"rules":2,"device":{"last_sync":"2026-01-01T00:00:00Z"},"locate":{"available":true}}""").jsonObject)
        assertEquals(LocationHostStatus(true, 3, 2, "2026-01-01T00:00:00Z", true), status)
        val reads = LocationRead.parse(Json.parseToJsonElement("""{"reads":[{"at":"t","action":"a"},{"at":"t","action":"a"}]}""").jsonObject)
        assertEquals(listOf(0, 1), reads.map { it.occurrence })
        val rules = LocationRule.parse(Json.parseToJsonElement("""{"rules":[{"id":"r","task":"x","place_id":"*","event":"leave","days":["mon","tue"],"call":true}]}""").jsonObject)
        assertTrue(rules.single().isAnySavedPlace); assertEquals("mon, tue", rules.single().days); assertTrue(rules.single().calls)
        assertEquals(listOf("device_id" to "abcdefgh"), LocationSyncEngine.statusQuery("abcdefgh"))
        assertTrue(LocationSyncEngine.statusQuery("bad id!").isEmpty())
    }

    @Test fun `distance is the great circle`() {
        assertEquals(111_195.0, LocationGeo.distanceMeters(0.0, 0.0, 1.0, 0.0), 50.0)
        assertEquals(0.0, LocationGeo.distanceMeters(10.0, 10.0, 10.0, 10.0), 0.0)
    }

    @Test fun `plugin off remedies and key loss wording`() {
        assertNotNull(SealedHostClient.pluginOffRemedy("Hermes has the conduit_push plugin turned off."))
        assertNull(SealedHostClient.pluginOffRemedy("Not Found"))
        assertTrue(HostKeyConflict.isKeyLoss("The body didn’t open with this device’s key"))
        assertFalse(HostKeyConflict.isKeyLoss("too many devices"))
        assertEquals("a%20b", SealedHostClient.encode("a b"))
        // ChaCha20Poly1305 is the cipher on the wire: a body sealed by hand opens too.
        val key = ByteArray(32) { it.toByte() }
        val sealed = ChaCha20Poly1305(key).encrypt("x".toByteArray(), "aad".toByteArray())
        assertEquals("x", ChaCha20Poly1305(key).decrypt(sealed, "aad".toByteArray()).toString(Charsets.UTF_8))
        assertNull(JsonPrimitive("x").contentOrNull?.takeIf { false })
    }
}
