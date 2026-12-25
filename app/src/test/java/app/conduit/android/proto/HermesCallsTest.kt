package app.conduit.android.proto

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HermesCallsTest {

    private fun obj(text: String) = Json.parseToJsonElement(text).jsonObject

    @Test
    fun `a call request reads its id kind title sessions and reason`() {
        val call = HermesCallRequest.parse(
            obj("""{"id":"watch_12345678","kind":"done","title":"  Check \"the\"\n server ","session_ids":[" a ","","b","c","d","e"],"reason":"x"}"""),
            "call.requested",
        )!!
        assertEquals("watch_12345678", call.id)
        assertEquals(HermesCallRequest.Kind.Done, call.kind)
        assertEquals("Check 'the' server", call.title)
        assertEquals(listOf("a", "b", "c", "d"), call.sessionIds)
        assertEquals("x", call.reason)
    }

    @Test
    fun `only call requested pushes are calls, and a dropped call object is still one`() {
        assertNull(HermesCallRequest.parse(obj("{}"), "reply.ready"))
        val bare = HermesCallRequest.parse(null, "call.requested")!!
        assertEquals("", bare.id)
        assertNull(bare.kind)
        assertEquals(emptyList<String>(), bare.sessionIds)
    }

    @Test
    fun `a scheduled run's call says so`() {
        assertTrue(HermesCallRequest.parse(obj("""{"scheduled":true}"""), "call.requested")!!.scheduled)
        assertFalse(HermesCallRequest.parse(obj("""{"scheduled":"yes"}"""), "call.requested")!!.scheduled)
    }

    @Test
    fun `an id that is not a plain token is dropped`() {
        assertEquals("", HermesCallRequest.parse(obj("""{"id":"short"}"""), "call.requested")!!.id)
        assertEquals("", HermesCallRequest.parse(obj("""{"id":"has space in it 123"}"""), "call.requested")!!.id)
    }

    @Test
    fun `titles and reasons are clipped`() {
        val long = "w".repeat(500)
        val call = HermesCallRequest.parse(obj("""{"title":"$long","reason":"$long"}"""), "call.requested")!!
        assertEquals(HermesCallRequest.MAX_TITLE, call.title!!.length)
        assertEquals(HermesCallRequest.MAX_REASON, call.reason!!.length)
        assertNull(HermesCallRequest.cleaned("   ", 10))
    }

    @Test
    fun `outcome sentences follow iOS`() {
        assertEquals("“Build” finished.", HermesCallCopy.outcome(HermesCallRequest.Kind.Done, "Build"))
        assertEquals("“Build” failed.", HermesCallCopy.outcome(HermesCallRequest.Kind.Failed, "Build"))
        assertEquals("Your job stopped before finishing.", HermesCallCopy.outcome(HermesCallRequest.Kind.Stopped, null))
        assertEquals("Your job ended.", HermesCallCopy.outcome(null, null))
        assertEquals("Hermes needs your OK.", HermesCallCopy.outcome(HermesCallRequest.Kind.Approval, "t"))
        assertEquals("Nova has a question for you.", HermesCallCopy.outcome(HermesCallRequest.Kind.Question, null, "Nova"))
        assertEquals("Missed call from Hermes", HermesCallCopy.missedCallTitle())
        assertEquals("Missed call from Nova", HermesCallCopy.missedCallTitle("Nova"))
    }

    @Test
    fun `settings read and write only what the host has`() {
        val minimal = HermesCallSettings.parse(obj("""{"enabled":true,"when_asked":false,"min_gap_s":60,"per_hour":3,"per_day":9}"""))!!
        assertTrue(minimal.enabled)
        assertFalse(minimal.whenAsked)
        assertNull(minimal.decides)
        val payload = minimal.payload()
        assertEquals(setOf("enabled", "when_asked", "min_gap_s", "per_hour", "per_day"), payload.keys)

        val full = HermesCallSettings.parse(
            obj("""{"enabled":true,"when_asked":true,"decides":true,"alerts":false,"quiet_at_screen":true,"min_gap_s":120,"per_hour":6,"per_day":20,"rules":"a\nb","avoid_places":["p1"],"avoid_unknown_place":true}"""),
        )!!
        assertEquals("a\nb", full.rules)
        assertEquals(listOf("p1"), full.avoidPlaces)
        assertEquals(11, full.payload().size)
    }

    @Test
    fun `settings without a required field are not settings`() {
        assertNull(HermesCallSettings.parse(obj("""{"enabled":true,"when_asked":true,"per_hour":1,"per_day":1}""")))
        assertNull(HermesCallSettings.parse(null))
    }

    @Test
    fun `avoid places are capped when saved`() {
        val many = HermesCallSettings(avoidPlaces = (1..30).map { "p$it" })
        assertEquals(HermesCallSettings.MAX_AVOID_PLACES, (many.payload()["avoid_places"] as kotlinx.serialization.json.JsonArray).size)
    }

    @Test
    fun `status reads bounds with fallbacks and says what calls wait on`() {
        val status = HermesCallsStatus.parse(
            obj("""{"ok":true,"paired":true,"settings":{"enabled":true,"when_asked":true,"min_gap_s":60,"per_hour":3,"per_day":9},"bounds":{"min_gap_s":{"min":10,"max":100},"per_hour":{"min":5,"max":2}},"rules_max":0,"watches":2}"""),
        )!!
        assertEquals(10..100, status.minGapBounds)
        assertEquals(HermesCallsStatus.DEFAULT_PER_HOUR, status.perHourBounds)
        assertEquals(HermesCallsStatus.DEFAULT_PER_DAY, status.perDayBounds)
        assertEquals(HermesCallsStatus.DEFAULT_RULES_MAX, status.rulesMax)
        assertEquals(2, status.watches)
        assertEquals(HermesCallAvailability.Available, status.availability())
        assertEquals(HermesCallAvailability.NotPaired, status.copy(paired = false).availability())
        assertEquals(HermesCallAvailability.CallsOff, status.copy(settings = status.settings.copy(enabled = false)).availability())
        assertEquals(HermesCallAvailability.WhenAskedOff, status.copy(settings = status.settings.copy(whenAsked = false)).availability())
        assertNull(HermesCallsStatus.parse(obj("""{"ok":false}""")))
    }

    @Test
    fun `calls can be turned on when the host paired this profile or this phone is Direct-paired`() {
        val status = HermesCallsStatus(paired = false, settings = HermesCallSettings())
        // Neither pairing: the gate stays shut (the note points at Notifications).
        assertFalse(status.canEnableCalls(directArmed = false))
        // Direct Connection pairing is app-local (no host file), but it is this
        // phone's pairing with the profile, so it opens the gate too.
        assertTrue(status.canEnableCalls(directArmed = true))
        // A relay pairing on the host opens it whatever this phone's transport.
        assertTrue(status.copy(paired = true).canEnableCalls(directArmed = false))
    }

    @Test
    fun `gap choices stay inside the bounds and keep the current one`() {
        assertEquals(listOf(60, 120, 300), HermesCallCopy.gapChoices(60..300, 120))
        assertEquals(listOf(60, 90, 120, 300), HermesCallCopy.gapChoices(60..300, 90))
        assertEquals("2 minutes", HermesCallCopy.gap(120))
        assertEquals("1 hour, 30 minutes", HermesCallCopy.gap(5400))
        assertEquals("1 minute, 1 second", HermesCallCopy.gap(61))
        assertEquals("30 seconds", HermesCallCopy.gap(30))
    }

    @Test
    fun `the call note is trimmed per line and held to its limit in code points`() {
        assertEquals("a\nb", HermesCallCopy.rules("  a  \n\n  b\n  "))
        assertNull(HermesCallCopy.limitRules("abc", 3))
        assertEquals("ab", HermesCallCopy.limitRules("abc", 2))
        // A surrogate pair is one character: never cut in half.
        assertEquals("a😀", HermesCallCopy.limitRules("a😀b", 2))
    }

    @Test
    fun `an outcome report says how long ago, not when`() {
        val call = HermesCallRequest("watch_12345678", HermesCallRequest.Kind.Done, "Build", listOf("s1"), "why")
        val report = HermesCallOutcomeReport.of(HermesCallOutcome.Declined, call, "fallback", "nova", atMillis = 1_000_000)!!
        val body = report.payload(nowMillis = 1_000_000 + 42_500)
        assertEquals("watch_12345678", (body["call_id"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("declined", (body["outcome"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("42", (body["age_s"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("done", (body["kind"] as kotlinx.serialization.json.JsonPrimitive).content)
        // A day-old word is held to the plugin's own limit, and a clock that ran back to zero.
        assertEquals(HermesCallOutcomeReport.MAX_AGE_SECONDS.toString(), (report.payload(Long.MAX_VALUE / 2)["age_s"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("0", (report.payload(0)["age_s"] as kotlinx.serialization.json.JsonPrimitive).content)
    }

    @Test
    fun `a call with no id has nothing to report, and no sessions falls back to the chat`() {
        assertNull(HermesCallOutcomeReport.of(HermesCallOutcome.Missed, HermesCallRequest("", null, null, emptyList()), "s", null, 0))
        val report = HermesCallOutcomeReport.of(HermesCallOutcome.Missed, HermesCallRequest("watch_12345678", null, null, emptyList()), "chat-1", null, 0)!!
        assertEquals(listOf("chat-1"), report.sessionIds)
    }

    @Test
    fun `a test ring says where it went`() {
        val rang = HermesTestCallResult.parse(
            obj("""{"ok":true,"test":{"outcome":"rang","device":{"name":"Pixel 8","installation":"abcd1234"}}}"""),
        )!!
        assertTrue(rang.rang)
        assertTrue(rang.wentHere("ABCD1234-0000-0000"))
        assertFalse(rang.wentHere("zzzz1234-0000"))
        assertEquals("Rang this phone. Answer it to hear that calls work.", rang.message("abcd1234-xyz"))
        assertEquals("Rang Pixel 8. Calls from this profile go to that device.", rang.message(null))

        // A Direct-armed phone is the feed poller the host calls its
        // computer: the same `computer` outcome then rang this phone.
        val computer = HermesTestCallResult.parse(obj("""{"ok":true,"test":{"outcome":"computer"}}"""))!!
        assertEquals(
            "Rang Conduit on your computer. No phone is paired with this profile.",
            computer.message(null),
        )
        assertEquals(
            "Rang this phone. Answer it to hear that calls work.",
            computer.message(null, directArmed = true),
        )
        val relayFailed = HermesTestCallResult.parse(obj("""{"ok":true,"test":{"outcome":"relay_failed"}}"""))!!
        assertTrue(relayFailed.message(null).startsWith("Nothing rang: the push relay"))
        assertEquals(
            "Rang this phone. Answer it to hear that calls work.",
            relayFailed.message(null, directArmed = true, rangViaDirectFeed = true),
        )

        val nowhere = HermesTestCallResult.parse(obj("""{"ok":true,"test":{"outcome":"nowhere"}}"""))!!
        assertFalse(nowhere.rang)
        assertTrue(nowhere.message(null).startsWith("Nothing rang: no device is paired"))
        assertNull(HermesTestCallResult.parse(obj("""{"ok":true,"test":{"outcome":"mystery"}}""")))
        assertNull(HermesTestCallResult.parse(obj("""{"ok":false}""")))
    }

    @Test
    fun `a test device's words are only plain words from the relay`() {
        val r = HermesTestCallResult.parse(obj("""{"ok":true,"test":{"outcome":"not_rung","ring_refused":"<script>","reason":"BadToken","device":{"installation":"ab"}}}"""))!!
        assertNull(r.ringRefused)
        assertEquals("BadToken", r.reason)
        assertEquals("Pixel got a notification instead of a ring.", r.copy(deviceName = "Pixel").message(null))
    }
}
