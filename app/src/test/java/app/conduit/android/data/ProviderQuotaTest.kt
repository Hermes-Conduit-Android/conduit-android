package app.conduit.android.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Provider quota parsing and summaries, after iOS ProviderQuota. */
class ProviderQuotaTest {

    private fun row(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    @Test
    fun `fromRow parses windows and accounts`() {
        val quota = ProviderQuota.fromRow(
            row(
                """{
                  "usage":{
                    "windows":[{"label":"5h","used_percent":25,"resets_at":"2023-11-14T22:13:20Z","scope":"account"},
                               {"used_percent":"50","scope":"model"}],
                    "accounts":[{"id":"a1","label":"Work","state":"ready","resets_at":1700000000,
                                 "windows":[{"label":"Day","used_percent":10}]}]
                  },
                  "unknown":{"ignored":true}
                }""",
            ),
        )!!
        assertEquals(2, quota.windows.size)
        assertEquals("5h", quota.windows[0].label)
        assertEquals(0.75, quota.windows[0].left, 0.0001)
        assertEquals(1700000000000L, quota.windows[0].resetsAtEpochMs)
        assertEquals("account", quota.windows[0].scope)
        assertEquals(0.5, quota.windows[1].left, 0.0001)
        assertEquals("model", quota.windows[1].scope)
        val account = quota.accounts.single()
        assertEquals("a1", account.id)
        assertEquals("Work", account.label)
        assertEquals(QuotaAccountState.READY, account.state)
        assertEquals(1700000000000L, account.resetsAtEpochMs)
        assertEquals(0.9, account.windows.single().left, 0.0001)
        assertNull(quota.limit)
    }

    @Test
    fun `fromRow parses account and models rate limits`() {
        val accountQuota = ProviderQuota.fromRow(row("""{"limit":{"scope":"account","resets_at":"2023-11-14T22:13:20Z"}}"""))!!
        assertEquals(ProviderRateLimit.Account(1700000000000L), accountQuota.limit)

        val modelsQuota = ProviderQuota.fromRow(
            row("""{"limit":{"scope":"models","models":{"gpt-5":1700000000,"claude":null}}}"""),
        )!!
        assertEquals(
            ProviderRateLimit.Models(mapOf("gpt-5" to 1700000000000L, "claude" to null)),
            modelsQuota.limit,
        )
    }

    @Test
    fun `reset parsing accepts ISO strings, offsets, seconds, and milliseconds`() {
        val windows = ProviderQuota.fromRow(
            row(
                """{"usage":{"windows":[
                  {"used_percent":1,"resets_at":"2023-11-14T22:13:20Z"},
                  {"used_percent":2,"resets_at":"2023-11-14T23:13:20+01:00"},
                  {"used_percent":3,"resets_at":1700000000},
                  {"used_percent":4,"resets_at":"1700000000"},
                  {"used_percent":5,"resets_at":1700000000000},
                  {"used_percent":6,"resets_at":"not a date"}
                ]}}""",
            ),
        )!!.windows
        assertEquals(listOf(1700000000000L, 1700000000000L, 1700000000000L, 1700000000000L, 1700000000000L, null), windows.map { it.resetsAtEpochMs })
    }

    @Test
    fun `reset parsing rejects non-positive, non-finite and oversized values and rounds fractional seconds`() {
        val windows = ProviderQuota.fromRow(
            row(
                """{"usage":{"windows":[
                  {"used_percent":1,"resets_at":0},
                  {"used_percent":2,"resets_at":-1700000000},
                  {"used_percent":3,"resets_at":1e30},
                  {"used_percent":4,"resets_at":"Infinity"},
                  {"used_percent":5,"resets_at":1800000000.6},
                  {"used_percent":6,"resets_at":"2023-11-14T17:13:20-05:00"}
                ]}}""",
            ),
        )!!.windows
        assertEquals(
            listOf(null, null, null, null, 1800000000600L, 1700000000000L),
            windows.map { it.resetsAtEpochMs },
        )
    }

    @Test
    fun `current drops expired windows and rate limits`() {
        val quota = ProviderQuota.fromRow(
            row(
                """{"usage":{"windows":[{"used_percent":50,"resets_at":1700000000000},{"used_percent":25,"resets_at":1800000000000}]},
                    "limit":{"scope":"account","resets_at":1700000000000}}""",
            ),
        )!!
        val now = 1700000000000L
        assertNull(quota.windows[0].current(now))
        assertEquals(quota.windows[1], quota.windows[1].current(now - 1))
        val current = quota.current(now)
        assertEquals(listOf(quota.windows[1]), current.windows)
        assertNull(current.limit)
    }

    @Test
    fun `current drops an expired account limit and expired model limit entries`() {
        val account = ProviderQuota.fromRow(row("""{"limit":{"scope":"account","resets_at":1700000000000}}"""))!!
        assertNull(account.current(1700000000000L).limit)
        assertEquals(account.limit, account.current(1699999999999L).limit)

        val models = ProviderQuota.fromRow(
            row("""{"limit":{"scope":"models","models":{"a":1700000000000,"b":1800000000000,"c":null}}}"""),
        )!!
        val current = models.current(1700000000000L)
        assertEquals(ProviderRateLimit.Models(mapOf("b" to 1800000000000L, "c" to null)), current.limit)

        val allExpired = ProviderQuota(limit = ProviderRateLimit.Models(mapOf("a" to 1700000000000L)))
        assertNull(allExpired.current(1700000000000L).limit)
    }

    @Test
    fun `current resets an expired limited account but keeps its windows`() {
        val account = QuotaAccount(
            id = "a",
            label = null,
            windows = listOf(QuotaWindow("5h", 80.0, 1600000000000L, null)),
            state = QuotaAccountState.LIMITED,
            resetsAtEpochMs = 1700000000000L,
        )
        val expired = account.current(1700000000000L)
        assertEquals(QuotaAccountState.UNKNOWN, expired.state)
        assertNull(expired.resetsAtEpochMs)
        assertEquals(account.windows, expired.windows)
        val future = account.current(1699999999999L)
        assertEquals(account, future)
    }

    @Test
    fun `unknown or missing wire state maps to UNKNOWN`() {
        assertEquals(QuotaAccountState.READY, QuotaAccountState.fromWire("ready"))
        assertEquals(QuotaAccountState.LIMITED, QuotaAccountState.fromWire("limited"))
        assertEquals(QuotaAccountState.UNAVAILABLE, QuotaAccountState.fromWire("unavailable"))
        assertEquals(QuotaAccountState.UNKNOWN, QuotaAccountState.fromWire("weird"))
        assertEquals(QuotaAccountState.UNKNOWN, QuotaAccountState.fromWire(null))
    }

    @Test
    fun `an account rate limit blocks the whole summary`() {
        val quota = ProviderQuota.fromRow(
            row(
                """{"usage":{"windows":[{"used_percent":10,"resets_at":1800000000000}]},
                    "limit":{"scope":"account","resets_at":1900000000000}}""",
            ),
        )!!
        assertEquals(ProviderQuotaSummary(left = null, resetsAtEpochMs = 1900000000000L), quota.summary(1700000000000L))
        val expiredLimit = quota.copy(limit = ProviderRateLimit.Account(1600000000000L))
        assertEquals(ProviderQuotaSummary(0.9, 1800000000000L), expiredLimit.summary(1700000000000L))
    }

    @Test
    fun `single provider summary picks the tightest non-model-scoped window`() {
        val quota = ProviderQuota(
            windows = listOf(
                QuotaWindow("model", 95.0, 1700000001000L, "model"),
                QuotaWindow("account a", 60.0, 1700000002000L, "account"),
                QuotaWindow("account b", 60.0, 1700000003000L, "account"),
                QuotaWindow("weekly", 10.0, null, null),
            ),
        )
        assertEquals(ProviderQuotaSummary(0.4, 1700000002000L), quota.summary(1000L))
    }

    @Test
    fun `single provider falls back to model-scoped windows when no others exist`() {
        val quota = ProviderQuota(
            windows = listOf(
                QuotaWindow("model a", 70.0, null, "model"),
                QuotaWindow("model b", 20.0, 1700000005000L, "model"),
            ),
        )
        assertEquals(ProviderQuotaSummary(0.3, null), quota.summary(1000L))
    }

    @Test
    fun `no accounts and no current windows means no summary`() {
        val quota = ProviderQuota(
            windows = listOf(QuotaWindow("old", 99.0, 500L, null)),
            limit = ProviderRateLimit.Models(mapOf("m" to 1700000000000L)),
        )
        assertNull(quota.summary(1000L))
        assertNull(ProviderQuota().summary(1000L))
    }

    @Test
    fun `multi-account summary picks the account with the largest left and tie-breaks on soonest reset`() {
        fun account(id: String, state: QuotaAccountState, leftPercent: Int, resets: Long?) = QuotaAccount(
            id = id,
            label = null,
            windows = listOf(QuotaWindow("w", 100.0 - leftPercent, resets, null)),
            state = state,
            resetsAtEpochMs = null,
        )

        val quota = ProviderQuota(
            accounts = listOf(
                account("limited", QuotaAccountState.LIMITED, 0, 1700000000000L),
                account("unavailable", QuotaAccountState.UNAVAILABLE, 100, 1700000000000L),
                account("a", QuotaAccountState.READY, 50, 1800000000000L),
                account("b", QuotaAccountState.UNKNOWN, 50, 1700000005000L),
                account("c", QuotaAccountState.READY, 10, 1700000000000L),
                QuotaAccount("empty", null, emptyList(), QuotaAccountState.READY, 1700000000000L),
            ),
        )
        assertEquals(ProviderQuotaSummary(0.5, 1700000005000L), quota.summary(1000L))

        val futureTie = ProviderQuota(
            accounts = listOf(
                account("null reset", QuotaAccountState.READY, 50, null),
                account("soon", QuotaAccountState.READY, 50, 1700000005000L),
            ),
        )
        assertEquals(ProviderQuotaSummary(0.5, 1700000005000L), futureTie.summary(1000L))
    }

    @Test
    fun `multi-account with an account having multiple windows uses its tightest window`() {
        val quota = ProviderQuota(
            accounts = listOf(
                QuotaAccount(
                    id = "a",
                    label = null,
                    windows = listOf(
                        QuotaWindow("5h", 20.0, 1800000000000L, null),
                        QuotaWindow("week", 70.0, 1700000000000L, null),
                    ),
                    state = QuotaAccountState.READY,
                    resetsAtEpochMs = null,
                ),
            ),
        )
        assertEquals(ProviderQuotaSummary(0.3, 1700000000000L), quota.summary(1000L))
    }

    @Test
    fun `all-limited or windowless accounts block with the earliest limited reset`() {
        val limited = ProviderQuota(
            accounts = listOf(
                QuotaAccount("a", null, emptyList(), QuotaAccountState.LIMITED, 1800000000000L),
                QuotaAccount("b", null, emptyList(), QuotaAccountState.LIMITED, 1700000005000L),
                QuotaAccount("c", null, emptyList(), QuotaAccountState.LIMITED, null),
                QuotaAccount("u", null, emptyList(), QuotaAccountState.UNAVAILABLE, 1600000000000L),
            ),
        )
        assertEquals(ProviderQuotaSummary(null, 1700000005000L), limited.summary(1000L))

        val allUnknownNoReset = limited.copy(
            accounts = listOf(QuotaAccount("a", null, emptyList(), QuotaAccountState.READY, null)),
        )
        assertNull(allUnknownNoReset.summary(1000L))

        val expiredLimit = ProviderQuota(
            accounts = listOf(
                QuotaAccount("a", null, emptyList(), QuotaAccountState.LIMITED, 500L),
            ),
        )
        assertNull(expiredLimit.summary(1000L))
    }

    @Test
    fun `windowless or expired-window ready accounts alongside limited fall through to top-level windows or null`() {
        val top = QuotaWindow("top", 40.0, 1800000000000L, "account")
        val accounts = listOf(
            QuotaAccount("limited", null, emptyList(), QuotaAccountState.LIMITED, 1700000005000L),
            QuotaAccount("ready", null, emptyList(), QuotaAccountState.READY, 1700000000000L),
            QuotaAccount(
                "expired",
                null,
                listOf(QuotaWindow("old", 99.0, 500L, "model")),
                QuotaAccountState.READY,
                null,
            ),
        )
        val withTop = ProviderQuota(windows = listOf(top), accounts = accounts)
        assertEquals(ProviderQuotaSummary(0.6, 1800000000000L), withTop.summary(1000L))
        assertNull(withTop.copy(windows = emptyList()).summary(1000L))
    }

    @Test
    fun `multi-account and top-level summaries prefer non-model scopes case-insensitively`() {
        val windows = listOf(
            QuotaWindow("model", 1.0, 1800000000900L, " MODEL "),
            QuotaWindow("models", 2.0, 1800000000800L, "Models"),
            QuotaWindow("account", 50.0, 1800000000200L, "Account"),
            QuotaWindow("blank", 70.0, 1800000000100L, "  "),
        )
        val quota = ProviderQuota(
            windows = windows,
            accounts = listOf(
                QuotaAccount("a", null, windows, QuotaAccountState.READY, null),
            ),
        )
        assertEquals(ProviderQuotaSummary(0.3, 1800000000100L), quota.summary(1000L))
        assertEquals(ProviderQuotaSummary(0.3, 1800000000100L), quota.copy(accounts = emptyList()).summary(1000L))
    }

    @Test
    fun `summary alert thresholds`() {
        assertNull(ProviderQuotaSummary(0.5, null).alert)
        assertFalse(ProviderQuotaSummary(0.5, null).isLimited)
        assertEquals(ProviderQuotaSummary.Alert.LOW, ProviderQuotaSummary(0.19, null).alert)
        assertEquals(ProviderQuotaSummary.Alert.OUT, ProviderQuotaSummary(0.0, null).alert)
        assertTrue(ProviderQuotaSummary(0.0, null).isLimited)
        assertEquals(ProviderQuotaSummary.Alert.OUT, ProviderQuotaSummary(null, null).alert)
        assertTrue(ProviderQuotaSummary(null, null).isLimited)
        assertNull(ProviderQuotaSummary(ProviderQuota.LOW_THRESHOLD, null).alert)
    }

    @Test
    fun `pendingResets returns sorted distinct future resets from windows and limits`() {
        val quota = ProviderQuota(
            windows = listOf(
                QuotaWindow("a", 10.0, 1700000000000L, null),
                QuotaWindow("b", 10.0, 1700000000000L, null),
                QuotaWindow("old", 10.0, 500L, null),
                QuotaWindow("c", 10.0, 1800000000000L, null),
            ),
            accounts = listOf(
                QuotaAccount(
                    "a",
                    null,
                    listOf(QuotaWindow("w", 10.0, 1720000000000L, null)),
                    QuotaAccountState.LIMITED,
                    1600000000000L,
                ),
                QuotaAccount("b", null, emptyList(), QuotaAccountState.READY, 500L),
                QuotaAccount(
                    "u",
                    null,
                    listOf(QuotaWindow("w", 10.0, 1620000000000L, null)),
                    QuotaAccountState.UNAVAILABLE,
                    1610000000000L,
                ),
            ),
            limit = ProviderRateLimit.Models(mapOf("m1" to 1750000000000L, "m2" to null, "m3" to 500L)),
        )
        assertEquals(
            listOf(1600000000000L, 1700000000000L, 1720000000000L, 1750000000000L, 1800000000000L),
            quota.pendingResets(1000L),
        )

        val accountLimit = quota.copy(limit = ProviderRateLimit.Account(1650000000000L))
        assertEquals(
            listOf(
                1600000000000L,
                1650000000000L,
                1700000000000L,
                1720000000000L,
                1800000000000L,
            ),
            accountLimit.pendingResets(1000L),
        )
    }

    @Test
    fun `fromRow returns null without usable quota data and drops malformed entries`() {
        assertNull(ProviderQuota.fromRow(row("""{}""")))
        assertNull(ProviderQuota.fromRow(row("""{"usage":{"windows":[],"accounts":[]}}""")))
        assertNull(ProviderQuota.fromRow(row("""{"usage":{"windows":"nope","accounts":[{"id":"  "}]}}""")))
        assertNull(
            ProviderQuota.fromRow(
                row(
                    """{"usage":{"windows":[{"label":"no percent"},{"used_percent":"abc"},{"used_percent":null},7],
                                 "accounts":[{"label":"no id","state":"ready"},{"id":" ","windows":[{"used_percent":"x"}]}]}}""",
                ),
            ),
        )
        assertNull(ProviderQuota.fromRow(row("""{"limit":{"scope":"models","models":{}}}""")))

        val partial = ProviderQuota.fromRow(
            row(
                """{"usage":{"windows":[{"label":"no percent"},{"used_percent":20}],
                             "accounts":[{"id":"a","state":"bogus"}]}}""",
            ),
        )!!
        assertEquals(1, partial.windows.size)
        assertEquals(QuotaAccountState.UNKNOWN, partial.accounts.single().state)
    }
}
