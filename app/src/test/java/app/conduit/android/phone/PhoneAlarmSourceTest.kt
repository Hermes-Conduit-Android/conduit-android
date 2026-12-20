package app.conduit.android.phone

import app.conduit.android.location.HostCall
import app.conduit.android.location.SealedKeyStore
import app.conduit.android.location.SealingScheme
import app.conduit.android.location.string
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class PhoneAlarmSourceTest {

    private val utc = ZoneId.of("UTC")

    @Test
    fun nextRingOneOffLaterTodayAndTomorrow() {
        // Wednesday 2026-06-10 08:00:00 UTC
        val now = ZonedDateTime.of(2026, 6, 10, 8, 0, 0, 0, utc).toInstant().toEpochMilli()
        val laterToday = PhoneAlarmSources.nextRing(PhoneClockTime(9, 30), repeats = null, afterMs = now, zoneId = utc)
        assertEquals(ZonedDateTime.of(2026, 6, 10, 9, 30, 0, 0, utc).toInstant().toEpochMilli(), laterToday)

        // Exact same time or earlier today rolls to tomorrow
        val exactNow = PhoneAlarmSources.nextRing(PhoneClockTime(8, 0), repeats = emptyList(), afterMs = now, zoneId = utc)
        assertEquals(ZonedDateTime.of(2026, 6, 11, 8, 0, 0, 0, utc).toInstant().toEpochMilli(), exactNow)

        val earlierToday = PhoneAlarmSources.nextRing(PhoneClockTime(6, 15), repeats = null, afterMs = now, zoneId = utc)
        assertEquals(ZonedDateTime.of(2026, 6, 11, 6, 15, 0, 0, utc).toInstant().toEpochMilli(), earlierToday)
    }

    @Test
    fun nextRingWeeklyRepeatsPicksEarliestMatchingDay() {
        // Wednesday 2026-06-10 10:00:00 UTC
        val now = ZonedDateTime.of(2026, 6, 10, 10, 0, 0, 0, utc).toInstant().toEpochMilli()
        // Mon & Fri at 07:00 -> Friday 2026-06-12 07:00
        val fri = PhoneAlarmSources.nextRing(PhoneClockTime(7, 0), listOf("mon", "fri"), now, utc)
        assertEquals(ZonedDateTime.of(2026, 6, 12, 7, 0, 0, 0, utc).toInstant().toEpochMilli(), fri)

        // Wed only at 09:00 (already passed today) -> next Wednesday 2026-06-17 09:00
        val nextWed = PhoneAlarmSources.nextRing(PhoneClockTime(9, 0), listOf("wed"), now, utc)
        assertEquals(ZonedDateTime.of(2026, 6, 17, 9, 0, 0, 0, utc).toInstant().toEpochMilli(), nextWed)

        // Wed only at 10:30 (still ahead today) -> today 2026-06-10 10:30
        val sameWed = PhoneAlarmSources.nextRing(PhoneClockTime(10, 30), listOf("wed"), now, utc)
        assertEquals(ZonedDateTime.of(2026, 6, 10, 10, 30, 0, 0, utc).toInstant().toEpochMilli(), sameWed)
    }

    @Test
    fun timerBoundsEnforcedByPhoneChangeParser() {
        fun timerJson(seconds: Int) = buildJsonObject {
            put("id", "ch_timer_$seconds")
            put("kind", "set_timer")
            put("fields", buildJsonObject { put("seconds", seconds) })
        }
        assertNull(PhoneChange.fromJson(timerJson(4)))
        assertNotNull(PhoneChange.fromJson(timerJson(5)))
        assertNotNull(PhoneChange.fromJson(timerJson(86_400)))
        assertNull(PhoneChange.fromJson(timerJson(86_401)))
    }

    @Test
    fun alarmRecordWireSerialization() {
        val firesAt = ZonedDateTime.of(2026, 6, 11, 6, 30, 0, 0, utc).toInstant().toEpochMilli()
        val record = PhoneAlarmRecord(
            id = "a1",
            kind = "alarm",
            label = "Wake up",
            firesAtMs = firesAt,
            hour = 6,
            minute = 30,
            repeats = listOf("mon", "wed", "fri"),
            state = PhoneAlarmRecord.STATE_SCHEDULED,
        )
        val wire = record.toWireJson(utc)
        assertEquals("a1", wire.string("id"))
        assertEquals("alarm", wire.string("kind"))
        assertEquals("Wake up", wire.string("label"))
        assertEquals("2026-06-11T06:30:00Z", wire.string("fires_at"))
        assertEquals("scheduled", wire.string("state"))
        assertEquals(listOf("mon", "wed", "fri"), (wire["repeats"] as JsonArray).map { (it as JsonPrimitive).content })
    }

    @Test
    fun engineAutoAddsAlarmWithUndoAndTimerWithoutUndoAndAlwaysAsksOnCancel() = runTest {
        val nowMs = ZonedDateTime.of(2026, 6, 10, 12, 0, 0, 0, utc).toInstant().toEpochMilli()
        val fakeAlarms = FakeAlarmSource()
        val harness = PhoneSyncTestHarness(
            preferences = PhoneSyncPreferences(
                destination = PhoneSyncDestination("d1", "default", "host.local"),
                alarms = true,
                autoAdd = true,
            ),
            alarmSource = fakeAlarms,
            nowMs = nowMs,
        )
        harness.enqueueChanges(
            buildJsonObject {
                put("id", "ch_alarm")
                put("kind", "set_alarm")
                put("auto", true)
                put("fields", buildJsonObject {
                    put("at", "2026-06-10T13:00:00Z")
                    put("label", "Standup")
                })
            },
            buildJsonObject {
                put("id", "ch_set")
                put("kind", "set_timer")
                put("auto", true)
                put("fields", buildJsonObject {
                    put("seconds", 300)
                    put("label", "Tea")
                })
            },
            buildJsonObject {
                put("id", "ch_cancel")
                put("kind", "cancel_alarm")
                put("auto", true)
                put("target", buildJsonObject { put("alarm_id", "al_1") })
            },
            buildJsonObject {
                put("id", "ch_past")
                put("kind", "set_alarm")
                put("auto", true)
                put("fields", buildJsonObject { put("at", "2026-06-10T11:00:00Z") })
            },
        )

        val outcome = harness.engine.sync()
        assertEquals(PhoneSyncOutcome.Synced, outcome)

        // set_alarm scheduled as Conduit alarm; set_timer delegated to system Clock (not in scheduled records)
        assertEquals(1, fakeAlarms.scheduled.size)
        assertEquals(listOf(300 to "Tea"), fakeAlarms.startedTimers)
        val timerBanner = harness.engine.autoAdded.value
        assertNotNull(timerBanner)
        assertTrue(timerBanner!!.isTimer)
        assertFalse(timerBanner.canUndo)
        assertTrue(harness.exchangedRequests.size >= 2)
        val reported = (harness.exchangedRequests[1]["results"] as JsonArray)
            .associateBy { (it as JsonObject).string("id")!! }
        assertEquals("applied", (reported["ch_alarm"] as JsonObject).string("outcome"))
        assertNotNull((reported["ch_alarm"] as JsonObject).string("item_id"))
        val timerResult = reported["ch_set"] as JsonObject
        assertEquals("applied", timerResult.string("outcome"))
        assertNull(timerResult.string("item_id"))
        assertEquals(AndroidPhoneAlarmSource.SYSTEM_TIMER_APPLIED_NOTE, timerResult.string("note"))
        assertEquals("failed", (reported["ch_past"] as JsonObject).string("outcome"))
        assertTrue(harness.engine.state.value.unreported.isEmpty())

        // cancel_alarm NEVER auto-applies even when auto=true & autoAdd=true
        assertEquals(1, harness.engine.prompts.value.size)
        assertEquals("ch_cancel", harness.engine.prompts.value.single().id)

        // Undo on a system timer banner only dismisses (never attempts cancel(""))
        harness.engine.undo(timerBanner)
        assertNull(harness.engine.autoAdded.value)
        assertEquals(1, fakeAlarms.scheduled.size)

        // Undo on a Conduit alarm cancels it
        val alarmId = fakeAlarms.scheduled.keys.single()
        harness.engine.undo(PhoneAutoAdded("ch_alarm", alarmId, "Standup", isEvent = false, isAlarm = true))
        assertTrue(fakeAlarms.scheduled.isEmpty())
    }

    @Test
    fun engineDefersAutoTimerWhileBackgroundedUntilForeground() = runTest {
        val fakeAlarms = FakeAlarmSource(canLaunchSystemTimer = false)
        val harness = PhoneSyncTestHarness(
            PhoneSyncPreferences(PhoneSyncDestination("d1", "default", "host.local"), alarms = true, autoAdd = true),
            alarmSource = fakeAlarms,
        )
        harness.enqueueChanges(buildJsonObject {
            put("id", "ch_bg_timer"); put("kind", "set_timer"); put("auto", true)
            put("fields", buildJsonObject { put("seconds", 300) })
        })

        assertEquals(PhoneSyncOutcome.Synced, harness.engine.sync())
        assertTrue(fakeAlarms.startedTimers.isEmpty())
        assertEquals(listOf("ch_bg_timer"), harness.engine.prompts.value.map { it.id })

        fakeAlarms.canLaunchSystemTimer = true
        assertEquals(PhoneSyncOutcome.Synced, harness.engine.sync())
        assertEquals(listOf(300 to null), fakeAlarms.startedTimers)
        assertTrue(harness.engine.prompts.value.isEmpty())
    }

    @Test
    fun engineSurfacesTimerFailuresToHermesAndOverlayAcrossSync() = runTest {
        val fakeAlarms = FakeAlarmSource(timerFailure = PhoneAlarmError.NoClockApp())
        val harness = PhoneSyncTestHarness(
            PhoneSyncPreferences(PhoneSyncDestination("d1", "default", "host.local"), alarms = true, autoAdd = false),
            alarmSource = fakeAlarms,
        )
        harness.enqueueChanges(buildJsonObject {
            put("id", "ch_fail_timer"); put("kind", "set_timer")
            put("fields", buildJsonObject { put("seconds", 300); put("label", "Pasta") })
        })

        assertEquals(PhoneSyncOutcome.Synced, harness.engine.sync())
        harness.engine.answer(harness.engine.prompts.value.single(), approve = true)

        val error = harness.engine.changeError.value!!
        assertEquals("ch_fail_timer", error.id)
        assertTrue(error.message.contains("Clock"))

        // Follow-up sync delivers FAILED to Hermes and keeps the overlay error visible to the user.
        assertEquals(PhoneSyncOutcome.Synced, harness.engine.sync())
        assertEquals(error, harness.engine.changeError.value)
        val reported = (harness.exchangedRequests.last()["results"] as JsonArray).single() as JsonObject
        assertEquals("failed", reported.string("outcome"))
        assertEquals(error.message, reported.string("note"))
    }

    @Test
    fun rescheduleRecordsRecomputesFutureRepeatingAlarmOnTimezoneChange() {
        val nowMs = ZonedDateTime.of(2026, 6, 10, 12, 0, 0, 0, ZoneId.of("UTC")).toInstant().toEpochMilli()
        val utc07 = ZonedDateTime.of(2026, 6, 11, 7, 0, 0, 0, ZoneId.of("UTC")).toInstant().toEpochMilli()
        val oneShotFuture = ZonedDateTime.of(2026, 6, 10, 15, 0, 0, 0, ZoneId.of("UTC")).toInstant().toEpochMilli()
        val oneShotPast = ZonedDateTime.of(2026, 6, 10, 11, 0, 0, 0, ZoneId.of("UTC")).toInstant().toEpochMilli()

        val repeating = PhoneAlarmRecord(
            id = "rep_1", kind = "alarm", label = "Wake", firesAtMs = utc07,
            repeats = listOf("mon", "tue", "wed", "thu", "fri", "sat", "sun"),
            hour = 7, minute = 0,
        )
        val futureOneShot = PhoneAlarmRecord(id = "one_future", kind = "timer", label = "Tea", firesAtMs = oneShotFuture)
        val pastOneShot = PhoneAlarmRecord(id = "one_past", kind = "timer", label = "Done", firesAtMs = oneShotPast)

        // Move timezone from UTC to America/Los_Angeles (UTC-7 in June): 12:00 UTC is 05:00 PDT,
        // so the next 07:00 PDT is 2026-06-10 07:00 PDT (14:00 UTC), not 2026-06-11 07:00 UTC.
        val la = ZoneId.of("America/Los_Angeles")
        val kept = AndroidPhoneAlarmSource.rescheduleRecords(listOf(repeating, futureOneShot, pastOneShot), nowMs, la)
        assertEquals(listOf("rep_1", "one_future"), kept.map { it.id })
        val expectedLa07 = ZonedDateTime.of(2026, 6, 10, 7, 0, 0, 0, la).toInstant().toEpochMilli()
        assertEquals(expectedLa07, kept.first { it.id == "rep_1" }.firesAtMs)
        assertEquals(oneShotFuture, kept.first { it.id == "one_future" }.firesAtMs)
    }

    @Test
    fun turnOffDuringInFlightKeyExchangeDoesNotPersistKey() = runTest {
        val keyGate = CompletableDeferred<Unit>()
        val keyEntered = CompletableDeferred<Unit>()
        val harness = PhoneSyncTestHarness(
            preferences = PhoneSyncPreferences(
                destination = PhoneSyncDestination("dash1", "default", "hermes.example"),
                alarms = true,
            ),
            beforeKeyReply = {
                keyEntered.complete(Unit)
                keyGate.await()
            },
        )
        val syncJob = async { harness.engine.sync() }
        keyEntered.await()
        val offJob = async { harness.engine.turnOff(deleteFromHost = false) }
        testScheduler.runCurrent()
        keyGate.complete(Unit)

        assertEquals(PhoneSyncOutcome.Off, syncJob.await())
        offJob.await()
        assertNull(harness.keyStore.load())
        assertNull(harness.engine.state.value.destination)
    }

    @Test
    fun clearForForgottenDashboardWipesKeyPrefsStateAndRotatesDeviceId() = runTest {
        val harness = PhoneSyncTestHarness(
            preferences = PhoneSyncPreferences(
                destination = PhoneSyncDestination("dash1", "default", "hermes.example"),
                alarms = true,
                status = true,
            ),
        )
        assertEquals(PhoneSyncOutcome.Synced, harness.engine.sync())
        val originalDeviceId = harness.engine.state.value.deviceId
        assertNotNull(harness.keyStore.load())
        assertTrue(harness.engine.preferences.value.isOn)

        harness.engine.forgetLocal()

        assertNull(harness.keyStore.load())
        assertFalse(harness.engine.preferences.value.isOn)
        assertNull(harness.engine.preferences.value.destination)
        assertNull(harness.engine.state.value.destination)
        assertTrue(harness.engine.state.value.deviceId != originalDeviceId)
    }
}

internal class FakeAlarmSource(
    override var authorized: Boolean = true,
    override var canLaunchSystemTimer: Boolean = true,
    var timerFailure: Throwable? = null,
) : PhoneAlarmSource {
    override val isSupported: Boolean = true
    val scheduled = linkedMapOf<String, PhoneAlarmRecord>()
    val startedTimers = mutableListOf<Pair<Int, String?>>()
    private var counter = 0

    override fun alarms(nowMillis: Long, zone: ZoneId): List<JsonObject> =
        scheduled.values.map { it.toWireJson(zone) }

    override suspend fun apply(change: PhoneChange, nowMillis: Long): PhoneAlarmApplyResult {
        if (!authorized) throw PhoneAlarmError.Denied()
        return when (change.kind) {
            PhoneChange.Kind.SET_TIMER -> {
                val seconds = change.fields.seconds?.takeIf { it in 5..86_400 } ?: throw PhoneAlarmError.NotFound()
                if (!canLaunchSystemTimer) throw PhoneAlarmError.NotOnScreen()
                timerFailure?.let { throw it }
                startedTimers += seconds to change.fields.label
                PhoneAlarmApplyResult(itemId = null, note = AndroidPhoneAlarmSource.SYSTEM_TIMER_APPLIED_NOTE)
            }
            PhoneChange.Kind.SET_ALARM -> {
                val at = change.fields.atMillis
                if (at != null) {
                    if (at <= nowMillis) throw PhoneAlarmError.Past()
                    val id = "al_${++counter}"
                    scheduled[id] = PhoneAlarmRecord(id, "alarm", change.fields.label, at)
                    PhoneAlarmApplyResult(itemId = id)
                } else {
                    val time = change.fields.time ?: throw PhoneAlarmError.NotFound()
                    val next = PhoneAlarmSources.nextRing(time, change.fields.repeats, nowMillis, ZoneId.of("UTC"))
                        ?: throw PhoneAlarmError.NotFound()
                    val id = "al_${++counter}"
                    scheduled[id] = PhoneAlarmRecord(id, "alarm", change.fields.label, next, time.hour, time.minute, change.fields.repeats)
                    PhoneAlarmApplyResult(itemId = id)
                }
            }
            PhoneChange.Kind.CANCEL_ALARM -> {
                val id = change.alarmId ?: throw PhoneAlarmError.NotFound()
                cancel(id)
                PhoneAlarmApplyResult(itemId = id)
            }
            else -> throw PhoneAlarmError.NotFound()
        }
    }

    override fun cancel(id: String) {
        if (scheduled.remove(id) == null) throw PhoneAlarmError.NotFound()
    }
}

internal class PhoneServiceKeyStore : SealedKeyStore {
    private var key: SealingScheme.SessionKey? = null
    override fun load(): SealingScheme.SessionKey? = key
    override fun save(key: SealingScheme.SessionKey): Boolean { this.key = key; return true }
    override fun clear() { key = null }
}

internal class FakeContactsSource(
    override var access: PhoneContactsAccess = PhoneContactsAccess.FULL,
) : PhoneContactsSource {
    val store = linkedMapOf<String, PhonePerson>()
    var nextId = 1

    override suspend fun read(identifiers: List<String>): Map<String, PhoneContactRead> =
        identifiers.associateWith { id ->
            store[id]?.let { PhoneContactRead.Person(it) } ?: PhoneContactRead.Problem(PhonePersonProblem.NOT_FOUND)
        }

    override suspend fun identifiers(forIds: Set<String>): Map<String, String> =
        store.entries.filter { PhonePerson.idForContact(it.key) in forIds }
            .associate { PhonePerson.idForContact(it.key) to it.key }

    override suspend fun applyChange(change: PhoneChange, contactId: String?): String {
        if (!access.canWrite) throw PhoneContactChangeError.NoAccess()
        return when (change.kind) {
            PhoneChange.Kind.ADD_CONTACT -> {
                val edit = change.fields.contact ?: throw PhoneContactChangeError.NotFound()
                val key = "cid_${nextId++}"
                val name = listOfNotNull(edit.givenName, edit.familyName).joinToString(" ").ifEmpty { edit.organization.orEmpty() }
                store[key] = PhonePerson(
                    id = PhonePerson.idForContact(key),
                    name = name,
                    nickname = edit.nickname,
                    organization = edit.organization,
                    phones = edit.phones.orEmpty(),
                    emails = edit.emails.orEmpty(),
                    birthday = edit.birthday,
                    contactId = key,
                )
                key
            }
            PhoneChange.Kind.UPDATE_CONTACT -> {
                val key = contactId ?: throw PhoneContactChangeError.NotFound()
                val existing = store[key] ?: throw PhoneContactChangeError.NotFound()
                val edit = change.fields.contact ?: throw PhoneContactChangeError.NotFound()
                val updatedName = listOfNotNull(edit.givenName, edit.familyName).joinToString(" ").ifEmpty { existing.name }
                store[key] = existing.copy(
                    name = updatedName,
                    nickname = edit.nickname ?: existing.nickname,
                    organization = edit.organization ?: existing.organization,
                    phones = edit.phones ?: existing.phones,
                    emails = edit.emails ?: existing.emails,
                    birthday = edit.birthday ?: existing.birthday,
                )
                key
            }
            PhoneChange.Kind.DELETE_CONTACT -> {
                val key = contactId ?: throw PhoneContactChangeError.NotFound()
                if (store.remove(key) == null) throw PhoneContactChangeError.NotFound()
                key
            }
            else -> throw PhoneContactChangeError.NotFound()
        }
    }
}

internal class FakeShortcutRunner(override var canRun: Boolean = true) : PhoneShortcutRunning {
    var handler: suspend (PhoneShortcut, String?) -> String? = { _, _ -> "ok" }
    val calls = mutableListOf<Pair<PhoneShortcut, String?>>()

    override suspend fun run(shortcut: PhoneShortcut, input: String?): String? {
        calls += shortcut to input
        return handler(shortcut, input)
    }
}

internal class PhoneSyncTestHarness(
    preferences: PhoneSyncPreferences,
    alarmSource: PhoneAlarmSource = FakeAlarmSource(),
    contactsSource: PhoneContactsSource = FakeContactsSource(),
    shortcutRunner: PhoneShortcutRunning = FakeShortcutRunner(),
    initialPeople: List<PhonePerson> = emptyList(),
    focusProvider: () -> PhoneFocusSnapshot? = { null },
    statusProvider: suspend (Long) -> JsonObject = { now ->
        buildJsonObject {
            put("at", PhoneDates.format(now, ZoneId.of("UTC")))
            put("battery", 0.85)
            put("charging", false)
            put("low_power", false)
            put("carplay", false)
            put("audio_route", "speaker")
            put("network", "wifi")
            put("activity", "unknown")
        }
    },
    var nowMs: Long = 1_750_000_000_000L,
    private val beforeKeyReply: (suspend () -> Unit)? = null,
) {
    private val hostKeys = PhoneCrypto.scheme.newDeviceKeys()
    private var agreed: SealingScheme.SessionKey? = null
    private val queuedChanges = mutableListOf<JsonObject>()
    val keyStore = PhoneServiceKeyStore()
    val ingestedBatches = mutableListOf<JsonObject>()
    val exchangedRequests = mutableListOf<JsonObject>()

    fun enqueueChanges(vararg changes: JsonObject) {
        queuedChanges += changes
    }

    private val host = HostCall { method, path, _, body ->
        when {
            method == "GET" && path.endsWith("/status") -> buildJsonObject {
                put("generation", "gen1")
                agreed?.let { k ->
                    put("device", buildJsonObject {
                        put("kid", k.kid)
                        put("pending", queuedChanges.size)
                    })
                }
            }
            method == "POST" && path.endsWith("/key") -> {
                beforeKeyReply?.invoke()
                val deviceId = body!!.string("device_id")!!
                val devicePub = app.conduit.android.push.NotificationE2E.base64UrlDecoded(body.string("public_key")!!)!!
                val kid = PhoneCrypto.scheme.keyId(devicePub, hostKeys.publicKey)
                val shared = com.google.crypto.tink.subtle.X25519.computeSharedSecret(hostKeys.privateKey, devicePub)
                fun derive(purpose: String): ByteArray {
                    val info = purpose.toByteArray() + "\n$deviceId\n".toByteArray() + devicePub + hostKeys.publicKey
                    return com.google.crypto.tink.subtle.Hkdf.computeHkdf("HmacSha256", shared, "conduit-phone-v1".toByteArray(), info, 32)
                }
                agreed = SealingScheme.SessionKey(
                    kid = kid,
                    key = derive("conduit-phone-v1 ingest device-to-host"),
                    deviceId = deviceId,
                    extras = mapOf(
                        PhoneCrypto.EXCHANGE_REQUEST_KEY to derive("conduit-phone-v1 exchange device-to-host"),
                        PhoneCrypto.EXCHANGE_ANSWER_KEY to derive("conduit-phone-v1 exchange host-to-device"),
                    ),
                )
                buildJsonObject {
                    put("host_public_key", app.conduit.android.push.NotificationE2E.base64Url(hostKeys.publicKey))
                    put("kid", kid)
                    put("generation", "gen1")
                }
            }
            method == "POST" && path.endsWith("/ingest") -> {
                val key = agreed!!
                val opened = PhoneCrypto.scheme.open(body!!, key)!!
                ingestedBatches += kotlinx.serialization.json.Json.parseToJsonElement(String(opened)) as JsonObject
                buildJsonObject { put("pending", queuedChanges.size) }
            }
            method == "POST" && path.endsWith("/exchange") -> {
                val key = agreed!!
                val callId = body!!.string("call_id")!!
                val op = body.string("op")!!
                val reqAad = PhoneCrypto.exchangeAad("request", op, key.kid, key.deviceId, callId)
                val reqBytes = SealingScheme.openSealed(body, key.extras[PhoneCrypto.EXCHANGE_REQUEST_KEY]!!, reqAad)!!
                val reqObj = kotlinx.serialization.json.Json.parseToJsonElement(String(reqBytes)) as JsonObject
                exchangedRequests += reqObj
                val settledIds = (reqObj["results"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonObject)?.string("id") }.orEmpty().toSet()
                queuedChanges.removeAll { it.string("id") in settledIds }
                val replyPlain = buildJsonObject {
                    put("call_id", callId)
                    put("changes", buildJsonArray { queuedChanges.forEach(::add) })
                }.toString().toByteArray()
                val ansAad = PhoneCrypto.exchangeAad("answer", op, key.kid, key.deviceId, callId)
                val sealed = com.google.crypto.tink.subtle.ChaCha20Poly1305(key.extras[PhoneCrypto.EXCHANGE_ANSWER_KEY]!!)
                    .encrypt(replyPlain, ansAad)
                buildJsonObject {
                    put("nonce", app.conduit.android.push.NotificationE2E.base64Url(sealed.copyOfRange(0, 12)))
                    put("ct", app.conduit.android.push.NotificationE2E.base64Url(sealed.copyOfRange(12, sealed.size)))
                }
            }
            method == "POST" && path.endsWith("/wipe") -> buildJsonObject { put("ok", true) }
            else -> error("Unexpected request: $method $path")
        }
    }

    private val emptyCalendar = object : PhoneCalendarSource {
        override val eventAccess: PhoneCalendarAccess = PhoneCalendarAccess.OFF
        override val remindersAuthorized: Boolean = false
        override fun calendars(eventsReadable: Boolean, reminders: Boolean): List<JsonObject> = emptyList()
        override suspend fun events(fromMillis: Long, toMillis: Long, hidden: Set<String>, details: Boolean, emails: Boolean, limit: Int): List<JsonObject> = emptyList()
        override suspend fun reminders(hidden: Set<String>, details: Boolean, completedSinceMillis: Long, limit: Int): List<JsonObject> = emptyList()
        override suspend fun apply(change: PhoneChange, window: LongRange): String? = null
        override suspend fun removeAdded(itemId: String, isEvent: Boolean, window: LongRange) {}
        override fun calendarTitle(id: String?, forEvents: Boolean): String? = null
        override fun nativeCalendarId(forShared: String): String? = null
        override fun startObservingChanges(handler: () -> Unit) {}
        override fun stopObservingChanges() {}
    }

    val engine = PhoneSyncEngine(
        keys = keyStore,
        host = host,
        calendarSource = emptyCalendar,
        deviceName = { "Pixel Test" },
        initialPreferences = preferences,
        now = { nowMs },
        zone = { ZoneId.of("UTC") },
        statusSource = object : PhoneStatusSource {
            override suspend fun snapshot(nowMillis: Long): JsonObject = statusProvider(nowMillis)
        },
        alarmSource = alarmSource,
        contactsSource = contactsSource,
        shortcutRunner = shortcutRunner,
        focusProvider = focusProvider,
        initialPeople = initialPeople,
    )
}
