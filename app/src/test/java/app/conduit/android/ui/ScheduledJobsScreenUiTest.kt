package app.conduit.android.ui

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.conduit.android.data.AppStrings
import app.conduit.android.data.CronApi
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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    private fun cron() = CronApi(DashboardHttp(server.url("/").toString(), AuthMode.Token("tok"), OkHttpClient()))

    private fun waitForText(text: String) = composeRule.waitUntil(10_000) {
        composeRule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    }
}
