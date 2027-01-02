package app.conduit.android.push

import android.app.Application
import app.conduit.android.data.Credentials
import app.conduit.android.data.FakeFeedsHost
import app.conduit.android.data.FakeFeedsHost.Companion.feedId
import app.conduit.android.data.FakeFeedsHost.Companion.reportId
import app.conduit.android.data.Feed
import app.conduit.android.data.FeedPush
import app.conduit.android.data.FeedSeverity
import app.conduit.android.data.SavedDashboardEntry
import app.conduit.android.net.DashboardHttpException
import app.conduit.android.ui.FeedRoutes
import app.conduit.android.ui.FeedTapOutcome
import app.conduit.android.ui.ROUTE_INBOX
import app.conduit.android.ui.resolveFeedTap
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import android.app.NotificationManager
import app.conduit.android.data.FeedsApi
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What an Inbox feed report notifies over Direct Connection, and where its tap leads. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class FeedNotificationTest {
    private val host = FakeFeedsHost()
    private val store = InMemoryPushStore()
    private val cursors = mutableMapOf<String, Double>()
    private val announced = mutableListOf<DirectAlert>()
    private var dashboard = "home"
    private var now = 1_000_000_000L
    private var noticed = 0

    private fun watcher(
        profiles: List<String> = listOf("default"),
        feedsAllowed: Boolean = true,
        isHeld: (DirectAlert) -> Boolean = { false },
    ) = DirectHostPushWatcher(
        dashboard = DashboardRequest { method, path, profile, query, body ->
            if (path.startsWith("/api/plugins/conduit_push/feeds")) host.request(method, path, profile, query, body)
            else JsonObject(emptyMap())
        },
        activeProfile = { profiles.first() },
        isSignedIn = { true },
        memory = DirectPollMemory(store),
        onAlert = { announced += it },
        isHeld = isHeld,
        ringProfiles = { profiles },
        clock = { now },
        readReplyCursor = { cursors[it] },
        writeReplyCursor = { key, value -> cursors[key] = value },
        replyCursorScope = { dashboard },
        dashboardIdProvider = { "$dashboard-id" },
        feedsAllowed = { feedsAllowed },
        onNewFeedReports = { noticed += 1 },
    )

    private val seconds get() = now / 1000.0

    @Test fun `a feed's push setting decides what notifies and how hard`() {
        fun level(push: FeedPush, severity: FeedSeverity, muted: Boolean = false) =
            Feed(feedId(1), "x", push = push, muted = muted).pushLevel(severity)
        FeedSeverity.entries.forEach { severity ->
            assertNull(level(FeedPush.OFF, severity))
            FeedPush.entries.forEach { assertNull(level(it, severity, muted = true)) }
            assertEquals("active", level(FeedPush.NOTIFY, severity))
            assertEquals("time-sensitive", level(FeedPush.TIME_SENSITIVE, severity))
            assertEquals("active".takeIf { severity == FeedSeverity.CRITICAL }, level(FeedPush.BADGE, severity))
        }
    }

    @Test fun `reports already there stay quiet and a quiet sweep costs one row per profile`() = runBlocking {
        host.report(host.feed(1, "Backups"), 1, "Old", severity = FeedSeverity.CRITICAL, at = seconds - 9)
        val watcher = watcher(listOf("default", "work"))
        repeat(3) { watcher.pollOnce() }
        assertTrue(announced.isEmpty())
        assertEquals(6, host.calls.size)
        assertTrue(host.calls.all { it.query == mapOf("limit" to "1") })
        assertEquals(0, noticed)
    }

    @Test fun `a report that comes while the app is in use alerts once after it is left, unless it was read meanwhile`() = runBlocking {
        val loud = host.feed(1, "Deploys") { it.copy(push = FeedPush.NOTIFY) }
        var inUse = true
        watcher(isHeld = { inUse }).pollOnce()
        host.report(loud, 1, "Deployed", at = seconds + 1)
        host.report(loud, 2, "Rolled back", at = seconds + 2)
        watcher(isHeld = { inUse }).pollOnce()
        assertTrue(announced.isEmpty())
        host.reports.getValue("default").replaceAll { if (it.id == reportId(2)) it.copy(read = true) else it }
        inUse = false
        watcher(isHeld = { inUse }).pollOnce()
        assertEquals(listOf("Deployed"), announced.map { it.body })
        watcher(isHeld = { inUse }).pollOnce()
        assertEquals(1, announced.size)
    }

    @Test fun `new reports notify once in order across restarts and marking unread again`() = runBlocking {
        val quiet = host.feed(1, "Backups")
        val loud = host.feed(2, "Deploys") { it.copy(push = FeedPush.NOTIFY) }
        watcher().pollOnce()
        host.report(quiet, 1, "Backed up", at = seconds + 1)
        host.report(loud, 2, "Deployed", at = seconds + 2)
        host.report(quiet, 3, "Backup failed", severity = FeedSeverity.CRITICAL, at = seconds + 3)
        host.report(loud, 4, "Read elsewhere", at = seconds + 4, read = true)
        watcher().pollOnce()
        assertEquals(listOf("Deployed", "Backup failed"), announced.map { it.body })
        assertEquals(listOf("active", "active"), announced.map { it.level })
        assertEquals(listOf("home-id"), announced.map { it.dashboardId }.distinct())
        host.reports.getValue("default").replaceAll { it.copy(read = false) }
        watcher().pollOnce()
        assertEquals(2, announced.size)
        assertEquals(1, noticed)
    }

    @Test fun `a new report notifies within a minute between full sweeps`() = runTest {
        val feed = host.feed(1, "Deploys") { it.copy(push = FeedPush.NOTIFY) }
        host.feed(2, "Quiet", "work")
        var ringing = 0
        val sweeps = mutableListOf<Long>()
        val watcher = DirectHostPushWatcher(
            dashboard = DashboardRequest { method, path, profile, query, body ->
                if (path == DirectHostPushWatcher.WAITING_PATH && profile == "default") sweeps += testScheduler.currentTime
                if (path == DirectHostPushWatcher.RINGS_PATH) ringing += 1
                if (path.startsWith(FeedsApi.PATH)) host.request(method, path, profile, query, body) else JsonObject(emptyMap())
            },
            activeProfile = { "default" }, isSignedIn = { true }, memory = DirectPollMemory(store), onAlert = { announced += it },
            ringProfiles = { listOf("default", "work") }, pollIntervalMs = { 300_000L }, feedsPollIntervalMs = { 60_000L },
            clock = { now + testScheduler.currentTime }, elapsedClock = { testScheduler.currentTime },
        )
        host.report(feed, 1, "Old", at = seconds - 60)
        watcher.start(backgroundScope)
        runCurrent()
        val swept = ringing
        advanceTimeBy(70_000L)
        host.report(feed, 2, "New", at = seconds + 70)
        advanceTimeBy(49_000L)
        assertTrue(announced.isEmpty())
        advanceTimeBy(2_000L)
        assertEquals(listOf("New"), announced.map { it.body })
        assertEquals(seconds + 70, announced.single().sentAtSeconds!!, 0.0)
        assertEquals("only feeds were asked for", swept, ringing)
        assertEquals("a profile without reports waits for the sweep", 1, host.calls.count { it.profile == "work" })
        advanceTimeBy(178_000L)
        assertEquals(listOf(0L), sweeps)
        advanceTimeBy(2_000L)
        assertEquals(listOf(0L, 300_000L), sweeps)
        watcher.stop()
        val calls = host.calls.size
        advanceTimeBy(600_000L)
        assertEquals("stopping ends both", calls, host.calls.size)
        assertEquals(1, announced.size)
    }

    @Test fun `a feed check that hangs holds up no call and no full sweep`() = runTest {
        val feed = host.feed(1, "Deploys") { it.copy(push = FeedPush.NOTIFY) }
        host.report(feed, 1, "Old", at = seconds - 60)
        val sweeps = mutableListOf<Long>()
        val rings = mutableListOf<Long>()
        val watcher = DirectHostPushWatcher(
            dashboard = DashboardRequest { method, path, profile, query, body ->
                if (path == DirectHostPushWatcher.WAITING_PATH) sweeps += testScheduler.currentTime
                if (path == DirectHostPushWatcher.RINGS_PATH) rings += testScheduler.currentTime
                if (path.startsWith(FeedsApi.PATH)) host.request(method, path, profile, query, body) else JsonObject(emptyMap())
            },
            activeProfile = { "default" }, isSignedIn = { true }, memory = DirectPollMemory(store), onAlert = { announced += it },
            pollIntervalMs = { 300_000L }, feedsPollIntervalMs = { 60_000L }, ringsPollIntervalMs = { 70_000L }, ringProfiles = { listOf("default") },
            clock = { now + testScheduler.currentTime }, elapsedClock = { testScheduler.currentTime },
        )
        watcher.updateCallsEnabled("default", true)
        watcher.start(backgroundScope)
        runCurrent()
        host.before = { awaitCancellation() }
        advanceTimeBy(299_000L)
        assertTrue("calls are still looked for: $rings", rings.count { it > 60_000L } >= 3)
        host.before = {}
        host.report(feed, 2, "New", at = seconds + 90)
        advanceTimeBy(2_000L)
        assertEquals(listOf(0L, 300_000L), sweeps)
        assertEquals(listOf("New"), announced.map { it.body })
        watcher.stop()
    }

    @Test fun `a notification says when its report was filed`() {
        val manager = RuntimeEnvironment.getApplication().getSystemService(NotificationManager::class.java)
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val notifier = PushNotifier(RuntimeEnvironment.getApplication(), store, MemorySeenStore())
        fun shownAt(n: Int, filed: Double): Long {
            notifier.postDirectNotification(
                DirectAlert(
                    id = "feedreport:$n", type = "feed.report", profile = "work", sessionId = null, title = "Backups", body = "Report $n",
                    feed = routing(report = reportId(n)).getValue("feed").jsonObject, sentAtSeconds = filed,
                ),
            )
            return manager.activeNotifications.single().notification.`when`.also { manager.cancelAll() }
        }
        val filed = System.currentTimeMillis() / 1000 - 240.0
        assertEquals((filed * 1000).toLong(), shownAt(1, filed))
        // A host whose clock runs ahead doesn't put it in the future.
        assertTrue(shownAt(2, filed + 9_999) <= System.currentTimeMillis())
    }

    @Test fun `unreadable settings hold the alert back until they can be read`() = runBlocking {
        val feed = host.feed(1, "Backups") { it.copy(muted = true) }
        val watcher = watcher()
        watcher.pollOnce()
        host.report(feed, 1, "Muted", severity = FeedSeverity.CRITICAL, at = seconds + 1)
        host.before = { if (it.path.endsWith("/feeds")) throw DashboardHttpException(503, "busy") }
        watcher.pollOnce()
        assertTrue(announced.isEmpty())
        host.before = {}
        host.feeds.getValue("default").replaceAll { it.copy(muted = false) }
        watcher.pollOnce()
        assertEquals(listOf("Muted"), announced.map { it.body })
    }

    @Test fun `after days away only the newest of the last day notify`() = runBlocking {
        val feed = host.feed(1, "Deploys") { it.copy(push = FeedPush.NOTIFY) }
        watcher().pollOnce()
        repeat(30) { host.report(feed, 100 + it, "Report $it", at = seconds + it) }
        watcher().pollOnce()
        assertEquals((10 until 30).map { "Report $it" }, announced.map { it.body })
        announced.clear()
        host.report(feed, 200, "Stale", at = seconds + 60)
        now += 3 * 24 * 60 * 60 * 1000L
        host.report(feed, 201, "Fresh", at = seconds)
        watcher().pollOnce()
        assertEquals(listOf("Fresh"), announced.map { it.body })
    }

    @Test fun `a critical report behind a burst still notifies`() = runBlocking {
        val burst = host.feed(1, "Deploys")
        val checks = host.feed(2, "Checks")
        watcher().pollOnce()
        host.report(checks, 1, "Disk full", severity = FeedSeverity.CRITICAL, at = seconds + 1)
        repeat(40) { host.report(burst, 100 + it, "Report $it", at = seconds + 2 + it) }
        repeat(2) { watcher().pollOnce() }
        assertEquals(listOf("Disk full"), announced.map { it.body })
    }

    @Test fun `a report filed while the critical ones are read is not passed over`() = runBlocking {
        val deploys = host.feed(1, "Deploys") { it.copy(push = FeedPush.NOTIFY) }
        watcher().pollOnce()
        repeat(25) { host.report(deploys, 100 + it, "Report $it", at = seconds + 1 + it) }
        host.before = {
            if (it.query["severity"] == "critical") {
                host.before = {}
                host.report(deploys, 200, "Between", at = seconds + 100)
                host.report(deploys, 201, "Late critical", at = seconds + 101, severity = FeedSeverity.CRITICAL)
            }
        }
        repeat(2) { watcher().pollOnce() }
        assertEquals(1, announced.count { it.body == "Between" })
        assertEquals(1, announced.count { it.body == "Late critical" })
    }

    @Test fun `history filled in as read neither notifies nor hides a new report`() = runBlocking {
        val money = host.feed(1, "Transactions")
        val deploys = host.feed(2, "Deploys") { it.copy(push = FeedPush.NOTIFY) }
        host.report(deploys, 1, "Before", at = seconds - 7_200, read = true)
        watcher().pollOnce()
        host.report(deploys, 2, "Deployed", at = seconds)
        repeat(300) { host.report(money, 100 + it, "Purchase $it", at = seconds + 1 - it * 600, read = true) }
        repeat(2) { watcher().pollOnce() }
        assertEquals(listOf("Deployed"), announced.map { it.body })
        assertEquals(0, FeedsApi(host).list("default").feeds.first { it.name == "Transactions" }.unread)
    }

    @Test fun `the relay and Direct Connection announce a report once between them`() {
        val manager = RuntimeEnvironment.getApplication().getSystemService(NotificationManager::class.java)
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val notifier = PushNotifier(RuntimeEnvironment.getApplication(), store, MemorySeenStore())
        fun direct(n: Int) = DirectAlert(
            id = "feedreport:$n", type = "feed.report", profile = "work", sessionId = null, title = "Backups", body = "Report $n",
            feed = routing(report = reportId(n)).getValue("feed").jsonObject,
        )
        fun relay(n: Int) = buildJsonObject {
            putJsonObject("aps") { putJsonObject("alert") { put("title", "Backups"); put("body", "Report $n") } }
            put("conduit", JsonObject(routing(report = reportId(n)) + ("level" to JsonPrimitive("time-sensitive"))))
        }
        notifier.postDirectNotification(direct(1))
        assertEquals(1, manager.activeNotifications.size)
        manager.cancelAll()
        notifier.handle(relay(1), "relay-1")
        assertEquals(0, manager.activeNotifications.size)
        notifier.handle(relay(2), "relay-2")
        assertEquals(listOf("approvals"), manager.activeNotifications.map { it.notification.channelId })
        manager.cancelAll()
        notifier.postDirectNotification(direct(2))
        assertEquals(0, manager.activeNotifications.size)
    }

    @Test fun `an answer without reports is not taken for an empty Inbox`() = runBlocking {
        val feed = host.feed(1, "Deploys") { it.copy(push = FeedPush.NOTIFY) }
        host.report(feed, 1, "Old", at = seconds - 60)
        var broken = true
        val watcher = DirectHostPushWatcher(
            dashboard = DashboardRequest { method, path, profile, query, body ->
                if (broken || "/feeds" !in path) JsonObject(emptyMap()) else host.request(method, path, profile, query, body)
            },
            activeProfile = { "default" }, isSignedIn = { true }, memory = DirectPollMemory(store), onAlert = { announced += it }, clock = { now },
        )
        watcher.pollOnce()
        broken = false
        repeat(2) { watcher.pollOnce() }
        assertTrue(announced.isEmpty())
    }

    @Test fun `each dashboard and profile keeps its own place`() = runBlocking {
        val feed = host.feed(1, "Deploys", "work") { it.copy(push = FeedPush.NOTIFY) }
        host.report(feed, 1, "Seen on home", "work", at = seconds + 1)
        val watcher = watcher(listOf("default", "work"))
        watcher.pollOnce()
        host.report(feed, 2, "New", "work", at = seconds + 2)
        dashboard = "other"
        watcher.clearReplyCursors()
        watcher.pollOnce()
        assertTrue("another dashboard starts quiet", announced.isEmpty())
        dashboard = "home"
        watcher.clearReplyCursors()
        watcher.pollOnce()
        assertEquals(listOf("work" to "New"), announced.map { it.profile to it.body })
    }

    @Test fun `a plugin without feeds is never asked`() = runBlocking {
        watcher(feedsAllowed = false).pollOnce()
        assertTrue(host.calls.isEmpty())
    }

    private fun routing(feed: String = feedId(1), report: String = reportId(2), type: String = "feed.report") = buildJsonObject {
        put("type", type)
        put("profile", "work")
        put("dashboard_id", "home-id")
        put("summary", "Private words")
        putJsonObject("feed") { put("id", feed); put("report", report); put("name", "Backups"); put("severity", "critical") }
    }

    @Test fun `a tap carries ids only and refuses odd ones`() {
        val tap = NotificationActions.routingTap(routing())!!
        assertEquals(FeedReportTap(feedId(1), reportId(2), "home-id"), tap.feedReport)
        assertNull(tap.description)
        assertNull(NotificationActions.routingTap(routing(report = "../../x"))!!.feedReport)
        assertNull(NotificationActions.routingTap(routing(feed = ""))!!.feedReport)
        assertNull(NotificationActions.routingTap(routing(type = "response.ready").let { JsonObject(it + ("session_id" to it.getValue("profile"))) })!!.feedReport)
        val nested = buildJsonObject {
            putJsonObject("conduit") { put("type", "feed.report"); put("profile", "work"); put("dashboard_id", "home-id") }
            putJsonObject("body") { put("conduit", routing()) }
        }
        assertEquals(tap, NotificationActions.routingTap(NotificationE2E.plaintextRouting(nested)))
    }

    private val home = SavedDashboardEntry("a", "https://home.example", username = "ada", modeType = "password", password = "pw")
    private val other = SavedDashboardEntry("b", "https://other.example", username = "ada", modeType = "password", password = "pw")
    private val switched = mutableListOf<String>()

    private fun open(
        tap: PushTap,
        signedIn: String? = "home-id",
        saved: List<SavedDashboardEntry> = listOf(home, other),
        locked: Boolean = false,
    ) = resolveFeedTap(tap, signedIn, saved, { if (it.id == "a") "home-id" else "other-id" }, { locked }, {}) { entry, _: Credentials -> switched += entry.id }

    private fun tap(dashboard: String?) =
        PushTap("surface", "work", type = "feed.report", feedReport = FeedReportTap(feedId(1), reportId(2), dashboard))

    @Test fun `a tap opens its report where it came from`() {
        assertEquals(FeedTapOutcome.Open(FeedRoutes.report("home-id", "work", feedId(1), reportId(2))), open(tap("home-id")))
        assertTrue(switched.isEmpty())
        assertEquals(FeedTapOutcome.Open(FeedRoutes.report("other-id", "work", feedId(1), reportId(2)), switched = true), open(tap("other-id")))
        assertEquals(listOf("b"), switched)
        assertEquals(FeedTapOutcome.AwaitingUnlock, open(tap("other-id"), locked = true))
        assertEquals(1, switched.size)
    }

    @Test fun `a tap from nowhere known is said not guessed`() {
        assertTrue(open(tap("gone-id")) is FeedTapOutcome.CannotOpen)
        assertTrue(open(tap("other-id"), saved = listOf(home, other.copy(signedIn = false))) is FeedTapOutcome.CannotOpen)
        assertTrue(open(tap(null)) is FeedTapOutcome.CannotOpen)
        assertEquals(FeedTapOutcome.Open(FeedRoutes.report("home-id", "work", feedId(1), reportId(2))), open(tap(null), saved = listOf(home)))
        assertEquals(FeedTapOutcome.Open(ROUTE_INBOX), open(tap("home-id").copy(feedReport = null)))
        assertFalse(switched.isNotEmpty())
    }
}
