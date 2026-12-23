package app.conduit.android.ui

import app.conduit.android.data.AppLanguages
import app.conduit.android.data.HermesInboxItem
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.ZonedDateTime
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InboxRowTextTest {
    @After
    fun reset() {
        AppLanguages.selection = AppLanguages.SYSTEM
    }

    /** What `inbox.list` sends: whitespace collapsed, the first 280 characters, no ellipsis. */
    private fun sent(report: String) = report.trim().split(Regex("\\s+")).joinToString(" ").take(280)

    private fun shown(report: String, job: String = "Job") = inboxPreviewText(sent(report), job)

    @Test
    fun dropsMarksThatOpenedALineBeforeTheHostJoinedThem() {
        assertEquals(
            "Health check All services are up. - Backup ran - Certificate is valid Nothing to do.",
            shown("## Health check\n\n**All services are up.**\n\n- Backup ran\n- Certificate is valid\n\n---\n\nNothing to do."),
        )
        assertEquals("Results • Backup ran • 3 files copied", shown("# Results\n* Backup ran\n* 3 files copied"))
        assertEquals("Upgrade before deploying.", shown("> Upgrade before deploying."))
        assertEquals("Note: Upgrade first.", shown("Note:\n\n> Upgrade first."))
    }

    @Test
    fun readsATableAsItsRows() {
        val rows = "Project · Version; Widget CLI · 2.4; Example SDK · 1.9"
        listOf("|---|:--|", "| --- | ---: |", "|:-:|:-:|").forEach { rule ->
            assertEquals(rule, rows, shown("| Project | Version |\n$rule\n| Widget CLI | 2.4 |\n| Example SDK | 1.9 |"))
        }
        assertEquals("$rows · Upgrade first.", shown("| Project | Version |\n| --- | --- |\n| Widget CLI | 2.4 |\n| Example SDK | 1.9 |\n\n> Upgrade first."))
    }

    @Test
    fun keepsWhatIsNotAMark() {
        listOf(
            "Fares held - no change to #424.", "Run ls | wc and compare 5 > 3.", "Latency: > 500 ms", "Health: Disk 40 - 50% used",
            "Portfolio: + 1.2% today", "3 new, 4 * 4 = 16", "Settings > Apps, in C# 12", "Runs at 0 9 * * 1-5.",
        ).forEach { assertEquals(it, shown(it)) }
        assertEquals("Set ## in x - y | z first", shown("Set `## in x - y | z` first"))
    }

    @Test
    fun closesWhatTheHostsCutLeftOpen() {
        val cut = shown("**Project watch: " + "a maintainer answered and the plan changed. ".repeat(10))
        assertFalse(cut.contains("*"))
        assertTrue(cut.startsWith("Project watch: a maintainer"))
        assertTrue(cut.endsWith("..."))
        val link = shown("x".repeat(250) + " [the advisory](https://example.com/a/very/long/path/to/it)")
        assertTrue(link.endsWith("the advisory..."))
    }

    @Test
    fun leavesOutOnlyARepeatOfTheJobName() {
        listOf(
            "Backup check: All folders copied.", "Backup Check - All folders copied.", "## Backup check: All folders copied.",
            "**Backup check**\n\nAll folders copied.", "**Backup check:** All folders copied.", "# **Backup check** - All folders copied.",
            "**Backup check: All folders** copied.",
        ).forEach { assertEquals(it, "All folders copied.", shown(it, job = "Backup check")) }
        listOf("Backup check finished early.", "Backup check-in moved.", "Backup check:").forEach { assertEquals(it, shown(it, job = "Backup check")) }
        assertEquals("Costs (weekly) are down.", shown("Costs (weekly) are down.", job = "Costs (weekly)"))
    }

    private fun item(id: String, at: ZonedDateTime?) =
        HermesInboxItem(id, "job", "Job", at?.toEpochSecond()?.toDouble() ?: 0.0, "", unread = false, running = false)

    @Test
    fun groupsRowsByTheDayTheyArrivedKeepingTheHostsOrder() {
        val noon = ZonedDateTime.of(2026, 3, 10, 12, 0, 0, 0, ZoneOffset.UTC)
        val days = inboxDays(
            listOf(item("a", noon), item("b", noon.minusHours(11)), item("c", noon.minusDays(2)), item("d", null)),
            ZoneOffset.UTC,
        )
        assertEquals(listOf(LocalDate.of(2026, 3, 10), LocalDate.of(2026, 3, 8), null), days.map { it.first })
        assertEquals(listOf(listOf("a", "b"), listOf("c"), listOf("d")), days.map { day -> day.second.map { it.sessionId } })
    }

    @Test
    fun aDayIsTheReadersDay() {
        val late = item("a", ZonedDateTime.of(2026, 3, 9, 22, 30, 0, 0, ZoneOffset.UTC))
        assertEquals(LocalDate.of(2026, 3, 9), inboxDays(listOf(late), ZoneOffset.UTC).single().first)
        assertEquals(LocalDate.of(2026, 3, 10), inboxDays(listOf(late), ZoneOffset.ofHours(2)).single().first)
    }

    @Test
    fun givesTheClockTimeInTheReadersZone() {
        // Other languages put the time differently, as Chinese does: "上午9:05".
        AppLanguages.selection = "en"
        val at = ZonedDateTime.of(2026, 3, 9, 9, 5, 0, 0, ZoneOffset.UTC).toEpochSecond().toDouble()
        assertTrue(formatInboxRowTime(at, ZoneOffset.UTC).startsWith("9:05"))
        assertTrue(formatInboxRowTime(at, ZoneOffset.ofHours(2)).startsWith("11:05"))
    }
}
