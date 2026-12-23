package app.conduit.android.ui

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.conduit.android.data.AppStrings
import app.conduit.android.data.CronApi
import app.conduit.android.data.CronJob
import app.conduit.android.data.NotifierPluginCapabilities
import app.conduit.android.net.AuthMode
import app.conduit.android.net.DashboardHttp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

private val ALL_FIVE = MockResponse().setBody(
    """{"ok":true,"runs":[{"session_id":"s1","outcome":"delivered"},
    {"session_id":"s2","outcome":"muted","reason":"nothing_to_report"},
    {"session_id":"s3","outcome":"failed","reason":"unreachable"},
    {"session_id":"s4","outcome":"uncertain","reason":"host_stopped"},
    {"session_id":"s5","outcome":"pending"}]}""",
)

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h640dp")
class ScheduledJobsScreenUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val server = MockWebServer()

    @Before
    fun setUp() {
        AppStrings.resolver = null
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `a failed first load offers a retry and does not claim there are no jobs`() {
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setBody("[]"))
        val api = cron()
        val connection = object : ConduitConnection by FakeConnection() {
            override fun cronApi() = api
        }
        composeRule.setContent { MaterialTheme { ScheduledJobsScreen(connection) } }

        waitForText("Try Again")
        composeRule.onNodeWithText("No Scheduled Jobs").assertDoesNotExist()

        composeRule.onNodeWithText("Try Again").performClick()
        waitForText("No Scheduled Jobs")
        composeRule.onNodeWithText("Try Again").assertDoesNotExist()
    }

    @Test
    fun `an older read that fails late leaves the refreshed list alone`() = runBlocking {
        val firstAsked = CountDownLatch(1)
        val refreshed = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            private val asked = AtomicInteger()
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (asked.incrementAndGet() > 1) return MockResponse().setBody("""[{"id":"j1","name":"Brief"}]""")
                firstAsked.countDown()
                refreshed.await(10, TimeUnit.SECONDS)
                return MockResponse().setResponseCode(503)
            }
        }
        val controller = ScheduledController(cron(), "default", RuntimeEnvironment.getApplication())

        val older = launch { controller.load() }
        withContext(Dispatchers.IO) { firstAsked.await(10, TimeUnit.SECONDS) }
        controller.load()
        refreshed.countDown()
        older.join()

        assertEquals("j1", controller.jobs.single().id)
        assertNull(controller.error)
        assertFalse(controller.loading)
    }

    @Test
    fun `run history adds what each notification came to, with one read for all runs`() {
        val host = RunHistoryHost(outcomes = ALL_FIVE)
        openHistory(host, serves = true)

        waitForText("Notified")
        listOf(
            "Not notified · Nothing to report", "Notification failed · Relay unreachable",
            "May not have notified", "Notifying…",
        ).forEach { composeRule.onNodeWithText(it).assertExists() }
        // Each outcome belongs to its run's item, and the rows are still not tappable.
        composeRule.onNodeWithText("Run one").assert(hasText("Notified")).assertHasNoClickAction()
        composeRule.onNodeWithText("Run six").assertHasNoClickAction()
        composeRule.onNodeWithText("Not notified · Notifications off").assertDoesNotExist()
        assertEquals(1, host.outcomeReads.get())
    }

    @Test
    fun `a host that doesn't report outcomes is not asked and the history shows as before`() {
        val host = RunHistoryHost(outcomes = ALL_FIVE)
        openHistory(host, serves = false)

        waitForText("Run one")
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Run six").assertExists()
        composeRule.onNodeWithText("Notified", substring = true).assertDoesNotExist()
        assertEquals(0, host.outcomeReads.get())
    }

    @Test
    fun `a missing, failing, silent or unreadable outcome read leaves the runs usable`() = runBlocking {
        listOf(
            MockResponse().setResponseCode(404),
            MockResponse().setResponseCode(500),
            MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE),
            MockResponse().setBody("<html>not json</html>"),
            MockResponse().setBody("""{"ok":false}"""),
        ).forEach { answer ->
            val host = RunHistoryHost(outcomes = answer)
            server.dispatcher = host
            val controller = controller(outcomesTimeoutMs = 500)

            controller.loadRuns(CronJob(id = "j1"))

            assertEquals(1, host.outcomeReads.get())
            assertEquals(6, controller.runs.size)
            assertEquals(emptyList<String>(), controller.runs.mapNotNull { it.pushOutcome?.label })
            assertNull(controller.runsFailure)
            assertNull(controller.error)
        }
    }

    @Test
    fun `refreshing reads the outcomes once more and drops ones no longer recorded`() = runBlocking {
        val host = RunHistoryHost(outcomes = ALL_FIVE)
        server.dispatcher = host
        val controller = controller()
        controller.loadRuns(CronJob(id = "j1"))
        assertEquals("Notified", controller.runs.first().pushOutcome?.label)

        host.outcomes = MockResponse().setBody("""{"ok":true,"runs":[]}""")
        controller.loadRuns(CronJob(id = "j1"))

        assertNull(controller.runs.first().pushOutcome)
        assertEquals(2, host.outcomeReads.get())
    }

    @Test
    fun `without the capability the outcomes are never asked for`() = runBlocking {
        val host = RunHistoryHost(outcomes = ALL_FIVE)
        server.dispatcher = host
        val controller = ScheduledController(cron(), "default", RuntimeEnvironment.getApplication())

        controller.loadRuns(CronJob(id = "j1"))

        assertEquals(6, controller.runs.size)
        assertEquals(0, host.outcomeReads.get())
    }

    @Test
    fun `a late run history, or its failure, can't overwrite another job's`() = runBlocking {
        listOf(
            MockResponse().setBody("""{"runs":[{"id":"stale"}]}"""),
            MockResponse().setResponseCode(503),
        ).forEach { late ->
            val asked = CountDownLatch(1)
            val release = CountDownLatch(1)
            val host = RunHistoryHost(outcomes = ALL_FIVE)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if ("/jobs/j1/runs" !in request.path.orEmpty()) return host.dispatch(request)
                    asked.countDown()
                    release.await(10, TimeUnit.SECONDS)
                    return late
                }
            }
            val controller = controller()

            val older = launch { controller.loadRuns(CronJob(id = "j1")) }
            withContext(Dispatchers.IO) { asked.await(10, TimeUnit.SECONDS) }
            controller.loadRuns(CronJob(id = "j2"))
            release.countDown()
            older.join()

            assertEquals("j2", controller.runsJobId)
            assertEquals("s1", controller.runs.first().id)
            assertNull(controller.runsFailure)
            assertEquals(1, host.outcomeReads.get())
        }
    }

    @Test
    fun `a late outcome read can't overwrite a newer load or another job`() = runBlocking {
        for (next in listOf("j1", "j2")) {
            val asked = CountDownLatch(1)
            val release = CountDownLatch(1)
            val host = RunHistoryHost(outcomes = ALL_FIVE)
            server.dispatcher = object : Dispatcher() {
                private val reads = AtomicInteger()
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if ("push-outcomes" in request.path.orEmpty() && reads.incrementAndGet() == 1) {
                        asked.countDown()
                        release.await(10, TimeUnit.SECONDS)
                        return MockResponse().setBody("""{"ok":true,"runs":[{"session_id":"s1","outcome":"failed"}]}""")
                    }
                    return host.dispatch(request)
                }
            }
            val controller = controller()

            val older = launch { controller.loadRuns(CronJob(id = "j1")) }
            withContext(Dispatchers.IO) { asked.await(10, TimeUnit.SECONDS) }
            // The runs are already there while their outcomes are still being read.
            assertEquals(6, controller.runs.size)
            assertTrue(controller.runsLoaded)
            controller.loadRuns(CronJob(id = next))
            release.countDown()
            older.join()

            assertEquals(next, controller.runsJobId)
            assertEquals("Notified", controller.runs.first().pushOutcome?.label)
        }
    }

    private fun openHistory(host: RunHistoryHost, serves: Boolean) {
        server.dispatcher = host
        val api = cron()
        val fake = FakeConnection()
        if (serves) {
            fake.pluginCapabilities.value =
                NotifierPluginCapabilities.reported(setOf(NotifierPluginCapabilities.CAPABILITY_CRON_PUSH_OUTCOMES))
        }
        val connection = object : ConduitConnection by fake {
            override fun cronApi() = api
        }
        composeRule.setContent { MaterialTheme { ScheduledJobsScreen(connection) } }
        waitForText("Brief")
        composeRule.onNodeWithText("Brief").performClick()
    }

    /** One job with six runs; the last has no record. */
    private class RunHistoryHost(@Volatile var outcomes: MockResponse) : Dispatcher() {
        val outcomeReads = AtomicInteger()

        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.path.orEmpty()
            return when {
                "push-outcomes" in path -> outcomes.also { outcomeReads.incrementAndGet() }
                "/runs" in path -> MockResponse().setBody(
                    listOf("one", "two", "three", "four", "five", "six").mapIndexed { i, name ->
                        """{"id":"s${i + 1}","title":"Run $name","source":"cron"}"""
                    }.joinToString(",", """{"runs":[""", "]}"),
                )
                path.startsWith("/api/cron/jobs") -> MockResponse().setBody("""[{"id":"j1","name":"Brief"}]""")
                else -> MockResponse().setResponseCode(404)
            }
        }
    }

    private fun controller(outcomesTimeoutMs: Long = CronApi.OUTCOMES_TIMEOUT_MS) = ScheduledController(
        cron(outcomesTimeoutMs), "default", RuntimeEnvironment.getApplication(), servesPushOutcomes = { true },
    )

    private fun cron(outcomesTimeoutMs: Long = CronApi.OUTCOMES_TIMEOUT_MS) = CronApi(
        DashboardHttp(server.url("/").toString(), AuthMode.Token("tok"), OkHttpClient()),
        outcomesTimeoutMs = outcomesTimeoutMs,
    )

    private fun waitForText(text: String) = composeRule.waitUntil(10_000) {
        composeRule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    }
}
