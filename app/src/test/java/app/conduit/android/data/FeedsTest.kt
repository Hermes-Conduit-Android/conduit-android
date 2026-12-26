package app.conduit.android.data

import app.conduit.android.data.FakeFeedsHost.Companion.feedId
import app.conduit.android.data.FakeFeedsHost.Companion.reportId
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedsTest {
    private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private fun row(n: Int, name: String, profile: String = "default", label: String? = null, change: (Feed) -> Feed = { it }) =
        FeedRow(FeedSource(profile, label), change(Feed(feedId(n), name)))

    private fun report(n: Int, at: Double, profile: String = "default") =
        FeedReportRow(profile, FeedReport(reportId(n), feedId(1), "Backups", at, "Report $n", "", FeedSeverity.INFO, emptyList(), false))

    @Test fun aFeedNeverKeepsItsSenderToken() {
        val feed = Feed.parse(
            json(
                """{"id":"${feedId(1)}","name":"Backups","group":" Home ","pinned":true,"push":"time-sensitive","token":"secret-token",
                "old_token":"older-token","unread":3,"critical_unread":1,"latest":{"title":"Nightly failed","at":12.5}}""",
            ),
        )!!
        assertEquals(
            Feed(feedId(1), "Backups", "Home", pinned = true, push = FeedPush.TIME_SENSITIVE, unread = 3, criticalUnread = 1, latestTitle = "Nightly failed", latestAt = 12.5),
            feed,
        )
        assertFalse(feed.toString().contains("token"))
    }

    @Test fun rowsWithoutAUsableIdAreLeftOut() {
        assertNull(Feed.parse(json("""{"id":"../reports","name":"x"}""")))
        assertNull(Feed.parse(json("""{"id":"${feedId(1)}"}""")))
        assertNull(FeedReport.parse(json("""{"id":"r_1","feed":"${feedId(1)}","title":"x"}""")))
        assertNull(FeedReport.parse(json("""{"id":"${reportId(1)}","feed":7,"title":"x"}""")))
        val odd = FeedReport.parse(json("""{"id":"${reportId(1)}","feed":"${feedId(1)}","title":"x","severity":"doom","at":"soon","links":"no"}"""))!!
        assertEquals(FeedSeverity.INFO, odd.severity)
        assertEquals(emptyList<FeedLink>(), odd.links)
    }

    @Test fun onlyWebLinksSurvive() {
        listOf("https://example.com/run?id=1", "HTTP://example.com", "http://my_nas:8080/a|b").forEach { assertTrue(it, isWebLink(it)) }
        listOf("javascript:alert(1)", "file:///etc/hosts", "conduit://session/1", "intent://x#Intent;end", "https://", "//example.com", "exa mple", "")
            .forEach { assertFalse(it, isWebLink(it)) }
        val report = FeedReport.parse(
            json(
                """{"id":"${reportId(1)}","feed":"${feedId(1)}","title":"x","links":[{"title":"Run","url":"https://example.com"},
                {"title":"Bad","url":"file:///x"},{"url":"https://example.com/2"},3]}""",
            ),
        )!!
        assertEquals(listOf(FeedLink("Run", "https://example.com"), FeedLink("https://example.com/2", "https://example.com/2")), report.links)
    }

    @Test fun sectionsPutPinnedFirstThenGroupsInAnyCasingThenLooseThenMuted() {
        val sections = FeedLists.sections(
            listOf(
                row(1, "zeta"),
                row(2, "Alpha"),
                row(3, "Unread") { it.copy(unread = 1) },
                row(4, "Pinned") { it.copy(pinned = true, group = "Home") },
                row(5, "Boiler") { it.copy(group = "home") },
                row(6, "Backups", "work", "Work") { it.copy(group = "Home", unread = 2) },
                row(7, "Noise") { it.copy(muted = true, pinned = true, unread = 9) },
            ),
        )
        assertEquals(listOf("Pinned"), sections.pinned.map { it.feed.name })
        assertEquals(listOf("Home" to listOf("Backups", "Boiler")), sections.groups.map { (name, rows) -> name to rows.map { it.feed.name } })
        assertEquals(listOf("Unread", "Alpha", "zeta"), sections.loose.map { it.feed.name })
        assertEquals(listOf("Noise"), sections.muted.map { it.feed.name })
    }

    @Test fun feedSearchLooksAtNamesGroupsAndProfiles() {
        val rows = listOf(row(1, "Backups"), row(2, "Boiler") { it.copy(group = "Home") }, row(3, "Deploys", "work", "Work"))
        assertEquals(listOf("Backups"), FeedLists.matching(rows, " back ").map { it.feed.name })
        assertEquals(listOf("Boiler"), FeedLists.matching(rows, "home").map { it.feed.name })
        assertEquals(listOf("Deploys"), FeedLists.matching(rows, "WORK").map { it.feed.name })
    }

    @Test fun aListOverProfilesNeverShowsPastWhatAPagingProfileHasRead() {
        val loaded = FeedLists.merged(
            listOf(report(1, 100.0), report(2, 90.0), report(3, 95.0, "work"), report(4, 10.0, "work"), report(1, 100.0)),
        )
        val cursors = mapOf("default" to "90:x")
        assertEquals(listOf(100.0, 95.0, 90.0), FeedLists.shown(loaded, cursors).map { it.report.at })
        assertEquals(listOf("default"), FeedLists.profilesToPage(loaded, cursors))
        assertEquals(4, FeedLists.shown(loaded, emptyMap()).size)
        assertEquals(listOf("default", "new"), FeedLists.profilesToPage(loaded, cursors + ("new" to "5:x") + ("work" to "10:x")))
    }

    @Test fun theApiAsksForWhatAFilterNames() = runTest {
        val host = FakeFeedsHost()
        val backups = host.feed(1, "Backups")
        host.report(backups, 1, "Nightly failed", severity = FeedSeverity.CRITICAL, body = "disk **full** on nas")
        val api = FeedsApi(host)
        val page = api.reports("default", FeedReportsFilter(backups.id, unread = true, FeedSeverity.CRITICAL, " disk nas "), before = "9.0:z")
        assertEquals("disk **full** on nas", page.reports.single().body)
        assertEquals(
            mapOf("limit" to "50", "feed" to backups.id, "unread" to "true", "severity" to "critical", "q" to "disk nas", "before" to "9.0:z"),
            host.calls.last().query,
        )
        api.reports("default", FeedReportsFilter())
        assertEquals(mapOf("limit" to "50", "unmuted" to "true"), host.calls.last().query)
        assertEquals("disk **full** on nas", api.report("default", reportId(1)).body)
        assertThrows(FeedGoneException::class.java) { kotlinx.coroutines.runBlocking { api.report("default", reportId(2)) } }
    }

    @Test fun aListKeepsTheFirstLineOfWords() {
        fun line(body: String) = FeedReport(reportId(1), feedId(1), "x", 1.0, "x", body, FeedSeverity.INFO, emptyList(), false).forList().body
        assertEquals("**Merged** #424 in bot_screen", line("\n---\n```sh\n\n  **Merged** #424 in bot_screen  \nMore below"))
        assertEquals("", line("---\n\n***"))
        assertEquals("w".repeat(200) + "...", line("w".repeat(5_000)))
    }

    @Test fun aFeedsIconComesFromItsNameThenItsFolder() {
        fun icon(name: String, group: String = "") = FeedIcon.suggested(name, group)
        assertEquals(FeedIcon.MONEY, icon("Transactions", "Home"))
        assertEquals(FeedIcon.CODE, icon("Conduit Android", "GitHub"))
        assertEquals(FeedIcon.SERVER, icon("Home server"))
        assertEquals(FeedIcon.HOME, icon("Home Assistant"))
        assertEquals(FeedIcon.SERVER, icon("Server checks"))
        assertEquals(FeedIcon.BACKUP, icon("BACKUPS"))
        // Whole words: neither "scarf" nor "mailing" is a car or mail.
        assertEquals(FeedIcon.LETTER, icon("Scarf mailing"))
        assertEquals(FeedIcon.LETTER, icon("天気"))
    }

    @Test fun feedsLookDifferentAndAnIconChosenHereWins() {
        val rows = (1..FeedLooks.SHADES).map { row(it, "Feed $it") }
        val looks = FeedLooks(rows, mapOf(feedId(2) to FeedIcon.CAR))
        assertEquals(FeedLooks.SHADES, rows.map { looks.of(it.feed).shade }.distinct().size)
        assertEquals(FeedIcon.CAR, looks.of(rows[1].feed).icon)
        assertEquals(FeedLook(FeedIcon.LETTER, "F", looks.of(rows[0].feed).shade), looks.of(rows[0].feed))
        // One that isn't listed (its feed was just deleted) still has a look.
        assertTrue(looks.of(feedId(99), "gone").shade in 0 until FeedLooks.SHADES)
        assertEquals("🚀", looks.of(feedId(99), " 🚀 Space").letter)
        assertEquals("?", looks.of(feedId(99), " ").letter)
    }

    @Test fun aSenderAddressNamesAHostItCanReach() {
        val path = "/p/default/feeds/${feedId(1)}"
        fun address(host: String, dashboard: String?) = FeedListener(host = host, port = 8651).address(path, dashboard)
        assertEquals("http://127.0.0.1:8651$path", address("127.0.0.1", "https://hermes.example"))
        assertEquals("http://hermes.example:8651$path", address("0.0.0.0", "https://hermes.example:9119/base"))
        assertEquals("http://my_nas:8651$path", address("0.0.0.0", "http://my_nas:9119"))
        assertEquals("http://[fd00::5]:8651$path", address("0.0.0.0", "http://[fd00::5]:9119"))
        assertEquals("http://[fd00::7]:8651$path", address("fd00::7", null))
        assertEquals("http://192.0.2.4:8651$path", address("192.0.2.4", "https://hermes.example"))
        assertEquals("http://127.0.0.1:8651$path", address("0.0.0.0", null))
    }

    @Test fun askHermesCarriesTheReportAndCutsALongBody() {
        val prompt = feedReportPrompt(
            FeedReport(reportId(1), feedId(1), "Backups", 1.0, "Nightly failed", "~".repeat(5_000), FeedSeverity.CRITICAL, listOf(FeedLink("Run", "https://example.com/1")), false),
        )
        assertTrue(prompt.startsWith("About this report from my Backups feed:\n\nNightly failed (Critical)\n\n"))
        assertEquals(4_000, prompt.count { it == '~' })
        assertTrue(prompt.contains("Run: https://example.com/1"))
    }

    @Test fun `travel suggestions leave every existing feed keyword intact`() {
        for (icon in FeedIcon.entries) {
            for (word in icon.words) assertEquals(word, icon, FeedIcon.suggested(word, ""))
        }
        for (word in listOf("travel", "trips", "flight", "holidays", "vacation", "itinerary")) {
            assertEquals(FeedIcon.TRAVEL, FeedIcon.suggested(word, ""))
        }
        assertEquals(FeedIcon.SHOPPING, FeedIcon.suggested("Travel deals", ""))
    }

    @Test fun onlyABooleanOffersTheHermesSwitch() {
        fun parse(extra: String) = Feed.parse(json("""{"id":"${feedId(1)}","name":"News"$extra}"""))!!
        assertNull(parse("").hermesReports)
        for (bad in listOf("null", "1", "\"true\"", "[]")) assertNull(parse(""","hermes_reports":$bad""").hermesReports)
        for (allowed in listOf(true, false)) assertEquals(allowed, parse(""","hermes_reports":$allowed""").hermesReports)
    }

    @Test fun onlyThePluginCanCreditHermesAndOnlyTheClosingLineIsRemoved() {
        fun filed(by: String) = FeedReport.parse(json(
            """{"id":"${reportId(1)}","feed":"${feedId(1)}","title":"Summary","by":"$by","body":"Done\n\n*Filed by Hermes*"}""",
        ))!!
        for (by in listOf("script", "Hermes", "hermes ")) {
            val script = filed(by)
            assertNull(script.filedBy)
            assertEquals(script.body, script.shownBody)
            assertTrue(script.readAloudText.endsWith("*Filed by Hermes*"))
        }
        val report = filed("hermes")
        assertEquals("Filed by Hermes", report.filedBy)
        assertEquals("Summary\n\nFiled by Hermes\n\nDone", report.readAloudText)
        assertEquals("Done", report.forList().body)
        assertEquals("", report.copy(body = "*Filed by Hermes*").forList().body)
        assertEquals("Done *Filed by Hermes*", report.copy(body = "Done *Filed by Hermes*").shownBody)
        assertEquals(report.body, report.copy(body = report.body + "\r\n*Filed by Hermes*  ").shownBody)
        val prompt = feedReportPrompt(report.copy(body = "x".repeat(9000) + "\n*Filed by Hermes*"))
        assertEquals(1, Regex("Filed by Hermes").findAll(prompt).count())
    }

    @Test fun theDotUsesTheHostsCountEvenForAFutureChoice() {
        for ((choice, count) in mapOf("all" to 6, "warning" to 4, "critical" to 2, "never" to 0, "future" to 3)) {
            val feed = Feed.parse(json(
                """{"id":"${feedId(1)}","name":"News","inbox_dot":"$choice","unread":6,"critical_unread":2,"dot_unread":$count}""",
            ))!!
            val row = FeedRow(FeedSource("work"), feed)
            val state = FeedsState("home", rows = listOf(row))
            val saved = setOf(state.dotKey(row))
            assertEquals(choice.takeUnless { it == "future" }, feed.inboxDot?.wire)
            assertEquals(count, state.dotUnread(saved))
            assertEquals(choice == "critical", state.isCriticalOnly(row, saved))
            assertEquals(count > 0, state.hasCriticalDot(saved))
            assertTrue(state.hasCriticalUnread)
            assertEquals(6, state.unread)
            assertEquals(0, state.dotUnread(row.copy(feed = feed.copy(muted = true)), saved))
        }
    }
}
