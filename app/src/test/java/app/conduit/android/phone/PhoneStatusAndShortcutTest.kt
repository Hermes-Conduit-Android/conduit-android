package app.conduit.android.phone

import app.conduit.android.calls.CallPlan
import app.conduit.android.location.bool
import app.conduit.android.location.string
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

class PhoneStatusAndShortcutTest {

    @Test
    fun comparableStatusBucketsAboveTwentyPercentAndKeepsExactBelow() {
        val high1 = buildJsonObject {
            put("at", "2026-06-10T10:00:00Z")
            put("battery", 0.84)
            put("network", "wifi")
        }
        val high2 = buildJsonObject {
            put("at", "2026-06-10T10:05:00Z")
            put("battery", 0.81)
            put("network", "wifi")
        }
        val c1 = PhoneSyncEngine.comparableStatus(high1)
        val c2 = PhoneSyncEngine.comparableStatus(high2)
        assertNull(c1["at"])
        assertEquals(0.80, (c1["battery"] as JsonPrimitive).double, 0.0001)
        assertEquals(c1, c2)

        val low1 = buildJsonObject { put("battery", 0.19) }
        val low2 = buildJsonObject { put("battery", 0.18) }
        assertEquals(0.19, (PhoneSyncEngine.comparableStatus(low1)["battery"] as JsonPrimitive).double, 0.0001)
        assertEquals(0.18, (PhoneSyncEngine.comparableStatus(low2)["battery"] as JsonPrimitive).double, 0.0001)
    }

    @Test
    fun focusSnapshotWireJsonAndCallHoldingPlan() {
        val snap = PhoneFocusSnapshot(active = true, label = "Deep Work".repeat(10), holdCalls = true, atMillis = 1_750_000_000_000L)
        val wire = snap.toWireJson()
        assertEquals(true, wire.bool("active"))
        assertEquals(true, wire.bool("hold_calls"))
        assertEquals(40, wire.string("label")?.length)
        assertNotNull(wire.string("at"))

        // DND active + manual holdCalls=true => holds calls; DND off & manual off => does not hold
        val combinedDnd = PhoneFocusStore.combine(dndActive = true, manual = null, nowMs = 1_000L)
        assertTrue(combinedDnd.active)
        assertEquals("Do Not Disturb", combinedDnd.label)
        assertFalse(combinedDnd.holdCalls)

        val combinedHold = PhoneFocusStore.combine(
            dndActive = false,
            manual = PhoneFocusSnapshot(active = true, label = "Meeting", holdCalls = true, atMillis = 900L),
            nowMs = 1_000L,
        )
        assertTrue(combinedHold.active)
        assertTrue(combinedHold.holdCalls)
        assertEquals("Meeting", combinedHold.label)

        // Turning manual Focus off with a saved label keeps active=false and holdCalls=false when DND is off
        val manualOff = PhoneFocusStore.combine(
            dndActive = false,
            manual = PhoneFocusSnapshot(active = false, label = "Work", holdCalls = true, atMillis = 900L),
            nowMs = 1_000L,
        )
        assertFalse(manualOff.active)
        assertFalse(manualOff.holdCalls)
        assertNull(manualOff.label)

        // When DND turns on while holdCalls preference is enabled, DND activates call holding with DND label
        val dndWithHold = PhoneFocusStore.combine(
            dndActive = true,
            manual = PhoneFocusSnapshot(active = false, label = "Work", holdCalls = true, atMillis = 900L),
            nowMs = 1_000L,
        )
        assertTrue(dndWithHold.active)
        assertTrue(dndWithHold.holdCalls)
        assertEquals("Do Not Disturb", dndWithHold.label)

        // CallPlan suppresses ringing when holdCalls is true
        assertEquals(
            CallPlan.Busy,
            CallPlan.plan(sentAtMillis = 1_000L, nowMillis = 2_000L, ringsLikeCall = true, inCall = false, holdCalls = true),
        )
        assertEquals(
            CallPlan.Ring,
            CallPlan.plan(sentAtMillis = 1_000L, nowMillis = 2_000L, ringsLikeCall = true, inCall = false, holdCalls = false),
        )
    }

    @Test
    fun changeResultJsonEnforcesSixteenKilobyteBudgetAcrossResults() {
        val bigA = "a".repeat(3_500)
        val bigB = "b".repeat(3_500)
        val bigC = "c".repeat(3_500)
        val bigD = "d".repeat(3_500)
        val bigE = "e".repeat(3_500) // pushes total over 16,000 bytes
        val encoded = PhoneChangeResult.toWireJsonArray(
            listOf(
                PhoneChangeResult("1", PhoneChangeResult.Outcome.APPLIED, result = bigA),
                PhoneChangeResult("2", PhoneChangeResult.Outcome.APPLIED, result = bigB),
                PhoneChangeResult("3", PhoneChangeResult.Outcome.APPLIED, result = bigC),
                PhoneChangeResult("4", PhoneChangeResult.Outcome.APPLIED, result = bigD),
                PhoneChangeResult("5", PhoneChangeResult.Outcome.APPLIED, result = bigE),
            ),
        )
        val lengths = encoded.map { (it as kotlinx.serialization.json.JsonObject).string("result")?.length ?: 0 }
        assertEquals(listOf(3_500, 3_500, 3_500, 3_500, 2_000), lengths)
        assertEquals(16_000, lengths.sum())

        // Control chars stripped and escaped chars counted properly
        val escaped = PhoneChangeResult.toWireJsonArray(
            listOf(PhoneChangeResult("x", PhoneChangeResult.Outcome.APPLIED, result = "hi\u0001\n\"ok\"")),
        )
        assertEquals("hi\n\"ok\"", (escaped[0] as kotlinx.serialization.json.JsonObject).string("result"))
    }

    @Test
    fun shortcutCallbackParsingAndTemplateResolution() = runTest {
        val parsedDone = AndroidShortcutRunner.parseCallback("conduit://shortcut-result/done?token=abc123&result=Hello%20World")
        assertNotNull(parsedDone)
        assertEquals("abc123", parsedDone?.token)
        assertEquals(AndroidShortcutRunner.CallbackStatus.DONE, parsedDone?.status)
        assertEquals("Hello World", parsedDone?.result)

        // Lenient parsing handles raw spaces from automation apps like Tasker/MacroDroid
        val parsedSpaces = AndroidShortcutRunner.parseCallback("conduit://shortcut-result/done?token=abc123&result=Hello World")
        assertEquals("Hello World", parsedSpaces?.result)

        // Disallowed URI schemes are rejected in PhoneShortcut.create
        assertNull(PhoneShortcut.create("Bad1", targetType = PhoneShortcutTargetType.APP_URI, targetValue = "conduit://connect?x=1"))
        assertNull(PhoneShortcut.create("Bad2", targetType = PhoneShortcutTargetType.APP_URI, targetValue = "file:///etc/passwd"))
        assertNull(PhoneShortcut.create("Bad3", targetType = PhoneShortcutTargetType.APP_URI, targetValue = "{input}://test"))
        assertNotNull(PhoneShortcut.create("Good", targetType = PhoneShortcutTargetType.APP_URI, targetValue = "tasker://run?x={input}"))

        val parsedCancel = AndroidShortcutRunner.parseCallback("conduit://shortcut-result/cancelled?token=t1")
        assertEquals(AndroidShortcutRunner.CallbackStatus.CANCELLED, parsedCancel?.status)

        val parsedFail = AndroidShortcutRunner.parseCallback("conduit://shortcut-result/failed?token=t2&errorMessage=Boom")
        assertEquals(AndroidShortcutRunner.CallbackStatus.FAILED, parsedFail?.status)
        assertEquals("Boom", parsedFail?.errorMessage)

        assertNull(AndroidShortcutRunner.parseCallback("https://example.com/shortcut-result/done?token=t1"))
        assertNull(AndroidShortcutRunner.parseCallback("conduit://shortcut-result/done"))

        val launchedUrl = CompletableDeferred<String>()
        val runner = AndroidShortcutRunner(
            isForeground = { true },
            timeoutMs = 5_000L,
            launchUri = { uri, _ ->
                launchedUrl.complete(uri)
                true
            },
        )
        val shortcut = PhoneShortcut.create(
            name = "Lights",
            note = "Toggle desk lamp",
            targetType = PhoneShortcutTargetType.URI_CALLBACK,
            targetValue = "tasker://run?arg={input}&ok={callback_done}",
            expectsCallback = true,
        )!!
        val job = async { runner.run(shortcut, "dim 30%") }
        val url = launchedUrl.await()
        assertTrue(url.contains("arg=dim%2030%25"))
        val token = Regex("token%3D([0-9a-f]+)").find(url)?.groupValues?.get(1)
        assertNotNull(token)
        assertTrue(runner.handleCallback("conduit://shortcut-result/done?token=$token&result=Dimmed"))
        assertEquals("Dimmed", job.await())
    }

    @Test
    fun shortcutAskerInvalidatesResultAfterTurnOffAndNotOnScreenLeavesUnanswered() = runTest {
        val shortcut = PhoneShortcut.create(
            name = "Morning Brief",
            targetType = PhoneShortcutTargetType.APP_URI,
            targetValue = "example://brief",
        )!!
        val gate = CompletableDeferred<String?>()
        val fakeRunner = FakeShortcutRunner(canRun = false)
        val harness = PhoneSyncTestHarness(
            preferences = PhoneSyncPreferences(
                destination = PhoneSyncDestination("d1", "default", "host.local"),
                shortcuts = true,
                shortcutsAuto = true,
                shortcutList = listOf(shortcut),
            ),
            shortcutRunner = fakeRunner,
        )

        // When not on screen, auto-run does NOT fire — stays on card
        harness.enqueueChanges(
            buildJsonObject {
                put("id", "ch_sc_1")
                put("kind", "run_shortcut")
                put("auto", true)
                put("fields", buildJsonObject { put("shortcut", "morning brief"); put("input", "today") })
            },
        )
        harness.engine.sync()
        assertEquals(1, harness.engine.prompts.value.size)
        assertTrue(fakeRunner.calls.isEmpty())

        // Answering while still NotOnScreen leaves change unanswered so card returns next exchange
        fakeRunner.handler = { _, _ -> throw PhoneShortcutError.NotOnScreen() }
        harness.engine.answer(harness.engine.prompts.value.single(), approve = true)
        assertNull(harness.engine.state.value.answered["ch_sc_1"])

        // Unlisted shortcut is immediately refused during exchange without showing a confirmation card
        harness.enqueueChanges(
            buildJsonObject {
                put("id", "ch_sc_unlisted")
                put("kind", "run_shortcut")
                put("fields", buildJsonObject { put("shortcut", "Not Listed") })
            },
        )
        harness.engine.sync()
        // ch_sc_1 returned to prompts (unanswered after NotOnScreen), while ch_sc_unlisted got no card and failed immediately
        assertEquals(listOf("ch_sc_1"), harness.engine.prompts.value.map { it.id })
        val lastExchange = harness.exchangedRequests.last()["results"] as kotlinx.serialization.json.JsonArray
        assertEquals("failed", (lastExchange.first() as kotlinx.serialization.json.JsonObject).string("outcome"))
        harness.engine.answer(harness.engine.prompts.value.single(), approve = false)

        // Turn off while a shortcut run is in flight -> ShortcutAsker discards its result
        fakeRunner.canRun = true
        fakeRunner.handler = { _, _ -> gate.await() }
        harness.enqueueChanges(
            buildJsonObject {
                put("id", "ch_sc_inflight")
                put("kind", "run_shortcut")
                put("fields", buildJsonObject { put("shortcut", "Morning Brief") })
            },
        )
        harness.engine.sync()
        val inflightPrompt = harness.engine.prompts.value.single()
        val runJob = async { harness.engine.answer(inflightPrompt, approve = true) }
        testScheduler.runCurrent()
        harness.engine.turnOff(deleteFromHost = false)
        gate.complete("late secret output")
        runJob.await()
        assertNull(harness.engine.state.value.answered["ch_sc_inflight"])
        assertTrue(harness.engine.state.value.unreported.isEmpty())
    }

    @Test
    fun phoneCryptoExchangeRoundTripAndTamperedAadRejected() {
        val device = PhoneCrypto.scheme.newDeviceKeys()
        val host = PhoneCrypto.scheme.newDeviceKeys()
        val kid = PhoneCrypto.scheme.keyId(device.publicKey, host.publicKey)
        val deviceKey = PhoneCrypto.scheme.agree(
            device = device,
            deviceId = "dev1",
            hostPublicKey = app.conduit.android.push.NotificationE2E.base64Url(host.publicKey),
            kid = kid,
        )
        val env = PhoneCrypto.exchangeEnvelope(
            plaintext = """{"call_id":"c1","results":[]}""".toByteArray(),
            op = "changes",
            key = deviceKey,
            deviceId = "dev1",
            callId = "c1",
        )
        assertEquals("changes", env.string("op"))
        assertEquals("c1", env.string("call_id"))

        val reqAad = PhoneCrypto.exchangeAad("request", "changes", kid, "dev1", "c1")
        val opened = app.conduit.android.location.SealingScheme.openSealed(
            env,
            deviceKey.extras[PhoneCrypto.EXCHANGE_REQUEST_KEY]!!,
            reqAad,
        )
        assertEquals("""{"call_id":"c1","results":[]}""", opened?.let { String(it) })

        val badAad = PhoneCrypto.exchangeAad("request", "voice", kid, "dev1", "c1")
        assertNull(
            app.conduit.android.location.SealingScheme.openSealed(
                env,
                deviceKey.extras[PhoneCrypto.EXCHANGE_REQUEST_KEY]!!,
                badAad,
            ),
        )
    }

    @Test
    fun turnStatusFlagFollowsStatusAndFocusInSharingJson() {
        val off = PhoneSyncPreferences(turnStatus = true)
        assertFalse(off.effectiveTurnStatus)
        assertEquals(false, off.sharingJson().bool("turn_status"))

        val withStatus = PhoneSyncPreferences(status = true, turnStatus = true)
        assertTrue(withStatus.effectiveTurnStatus)
        assertEquals(true, withStatus.sharingJson().bool("turn_status"))

        val withFocus = PhoneSyncPreferences(focus = true, turnStatus = true)
        assertTrue(withFocus.effectiveTurnStatus)
        assertEquals(true, withFocus.sharingJson().bool("turn_status"))
    }

    @Test
    fun broadcastShortcutRejectsSelfPackageName() = runTest {
        var broadcastCalls = 0
        val runner = AndroidShortcutRunner(
            isForeground = { true },
            selfPackageName = "app.conduit.android",
            sendBroadcastIntent = { _, _, _ -> broadcastCalls += 1; true },
        )
        val selfTarget = PhoneShortcut.create(
            name = "Self",
            targetType = PhoneShortcutTargetType.BROADCAST_INTENT,
            targetValue = "app.conduit.android.phone.ACTION_FIRE",
            packageName = "APP.CONDUIT.ANDROID",
        )!!
        var threw = false
        try {
            runner.run(selfTarget, null)
        } catch (_: PhoneShortcutError.CouldNotOpen) {
            threw = true
        }
        assertTrue(threw)
        assertEquals(0, broadcastCalls)

        val externalTarget = PhoneShortcut.create(
            name = "Tasker",
            targetType = PhoneShortcutTargetType.BROADCAST_INTENT,
            targetValue = "net.dinglisch.android.tasker.ACTION_TASK",
            packageName = "net.dinglisch.android.taskerm",
        )!!
        assertNull(runner.run(externalTarget, "hello"))
        assertEquals(1, broadcastCalls)
    }

    @Test
    fun turnOffRethrowsCancellationException() = runTest {
        val harness = PhoneSyncTestHarness(
            preferences = PhoneSyncPreferences(
                destination = PhoneSyncDestination("dash1", "default", "hermes.example"),
                status = true,
            ),
        )
        var cancelled = false
        try {
            harness.engine.turnOff(deleteFromHost = true) {
                throw kotlinx.coroutines.CancellationException("cancelled")
            }
        } catch (_: kotlinx.coroutines.CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
    }
}
