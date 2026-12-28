package app.conduit.android.phone

import app.conduit.android.location.HostCall
import app.conduit.android.location.LocationBinding
import app.conduit.android.location.SealedKeyStore
import app.conduit.android.location.SealingScheme
import app.conduit.android.net.DashboardHttpException
import app.conduit.android.push.NotificationE2E
import app.conduit.android.ui.PhoneChangeWording
import app.conduit.android.ui.pulseSyncFailureMessage
import com.google.crypto.tink.subtle.Hkdf
import com.google.crypto.tink.subtle.X25519
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

private class FakePhoneHost {
    val hostPriv = X25519.generatePrivateKey()
    val hostPub = X25519.publicFromPrivate(hostPriv)
    var sessionKey: SealingScheme.SessionKey? = null
    var generation = "gen1"
    val batches = mutableListOf<JsonObject>()
    val reportedResults = mutableListOf<JsonObject>()
    var pendingChanges: List<JsonObject> = emptyList()
    var clearReported: Boolean = true
    var ingestError: DashboardHttpException? = null
    var wipeError: DashboardHttpException? = null
    var wiped = false

    val call = HostCall { _, path, _, body ->
        when {
            path.endsWith("/status") -> buildJsonObject {
                put("generation", generation)
                sessionKey?.let { k ->
                    put(
                        "device",
                        buildJsonObject {
                            put("kid", k.kid)
                            put("pending", pendingChanges.size)
                        },
                    )
                }
            }

            path.endsWith("/key") -> {
                val devPub = NotificationE2E.base64UrlDecoded(body!!["public_key"]!!.jsonPrimitive.content)!!
                val devId = body["device_id"]!!.jsonPrimitive.content
                val kid = PhoneCrypto.scheme.keyId(devPub, hostPub)
                val shared = X25519.computeSharedSecret(hostPriv, devPub)
                fun derive(purpose: String): ByteArray {
                    val info = purpose.toByteArray() + "\n$devId\n".toByteArray() + devPub + hostPub
                    return Hkdf.computeHkdf("HmacSha256", shared, "conduit-phone-v1".toByteArray(), info, 32)
                }
                sessionKey = SealingScheme.SessionKey(
                    kid = kid,
                    key = derive("conduit-phone-v1 ingest device-to-host"),
                    deviceId = devId,
                    extras = mapOf(
                        PhoneCrypto.EXCHANGE_REQUEST_KEY to derive("conduit-phone-v1 exchange device-to-host"),
                        PhoneCrypto.EXCHANGE_ANSWER_KEY to derive("conduit-phone-v1 exchange host-to-device"),
                    ),
                )
                buildJsonObject {
                    put("host_public_key", NotificationE2E.base64Url(hostPub))
                    put("kid", kid)
                    put("generation", generation)
                }
            }

            path.endsWith("/ingest") -> {
                ingestError?.let { throw it }
                val plain = PhoneCrypto.scheme.open(body!!, sessionKey!!)
                    ?: throw DashboardHttpException(409, "bad_seal")
                batches += Json.parseToJsonElement(plain.toString(Charsets.UTF_8)).jsonObject
                buildJsonObject { put("pending", pendingChanges.size) }
            }

            path.endsWith("/exchange") -> {
                val plain = PhoneCrypto.openExchangeRequest(body!!, op = "changes", key = sessionKey!!)
                    ?: throw DashboardHttpException(409, "bad_seal")
                val req = Json.parseToJsonElement(plain.toString(Charsets.UTF_8)).jsonObject
                val callId = req["call_id"]!!.jsonPrimitive.content
                val settledIds = mutableSetOf<String>()
                req["results"]?.jsonArray?.forEach { el ->
                    val obj = el.jsonObject
                    reportedResults += obj
                    obj["id"]?.jsonPrimitive?.content?.let(settledIds::add)
                }
                if (clearReported && settledIds.isNotEmpty()) {
                    pendingChanges = pendingChanges.filterNot { it["id"]?.jsonPrimitive?.content in settledIds }
                }
                val reply = buildJsonObject {
                    put("call_id", callId)
                    put("changes", JsonArray(pendingChanges))
                }
                PhoneCrypto.sealExchangeAnswer(
                    plaintext = PhoneHash.canonicalJson(reply).toByteArray(),
                    op = "changes",
                    key = sessionKey!!,
                    callId = callId,
                )
            }

            path.endsWith("/wipe") -> {
                wipeError?.let { throw it }
                wiped = true
                buildJsonObject { put("ok", true) }
            }

            else -> JsonObject(emptyMap())
        }
    }
}

private class InMemoryKeyStore : SealedKeyStore {
    var key: SealingScheme.SessionKey? = null
    override fun load() = key
    override fun save(key: SealingScheme.SessionKey): Boolean {
        this.key = key
        return true
    }

    override fun clear() {
        key = null
    }
}

private class FakeCalendarSource(
    override var eventAccess: PhoneCalendarAccess = PhoneCalendarAccess.FULL,
    override var remindersAuthorized: Boolean = true,
) : PhoneCalendarSource {
    var calendarsList: List<JsonObject> = listOf(
        buildJsonObject {
            put("id", PhoneHash.hashed("c_", "1"))
            put("title", "Personal")
            put("kind", "event")
            put("writable", true)
            put("default", true)
        },
    )
    var eventsList: MutableList<JsonObject> = mutableListOf()
    var remindersList: MutableList<JsonObject> = mutableListOf()
    val applied = mutableListOf<PhoneChange>()
    val removed = mutableListOf<Pair<String, Boolean>>()
    var onApply: (suspend (PhoneChange) -> Unit)? = null

    override fun calendars(eventsReadable: Boolean, reminders: Boolean) = calendarsList
    override suspend fun events(
        fromMillis: Long,
        toMillis: Long,
        hidden: Set<String>,
        details: Boolean,
        emails: Boolean,
        limit: Int,
    ) = eventsList.take(limit)

    override suspend fun reminders(
        hidden: Set<String>,
        details: Boolean,
        completedSinceMillis: Long,
        limit: Int,
    ) = remindersList.take(limit)

    override suspend fun apply(change: PhoneChange, window: LongRange): String {
        onApply?.invoke(change)
        applied += change
        return if (change.kind.isEvent) "e_applied_${applied.size}" else "r_applied_${applied.size}"
    }

    override suspend fun removeAdded(itemId: String, isEvent: Boolean, window: LongRange) {
        removed += itemId to isEvent
    }

    override fun calendarTitle(id: String?, forEvents: Boolean): String = "Personal"
    override fun nativeCalendarId(forShared: String): String? = "1"
    override fun startObservingChanges(handler: () -> Unit) = Unit
    override fun stopObservingChanges() = Unit
}

class PhoneSyncEngineTest {
    private val dest = LocationBinding("dash-1", "default", "hermes.local")
    private var clock = 1_765_000_000_000L

    private fun eventJson(id: String, title: String = "Standup"): JsonObject = buildJsonObject {
        put("id", id)
        put("calendar_id", PhoneHash.hashed("c_", "1"))
        put("title", title)
        put("start", "2026-12-17T09:00:00Z")
        put("end", "2026-12-17T09:30:00Z")
        put("all_day", false)
    }

    private fun changeJson(id: String, kind: String, auto: Boolean = false, title: String = "Lunch", eventId: String? = null): JsonObject =
        buildJsonObject {
            put("id", id)
            put("kind", kind)
            put("auto", auto)
            if (eventId != null) put("target", buildJsonObject { put("event_id", eventId) })
            put(
                "fields",
                buildJsonObject {
                    put("title", title)
                    put("start", "2026-12-17T12:00:00Z")
                    put("end", "2026-12-17T13:00:00Z")
                },
            )
        }

    @Test
    fun `incremental diff detects upserts and deletions, and truncation suppresses deletions`() {
        val e1 = eventJson("e_1", "A")
        val e2 = eventJson("e_2", "B")
        val first = PhoneSyncEngine.diff(listOf(e1, e2), emptyMap(), full = true)
        assertEquals(2, first.upsert.size)
        assertTrue(first.delete.isEmpty())

        // Unchanged e1, removed e2, added e3.
        val e3 = eventJson("e_3", "C")
        val second = PhoneSyncEngine.diff(listOf(e1, e3), first.hashes, full = false)
        assertEquals(listOf("e_3"), second.upsert.map { it["id"]!!.jsonPrimitive.content })
        assertEquals(listOf("e_2"), second.delete)

        // Truncated list never reports deletions.
        val truncated = PhoneSyncEngine.diff(listOf(e1), first.hashes, full = false, truncated = true)
        assertTrue(truncated.delete.isEmpty())
    }

    @Test
    fun `parts chunks batches by item and byte limits with deletions first and full only on first chunk`() {
        val upserts = (1..6).map { eventJson("e_$it", "Event $it " + "x".repeat(40)) }
        val deletes = listOf("e_del1", "e_del2")
        val batch = buildJsonObject {
            put("sent_at", "2026-12-17T09:00:00Z")
            put("time_zone", "UTC")
            put("sharing", PhoneSyncPreferences(destination = dest, calendar = PhoneCalendarAccess.FULL).sharingJson())
            put("calendars", buildJsonArray { add(buildJsonObject { put("id", "c_1") }) })
            put(
                "events",
                buildJsonObject {
                    put("full", true)
                    put("from", "2026-12-10T00:00:00Z")
                    put("to", "2027-02-15T00:00:00Z")
                    put("upsert", JsonArray(upserts))
                    put("delete", buildJsonArray { deletes.forEach { add(JsonPrimitive(it)) } })
                },
            )
        }
        // Item cap of 4 (1 calendar + 2 deletes + 1 upsert on first part, then 4 + 1 on subsequent parts).
        val chunks = PhoneSyncEngine.parts(batch, maxItems = 4, maxBytes = 100_000)
        assertEquals(3, chunks.size)
        assertTrue(chunks[0]["events"]!!.jsonObject["full"]!!.jsonPrimitive.boolean)
        assertEquals(2, chunks[0]["events"]!!.jsonObject["delete"]!!.jsonArray.size)
        assertEquals(1, chunks[0]["events"]!!.jsonObject["upsert"]!!.jsonArray.size)
        assertNotNull(chunks[0]["calendars"])

        assertFalse(chunks[1]["events"]!!.jsonObject["full"]!!.jsonPrimitive.boolean)
        assertEquals(4, chunks[1]["events"]!!.jsonObject["upsert"]!!.jsonArray.size)
        assertNull(chunks[1]["calendars"])

        assertFalse(chunks[2]["events"]!!.jsonObject["full"]!!.jsonPrimitive.boolean)
        assertEquals(1, chunks[2]["events"]!!.jsonObject["upsert"]!!.jsonArray.size)

        // Byte cap forces splitting too.
        val byteChunks = PhoneSyncEngine.parts(batch, maxItems = 5_000, maxBytes = 500)
        assertTrue(byteChunks.size > 1)
    }

    @Test
    fun `effectiveSharing narrows calendar and details when OS permissions are revoked`() {
        val prefs = PhoneSyncPreferences(
            destination = dest,
            calendar = PhoneCalendarAccess.FULL,
            reminders = true,
            details = true,
            attendeeEmails = true,
        )
        val revoked = PhoneSyncEngine.effectiveSharing(prefs, access = PhoneCalendarAccess.OFF, remindersAuthorized = false)
        assertEquals("off", revoked["calendar"]!!.jsonPrimitive.content)
        assertFalse(revoked["calendar_read_only"]!!.jsonPrimitive.boolean)
        assertFalse(revoked["reminders"]!!.jsonPrimitive.boolean)
        assertFalse(revoked["details"]!!.jsonPrimitive.boolean)
        assertFalse(revoked["attendee_emails"]!!.jsonPrimitive.boolean)

        val readOnly = PhoneSyncEngine.effectiveSharing(prefs, access = PhoneCalendarAccess.READ_ONLY, remindersAuthorized = true)
        assertEquals("full", readOnly["calendar"]!!.jsonPrimitive.content)
        assertTrue(readOnly["calendar_read_only"]!!.jsonPrimitive.boolean)
        assertTrue(readOnly["attendee_emails"]!!.jsonPrimitive.boolean)

        val writeOnly = PhoneSyncEngine.effectiveSharing(prefs, access = PhoneCalendarAccess.WRITE_ONLY, remindersAuthorized = false)
        assertEquals("write_only", writeOnly["calendar"]!!.jsonPrimitive.content)
        assertFalse(writeOnly["details"]!!.jsonPrimitive.boolean)
        assertFalse(writeOnly["attendee_emails"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `idempotent receipts never apply a change twice and read-only refuses write changes`() = runBlocking {
        val host = FakePhoneHost()
        val source = FakeCalendarSource()
        val keys = InMemoryKeyStore()
        val engine = PhoneSyncEngine(
            keys = keys,
            host = host.call,
            calendarSource = source,
            initialPreferences = PhoneSyncPreferences(destination = dest, calendar = PhoneCalendarAccess.FULL),
            now = { clock },
            zone = { ZoneOffset.UTC },
        )
        host.pendingChanges = listOf(changeJson("ch_1", "add_event"))
        assertEquals(PhoneSyncOutcome.Synced, engine.sync())
        assertEquals(1, engine.prompts.value.size)

        // User approves once.
        engine.answer(engine.prompts.value.single(), approve = true)
        assertEquals(1, source.applied.size)

        // Simulate host still re-delivering ch_1 on the next exchange (dropped response): must NOT re-apply!
        host.clearReported = false
        assertEquals(PhoneSyncOutcome.Synced, engine.sync())
        assertEquals(1, source.applied.size)
        assertTrue(engine.prompts.value.isEmpty())
        assertTrue(host.reportedResults.any { it["id"]?.jsonPrimitive?.content == "ch_1" && it["outcome"]?.jsonPrimitive?.content == "applied" })

        // Read-only mode refuses write changes without showing any prompt and reports the refusal right away.
        host.clearReported = true
        engine.savePreferences(PhoneSyncPreferences(destination = dest, calendar = PhoneCalendarAccess.READ_ONLY))
        host.pendingChanges = listOf(changeJson("ch_ro", "add_event"))
        assertEquals(PhoneSyncOutcome.Synced, engine.sync())
        assertTrue(engine.prompts.value.isEmpty())
        assertEquals(1, source.applied.size)
        assertTrue(host.reportedResults.any { it["id"]?.jsonPrimitive?.content == "ch_ro" && it["outcome"]?.jsonPrimitive?.content == "failed" })
        assertTrue(engine.state.value.unreported.isEmpty())
    }

    @Test
    fun `autoAdd applies additions with Undo banner while updates and deletes always ask`() = runBlocking {
        val host = FakePhoneHost()
        val source = FakeCalendarSource()
        val engine = PhoneSyncEngine(
            keys = InMemoryKeyStore(),
            host = host.call,
            calendarSource = source,
            initialPreferences = PhoneSyncPreferences(
                destination = dest,
                calendar = PhoneCalendarAccess.FULL,
                autoAdd = true,
            ),
            now = { clock },
            zone = { ZoneOffset.UTC },
        )
        host.pendingChanges = listOf(
            changeJson("ch_add", "add_event", auto = true, title = "Coffee"),
            changeJson("ch_upd", "update_event", auto = true, title = "Renamed", eventId = "e_9"),
            changeJson("ch_del", "delete_event", auto = true, title = "Old", eventId = "e_10"),
        )
        assertEquals(PhoneSyncOutcome.Synced, engine.sync())
        // Only add_event was auto-applied; update & delete remain as prompts, and the auto-add receipt went back immediately.
        assertEquals(1, source.applied.size)
        assertEquals("ch_add", source.applied.single().id)
        assertTrue(host.reportedResults.any { it["id"]?.jsonPrimitive?.content == "ch_add" && it["outcome"]?.jsonPrimitive?.content == "applied" })
        assertNotNull(engine.autoAdded.value)
        assertEquals("Coffee", engine.autoAdded.value!!.title)
        assertEquals(setOf("ch_upd", "ch_del"), engine.prompts.value.map { it.id }.toSet())

        // Undo removes the auto-added event and clears the banner.
        engine.undo(engine.autoAdded.value!!)
        assertNull(engine.autoAdded.value)
        assertEquals(1, source.removed.size)
    }

    @Test
    fun `approveFromCard applies matching Pulse kind within 15 min and rejects mismatched kind or expired window`() = runBlocking {
        val host = FakePhoneHost()
        val source = FakeCalendarSource()
        val engine = PhoneSyncEngine(
            keys = InMemoryKeyStore(),
            host = host.call,
            calendarSource = source,
            initialPreferences = PhoneSyncPreferences(destination = dest, calendar = PhoneCalendarAccess.FULL),
            now = { clock },
            zone = { ZoneOffset.UTC },
        )
        val session = engine.sharingSession
        engine.approveFromCard("ch_pulse_ok", PhoneChange.Kind.ADD_EVENT, session)
        engine.approveFromCard("ch_pulse_wrong_kind", PhoneChange.Kind.ADD_REMINDER, session)
        engine.approveFromCard("ch_pulse_expired", PhoneChange.Kind.ADD_EVENT, session)

        // Advance 10 min: ch_pulse_ok applies, ch_pulse_wrong_kind stays as prompt.
        clock += 10L * 60_000L
        host.pendingChanges = listOf(
            changeJson("ch_pulse_ok", "add_event"),
            changeJson("ch_pulse_wrong_kind", "add_event"),
        )
        assertEquals(PhoneSyncOutcome.Synced, engine.sync())
        assertEquals(listOf("ch_pulse_ok"), source.applied.map { it.id })
        assertEquals(listOf("ch_pulse_wrong_kind"), engine.prompts.value.map { it.id })

        // Advance another 10 min (>15 min total): ch_pulse_expired is expired and shows a card.
        clock += 10L * 60_000L
        host.pendingChanges = listOf(changeJson("ch_pulse_expired", "add_event"))
        assertEquals(PhoneSyncOutcome.Synced, engine.sync())
        assertEquals(listOf("ch_pulse_expired"), engine.prompts.value.map { it.id })
    }

    @Test
    fun `HTTP 409 key loss forgets key and sent hashes while newer plugin pauses cleanly`() = runBlocking {
        val host = FakePhoneHost()
        val source = FakeCalendarSource()
        val keys = InMemoryKeyStore()
        val engine = PhoneSyncEngine(
            keys = keys,
            host = host.call,
            calendarSource = source,
            initialPreferences = PhoneSyncPreferences(destination = dest, calendar = PhoneCalendarAccess.FULL),
            now = { clock },
            zone = { ZoneOffset.UTC },
        )
        source.eventsList += eventJson("e_1")
        assertEquals(PhoneSyncOutcome.Synced, engine.sync())
        assertNotNull(keys.key)
        assertEquals(1, engine.state.value.eventHashes.size)

        // Trigger 409 key-loss on next change.
        source.eventsList += eventJson("e_2")
        host.ingestError = DashboardHttpException(409, "unknown_key")
        assertEquals(PhoneSyncOutcome.Unfinished, engine.sync())
        assertNull(keys.key)
        assertTrue(engine.state.value.eventHashes.isEmpty())

        // Recover and test 409 newer-plugin-store (keeps key & hashes, pauses with PluginMissing).
        host.ingestError = null
        assertEquals(PhoneSyncOutcome.Synced, engine.sync())
        assertNotNull(keys.key)

        source.eventsList += eventJson("e_3")
        host.ingestError = DashboardHttpException(409, "store written by a newer plugin schema")
        assertEquals(PhoneSyncOutcome.Paused(PhoneSyncPause.PluginMissing), engine.sync())
        assertNotNull(keys.key)
        assertEquals(2, engine.state.value.eventHashes.size)
    }

    @Test
    fun `turnOff wipes host, treats plain 404 as deleted, and reports failure when offline`() = runBlocking {
        val host = FakePhoneHost()
        val keys = InMemoryKeyStore()
        val engine = PhoneSyncEngine(
            keys = keys,
            host = host.call,
            calendarSource = FakeCalendarSource(),
            initialPreferences = PhoneSyncPreferences(destination = dest, calendar = PhoneCalendarAccess.FULL),
            now = { clock },
            zone = { ZoneOffset.UTC },
        )
        assertTrue(engine.turnOff(deleteFromHost = true))
        assertTrue(host.wiped)

        // Plain 404 counts as deleted.
        host.wipeError = DashboardHttpException(404, "not found")
        assertTrue(engine.turnOff(deleteFromHost = true))

        // Plugin-off 404 does NOT count as deleted and saves remedy.
        host.wipeError = DashboardHttpException(404, "The plugin is turned off for this profile")
        assertFalse(engine.turnOff(deleteFromHost = true))
        assertNotNull(engine.deleteRefusedPluginOff)
    }

    @Test
    fun `all-day UTC bounds, RRULE truncation, moveDestination, and wording helpers`() {
        // Spring-forward / multi-day UTC bounds stay exact calendar days.
        val (s, e) = CalendarContractPhoneSource.allDayUtcBounds(LocalDate.of(2026, 3, 8), null, defaultDays = 1)
        assertEquals(LocalDate.of(2026, 3, 8).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(), s)
        assertEquals(LocalDate.of(2026, 3, 9).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(), e)

        // RRULE UNTIL stripping old COUNT/UNTIL, plus rruleWithoutCount & RFC 5545 DURATION helpers.
        val rrule = CalendarContractPhoneSource.rruleUntilBefore("FREQ=WEEKLY;COUNT=10;BYDAY=MO", 1_765_000_000_000L)
        assertFalse(rrule.contains("COUNT="))
        assertTrue(rrule.contains("UNTIL="))
        assertTrue(rrule.contains("FREQ=WEEKLY"))
        assertEquals("FREQ=WEEKLY;BYDAY=MO", CalendarContractPhoneSource.rruleWithoutCount("FREQ=WEEKLY;COUNT=10;BYDAY=MO"))
        assertEquals("PT3600S", CalendarContractPhoneSource.rfc5545Duration(0L, 3_600_000L, allDay = false))
        assertEquals("P2D", CalendarContractPhoneSource.rfc5545Duration(s, s + 2L * 86_400_000L, allDay = true))

        // Removal classification for confirmation cards.
        assertTrue(PhoneChangeWording.isRemoval(PhoneChange.Kind.DELETE_EVENT))
        assertTrue(PhoneChangeWording.isRemoval(PhoneChange.Kind.DELETE_REMINDER))
        assertFalse(PhoneChangeWording.isRemoval(PhoneChange.Kind.ADD_EVENT))
    }

    @Test
    fun `persisted preferences, state with all pause subtypes, and pending deletions round-trip cleanly`() {
        val prefs = PhoneSyncPreferences(
            destination = dest,
            calendar = PhoneCalendarAccess.READ_ONLY,
            reminders = true,
            remindersReadOnly = true,
            details = true,
            attendeeEmails = true,
            autoAdd = true,
            window = PhoneCalendarWindow.DAYS_180,
            hiddenCalendars = setOf("cal-2", "cal-9"),
            otherProfiles = true,
        )
        assertEquals(prefs, PhoneSyncPreferences.fromJson(prefs.toJson()))

        val pauses = listOf(
            PhoneSyncPause.SignInRequired,
            PhoneSyncPause.PluginMissing,
            PhoneSyncPause.OtherDashboard,
            PhoneSyncPause.PluginOff("Enable conduit_push"),
            PhoneSyncPause.Refused("413 too large"),
        )
        val receipt = PhoneChangeResult("ch_9", PhoneChangeResult.Outcome.APPLIED, itemId = "e_9", note = "ok")
        for (pause in pauses) {
            val st = PhoneSyncState(
                deviceId = "0123456789abcdef0123456789abcdef",
                destination = dest,
                generation = "g2",
                fingerprint = prefs.fingerprint,
                eventHashes = mapOf("e_1" to "abc"),
                reminderHashes = mapOf("r_1" to "def"),
                pause = pause,
                unreported = listOf(receipt),
                answered = mapOf(receipt.id to receipt),
            )
            assertEquals(st, PhoneSyncState.fromJson(st.toJson()))
        }

        val pending = PhoneSyncPendingDeletion(dest.dashboardId, dest.profile, "0123456789abcdef0123456789abcdef")
        assertEquals(pending, PhoneSyncPendingDeletion.fromJson(pending.toJson()))
    }

    @Test
    fun `clearActivePrompts drops transient prompts and autoAdded without wiping keys or prefs`() = runBlocking {
        val host = FakePhoneHost()
        val keys = InMemoryKeyStore()
        val engine = PhoneSyncEngine(
            keys = keys,
            host = host.call,
            calendarSource = FakeCalendarSource(),
            initialPreferences = PhoneSyncPreferences(destination = dest, calendar = PhoneCalendarAccess.FULL, autoAdd = true),
            now = { clock },
            zone = { ZoneOffset.UTC },
        )
        host.pendingChanges = listOf(
            changeJson("ch_auto", "add_event", auto = true, title = "Standup"),
            changeJson("ch_card", "delete_event", auto = false, title = "Old", eventId = "e_1"),
        )
        assertEquals(PhoneSyncOutcome.Synced, engine.sync())
        assertEquals(1, engine.prompts.value.size)
        assertNotNull(engine.autoAdded.value)
        assertNotNull(keys.key)

        engine.clearActivePrompts()
        assertTrue(engine.prompts.value.isEmpty())
        assertNull(engine.autoAdded.value)
        assertNotNull(keys.key)
        assertTrue(engine.preferences.value.isOn)
    }

    @Test
    fun `forgetLocal clears keys, prefs, state, prompts, and bumps sharingSession`() = runBlocking {
        val host = FakePhoneHost()
        val keys = InMemoryKeyStore()
        val engine = PhoneSyncEngine(
            keys = keys,
            host = host.call,
            calendarSource = FakeCalendarSource(),
            initialPreferences = PhoneSyncPreferences(destination = dest, calendar = PhoneCalendarAccess.FULL),
            now = { clock },
            zone = { ZoneOffset.UTC },
        )
        host.pendingChanges = listOf(changeJson("ch_1", "add_event", title = "Lunch"))
        assertEquals(PhoneSyncOutcome.Synced, engine.sync())
        val prevSession = engine.sharingSession
        assertNotNull(keys.key)
        assertEquals(1, engine.prompts.value.size)
        assertEquals(dest, engine.preferences.value.destination)

        engine.forgetLocal()
        assertNull(keys.key)
        assertFalse(engine.preferences.value.isOn)
        assertNull(engine.state.value.destination)
        assertTrue(engine.prompts.value.isEmpty())
        assertNull(engine.autoAdded.value)
        assertEquals(prevSession + 1, engine.sharingSession)
    }

    @Test
    fun `answerAll applies batch in one sync and guards batchablePrompts and wording`() = runBlocking {
        val host = FakePhoneHost()
        val engine = PhoneSyncEngine(
            InMemoryKeyStore(), host.call, FakeCalendarSource(),
            initialPreferences = PhoneSyncPreferences(destination = dest, reminders = true),
            now = { clock }, zone = { ZoneOffset.UTC },
        )
        host.pendingChanges = listOf(
            changeJson("ch_1", "add_reminder", title = "Buy milk"),
            changeJson("ch_2", "add_reminder", title = "Call dentist"),
            buildJsonObject { put("id", "ch_3"); put("kind", "delete_reminder"); put("target", buildJsonObject { put("reminder_id", "r_1") }) },
        )
        assertEquals(PhoneSyncOutcome.Synced, engine.sync())
        val batch = PhoneChangeWording.batchablePrompts(engine.prompts.value)
        assertEquals(listOf("ch_1", "ch_2"), batch.map { it.id })
        assertEquals("Add 2 reminders", PhoneChangeWording.batchHeadline(PhoneChange.Kind.ADD_REMINDER, 2))
        assertEquals("Start all (2)", PhoneChangeWording.batchApproveTitle(PhoneChange.Kind.SET_TIMER, 2))
        assertEquals(listOf("ch_3"), PhoneChangeWording.batchablePrompts(engine.prompts.value.reversed()).map { it.id })
        assertTrue(PhoneChangeWording.destinationLabel(batch.first().copy(calendarTitle = "Reminders"))!!.contains("Conduit"))
        val evtWork1 = PhoneChangePrompt(PhoneChange("e1", PhoneChange.Kind.ADD_EVENT, fields = PhoneChangeFields(calendarId = "c_work")), calendarTitle = "Work")
        val evtWork2 = PhoneChangePrompt(PhoneChange("e2", PhoneChange.Kind.ADD_EVENT, fields = PhoneChangeFields(calendarId = "c_work")), calendarTitle = "Work")
        val evtHome = PhoneChangePrompt(PhoneChange("e3", PhoneChange.Kind.ADD_EVENT, fields = PhoneChangeFields(calendarId = "c_home")), calendarTitle = "Home")
        assertEquals(listOf("e1", "e2"), PhoneChangeWording.batchablePrompts(listOf(evtWork1, evtHome, evtWork2)).map { it.id })
        assertEquals("In Work", PhoneChangeWording.destinationLabel(evtWork1))

        engine.answerAll(batch, approve = true)
        assertEquals(PhoneSyncOutcome.Synced, engine.sync())
        assertEquals(
            mapOf("ch_1" to "applied", "ch_2" to "applied"),
            host.reportedResults.associate { it["id"]!!.jsonPrimitive.content to it["outcome"]!!.jsonPrimitive.content },
        )
    }

    @Test
    fun `answerAll holds every approved member in flight against concurrent exchange`() = runBlocking {
        val host = FakePhoneHost()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val baseCalendar = FakeCalendarSource()
        val blockingCalendar = object : PhoneCalendarSource by baseCalendar {
            override suspend fun apply(change: PhoneChange, window: LongRange): String {
                if (change.id == "ch_1") { entered.complete(Unit); release.await() }
                return baseCalendar.apply(change, window)
            }
        }
        val engine = PhoneSyncEngine(
            InMemoryKeyStore(), host.call, blockingCalendar,
            initialPreferences = PhoneSyncPreferences(destination = dest, reminders = true),
            now = { clock }, zone = { ZoneOffset.UTC },
        )
        host.pendingChanges = listOf(changeJson("ch_1", "add_reminder", title = "One"), changeJson("ch_2", "add_reminder", title = "Two"))
        assertEquals(PhoneSyncOutcome.Synced, engine.sync())
        val batch = PhoneChangeWording.batchablePrompts(engine.prompts.value)
        assertEquals(2, batch.size)

        val job = launch(Dispatchers.Default) { engine.answerAll(batch, approve = true) }
        entered.await()
        assertEquals(PhoneSyncOutcome.Synced, engine.sync())
        assertTrue(engine.prompts.value.isEmpty())
        engine.answerAll(listOf(batch.last()), approve = false)
        release.complete(Unit)
        job.join()

        assertEquals(PhoneSyncOutcome.Synced, engine.sync())
        assertEquals(
            mapOf("ch_1" to "applied", "ch_2" to "applied"),
            host.reportedResults.associate { it["id"]!!.jsonPrimitive.content to it["outcome"]!!.jsonPrimitive.content },
        )
    }

    @Test
    fun `pulseSyncFailureMessage surfaces paused, failed, off, unfinished, and failed receipts`() {
        assertNull(pulseSyncFailureMessage(PhoneSyncOutcome.Synced))
        assertNull(pulseSyncFailureMessage(PhoneSyncOutcome.Synced, PhoneChangeResult("c1", PhoneChangeResult.Outcome.APPLIED)))
        assertEquals(
            "Read only",
            pulseSyncFailureMessage(PhoneSyncOutcome.Synced, PhoneChangeResult("c1", PhoneChangeResult.Outcome.FAILED, note = "Read only")),
        )
        assertTrue(pulseSyncFailureMessage(PhoneSyncOutcome.Paused(PhoneSyncPause.OtherDashboard))!!.contains("Waiting"))
        assertEquals("Host unreachable", pulseSyncFailureMessage(PhoneSyncOutcome.Failed("Host unreachable")))
        assertNotNull(pulseSyncFailureMessage(PhoneSyncOutcome.Off))
        assertEquals("Timed out", pulseSyncFailureMessage(PhoneSyncOutcome.Unfinished, lastError = "Timed out"))
        assertNotNull(pulseSyncFailureMessage(PhoneSyncOutcome.Unfinished))
    }

    @Test
    fun `sync with waitForLock false returns Unfinished immediately while another sync holds the lock`() = runBlocking {
        val baseHost = FakePhoneHost()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val blockingCall = HostCall { method, path, query, body ->
            if (!entered.isCompleted && path.endsWith("/key")) {
                entered.complete(Unit)
                release.await()
            }
            baseHost.call.call(method, path, query, body)
        }
        val engine = PhoneSyncEngine(
            InMemoryKeyStore(), blockingCall, FakeCalendarSource(),
            initialPreferences = PhoneSyncPreferences(destination = dest, reminders = true),
            now = { clock }, zone = { ZoneOffset.UTC },
        )

        val first = async(Dispatchers.Default) { engine.sync() }
        entered.await()
        assertEquals(PhoneSyncOutcome.Unfinished, engine.sync(waitForLock = false))
        release.complete(Unit)
        assertEquals(PhoneSyncOutcome.Synced, first.await())
    }

    @Test
    fun `cancelling sync during auto-add calendar commit still records receipt and avoids duplicate insert`() = runBlocking {
        val host = FakePhoneHost()
        host.pendingChanges = listOf(
            buildJsonObject {
                put("id", "chg_auto_cancel")
                put("kind", "add_event")
                put("auto", true)
                put(
                    "fields",
                    buildJsonObject {
                        put("title", "Dentist")
                        put("start", "2026-12-18T10:00:00Z")
                        put("end", "2026-12-18T11:00:00Z")
                    },
                )
            },
        )
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val calendar = FakeCalendarSource().apply {
            onApply = {
                withContext(Dispatchers.IO) {
                    entered.complete(Unit)
                    release.await()
                }
            }
        }
        val engine = PhoneSyncEngine(
            InMemoryKeyStore(), host.call, calendar,
            initialPreferences = PhoneSyncPreferences(
                destination = dest,
                calendar = PhoneCalendarAccess.FULL,
                autoAdd = true,
            ),
            now = { clock }, zone = { ZoneOffset.UTC },
        )

        val poll = launch(Dispatchers.Default) { engine.sync(waitForLock = false) }
        entered.await()
        poll.cancel()
        release.complete(Unit)
        poll.cancelAndJoin()

        assertEquals(1, calendar.applied.size)
        assertEquals(PhoneChangeResult.Outcome.APPLIED, engine.state.value.answered["chg_auto_cancel"]?.outcome)
        assertTrue(engine.state.value.unreported.any { it.id == "chg_auto_cancel" && it.outcome == PhoneChangeResult.Outcome.APPLIED })

        // Subsequent sync reports the saved receipt without inserting the event a second time.
        assertEquals(PhoneSyncOutcome.Synced, engine.sync())
        assertEquals(1, calendar.applied.size)
        assertEquals(
            mapOf("chg_auto_cancel" to "applied"),
            host.reportedResults.associate { it["id"]!!.jsonPrimitive.content to it["outcome"]!!.jsonPrimitive.content },
        )
    }

    @Test
    fun `a calendar and reminders past one upload all reach the host, and a later deletion too`() = runBlocking {
        val host = FakePhoneHost()
        val calendar = FakeCalendarSource().apply {
            eventsList = MutableList(12_000) { eventJson("e_$it") }
            remindersList = MutableList(3_000) { buildJsonObject { put("id", "r_$it"); put("title", "Water the plants") } }
        }
        val engine = PhoneSyncEngine(
            keys = InMemoryKeyStore(), host = host.call, calendarSource = calendar,
            initialPreferences = PhoneSyncPreferences(destination = dest, calendar = PhoneCalendarAccess.FULL, reminders = true),
            now = { clock }, zone = { ZoneOffset.UTC },
        )
        fun JsonObject.list(section: String, name: String) = (this[section] as? JsonObject)?.get(name)?.jsonArray.orEmpty()

        assertEquals(PhoneSyncOutcome.Synced, engine.sync())
        assertEquals(12_000, host.batches.flatMap { it.list("events", "upsert") }.map { it.jsonObject["id"] }.toSet().size)
        assertEquals(3_000, host.batches.flatMap { it.list("reminders", "upsert") }.map { it.jsonObject["id"] }.toSet().size)
        // phone_store.py refuses a batch of more than 5,000 items, calendars included.
        host.batches.forEach { batch ->
            val items = listOf("events", "reminders").sumOf { batch.list(it, "upsert").size + batch.list(it, "delete").size }
            assertTrue(items + (batch["calendars"]?.jsonArray?.size ?: 0) <= 5_000)
        }
        // "full" empties the host's copy first, so only the first part may say it.
        assertEquals(
            listOf(true) + List(host.batches.size - 1) { false },
            host.batches.map { batch -> listOf("events", "reminders").any { (batch[it] as? JsonObject)?.get("full")?.jsonPrimitive?.boolean == true } },
        )

        host.batches.clear()
        calendar.eventsList.removeAt(11_999)
        assertEquals(PhoneSyncOutcome.Synced, engine.sync())
        assertEquals(listOf(JsonPrimitive("e_11999")), host.batches.flatMap { it.list("events", "delete") })
    }

    @Test
    fun `parts with the longest notes stay under the host's body limit`() {
        val upserts = List(2_000) { JsonObject(eventJson("e_$it") + ("notes" to JsonPrimitive("\u4f1a".repeat(PhoneSyncLimits.NOTES_CHARS)))) }
        val batch = buildJsonObject {
            put("sent_at", "2026-12-17T10:00:00Z")
            put("events", buildJsonObject { put("full", true); put("upsert", JsonArray(upserts)); put("delete", JsonArray(emptyList())) })
        }
        val parts = PhoneSyncEngine.parts(batch)
        assertEquals(upserts, parts.flatMap { it["events"]!!.jsonObject["upsert"]!!.jsonArray })
        val key = SealingScheme.SessionKey(kid = "0".repeat(32), key = ByteArray(32), deviceId = "device-1")
        parts.forEach { part ->
            val sealed = PhoneCrypto.scheme.envelope(PhoneHash.canonicalJson(part).toByteArray(), key, "batch-1", "device-1")
            assertTrue(sealed.toString().toByteArray().size <= 4 * 1024 * 1024)
        }
    }

    @Test
    fun `an alarm keeps the 80 characters of a label the host allows`() {
        val label = "a".repeat(80)
        assertEquals(label, PhoneChangeFields.fromJson(buildJsonObject { put("label", label + "b") }).label)
    }
}
