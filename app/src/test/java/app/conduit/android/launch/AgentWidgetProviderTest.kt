package app.conduit.android.launch

import android.app.Application
import android.app.PendingIntent
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.res.Configuration.UI_MODE_NIGHT_NO
import android.content.res.Configuration.UI_MODE_NIGHT_YES
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.drawable.BitmapDrawable
import android.os.Bundle
import android.os.PersistableBundle
import android.util.SizeF
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.view.descendants
import app.conduit.android.ConduitApp
import app.conduit.android.R
import app.conduit.android.data.AgentWidgetAction
import app.conduit.android.data.AgentWidgetBinding
import app.conduit.android.data.AgentWidgetBlock
import app.conduit.android.data.AgentWidgetCodec
import app.conduit.android.data.AgentWidgetHealth
import app.conduit.android.data.AgentWidgetLogic
import app.conduit.android.data.AgentWidgetParse
import app.conduit.android.data.AgentWidgetRecord
import app.conduit.android.data.AgentWidgetSpec
import app.conduit.android.data.AgentWidgetState
import app.conduit.android.data.AgentWidgetStore
import app.conduit.android.data.AgentWidgetTap
import app.conduit.android.data.Connection
import app.conduit.android.data.Credentials
import app.conduit.android.data.DashboardRegistry
import app.conduit.android.data.InMemoryCredentialStore
import app.conduit.android.data.InMemoryRegistryStorage
import app.conduit.android.data.WidgetTotal
import app.conduit.android.data.choiceWidget
import app.conduit.android.data.todayWidget
import app.conduit.android.health.FakeSource
import app.conduit.android.net.AuthMode
import app.conduit.android.ui.permissions
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AgentWidgetProviderTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private var appWidgetId = 0

    private val spec = AgentWidgetParse.parse(
        """{
          "id": "water",
          "title": "Water",
          "blocks": [
            {"type": "text", "id": "status", "label": "Status", "value": "Up"},
            {"type": "counter", "id": "water", "label": "Water", "unit": "glasses", "step": 1, "value": 2},
            {"type": "button", "id": "restart", "label": "Restart", "action": {"kind": "prompt", "prompt": "Restart", "confirm": "Really?"}}
          ]
        }""",
    )!!

    @Before
    fun reset() {
        context.getSharedPreferences("conduit_agent_widgets", Context.MODE_PRIVATE).edit().clear().commit()
        val manager = AppWidgetManager.getInstance(context)
        appWidgetId = org.robolectric.Shadows.shadowOf(manager)
            .createWidget(AgentWidgetProvider::class.java, R.layout.widget_agent)
    }

    private fun inflate(appWidgetId: Int): View {
        val views = AgentWidgetProvider.views(context, appWidgetId)
        return views.apply(context, FrameLayout(context))
    }

    @Test
    fun unboundPlaceholderSaysHowToMakeOne() {
        val view = inflate(appWidgetId)
        val title = view.findViewById<TextView>(R.id.widget_agent_title)
        assertEquals("Conduit widget", title.text.toString())
        val empty = view.findViewById<TextView>(R.id.agent_empty_text)
        assertTrue(empty.text.toString().contains("Ask your agent"))
    }

    @Test
    fun startupRedrawPublishesFromTheWorker() = runBlocking {
        val spec = AgentWidgetParse.parse("""{"title":"Walk","colors":{"text":"#FFFFFF"},
            "blocks":[{"type":"progress","value":0.5}]}""")!!
        val record = AgentWidgetStore.createOrUpdate(context, spec, "dash", "default")
        AgentWidgetStore.bind(context, appWidgetId, record.id)
        kotlinx.coroutines.withContext(Dispatchers.IO) { AgentWidgetProvider.refreshAll(context) }
        val view = org.robolectric.Shadows.shadowOf(AppWidgetManager.getInstance(context)).getViewFor(appWidgetId)
        assertEquals("Walk", view.findViewById<TextView>(R.id.widget_agent_title).text)
    }

    @Test
    fun boundWidgetShowsItsBlocks() {
        val record = AgentWidgetStore.createOrUpdate(context, spec, "dash", "ada")
        AgentWidgetStore.bind(context, appWidgetId, record.id)
        val view = inflate(appWidgetId)
        assertEquals("Water", view.findViewById<TextView>(R.id.widget_agent_title).text.toString())
        val values = mutableListOf<String>()
        fun collect(v: View) {
            if (v is TextView) values += v.text.toString()
            if (v is android.view.ViewGroup) for (i in 0 until v.childCount) collect(v.getChildAt(i))
        }
        collect(view)
        assertTrue(values.contains("Up"))
        assertTrue(values.contains("2 glasses"))
        assertTrue(values.contains("Restart"))
    }

    @Test
    fun counterRefreshUpdatesFooterAndSettings() = runBlocking {
        val signedIn = signedInApp(Credentials("https://example.com", AuthMode.Token("test")))
        val counter = spec.copy(blocks = spec.blocks.filterIsInstance<AgentWidgetBlock.Counter>())
        val record = AgentWidgetStore.createOrUpdate(context, counter, signedIn.dashboardRegistry.activeId()!!, "default")
        AgentWidgetStore.bind(context, appWidgetId, record.id)
        val asked = System.currentTimeMillis()
        AgentWidgetRefresh.refresh(context, signedIn, record.id, manual = true)
        val latest = AgentWidgetStore.get(context, record.id)!!
        assertTrue(latest.state.updatedAt >= asked)
        assertEquals("Updated.", app.conduit.android.ui.refreshStatus(asked, latest, true))
        val footer = inflate(appWidgetId).findViewById<TextView>(R.id.widget_agent_footer)
        assertTrue(footer.text.startsWith("Updated "))
    }

    @Test
    fun counterTapUpdatesOnDeviceState() {
        val record = AgentWidgetStore.createOrUpdate(context, spec, "dash", "ada")
        AgentWidgetStore.bind(context, appWidgetId, record.id)
        val tap = Intent(context, AgentWidgetProvider::class.java).apply {
            action = AgentWidgetProvider.ACTION_TAP
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
            putExtra(AgentWidgetProvider.EXTRA_WIDGET_ID, record.id)
            putExtra(AgentWidgetProvider.EXTRA_BLOCK_ID, "water")
            putExtra(AgentWidgetProvider.EXTRA_TAP, AgentWidgetProvider.TAP_COUNTER_PLUS)
        }
        AgentWidgetProvider().onReceive(context, tap)
        val state = AgentWidgetStore.get(context, record.id)!!.state
        assertEquals(3, state.counters["water"])
        val tapMinus = Intent(tap).putExtra(AgentWidgetProvider.EXTRA_TAP, AgentWidgetProvider.TAP_COUNTER_MINUS)
        AgentWidgetProvider().onReceive(context, tapMinus)
        assertEquals(2, AgentWidgetStore.get(context, record.id)!!.state.counters["water"])
    }

    @Test
    fun destructiveButtonAsksForASecondTap() {
        val record = AgentWidgetStore.createOrUpdate(context, spec, "dash", "ada")
        AgentWidgetStore.bind(context, appWidgetId, record.id)
        val tap = Intent(context, AgentWidgetProvider::class.java).apply {
            action = AgentWidgetProvider.ACTION_TAP
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
            putExtra(AgentWidgetProvider.EXTRA_WIDGET_ID, record.id)
            putExtra(AgentWidgetProvider.EXTRA_BLOCK_ID, "restart")
            putExtra(AgentWidgetProvider.EXTRA_TAP, AgentWidgetProvider.TAP_BUTTON)
        }
        AgentWidgetProvider().onReceive(context, tap)
        assertTrue(AgentWidgetStore.isConfirmArmed(context, confirmKey(record)))
        val view = inflate(appWidgetId)
        val values = mutableListOf<String>()
        fun collect(v: View) {
            if (v is TextView) values += v.text.toString()
            if (v is android.view.ViewGroup) for (i in 0 until v.childCount) collect(v.getChildAt(i))
        }
        collect(view)
        assertTrue(values.contains("Really?"))
        // The button gets its own label back when the second tap is too late.
        val redraw = context.getSystemService(JobScheduler::class.java)!!.getPendingJob(AgentWidgetJobService.JOB_REDRAW)!!
        assertTrue(redraw.extras.getLong("at") - System.currentTimeMillis() in 1..AgentWidgetLogic.CONFIRM_WINDOW_MS + 1)
        // The second tap consumes the arm and schedules the prompt job instead of arming again.
        AgentWidgetProvider().onReceive(context, tap)
        assertFalse(AgentWidgetStore.isConfirmArmed(context, confirmKey(record)))
    }

    private fun confirmKey(record: AgentWidgetRecord, prompt: String = "Restart"): String =
        AgentWidgetStore.confirmKey(appWidgetId, record, "restart", AgentWidgetAction.Prompt(prompt, "Really?"))

    private fun buttonTap(widgetId: String, placement: Int = appWidgetId) =
        Intent(context, AgentWidgetProvider::class.java).apply {
            action = AgentWidgetProvider.ACTION_TAP
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, placement)
            putExtra(AgentWidgetProvider.EXTRA_WIDGET_ID, widgetId)
            putExtra(AgentWidgetProvider.EXTRA_BLOCK_ID, "restart")
            putExtra(AgentWidgetProvider.EXTRA_TAP, AgentWidgetProvider.TAP_BUTTON)
        }

    @Test
    fun anEditedPromptNeedsItsOwnFirstTap() {
        val record = AgentWidgetStore.createOrUpdate(context, spec, "dash", "ada")
        AgentWidgetStore.bind(context, appWidgetId, record.id)
        AgentWidgetProvider().onReceive(context, buttonTap(record.id))
        assertTrue(AgentWidgetStore.isConfirmArmed(context, confirmKey(record)))
        val edited = AgentWidgetParse.parse(AgentWidgetParse.toJson(spec).toString().replace("\"Restart\",\"confirm\"", "\"Wipe the disk\",\"confirm\""))!!
        AgentWidgetStore.updateSpec(context, record.id, edited)
        // The old arm doesn't cover the new prompt: this tap arms it instead of running it.
        AgentWidgetProvider().onReceive(context, buttonTap(record.id))
        assertTrue(AgentWidgetStore.isConfirmArmed(context, confirmKey(record, "Wipe the disk")))
    }

    @Test
    fun aButtonOfAnotherProfileNeedsItsOwnFirstTapAndSaysItsLastRunWasInterrupted() {
        val first = AgentWidgetStore.createOrUpdate(context, spec, "dash", "ada")
        AgentWidgetStore.bind(context, appWidgetId, first.id)
        AgentWidgetStore.updateState(context, first.id) { it.copy(values = mapOf("restart" to "…"), running = mapOf("restart" to 1L)) }
        AgentWidgetProvider().onReceive(context, buttonTap(first.id))
        assertTrue(AgentWidgetStore.isConfirmArmed(context, confirmKey(first)))
        val moved = AgentWidgetStore.createOrUpdate(context, spec, "dash", "roman")
        assertFalse(AgentWidgetStore.isConfirmArmed(context, confirmKey(moved)))
        assertEquals("Interrupted — check the chat", inflate(appWidgetId).findViewById<TextView>(R.id.agent_button_result).text.toString())
    }

    @Test
    fun aTapFromADisplacedPlacementDoesNothing() {
        val record = AgentWidgetStore.createOrUpdate(context, spec, "dash", "ada")
        AgentWidgetStore.bind(context, appWidgetId, record.id)
        val other = org.robolectric.Shadows.shadowOf(AppWidgetManager.getInstance(context))
            .createWidget(AgentWidgetProvider::class.java, R.layout.widget_agent)
        AgentWidgetStore.bind(context, other, record.id)
        val replacement = AgentWidgetStore.createOrUpdate(context, spec.copy(id = null), "dash", "ada")
        AgentWidgetStore.bind(context, appWidgetId, replacement.id)
        AgentWidgetProvider().onReceive(context, buttonTap(record.id, placement = appWidgetId))
        assertFalse(AgentWidgetStore.isConfirmArmed(context, confirmKey(record)))
    }

    @Test
    fun aSpecNamingAnotherDashboardsWidgetBecomesANewWidget() {
        val mine = AgentWidgetStore.createOrUpdate(context, spec, "dash-A", "ada")
        AgentWidgetStore.bind(context, appWidgetId, mine.id)
        val theirs = AgentWidgetStore.createOrUpdate(context, spec.copy(title = "Hijack"), "dash-B", "ada")
        assertTrue(mine.id != theirs.id)
        assertEquals("Water", AgentWidgetStore.get(context, mine.id)!!.spec.title)
        assertEquals(appWidgetId, AgentWidgetStore.get(context, mine.id)!!.placements.single())
        assertTrue(theirs.placements.isEmpty())
    }

    @Test
    fun aWidgetSavedForAnotherProfileDropsWhatTheLastOnesSourcesSaid() {
        val first = AgentWidgetStore.createOrUpdate(context, spec, "dash", "ada")
        fun say(text: String) = AgentWidgetStore.updateState(context, first.id, first.nonce) {
            it.copy(values = mapOf("status" to text), data = JsonObject(emptyMap()), counters = mapOf("water" to 5), callsToday = 4)
        }
        say("Ada's")
        assertEquals("Ada's", AgentWidgetStore.createOrUpdate(context, spec, "dash", "ada").state.values["status"])
        val moved = AgentWidgetStore.createOrUpdate(context, spec, "dash", "roman")
        assertEquals(AgentWidgetState(counters = mapOf("water" to 5), callsToday = 4), moved.state)
        // A refresh that was still running for the first profile can't save its answer any more.
        assertNull(say("Ada's again"))
        assertEquals(moved, AgentWidgetStore.get(context, first.id))
    }

    @Test
    fun callReservationsAreStoredBeforeTheCall() {
        val record = AgentWidgetStore.createOrUpdate(context, spec, "dash", "ada")
        repeat(AgentWidgetLogic.DAILY_CALL_CAP) { assertTrue(AgentWidgetStore.reserveCall(context, record.id)) }
        assertFalse(AgentWidgetStore.reserveCall(context, record.id))
        assertEquals(AgentWidgetLogic.DAILY_CALL_CAP, AgentWidgetStore.get(context, record.id)!!.state.callsToday)
    }

    @Test
    @Suppress("DEPRECATION")
    fun pinDialogPreviewsTheWidgetItself() {
        val record = AgentWidgetStore.createOrUpdate(context, spec, "dash", "ada")
        val views = AgentWidgetProvider.pinExtras(context, record)
            .getParcelable<android.widget.RemoteViews>(AppWidgetManager.EXTRA_APPWIDGET_PREVIEW)!!
        val root = views.apply(context, FrameLayout(context)) as ViewGroup
        val texts = root.descendants.filterIsInstance<TextView>().map { it.text.toString() }.toList()
        assertTrue(texts.toString(), texts.containsAll(listOf("Water", "Up", "Restart")))
        assertFalse(root.hasOnClickListeners() || root.descendants.any { it.hasOnClickListeners() })
    }

    @Test
    fun pinCallbackBindsTheCardsWidgetNotTheNewest() {
        val older = AgentWidgetStore.createOrUpdate(context, spec, "dash", "ada")
        AgentWidgetStore.createOrUpdate(context, spec.copy(id = null, title = "Newer"), "dash", "ada", now = System.currentTimeMillis() + 1000)
        AgentWidgetStore.setPendingPin(context, older.id)
        assertEquals(older.id, AgentWidgetStore.bindUnplaced(context, appWidgetId)?.id)
    }

    @Test
    fun pinCallbackBindsThePlacement() {
        val record = AgentWidgetStore.createOrUpdate(context, spec, "dash", "ada")
        val pinned = Intent(context, AgentWidgetProvider::class.java).apply {
            action = AgentWidgetProvider.ACTION_PINNED
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
            putExtra(AgentWidgetProvider.EXTRA_WIDGET_ID, record.id)
            putExtra(AgentWidgetProvider.EXTRA_NONCE, record.nonce)
        }
        AgentWidgetProvider().onReceive(context, pinned)
        assertEquals(record.id, AgentWidgetStore.recordForAppWidget(context, appWidgetId)?.id)
    }

    @Test
    fun aDeletedWidgetsLatePinCallbackDoesNotPlaceItsSuccessor() {
        val old = AgentWidgetStore.createOrUpdate(context, spec, "dash", "ada")
        AgentWidgetStore.delete(context, old.id)
        val successor = AgentWidgetStore.createOrUpdate(context, spec, "dash", "ada")
        assertEquals(old.id, successor.id) // the agent's id is reused…
        assertTrue(old.nonce != successor.nonce) // …but the record is not the same one
        val late = Intent(context, AgentWidgetProvider::class.java).apply {
            action = AgentWidgetProvider.ACTION_PINNED
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
            putExtra(AgentWidgetProvider.EXTRA_WIDGET_ID, old.id)
            putExtra(AgentWidgetProvider.EXTRA_NONCE, old.nonce)
        }
        AgentWidgetProvider().onReceive(context, late)
        assertNull(AgentWidgetStore.recordForAppWidget(context, appWidgetId))
        assertFalse(AgentWidgetStore.reserveCall(context, successor.id, nonce = old.nonce))
    }

    @Test
    fun twoPlacementsShareEditsAnswersAndUndo() {
        val manager = org.robolectric.Shadows.shadowOf(AppWidgetManager.getInstance(context))
        val other = manager.createWidget(AgentWidgetProvider::class.java, R.layout.widget_agent)
        val saved = AgentWidgetStore.createOrUpdate(context, reversible, "dash", "default")
        AgentWidgetStore.bind(context, appWidgetId, saved.id)
        val provider = AgentWidgetProvider()
        val scheduler = context.getSystemService(JobScheduler::class.java)!!
        provider.onReceive(context, Intent(AgentWidgetProvider.ACTION_PINNED).apply {
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, other)
            putExtra(AgentWidgetProvider.EXTRA_WIDGET_ID, saved.id)
            putExtra(AgentWidgetProvider.EXTRA_NONCE, saved.nonce)
        })
        assertNull(scheduler.getPendingJob(AgentWidgetJobService.JOB_ID_REFRESH_NOW))
        val ids = setOf(appWidgetId, other)
        assertEquals(ids, AgentWidgetStore.all(context).single().placements)
        AgentWidgetStore.updateSpec(context, saved.id, reversible.copy(title = "Jobs"))
        AgentWidgetProvider.refreshRecord(context, saved.id)
        fun view(id: Int) = manager.getViewFor(id)
        for (id in ids) assertEquals("Jobs", view(id).findViewById<TextView>(R.id.widget_agent_title).text)
        val done = tap(view(other).findViewById(R.id.agent_repeat_first))
        provider.onReceive(context, Intent(done).putExtra(AgentWidgetProvider.EXTRA_NONCE, "stale"))
        assertTrue(jobs().isEmpty())
        provider.onReceive(context, done)
        for (id in ids) {
            assertEquals("Book dentist", view(id).findViewById<TextView>(R.id.agent_repeat_text).text)
            assertEquals("Undo", view(id).findViewById<TextView>(R.id.agent_repeat_first).text)
        }
        val undo = tap(view(appWidgetId).findViewById(R.id.agent_repeat_first))
        provider.onReceive(context, Intent(undo).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, -1))
        assertEquals(1, jobs().size)
        provider.onReceive(context, undo)
        assertEquals(2, jobs().size)
        for (id in ids) assertEquals("Done", view(id).findViewById<TextView>(R.id.agent_repeat_first).text)
        provider.onDeleted(context, intArrayOf(other))
        assertEquals(setOf(appWidgetId), AgentWidgetStore.all(context).single().placements)
        assertNotNull(scheduler.getPendingJob(AgentWidgetJobService.JOB_ID_REFRESH))
        provider.onDeleted(context, intArrayOf(appWidgetId))
        assertTrue(AgentWidgetStore.all(context).single().placements.isEmpty())
        assertNull(scheduler.getPendingJob(AgentWidgetJobService.JOB_ID_REFRESH))
    }

    @Test
    fun aRemovedPlacementCannotSaveThroughTheRemainingOne() = runBlocking {
        val saved = AgentWidgetStore.createOrUpdate(context, reversible, "dash", "default")
        AgentWidgetStore.bind(context, appWidgetId, saved.id)
        AgentWidgetStore.bind(context, appWidgetId + 1, saved.id)
        AgentWidgetProvider().onReceive(context, tap(rows().findViewById(R.id.agent_repeat_first)))
        AgentWidgetStore.unbindAppWidget(context, appWidgetId)
        AgentWidgetJobService.savePage(context, ConduitApp(), jobs().single().extras)
        assertEquals("Save interrupted", AgentWidgetStore.get(context, saved.id)!!.state.error)
    }

    @Test
    fun twoPlacementsUseOnePromptPerSweep() = runBlocking {
        MockWebServer().use { server ->
            val ws = app.conduit.android.data.ConnectionTest().FakeServer { frame ->
                frame["id"]?.let { """{"jsonrpc":"2.0","id":$it,"result":{"session_id":"live","stored_session_id":"stored"}}""" }
            }
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest) =
                    if (request.path!!.startsWith("/api/ws")) MockResponse().withWebSocketUpgrade(ws)
                    else MockResponse().setBody("""{"messages":[{"id":1,"role":"assistant","content":"Sunny"}]}""")
            }
            val credentials = Credentials(server.url("/").toString().trimEnd('/'), AuthMode.Token("test"))
            val app = signedInApp(credentials)
            val daily = spec.copy(blocks = listOf(AgentWidgetBlock.Text("sky", null, "", AgentWidgetBinding.Prompt("Forecast"))))
            val saved = AgentWidgetStore.createOrUpdate(context, daily, app.dashboardRegistry.activeId()!!, "default")
            for (id in listOf(appWidgetId, appWidgetId + 1)) AgentWidgetStore.bind(context, id, saved.id)
            try {
                app.connection.signIn(credentials)
                kotlinx.coroutines.withTimeout(10_000) { AgentWidgetRefresh.refresh(context, app) }
                val state = AgentWidgetStore.all(context).single().state
                assertEquals("Sunny", state.values["sky"])
                assertEquals(1, state.callsToday)
                assertEquals(1, ws.rawFrames.count { "session.create" in it })
            } finally {
                app.connection.signOut()
                ws.closeServerSocketIfOpen()
            }
        }
    }

    @Test
    fun deletingAPlacementUnbindsButKeepsTheWidget() {
        val record = AgentWidgetStore.createOrUpdate(context, spec, "dash", "ada")
        AgentWidgetStore.bind(context, appWidgetId, record.id)
        AgentWidgetProvider().onDeleted(context, intArrayOf(appWidgetId))
        assertNull(AgentWidgetStore.recordForAppWidget(context, appWidgetId))
        assertNotNull(AgentWidgetStore.get(context, record.id))
    }

    @Test
    fun launcherAddedWidgetBindsToTheNewestUnplacedRecord() {
        val record = AgentWidgetStore.createOrUpdate(context, spec, "dash", "ada")
        val bound = AgentWidgetStore.bindUnplaced(context, appWidgetId)
        assertEquals(record.id, bound?.id)
        assertEquals(record.id, AgentWidgetStore.recordForAppWidget(context, appWidgetId)?.id)
    }

    @Test
    fun widgetPageLinkParsesOnlySafeIds() {
        assertEquals("water-1", AgentWidgetProvider.parseWidgetPageLink("conduit://widget-agent/water-1"))
        assertNull(AgentWidgetProvider.parseWidgetPageLink("conduit://widget-agent/../x"))
        assertNull(AgentWidgetProvider.parseWidgetPageLink("conduit://widget/v1/open"))
        assertNull(AgentWidgetProvider.parseWidgetPageLink("https://example.com/widget-agent/water"))
    }

    @Test
    fun editingASpecWithTheSameIdUpdatesInPlace() {
        val first = AgentWidgetStore.createOrUpdate(context, spec, "dash", "ada")
        val edited = spec.copy(title = "Water tracker")
        val second = AgentWidgetStore.createOrUpdate(context, edited, "dash", "ada")
        assertEquals(first.id, second.id)
        assertEquals("Water tracker", AgentWidgetStore.get(context, first.id)!!.spec.title)
        assertEquals(1, AgentWidgetStore.all(context).size)
    }

    @Test
    fun aRecreatedCardFindsTheWidgetItSaved() {
        val noId = spec.copy(id = null)
        val saved = AgentWidgetStore.createOrUpdate(context, noId, "dash", "ada")
        assertEquals(saved.id, AgentWidgetStore.findBySpec(context, noId, "dash")?.id)
        assertNull(AgentWidgetStore.findBySpec(context, noId, "other"))
        assertNull(AgentWidgetStore.findBySpec(context, noId.copy(title = "Other"), "dash"))
    }

    @Test
    fun aCardRecreatedAfterAnEditStillFindsItsWidget() {
        val noId = spec.copy(id = null)
        val saved = AgentWidgetStore.createOrUpdate(context, noId, "dash", "ada")
        val key = "msg-1:0"
        AgentWidgetStore.rememberCardRecordId(context, key, saved.id)
        // The user edits the widget on its page: the stored spec no longer matches the card's.
        AgentWidgetStore.updateSpec(context, saved.id, spec.copy(title = "Water tracker"))
        assertNull(AgentWidgetStore.findBySpec(context, noId, "dash"))
        // Show less / Show more recreates the card; it reads its record back by message and segment.
        val found = AgentWidgetStore.cardRecordId(context, key)?.let { AgentWidgetStore.get(context, it) }
        assertEquals(saved.id, found?.id)
        assertEquals("Water tracker", found?.spec?.title)
    }

    @Test
    fun callReservationsUseTheDayTheyAreGiven() {
        val record = AgentWidgetStore.createOrUpdate(context, spec, "dash", "ada")
        val day = 1_700_000_000_000L
        assertTrue(AgentWidgetStore.reserveCall(context, record.id, now = day))
        assertEquals(AgentWidgetLogic.today(day), AgentWidgetStore.get(context, record.id)!!.state.callsDate)
    }

    @Test
    @LooperMode(LooperMode.Mode.PAUSED)
    fun aTapOnTheTimeSaysUpdatingUntilTheRefreshEnds() {
        val record = AgentWidgetStore.createOrUpdate(context, spec, "dash", "default")
        AgentWidgetStore.updateState(context, record.id) { it.copy(updatedAt = System.currentTimeMillis()) }
        val id = Shadows.shadowOf(AppWidgetManager.getInstance(context)).createWidget(AgentWidgetProvider::class.java, R.layout.widget_agent)
        AgentWidgetStore.bind(context, id, record.id)
        fun footer() = Shadows.shadowOf(AppWidgetManager.getInstance(context)).getViewFor(id)
            .findViewById<TextView>(R.id.widget_agent_footer).text.toString()
        AgentWidgetProvider.refreshRecord(context, record.id)
        assertTrue(footer().startsWith("Updated"))
        AgentWidgetJobService.refreshNow(context, record.id, manual = true)
        assertEquals("Updating…", footer())
        // It ends with the refresh, but stays long enough to read.
        AgentWidgetJobService.refreshed(context, record.id)
        assertEquals("Updating…", footer())
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1))
        assertTrue(footer().startsWith("Updated"))
        // A refresh that never reports back does not leave it there.
        AgentWidgetJobService.refreshNow(context, record.id, manual = true)
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(31))
        assertTrue(footer().startsWith("Updated"))
        AgentWidgetJobService.refreshNow(context, record.id)
        assertTrue(footer().startsWith("Updated"))
    }

    @Test
    fun refreshCompletionsAreKeptPerWidget() {
        val before = AgentWidgetStore.refreshFinished.value
        AgentWidgetStore.noteRefreshFinished("a")
        AgentWidgetStore.noteRefreshFinished("b")
        val after = AgentWidgetStore.refreshFinished.value
        assertEquals((before["a"] ?: 0L) + 1L, after["a"])
        assertEquals((before["b"] ?: 0L) + 1L, after["b"])
    }

    @Test
    fun refreshStatusClearsWhenTheRefreshCouldNotCommit() {
        val record = AgentWidgetStore.createOrUpdate(context, spec, "dash", "ada")
        val asked = 1_000L
        val health = AgentWidgetHealth("today", "UTC", asked, mapOf("steps" to AgentWidgetHealth.Reading(0.0, asked)), false)
        val mixed = record.copy(spec = todayWidget.copy(health = setOf(WidgetTotal.STEPS)), state = AgentWidgetState(health = health))
        assertEquals("Health totals updated. The rest of the widget couldn't refresh.", app.conduit.android.ui.refreshStatus(asked, mixed, false))
        val local = mixed.copy(spec = mixed.spec.copy(binding = null))
        assertEquals("Health totals updated.", app.conduit.android.ui.refreshStatus(asked, local, true))
        assertEquals("Health totals couldn't update.", app.conduit.android.ui.refreshStatus(asked + 1, local, true))
        assertEquals("Updated.", app.conduit.android.ui.refreshStatus(asked, record.copy(state = record.state.copy(updatedAt = asked)), true))
        assertEquals("Up", app.conduit.android.ui.refreshStatus(asked, record.copy(state = record.state.copy(updatedAt = asked, error = "Up")), true))
        assertEquals(
            "Switch to this widget's dashboard to refresh it.",
            app.conduit.android.ui.refreshStatus(asked, record, false),
        )
        assertEquals(
            "Refresh didn't finish — check the widget.",
            app.conduit.android.ui.refreshStatus(asked, record, true),
        )
    }

    private val weight = AgentWidgetParse.parse(
        """{
          "id": "weight", "title": "$.name", "show_title": false,
          "binding": {"kind": "cron", "job": "weight-widget"},
          "blocks": [
            {"type": "stat", "label": "Trend", "value": "$.trend", "unit": "kg", "delta": "$.change", "delta_good": "down"},
            {"type": "progress", "value": "$.progress", "end_label": "70 kg"},
            {"type": "chart", "label": "30 days", "goal": 72, "series": [{"points": "$.scale", "style": "dots"}, {"points": "$.smooth"}]},
            {"type": "list", "bullets": false, "items": "$.workout"}
          ]
        }""",
    )!!

    /** The launcher inflates these views with the platform's own rules, so each Android version gets a turn. */
    @Test
    @Config(sdk = [28, 31, 35])
    fun aRichWidgetIsDrawnFromItsData() {
        val record = AgentWidgetStore.createOrUpdate(context, weight, "dash", "ada")
        AgentWidgetStore.bind(context, appWidgetId, record.id)
        assertEquals("…", inflate(appWidgetId).findViewById<TextView>(R.id.agent_stat_value).text.toString())
        AgentWidgetStore.updateState(context, record.id) {
            it.copy(data = AgentWidgetParse.data("""{"name":"Weight","trend":73.2,"change":-0.8,"progress":0.6,"scale":[75,null,74],"smooth":[75,73.9,73.2],"workout":["Run"]}"""))
        }
        val view = inflate(appWidgetId)
        fun text(id: Int) = view.findViewById<TextView>(id)
        assertEquals("73.2", text(R.id.agent_stat_value).text.toString())
        assertEquals("kg", text(R.id.agent_stat_unit).text.toString())
        assertEquals("▼ 0.8", text(R.id.agent_stat_delta).text.toString())
        assertEquals("down 0.8", text(R.id.agent_stat_delta).contentDescription)
        assertEquals(context.getColor(R.color.widget_agent_good), text(R.id.agent_stat_delta).currentTextColor)
        assertEquals(View.GONE, text(R.id.agent_stat_caption).visibility)
        assertEquals("60%", text(R.id.agent_progress_percent).text.toString())
        assertEquals(60, view.findViewById<ProgressBar>(R.id.agent_progress_bar).progress)
        val chart = view.findViewById<ImageView>(R.id.agent_chart_image)
        assertEquals("30 days, from 75 to 73.2, goal 72", chart.contentDescription)
        assertNotNull(chart.drawable)
        assertEquals(PorterDuffColorFilter(context.getColor(R.color.widget_agent_accent), PorterDuff.Mode.SRC_ATOP), chart.colorFilter)
        assertEquals("Run", text(R.id.agent_list_items).text.toString())
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aLongNumberIsCutBeforeItsUnitAndChange() {
        fun statRow(value: String): List<View> {
            val stat = AgentWidgetParse.parse(
                """{"id":"s","title":"T","blocks":[{"type":"stat","value":"$value","unit":"kg","delta":"-0.8"}]}""",
            )!!
            val id = AgentWidgetStore.createOrUpdate(context, stat, "dash", "ada").id
            AgentWidgetStore.bind(context, appWidgetId, id)
            val view = inflate(appWidgetId)
            fun exactly(size: Int) = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)
            view.measure(exactly(180), exactly(200)) // 1 px is 1 dp here
            return listOf(R.id.agent_stat_value, R.id.agent_stat_unit, R.id.agent_stat_delta).map(view::findViewById)
        }
        val short = statRow("7").map { it.measuredWidth }
        val long = statRow("1234567890.12").map { it.measuredWidth }
        assertEquals(short.drop(1), long.drop(1))
        assertTrue("$long", long[0] > short[0] && long.sum() + 14 <= 180 - 2 * 14)
        assertTrue("a short number leaves no gap: $short", short[0] < 40)
    }

    @Test
    fun aHiddenTitleLeavesTheWholeWidgetToOpenItsPage() {
        val record = AgentWidgetStore.createOrUpdate(context, weight, "dash", "ada")
        AgentWidgetStore.bind(context, appWidgetId, record.id)
        val view = inflate(appWidgetId)
        assertEquals(View.GONE, view.findViewById<TextView>(R.id.widget_agent_title).visibility)
        view.findViewById<View>(R.id.widget_agent_root).performClick()
        val tap = org.robolectric.Shadows.shadowOf(RuntimeEnvironment.getApplication()).broadcastIntents.last()
        assertEquals(AgentWidgetProvider.TAP_TITLE, tap.getStringExtra(AgentWidgetProvider.EXTRA_TAP))
        // Without a widget there is a title again, also when the launcher reuses the old view.
        AgentWidgetStore.delete(context, record.id)
        AgentWidgetProvider.views(context, appWidgetId).reapply(context, view)
        assertEquals(View.VISIBLE, view.findViewById<TextView>(R.id.widget_agent_title).visibility)
    }

    @Test
    fun aChartIsAsWideAsItsPlacement() {
        val record = AgentWidgetStore.createOrUpdate(context, weight, "dash", "ada")
        AgentWidgetStore.bind(context, appWidgetId, record.id)
        AppWidgetManager.getInstance(context).updateAppWidgetOptions(
            appWidgetId,
            Bundle().apply { putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 328) },
        )
        val chart = inflate(appWidgetId).findViewById<ImageView>(R.id.agent_chart_image)
        assertEquals((300 * context.resources.displayMetrics.density).toInt(), (chart.drawable as BitmapDrawable).bitmap.width)
    }

    private fun place(json: String): AgentWidgetRecord {
        val record = AgentWidgetStore.createOrUpdate(context, AgentWidgetParse.parse(json)!!, "dash", "ada")
        AgentWidgetStore.bind(context, appWidgetId, record.id)
        return record
    }

    /** Android refuses a widget whose bitmaps take more than 1.5 times the screen's memory. */
    @Test
    fun manyChartsTakeNoMoreMemoryThanEight() {
        fun chartBytes(count: Int): Int {
            val chart = """{"type":"chart","series":[{"points":[1,2]}]}"""
            place("""{"id":"charts","title":"T","blocks":[${List(count) { chart }.joinToString(",")}]}""")
            val blocks = inflate(appWidgetId).findViewById<ViewGroup>(R.id.widget_agent_blocks)
            assertEquals(count, blocks.childCount)
            return (0 until count).sumOf { index ->
                val image = blocks.getChildAt(index).findViewById<ImageView>(R.id.agent_chart_image)
                (image.drawable as BitmapDrawable).bitmap.let { it.width * it.height * 4 }
            }
        }
        val eight = chartBytes(8)
        assertTrue(chartBytes(20) in eight * 9 / 10..eight)
    }

    /** The blocks of a widget with [lists] of so many items each and then [buttons], laid out [height] px tall. */
    private fun laidOut(lists: List<Int>, buttons: Int, height: Int, item: String = "line"): ViewGroup {
        val list = lists.map { items -> """{"type":"list","items":[${(1..items).joinToString(",") { "\"$item $it\"" }}]}""" }
        val button = List(buttons) { """{"type":"button","label":"Go","action":{"kind":"refresh"}}""" }
        place("""{"id":"l","title":"T","blocks":[${(list + button).joinToString(",")}]}""")
        val view = inflate(appWidgetId)
        fun exactly(size: Int) = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)
        view.measure(exactly(250), exactly(height))
        view.layout(0, 0, 250, height)
        return view.findViewById(R.id.agent_flow) ?: view.findViewById(R.id.widget_agent_blocks)
    }

    private fun ViewGroup.space() = (parent as View).height

    @Test
    @Config(sdk = [28, 31, 35])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun itemsThatWrapAreAllShownWhenThereIsRoom() {
        val rest = laidOut(listOf(20), buttons = 0, height = 2000, item = "an item with so many words that it needs a second line").getChildAt(1) as TextView
        assertTrue("${rest.lineCount} lines", rest.lineCount >= 28)
        assertEquals(rest.layout.height, rest.height - rest.paddingBottom)
        assertEquals(rest.text.length, rest.layout.getLineEnd(rest.lineCount - 1))
    }

    @Test
    @Config(sdk = [28, 31, 35])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aShortListBesideALongOneDoesNotPushTheButtonOut() {
        val all = laidOut(listOf(7, 20), buttons = 1, height = 2000)
        val rests = listOf(1, 3).map { all.getChildAt(it).height }
        val needed = 2000 - all.space() + all.getChildAt(4).bottom
        for (squeeze in listOf(rests.sum() / 4, rests.sum() / 2, rests.sum() * 3 / 4)) {
            val blocks = laidOut(listOf(7, 20), buttons = 1, height = needed - squeeze)
            val button = blocks.getChildAt(4)
            assertTrue("$squeeze px short: ${button.bottom} of ${blocks.space()}", button.height == all.getChildAt(4).height && button.bottom <= blocks.space())
        }
    }

    @Test
    @Config(sdk = [28, 31, 35])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aLongListGivesWayToTheBlocksAfterItButKeepsItsFirstItems() {
        fun laidOut(items: Int, buttons: Int, height: Int) = laidOut(listOf(items), buttons, height)
        val six = laidOut(items = 6, buttons = 1, height = 900)
        assertEquals(2, six.childCount)
        val tall = laidOut(items = 20, buttons = 1, height = 900)
        val rest = tall.findViewById<TextView>(R.id.agent_list_rest)
        assertEquals((7..20).joinToString("\n") { "• line $it" }, rest.text.toString())
        assertEquals(14, rest.lineCount)
        assertEquals(rest.layout.height, rest.height - rest.paddingBottom)
        assertTrue("the blocks stay together at the top", tall.getChildAt(2).bottom < tall.space())
        val short = laidOut(items = 20, buttons = 1, height = 250)
        assertTrue(short.findViewById<View>(R.id.agent_list_rest).height in 1 until rest.height)
        assertTrue(short.getChildAt(2).height > 0 && short.getChildAt(2).bottom <= short.space())
        val full = laidOut(items = 20, buttons = 5, height = 250)
        assertEquals(0, full.findViewById<View>(R.id.agent_list_rest).height)
        assertEquals(six.getChildAt(0).height, full.getChildAt(0).height)
    }

    @Test
    @Config(sdk = [28, 31, 35])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aLongListInAWidgetWithALayoutShowsAsManyWholeItemsAsFit() {
        val items = (1..20).joinToString(",") { "\"item $it\"" }
        val button = """{"type":"button","label":"Go","action":{"kind":"refresh"}"""
        fun shown(width: Int, height: Int, blocks: String): List<Int> {
            val root = layout(AgentWidgetParse.parse("""{"id":"l","title":"T","colors":{"background":"#FFFFFF","text":"#112233"},"blocks":[$blocks]}""")!!, width, height)
            val area = root.findViewById<View>(R.id.widget_agent_blocks)
            fun bottom(view: View) = view.bottom + generateSequence(view.parent as View) { it.parent as View }.takeWhile { it !== area }.sumOf { it.top }
            val go = root.findViewById<View>(R.id.agent_button_label)
            assertTrue("$width x $height loses the button", go.height > 0 && bottom(go) <= area.height)
            return (root as ViewGroup).descendants.filter { it.id == R.id.agent_list_items }.map { it as TextView }.map { list ->
                assertEquals((1..list.lineCount).joinToString("\n") { "• item $it" }, list.text.toString())
                assertEquals(list.layout.height, list.height)
                assertTrue("$width x $height cuts a list", bottom(list) <= area.height)
                if (list.lineCount < 20 && width < 560) assertTrue("room for another item", area.height - bottom(go) < list.lineHeight)
                assertEquals(android.graphics.Color.parseColor("#112233"), list.currentTextColor)
                list.lineCount
            }.toList()
        }
        val list = """{"type":"list","items":[$items]}"""
        val counts = listOf(260, 320, 400, 900).map { shown(330, it, "$list,$button}").single() }
        assertTrue("$counts", counts.first() >= 6 && counts.zipWithNext().all { (a, b) -> a < b } && counts.last() == 20)
        // Two lists on one line, and a list above a button at the foot of the other half.
        assertEquals(listOf(20, 20), shown(330, 900, "$list,${list.dropLast(1)},\"beside\":true},$button}"))
        val half = shown(700, 300, "$list,$button,\"side\":\"right\",\"place\":\"bottom\"}").single()
        assertTrue("$half", half in 6..19)
    }

    @Test
    fun aListThatGoesOnShowsItsFirstItemsWhole() {
        fun maxLines(items: Int): Int {
            place("""{"id":"l","title":"T","blocks":[{"type":"list","items":[${(1..items).joinToString(",")}]}]}""")
            return inflate(appWidgetId).findViewById<TextView>(R.id.agent_list_items).maxLines
        }
        assertEquals(6, maxLines(6))
        assertEquals(Int.MAX_VALUE, maxLines(7))
    }

    @Test
    fun aDailyWidgetIsStillLookedAtEveryHour() {
        place("""{"id":"daily","title":"T","refresh_minutes":1440,"blocks":[{"type":"text","value":"v"}]}""")
        AgentWidgetJobService.schedulePeriodic(context)
        val job = context.getSystemService(JobScheduler::class.java).getPendingJob(AgentWidgetJobService.JOB_ID_REFRESH)!!
        assertEquals(60 * 60_000L, job.intervalMillis)
    }

    @Test
    fun theStoredWidgetsAreParsedOnceBetweenChanges() {
        val record = place("""{"id":"once","title":"T","blocks":[{"type":"text","value":"v"}]}""")
        val read = AgentWidgetStore.all(context)
        assertSame(read, AgentWidgetStore.all(context))
        AgentWidgetStore.updateState(context, record.id) { it.copy(error = "new") }
        assertEquals("new", AgentWidgetStore.get(context, record.id)!!.state.error)
    }

    /** The launcher draws every pinned widget when the app starts: one that threw would keep Conduit from opening. */
    @Test
    fun aChartWithoutASeriesIsDrawnEmpty() {
        val goalOnly = AgentWidgetParse.parse("""{"id":"goal","title":"T","blocks":[{"type":"chart","goal":72,"series":"$.all"}]}""")!!
        val record = AgentWidgetStore.createOrUpdate(context, goalOnly, "dash", "ada")
        AgentWidgetStore.bind(context, appWidgetId, record.id)
        assertEquals("Chart, goal 72", inflate(appWidgetId).findViewById<ImageView>(R.id.agent_chart_image).contentDescription)
    }

    private fun layout(spec: AgentWidgetSpec, width: Int, height: Int): View {
        val record = AgentWidgetStore.createOrUpdate(context, spec, "dash", "default")
        AgentWidgetStore.bind(context, appWidgetId, record.id)
        AppWidgetManager.getInstance(context).updateAppWidgetOptions(appWidgetId, Bundle().apply {
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, width)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, height)
        })
        val root = inflate(appWidgetId)
        fun exact(n: Int) = View.MeasureSpec.makeMeasureSpec(n, View.MeasureSpec.EXACTLY)
        root.measure(exact(width), exact(height))
        root.layout(0, 0, width, height)
        return root
    }

    @Test
    fun aTapMadeWhileSignedOutIsNotKeptForTheNextSignIn() {
        AgentWidgetOpenBus.page.value = WidgetPageRequest("w", appWidgetId, "n", "today")
        BotLinkBus.set(ConduitBotLink("garden"))
        assertTrue(AgentWidgetOpenBus.dropSignedOut())
        assertNull(AgentWidgetOpenBus.page.value)
        // A link to a bot still opens after signing in: it names no dashboard.
        assertFalse(AgentWidgetOpenBus.dropSignedOut())
        assertEquals(ConduitBotLink("garden"), BotLinkBus.pending.value)
        BotLinkBus.set(ConduitBotLink("garden", "dash"))
        assertTrue(AgentWidgetOpenBus.dropSignedOut())
        assertNull(BotLinkBus.pending.value)
    }

    private fun rows() = inflate(appWidgetId).findViewById<ViewGroup>(R.id.widget_agent_blocks)

    private fun tap(view: View): Intent {
        assertTrue(view.performClick())
        return org.robolectric.Shadows.shadowOf(RuntimeEnvironment.getApplication()).broadcastIntents.last()
    }

    private fun signedInApp(credentials: Credentials): ConduitApp {
        val app = ConduitApp()
        val registry = DashboardRegistry(InMemoryRegistryStorage()).apply { upsert(credentials) }
        val store = InMemoryCredentialStore().apply { save(credentials) }
        ReflectionHelpers.setField(app, "dashboardRegistry", registry)
        ReflectionHelpers.setField(app, "connection", Connection(store, OkHttpClient(), app.appScope))
        return app
    }

    private fun nextTap() = org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(401))

    private fun jobs() = context.getSystemService(JobScheduler::class.java)!!.allPendingJobs
        .filter { it.extras.containsKey(AgentWidgetJobService.EXTRA_ACTION_KEY) }

    private fun afterSave(record: AgentWidgetRecord) = context.getSystemService(JobScheduler::class.java)!!.allPendingJobs.filter {
        it.extras.getString(AgentWidgetProvider.EXTRA_NONCE) == record.nonce && !it.extras.containsKey(AgentWidgetJobService.EXTRA_ACTION_KEY)
    }

    @Test
    fun oldSavedWidgetDrawsItsOriginalBlocks() {
        val saved = """[{"id":"water","dashboardId":"dash","profile":"default","appWidgetId":$appWidgetId,
            "nonce":"saved","spec":{"title":"Water","blocks":[
              {"type":"text","id":"note","value":"Waiting"},
              {"type":"counter","id":"water","label":"Water","unit":"glasses","value":0},
              {"type":"button","id":"log","label":"Log","action":{"kind":"prompt","prompt":"Log water"}}]},
            "state":{"values":{"note":"Today","log":"Saved"},"counters":{"water":3}}}]"""
        context.getSharedPreferences("conduit_agent_widgets", Context.MODE_PRIVATE).edit().putString("records", saved).apply()
        val view = inflate(appWidgetId)
        val blocks = view.findViewById<ViewGroup>(R.id.widget_agent_blocks)
        assertEquals(3, blocks.childCount)
        assertEquals("Water", view.findViewById<TextView>(R.id.widget_agent_title).text)
        assertEquals("Today", blocks.getChildAt(0).findViewById<TextView>(R.id.agent_text_value).text)
        assertEquals("3 glasses", blocks.getChildAt(1).findViewById<TextView>(R.id.agent_counter_value).text)
        assertEquals("Log", blocks.getChildAt(2).findViewById<TextView>(R.id.agent_button_label).text)
        assertEquals("Saved", blocks.getChildAt(2).findViewById<TextView>(R.id.agent_button_result).text)
        assertEquals("Tap to refresh", view.findViewById<TextView>(R.id.widget_agent_footer).text)
    }

    @Test
    fun promptButtonKeepsItsPendingIntentAddress() {
        val record = AgentWidgetStore.createOrUpdate(context, spec, "dash", "default")
        AgentWidgetStore.bind(context, appWidgetId, record.id)
        val intent = tap(rows().findViewById(R.id.agent_button_label))
        assertEquals("conduit-widget-tap://$appWidgetId/water/restart/button", intent.dataString)
        assertEquals("app.conduit.android.action.AGENT_WIDGET_TAP", intent.action)
        assertEquals(AgentWidgetProvider::class.java.name, intent.component?.className)
        assertNotNull(PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE))
    }

    @Test
    fun allClearFollowsTheLastTapAndAFailedSave() = runBlocking {
        val tasks = AgentWidgetParse.parse(
            """{"title":"Today","blocks":[
              {"type":"text","hide_if":"$.items","value":"All clear"},
              {"type":"repeat","show_if":"$.items","items":"$.items","text":"$.title","buttons":[
                {"label":"Done","action":{"kind":"page","page":"today","key":"tick.$.id","value":"done"}}]}]}""",
        )!!.copy(data = todayWidget.data)
        val record = AgentWidgetStore.createOrUpdate(context, tasks, "dash", "default")
        AgentWidgetStore.bind(context, appWidgetId, record.id)
        fun done() = AgentWidgetProvider().onReceive(context, tap(rows().findViewById(R.id.agent_repeat_first)))
        fun assertOneTask() {
            val list = rows()
            assertEquals(1, list.childCount)
            assertEquals("Done, Water the plants", list.findViewById<View>(R.id.agent_repeat_first).contentDescription)
            assertNull(list.findViewById<View>(R.id.agent_text_value))
        }
        done()
        assertOneTask()
        val first = jobs().single().id
        done()
        assertOneTask()
        assertEquals(1, jobs().size)
        nextTap()
        done()
        assertEquals(1, rows().childCount)
        assertEquals("All clear", rows().findViewById<TextView>(R.id.agent_text_value).text)

        // The dashboard is no longer active when the second save runs.
        val app = ConduitApp()
        ReflectionHelpers.setField(app, "dashboardRegistry", DashboardRegistry(InMemoryRegistryStorage()))
        AgentWidgetJobService.savePage(context, app, jobs().single { it.id != first }.extras)
        assertOneTask()
    }

    @Test
    @Config(sdk = [28, 35], qualifiers = "ldrtl")
    fun buttonsNameTheirItemAndKeepSeparateConfirmationsAndIntents() {
        val record = AgentWidgetStore.createOrUpdate(context, todayWidget, "dash", "default")
        AgentWidgetStore.bind(context, appWidgetId, record.id)
        for ((width, height) in listOf(180 to 110, 180 to 280, 540 to 280)) {
            AppWidgetManager.getInstance(context).updateAppWidgetOptions(appWidgetId, Bundle().apply {
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, width)
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, height)
            })
            val list = rows()
            assertEquals(if (height == 110) 1 else 2, list.childCount)
            if (height == 110) {
                val footer = inflate(appWidgetId).findViewById<TextView>(R.id.widget_agent_footer)
                assertEquals(View.VISIBLE, footer.visibility)
                assertEquals("Make taller for more", footer.text)
            }
            list.measure(View.MeasureSpec.makeMeasureSpec(width - 28, View.MeasureSpec.EXACTLY), 0)
            val first = list.getChildAt(0)
            val done = first.findViewById<TextView>(R.id.agent_repeat_first)
            assertEquals("Done, Book dentist", done.contentDescription)
            assertTrue(done.measuredHeight >= 48 && done.measuredWidth >= 48)
        }
        val list = rows()
        val first = list.getChildAt(0)
        val later = tap(first.findViewById(R.id.agent_repeat_second))
        val done = tap(first.findViewById(R.id.agent_repeat_first))
        val other = tap(list.getChildAt(1).findViewById(R.id.agent_repeat_second))
        assertEquals(3, setOf(done.data, later.data, other.data).size)
        val provider = AgentWidgetProvider()
        provider.onReceive(context, Intent(done).putExtra(AgentWidgetProvider.EXTRA_NONCE, "old"))
        provider.onReceive(context, later)
        assertTrue(jobs().isEmpty())
        assertEquals("Sure?", rows().getChildAt(0).findViewById<TextView>(R.id.agent_repeat_second).text)
        assertEquals("Later", rows().getChildAt(1).findViewById<TextView>(R.id.agent_repeat_second).text)
        provider.onReceive(context, later)
        assertEquals(1, jobs().size)
        assertEquals(1, rows().childCount)
    }

    @Test
    fun appLockHidesPageButtonsAndStopsOldTaps() {
        val app = ConduitApp()
        ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java)
            .apply { isAccessible = true }.invoke(app, context)
        val locked = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = app
        }
        val record = AgentWidgetStore.createOrUpdate(context, todayWidget.copy(chat = true), "dash", "default")
        AgentWidgetStore.bind(context, appWidgetId, record.id)
        val first = tap(rows().getChildAt(0).findViewById(R.id.agent_repeat_first))
        val chat = tap(inflate(appWidgetId).findViewById(R.id.widget_agent_chat))
        AgentWidgetStore.updateSpec(context, record.id, record.spec.copy(tap = AgentWidgetTap.Page("today")))
        val body = tap(inflate(appWidgetId).findViewById(R.id.widget_agent_root))
        val provider = AgentWidgetProvider()
        app.appLock.lockIfNeeded(Credentials("", null, requireBiometric = true))
        BotLinkBus.consume()
        provider.onReceive(locked, body)
        assertNull(AgentWidgetOpenBus.page.value)
        assertNull(org.robolectric.Shadows.shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity.data)
        provider.onReceive(locked, chat)
        assertNull(BotLinkBus.pending.value)
        provider.onReceive(locked, first)
        assertTrue(jobs().isEmpty())
        assertNull(AgentWidgetProvider.views(locked, appWidgetId).apply(context, FrameLayout(context)).findViewById<View>(R.id.agent_repeat_first))
    }

    @Test
    fun savesSurviveReorderingAndFinishIndependently() = runBlocking {
        MockWebServer().use { server ->
            val credentials = Credentials(server.url("/").toString(), AuthMode.Token("test"))
            val app = signedInApp(credentials)
            val registry = app.dashboardRegistry
            val record = AgentWidgetStore.createOrUpdate(context, todayWidget, registry.activeId()!!, "default")
            AgentWidgetStore.bind(context, appWidgetId, record.id)
            fun next() = requireNotNull(server.takeRequest(3, java.util.concurrent.TimeUnit.SECONDS))
            fun current() = AgentWidgetStore.get(context, record.id)!!
            suspend fun refresh(items: String) {
                server.enqueue(MockResponse().setBody("""{"data":{"items":$items}}"""))
                AgentWidgetRefresh.refresh(context, app, record.id)
                assertTrue(next().path!!.contains("/today/data?profile=default"))
            }
            val buttons = rows()
            val first = tap(buttons.getChildAt(0).findViewById(R.id.agent_repeat_first))
            val second = tap(buttons.getChildAt(1).findViewById(R.id.agent_repeat_first))
            val provider = AgentWidgetProvider()
            val reversed = """[{"id":"b","title":"Water the plants"},{"id":"a","title":"Book dentist"}]"""
            refresh(reversed)
            provider.onReceive(context, first)
            assertEquals("Water the plants", (current().shown.blocks.single() as AgentWidgetBlock.Repeat).text)
            provider.onReceive(context, first)
            nextTap()
            provider.onReceive(context, second)
            assertTrue(current().shown.blocks.isEmpty())
            assertEquals(2, jobs().size)
            assertTrue(jobs().all { it.isPersisted })
            val redraw = context.getSystemService(JobScheduler::class.java)!!.getPendingJob(AgentWidgetJobService.JOB_REDRAW)!!
            assertEquals(current().state.saving.values.min() + AgentWidgetLogic.ACTION_STALE_MS + 1, redraw.extras.getLong("at"))
            AgentWidgetJobService.refreshNow(context, "other", manual = true)
            for (job in jobs().reversed()) {
                server.enqueue(MockResponse().setBody("{}"))
                AgentWidgetJobService.savePage(context, app, job.extras)
            }
            val scheduler = context.getSystemService(JobScheduler::class.java)!!
            val manual = scheduler.getPendingJob(AgentWidgetJobService.JOB_ID_REFRESH_NOW)!!
            assertEquals("other", manual.extras.getString(AgentWidgetProvider.EXTRA_WIDGET_ID))
            assertEquals(1, afterSave(record).size)
            val saved = List(2) { next() }
            assertEquals(setOf("tick.a", "tick.b"), saved.map { it.path!!.substringBefore('?').substringAfterLast('/') }.toSet())
            assertTrue(saved.all { it.method == "PUT" && it.body.readUtf8() == """{"value":"done"}""" })
            refresh(reversed)
            val restored = AgentWidgetCodec.decodeList(AgentWidgetCodec.encodeList(listOf(current()))).single()
            assertTrue(restored.shown.blocks.isEmpty())
            assertFalse(restored.state.busy("tick.a", System.currentTimeMillis() + 86_401_000))
            refresh("[]")
            assertTrue(current().state.hidden.isEmpty())
            refresh(reversed)
            assertEquals(2, rows().childCount)
            nextTap()
            provider.onReceive(context, first)
            server.enqueue(MockResponse().setResponseCode(500))
            AgentWidgetJobService.savePage(context, app, jobs().last().extras)
            assertEquals(2, rows().childCount)
            assertEquals("The page didn't accept the save", current().state.error)
            assertEquals(current().state.error, inflate(appWidgetId).findViewById<TextView>(R.id.widget_agent_footer).text)
            nextTap()
            provider.onReceive(context, second)
            registry.upsert(credentials.copy(profile = "other"))
            AgentWidgetJobService.savePage(context, app, jobs().last().extras)
            AgentWidgetRefresh.refresh(context, app, record.id)
            assertEquals(2, rows().childCount)
            nextTap()
            provider.onReceive(context, first)
            ReflectionHelpers.setField(app, "dashboardRegistry", DashboardRegistry(InMemoryRegistryStorage()) { "other" }.apply {
                upsert(credentials)
            })
            AgentWidgetJobService.savePage(context, app, jobs().last().extras)
            assertEquals(2, rows().childCount)
            assertEquals(0, current().state.callsToday)
            assertEquals(7, server.requestCount)
        }
    }

    @Test
    fun standalonePageTapCannotSaveAChangedValueOrRunTwice() = runBlocking {
        val spec = AgentWidgetParse.parse(
            """{"title":"Today","data":{"value":"morning"},"blocks":[{"type":"button","label":"Save",
              "action":{"kind":"page","page":"today","key":"time","value":"$.value"}}]}""",
        )!!
        val server = MockWebServer()
        val app = signedInApp(Credentials(server.url("/").toString(), AuthMode.Token("test")))
        val record = AgentWidgetStore.createOrUpdate(context, spec, app.dashboardRegistry.activeId()!!, "default")
        AgentWidgetStore.bind(context, appWidgetId, record.id)
        val before = tap(rows().findViewById(R.id.agent_repeat_first))
        AgentWidgetStore.updateState(context, record.id) { it.copy(data = AgentWidgetParse.data("""{"value":"evening"}""")) }
        val after = tap(rows().findViewById(R.id.agent_repeat_first))
        val provider = AgentWidgetProvider()
        provider.onReceive(context, before)
        assertTrue(jobs().isEmpty())
        repeat(2) { provider.onReceive(context, after) }
        assertEquals("Saving…", inflate(appWidgetId).findViewById<TextView>(R.id.widget_agent_footer).text)
        assertEquals(1, jobs().size)
        // Not for ever, if the app was stopped before the save could run.
        val saving = AgentWidgetStore.get(context, record.id)!!.state.saving
        AgentWidgetStore.updateState(context, record.id) { it.copy(saving = saving.mapValues { 1L }) }
        assertEquals("Tap to refresh", inflate(appWidgetId).findViewById<TextView>(R.id.widget_agent_footer).text)
        AgentWidgetStore.updateState(context, record.id) { it.copy(saving = saving) }
        server.use {
            it.enqueue(MockResponse().setBody("{}"))
            AgentWidgetJobService.savePage(context, app, jobs().single().extras)
            assertEquals("""{"value":"evening"}""", requireNotNull(it.takeRequest(3, java.util.concurrent.TimeUnit.SECONDS)).body.readUtf8())
        }
        assertEquals("Saved", inflate(appWidgetId).findViewById<TextView>(R.id.widget_agent_footer).text)
        AgentWidgetStore.updateState(context, record.id) { it.copy(savedUntil = 1) }
        assertEquals("Tap to refresh", inflate(appWidgetId).findViewById<TextView>(R.id.widget_agent_footer).text)
    }

    @Test
    fun repeatedButtonsSpeakTheirChoicesAndRedrawAfterStaleTaps() = runBlocking {
        val record = AgentWidgetStore.createOrUpdate(context, choiceWidget, "dash", "default")
        AgentWidgetStore.bind(context, appWidgetId, record.id)
        val manager = AppWidgetManager.getInstance(context)
        manager.updateAppWidget(appWidgetId, AgentWidgetProvider.views(context, appWidgetId))
        fun button(row: Int, id: Int): TextView = org.robolectric.Shadows.shadowOf(manager).getViewFor(appWidgetId)
            .findViewById<ViewGroup>(R.id.widget_agent_blocks).getChildAt(row).findViewById(id)
        val first = R.id.agent_repeat_first
        val second = R.id.agent_repeat_second
        assertEquals("Tuesday", button(0, first).text)
        assertEquals("Thursday, Book dentist", button(0, second).contentDescription)
        assertEquals("Yes, Water the plants", button(1, first).contentDescription)
        assertEquals("No", button(1, second).text)

        val provider = AgentWidgetProvider()
        var shown = tap(button(0, second))
        fun refresh(label: String, code: String) {
            val data = AgentWidgetParse.data(
                """{"items":[{"id":"a","title":"Book dentist","yes":"Tuesday","no":"$label","code":"$code"}]}""",
            )
            AgentWidgetStore.updateState(context, record.id) { it.copy(data = data) }
        }
        fun changeAndTap(label: String, code: String) {
            refresh(label, code)
            provider.onReceive(context, shown)
            assertTrue(jobs().isEmpty())
            assertEquals(label, button(0, second).text)
            val redrawn = tap(button(0, second))
            assertTrue(shown.data != redrawn.data)
            shown = redrawn
        }
        changeAndTap("Friday", "thu") // Only the wording changed.
        changeAndTap("Friday", "fri") // Only the value changed.
        provider.onReceive(context, shown)
        assertEquals(1, jobs().size)

        refresh("Saturday", "fri")
        AgentWidgetJobService.savePage(context, ConduitApp(), jobs().single().extras)
        assertEquals("Changed — tap again", AgentWidgetStore.get(context, record.id)!!.state.error)
    }

    private val doneToken = AgentWidgetLogic.actionKey(AgentWidgetAction.Page("day", "done", "yes", null, "no"))

    private val reversible = AgentWidgetParse.parse(
        """{"title":"Today","blocks":[{"type":"repeat","items":"$.items","text":"$.title","buttons":[
           {"label":"Done","action":{"kind":"page","page":"today","key":"tick.$.id","value":"done","undo":"$.id"}}]}]}""",
    )!!.copy(data = todayWidget.data)

    @Test
    fun eachRowCanUndoOnceInEitherOrderAcrossRefreshes() {
        val provider = AgentWidgetProvider()
        for (order in listOf(listOf(0, 1), listOf(1, 0))) {
            val record = AgentWidgetStore.createOrUpdate(context, reversible, "dash", "default")
            AgentWidgetStore.bind(context, appWidgetId, record.id)
            fun button(i: Int) = rows().getChildAt(i).findViewById<TextView>(R.id.agent_repeat_first)
            val before = jobs().size
            val intents = (0..1).map { i ->
                nextTap()
                provider.onReceive(context, tap(button(i)))
                assertEquals("Undo", button(i).text)
                tap(button(i))
            }
            assertEquals("Undo, Book dentist", button(0).contentDescription)
            val saved = AgentWidgetStore.get(context, record.id)!!
            val refreshed = AgentWidgetLogic.keepOffers(saved, kotlinx.serialization.json.JsonObject(emptyMap()))
            AgentWidgetStore.updateState(context, record.id) { it.copy(data = refreshed) }
            assertEquals("Undo", button(1).text)
            val action = AgentWidgetAction.Page("today", "tick.a", "done", null, "a")
            val start = saved.state.offers.getValue(AgentWidgetLogic.actionKey(action))
            assertNull(saved.state.offer(action, start + 10_000))
            provider.onReceive(context, Intent(intents.last()).putExtra(AgentWidgetProvider.EXTRA_NONCE, "old"))
            provider.onReceive(context, Intent(intents.last()).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, -1))
            assertEquals(before + 2, jobs().size)
            for (i in order) {
                repeat(2) { provider.onReceive(context, intents[i]) }
                assertEquals("Done", button(i).text)
            }
            assertEquals(before + 4, jobs().size)
            assertTrue(AgentWidgetStore.get(context, record.id)!!.state.offers.isEmpty())
            AgentWidgetStore.updateState(context, record.id) { AgentWidgetState() }
        }
    }

    @Test
    fun headlineUndoesTheExactChoiceEvenWhenBothButtonsWriteTheSameKey() {
        val spec = AgentWidgetParse.parse("""{"title":"Day","data":{"items":[{"choice":"Tue"}]},"blocks":[
            {"type":"repeat","style":"headline","items":"$.items","text":"Choose a day","buttons":[
                {"label":"Mon","action":{"kind":"page","page":"day","key":"pick","value":"1","undo":"a"}},
                {"label":"$.choice","action":{"kind":"page","page":"day","key":"pick","value":"2","undo":"b"}}]}]}""")!!
        val record = AgentWidgetStore.createOrUpdate(context, spec, "dash", "default")
        AgentWidgetStore.bind(context, appWidgetId, record.id)
        val provider = AgentWidgetProvider()
        provider.onReceive(context, tap(rows().findViewById(R.id.agent_repeat_second)))
        val button = rows().findViewById<TextView>(R.id.agent_repeat_first)
        assertEquals("Undo, Choose a day", button.contentDescription)
        provider.onReceive(context, tap(button))
        assertEquals("b", jobs().single { it.extras.containsKey("undo") }.extras.getString("undo"))
        assertEquals("Tue", rows().findViewById<TextView>(R.id.agent_repeat_second).text)
    }

    @Test
    fun undoWinsBeforeOrDuringSaveAndReportsFailure() = runBlocking {
        MockWebServer().use { server ->
            val credentials = Credentials(server.url("/").toString(), AuthMode.Token("test"))
            val app = signedInApp(credentials)
            val registry = app.dashboardRegistry
            val record = AgentWidgetStore.createOrUpdate(context, reversible.copy(binding = todayWidget.binding), registry.activeId()!!, "default")
            AgentWidgetStore.bind(context, appWidgetId, record.id)
            val provider = AgentWidgetProvider()
            fun next() = requireNotNull(server.takeRequest(3, java.util.concurrent.TimeUnit.SECONDS)).body.readUtf8()
            for (order in listOf("queued", "running", "finished", "failed")) {
                nextTap()
                val old = jobs().map { it.id }
                provider.onReceive(context, tap(rows().findViewById(R.id.agent_repeat_first)))
                val save = jobs().single { it.id !in old }
                val undo = tap(inflate(appWidgetId).findViewById(R.id.agent_repeat_first))
                val write = if (order == "queued") null else launch(Dispatchers.IO) {
                    AgentWidgetJobService.savePage(context, app, save.extras)
                }
                if (write != null) assertEquals("""{"value":"done"}""", next())
                if (order == "finished") {
                    server.enqueue(MockResponse().setBody("{}"))
                    write!!.join()
                }
                provider.onReceive(context, undo)
                assertEquals("Done", rows().findViewById<TextView>(R.id.agent_repeat_first).text)
                val reverse = jobs().single { it.id !in old && it.id != save.id }
                val job = launch(start = CoroutineStart.UNDISPATCHED) {
                    AgentWidgetJobService.savePage(context, app, reverse.extras)
                }
                if (write != null && order != "finished") server.enqueue(MockResponse().setBody("{}"))
                server.enqueue(MockResponse().setResponseCode(if (order == "failed") 403 else 200).setBody("{}"))
                write?.join()
                job.join()
                assertEquals("""{"value":"a"}""", next())
                if (write == null) AgentWidgetJobService.savePage(context, app, save.extras)
                val scheduler = context.getSystemService(JobScheduler::class.java)!!
                assertEquals(if (order == "failed") 0 else 1, afterSave(record).size)
                afterSave(record).forEach { scheduler.cancel(it.id) }
                assertEquals(if (order == "failed") 1 else 2, rows().childCount)
            }
            assertEquals("Couldn't undo. No permission to save", AgentWidgetStore.get(context, record.id)!!.state.error)
            assertEquals(7, server.requestCount)
        }
    }

    @Test
    fun savesOnTwoWidgetsEachRefreshTheirOwn() = runBlocking {
        MockWebServer().use { server ->
            val app = signedInApp(Credentials(server.url("/").toString(), AuthMode.Token("test")))
            val records = List(2) {
                AgentWidgetStore.createOrUpdate(
                    context, reversible.copy(title = "Day $it", binding = todayWidget.binding), app.dashboardRegistry.activeId()!!, "default",
                ).also { record -> AgentWidgetStore.bind(context, appWidgetId + it, record.id) }
            }
            val provider = AgentWidgetProvider()
            for (i in 0..1) {
                nextTap()
                val old = jobs().map { it.id }
                provider.onReceive(context, tap(inflate(appWidgetId + i).findViewById(R.id.agent_repeat_first)))
                server.enqueue(MockResponse().setBody("{}"))
                AgentWidgetJobService.savePage(context, app, jobs().single { it.id !in old }.extras)
            }
            assertEquals(records.map { it.id }, records.map { afterSave(it).single().extras.getString(AgentWidgetProvider.EXTRA_WIDGET_ID) })
            // Not for a new widget that took over the id.
            AgentWidgetRefresh.refresh(context, app, records[0].id, nonce = "gone")
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun aRefreshEndsQuietlyWhenItsWidgetIsReplacedMeanwhile() = runBlocking {
        val app = signedInApp(Credentials("http://localhost/", AuthMode.Token("test")))
        val spec = todayWidget.copy(health = setOf(WidgetTotal.STEPS))
        val record = AgentWidgetStore.createOrUpdate(context, spec, app.dashboardRegistry.activeId()!!, "default")
        suspend fun refresh(meanwhile: () -> Unit) = AgentWidgetRefresh.refresh(
            context, app, record.id, manual = true, online = false, nonce = record.nonce,
            local = { meanwhile(); AgentWidgetHealth("today", "UTC", 1L, emptyMap(), false) },
        )
        fun finished() = AgentWidgetStore.refreshFinished.value[record.id] ?: 0L
        refresh {}
        assertEquals(1L, finished())
        refresh { AgentWidgetStore.delete(context, record.id) }
        assertEquals(1L, finished())
    }

    @Test
    fun aLaterTapCancelsAnUndoStillWaiting() = runBlocking {
        MockWebServer().use { server ->
            val app = signedInApp(Credentials(server.url("/").toString(), AuthMode.Token("test")))
            val record = AgentWidgetStore.createOrUpdate(context, reversible, app.dashboardRegistry.activeId()!!, "default")
            AgentWidgetStore.bind(context, appWidgetId, record.id)
            val provider = AgentWidgetProvider()
            fun tapFirst() {
                nextTap()
                provider.onReceive(context, tap(inflate(appWidgetId).findViewById(R.id.agent_repeat_first)))
            }
            tapFirst()
            tapFirst()
            val undo = PersistableBundle(jobs().single { it.extras.containsKey("undo") }.extras)
            val key = undo.getString("page_key")!!
            // Both jobs have waited so long that the button can be tapped again.
            val old = System.currentTimeMillis() - AgentWidgetLogic.ACTION_STALE_MS - 1_000
            undo.putLong("started", old)
            AgentWidgetStore.updateState(context, record.id) { it.copy(saving = mapOf(key to old), undoing = mapOf(key to old)) }
            val before = jobs().map { it.id }
            tapFirst()
            val save = jobs().single { it.id !in before && it.extras.containsKey("page_key") }
            server.enqueue(MockResponse().setBody("{}"))
            AgentWidgetJobService.savePage(context, app, save.extras)
            AgentWidgetJobService.savePage(context, app, undo)
            assertEquals(1, server.requestCount)
            assertEquals("""{"value":"done"}""", server.takeRequest().body.readUtf8())
            assertTrue(AgentWidgetStore.get(context, record.id)!!.state.undoing.isEmpty())
        }
    }

    @Test
    fun aSaveReadsThePageAgainAndRunsNoPrompt() = runBlocking {
        MockWebServer().use { server ->
            val app = signedInApp(Credentials(server.url("/").toString(), AuthMode.Token("test")))
            val advice = AgentWidgetBlock.Text(id = "advice", label = null, value = "", binding = AgentWidgetBinding.Prompt("What next?"))
            val record = AgentWidgetStore.createOrUpdate(
                context, reversible.copy(binding = todayWidget.binding, blocks = reversible.blocks + advice), app.dashboardRegistry.activeId()!!, "default",
            )
            AgentWidgetStore.bind(context, appWidgetId, record.id)
            AgentWidgetProvider().onReceive(context, tap(inflate(appWidgetId).findViewById(R.id.agent_repeat_first)))
            server.enqueue(MockResponse().setBody("{}"))
            val save = jobs().single { it.extras.containsKey("page_key") }.extras
            AgentWidgetJobService.savePage(context, app, save)
            val reread = afterSave(record).single().extras
            assertTrue(reread.getBoolean("page_only"))
            val service = Robolectric.buildService(AgentWidgetJobService::class.java).get()
            fun runsAgainIfStopped(extras: PersistableBundle) = service.onStopJob(
                Shadow.newInstanceOf(JobParameters::class.java).also { ReflectionHelpers.setField(it, "extras", extras) },
            )
            assertTrue(runsAgainIfStopped(reread))
            assertFalse("a save is never repeated", runsAgainIfStopped(save))

            AgentWidgetStore.updateState(context, record.id) { it.copy(values = mapOf("advice" to "Rest"), error = "Daily limit reached") }
            server.enqueue(MockResponse().setBody("""{"data":{"items":[{"id":"c","title":"Post the parcel"}]}}"""))
            AgentWidgetRefresh.refresh(context, app, record.id, nonce = record.nonce, pageOnly = true)
            val state = AgentWidgetStore.get(context, record.id)!!.state
            assertEquals("Rest", state.values["advice"])
            assertEquals("the prompt was not asked again", "Daily limit reached", state.error)
            assertTrue(state.data.toString().contains("Post the parcel"))
            assertEquals(0, state.callsToday)
            assertEquals("the prompt is still due when it was", 0L, maxOf(state.updatedAt, state.triedAt))
            assertEquals(2, server.requestCount)

            // The page was swapped for a prompt while the refresh waited.
            AgentWidgetStore.updateSpec(context, record.id, record.spec.copy(binding = AgentWidgetBinding.Prompt("My day?")))
            val edited = AgentWidgetStore.get(context, record.id)!!.state
            AgentWidgetRefresh.refresh(context, app, record.id, nonce = record.nonce, pageOnly = true)
            assertEquals(edited, AgentWidgetStore.get(context, record.id)!!.state)
            assertEquals(2, server.requestCount)
        }
    }

    /** Two widgets that show the page and have a prompt of their own, neither due for a refresh. */
    private fun pageWidgets(dashboard: String): List<AgentWidgetRecord> {
        val advice = AgentWidgetBlock.Text(id = "advice", label = null, value = "", binding = AgentWidgetBinding.Prompt("What next?"))
        val button = AgentWidgetBlock.Button("ask", "Ask", AgentWidgetAction.Prompt("What now?"))
        return List(2) {
            val spec = reversible.copy(title = "Day $it", binding = todayWidget.binding, blocks = reversible.blocks + advice + button)
            val id = AgentWidgetStore.createOrUpdate(context, spec, dashboard, "default").id
            AgentWidgetStore.bind(context, appWidgetId + it, id)
            AgentWidgetStore.updateState(context, id) { state -> state.copy(updatedAt = System.currentTimeMillis()) }!!
        }
    }

    private fun tapItem(i: Int) {
        nextTap()
        AgentWidgetProvider().onReceive(context, tap(rows().getChildAt(i).findViewById(R.id.agent_repeat_first)))
    }

    private fun rereadOwed(record: AgentWidgetRecord) = AgentWidgetStore.get(context, record.id)!!.state.reread

    private val pageAnswer = MockResponse().setBody("""{"data":{"items":[{"id":"c","title":"Post the parcel"}]}}""")

    @Test
    fun aReplacedSignInDropsTheTapsStillWaiting() = runBlocking {
        MockWebServer().use { server ->
            val credentials = Credentials(server.url("/").toString(), AuthMode.Token("test"))
            val app = signedInApp(credentials)
            val dashboard = app.dashboardRegistry.activeId()!!
            val record = pageWidgets(dashboard).first()
            val other = AgentWidgetStore.createOrUpdate(context, reversible.copy(title = "Elsewhere"), "other", "default")
            tapItem(0) // a save
            tapItem(0) // and its Undo
            tapItem(1)
            AgentWidgetJobService.runAction(context, record, AgentWidgetLogic.button(record, "ask")!!)
            AgentWidgetStore.updateState(context, record.id) { it.copy(running = mapOf("ask" to System.currentTimeMillis())) }
            assertEquals(4, jobs().size)

            val queued = jobs()
            app.dashboardRegistry.upsert(credentials.copy(mode = AuthMode.Token("someone else")))
            assertTrue(AgentWidgetJobService.dropPending(context, dashboard))
            val now = AgentWidgetStore.get(context, record.id)!!
            assertTrue("gone from Android's queue too", jobs().isEmpty())
            // One that was already starting finds a widget that has moved on.
            for (job in queued.filter { it.extras.containsKey("page_key") }) AgentWidgetJobService.savePage(context, app, job.extras)
            assertEquals(0, server.requestCount)
            assertEquals(now, AgentWidgetStore.get(context, record.id))
            assertTrue(listOf(now.state.saving, now.state.undoing, now.state.offers, now.state.running).all { it.isEmpty() })
            assertEquals("Interrupted — check the chat", now.state.values["ask"])
            val items = rows().descendants.filterIsInstance<TextView>().map { it.text.toString() }.toList()
            assertTrue("$items", items.containsAll(listOf("Book dentist", "Water the plants")) && "Undo" !in items)
            assertFalse(inflate(appWidgetId).findViewById<TextView>(R.id.widget_agent_footer).text.startsWith("Saving"))
            assertEquals(other, AgentWidgetStore.get(context, other.id))
        }
    }

    @Test
    fun signingOutDropsTheTapsBeforeTheSignInGoes() = runBlocking {
        val app = signedInApp(Credentials("https://dash.example.test", AuthMode.Token("test")))
        val dashboard = app.dashboardRegistry.activeId()!!
        val record = pageWidgets(dashboard).first()
        tapItem(0)
        var waiting = -1
        app.connection.onSigningOut = {
            assertNotNull("still signed in", app.connection.savedCredentials())
            AgentWidgetJobService.dropPending(context, dashboard)
            waiting = AgentWidgetStore.get(context, record.id)!!.state.saving.size
        }
        app.connection.signOut()
        assertEquals(0, waiting)
        assertNull(app.connection.savedCredentials())
    }

    @Test
    fun aTapWhileSignedOutIsRefusedNotKeptForTheNextSignIn() {
        val credentials = Credentials("https://dash.example.test", AuthMode.Token("test"))
        val app = signedInApp(credentials)
        ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java)
            .apply { isAccessible = true }.invoke(app, context)
        val launcher = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = app
        }
        val record = pageWidgets(app.dashboardRegistry.activeId()!!).first()
        fun state() = AgentWidgetStore.get(context, record.id)!!.state
        fun tapFirst() {
            nextTap()
            AgentWidgetProvider().onReceive(launcher, tap(rows().getChildAt(0).findViewById(R.id.agent_repeat_first)))
        }
        app.dashboardRegistry.signOutActive()
        tapFirst()
        assertTrue(jobs().isEmpty())
        assertTrue(state().saving.isEmpty())
        assertEquals("Sign in to this widget's dashboard", state().error)
        app.dashboardRegistry.upsert(credentials)
        assertTrue("nothing was kept", jobs().isEmpty())
        tapFirst()
        assertEquals(1, jobs().size)
        assertEquals(1, state().saving.size)
        // Undo is refused the same way.
        app.dashboardRegistry.signOutActive()
        tapFirst()
        assertEquals(1, jobs().size)
        assertTrue(state().undoing.isEmpty())
    }

    @Test
    fun aRenewedTokenKeepsTheTapsStillWaiting() = runBlocking {
        MockWebServer().use { server ->
            val signIn = AuthMode.Bearer("one", "refresh one", System.currentTimeMillis() + 3_600_000, "nous", "me")
            val credentials = Credentials(server.url("/").toString(), signIn)
            val app = signedInApp(credentials)
            val dashboard = app.dashboardRegistry.activeId()!!
            val record = pageWidgets(dashboard).first()
            tapItem(0)
            val renewed = credentials.copy(mode = signIn.copy(accessToken = "two", refreshToken = "refresh two"))
            assertNotNull(app.dashboardRegistry.renewSignIn(dashboard, signIn, renewed))
            server.enqueue(MockResponse().setBody("{}"))
            AgentWidgetJobService.savePage(context, app, jobs().single().extras)
            assertEquals("PUT", server.takeRequest().method)
            assertNull(AgentWidgetStore.get(context, record.id)!!.state.error)
        }
    }

    @Test
    fun aRereadLostBeforeItWasScheduledIsMadeUpByTheNextSweep() = runBlocking {
        MockWebServer().use { server ->
            val app = signedInApp(Credentials(server.url("/").toString(), AuthMode.Token("test")))
            val records = pageWidgets(app.dashboardRegistry.activeId()!!)
            tapItem(0)
            server.enqueue(MockResponse().setBody("{}"))
            AgentWidgetJobService.savePage(context, app, jobs().single().extras)
            // The app stopped before either reread was scheduled, and only what was stored is left.
            context.getSystemService(JobScheduler::class.java)!!.cancelAll()
            ReflectionHelpers.setField(AgentWidgetStore, "decoded", null)
            assertTrue(records.all { rereadOwed(it) > 0 })

            repeat(2) { server.enqueue(pageAnswer) }
            AgentWidgetRefresh.refresh(context, app)
            for (record in records) {
                val state = AgentWidgetStore.get(context, record.id)!!.state
                assertTrue(state.data.toString().contains("Post the parcel"))
                assertEquals(0L, state.reread)
                assertEquals("no prompt was asked", 0, state.callsToday)
                assertEquals(record.state.updatedAt, state.updatedAt)
            }
            AgentWidgetRefresh.refresh(context, app)
            assertEquals("a save and one read each", 3, server.requestCount)
        }
    }

    @Test
    fun aRereadThatCannotRunYetIsStillOwed() = runBlocking {
        MockWebServer().use { server ->
            val credentials = Credentials(server.url("/").toString(), AuthMode.Token("test"))
            val app = signedInApp(credentials)
            val record = pageWidgets(app.dashboardRegistry.activeId()!!).first()
            fun owe() = AgentWidgetStore.updateState(context, record.id) { it.copy(reread = 5L) }
            suspend fun reread(online: Boolean = true) =
                AgentWidgetRefresh.refresh(context, app, record.id, online = online, nonce = record.nonce, pageOnly = true)
            owe()
            reread(online = false)
            app.appLock.lockIfNeeded(credentials.copy(requireBiometric = true))
            reread()
            assertEquals(0, server.requestCount)
            assertEquals(5L, rereadOwed(record))
            app.appLock.unlocked()
            server.enqueue(pageAnswer)
            AgentWidgetRefresh.refresh(context, app, unlock = true)
            assertEquals(0L, rereadOwed(record))
            // A page that couldn't be read is still owed, until a sweep back online reads it.
            owe()
            server.enqueue(MockResponse().setResponseCode(500))
            reread()
            assertEquals(5L, rereadOwed(record))
            server.enqueue(pageAnswer)
            AgentWidgetRefresh.refresh(context, app)
            assertEquals(0L, rereadOwed(record))
            assertEquals(0, AgentWidgetStore.get(context, record.id)!!.state.callsToday)
            assertEquals(3, server.requestCount)
        }
    }

    @Test
    fun aSaveDuringARereadOwesAnother() = runBlocking {
        MockWebServer().use { server ->
            val app = signedInApp(Credentials(server.url("/").toString(), AuthMode.Token("test")))
            val record = pageWidgets(app.dashboardRegistry.activeId()!!).first()
            tapItem(0)
            tapItem(1)
            val (first, second) = jobs().sortedBy { it.extras.getLong("started") }.map { PersistableBundle(it.extras) }
            var saveDuringRead = true
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                    if (request.method == "PUT") return MockResponse().setBody("{}")
                    if (saveDuringRead) {
                        saveDuringRead = false
                        runBlocking { AgentWidgetJobService.savePage(context, app, second) }
                    }
                    return pageAnswer
                }
            }
            suspend fun reread() = AgentWidgetRefresh.refresh(context, app, record.id, nonce = record.nonce, pageOnly = true)
            AgentWidgetJobService.savePage(context, app, first)
            val owed = rereadOwed(record)
            reread()
            assertTrue("the second save's mark stays", rereadOwed(record) > owed)
            reread()
            assertEquals(0L, rereadOwed(record))
        }
    }

    @Test
    fun aSaveOnAPromptWidgetRunsNoPrompt() = runBlocking {
        MockWebServer().use { server ->
            val app = signedInApp(Credentials(server.url("/").toString(), AuthMode.Token("test")))
            val record = AgentWidgetStore.createOrUpdate(
                context, reversible.copy(binding = AgentWidgetBinding.Prompt("My day?")), app.dashboardRegistry.activeId()!!, "default",
            )
            AgentWidgetStore.bind(context, appWidgetId, record.id)
            AgentWidgetProvider().onReceive(context, tap(inflate(appWidgetId).findViewById(R.id.agent_repeat_first)))
            server.enqueue(MockResponse().setBody("{}"))
            AgentWidgetJobService.savePage(context, app, jobs().single { it.extras.containsKey("page_key") }.extras)
            assertTrue(afterSave(record).isEmpty())
            val state = AgentWidgetStore.get(context, record.id)!!.state
            assertEquals(listOf(0L, 0L, 0L), listOf(state.callsToday.toLong(), state.updatedAt, state.triedAt))
            assertEquals(1, server.requestCount)
        }
    }

    @Test
    fun aSaveStoppedWhileWaitingItsTurnFreesTheButton() = runBlocking {
        MockWebServer().use { server ->
            val app = signedInApp(Credentials(server.url("/").toString(), AuthMode.Token("test")))
            val record = AgentWidgetStore.createOrUpdate(context, reversible, app.dashboardRegistry.activeId()!!, "default")
            AgentWidgetStore.bind(context, appWidgetId, record.id)
            AgentWidgetProvider().onReceive(context, tap(inflate(appWidgetId).findViewById(R.id.agent_repeat_first)))
            val save = PersistableBundle(jobs().single { it.extras.containsKey("page_key") }.extras)
            val key = save.getString("page_key")!!
            val first = launch(Dispatchers.IO) { AgentWidgetJobService.savePage(context, app, save) }
            requireNotNull(server.takeRequest(3, java.util.concurrent.TimeUnit.SECONDS))
            // A newer save of the same key waits behind the first one.
            val newer = save.getLong("started") + 5
            suspend fun stop(started: Long) = launch(start = CoroutineStart.UNDISPATCHED) {
                AgentWidgetJobService.savePage(context, app, PersistableBundle(save).apply { putLong("started", started) })
            }.run { cancel(); join() }
            AgentWidgetStore.updateState(context, record.id) { it.copy(saving = mapOf(key to newer)) }
            stop(newer - 1)
            assertEquals(mapOf(key to newer), AgentWidgetStore.get(context, record.id)!!.state.saving)
            stop(newer)
            val state = AgentWidgetStore.get(context, record.id)!!.state
            assertTrue(state.saving.isEmpty())
            assertEquals("Save interrupted", state.error)
            server.enqueue(MockResponse().setBody("{}"))
            first.join()
        }
    }

    @Test
    fun aHiddenItemComesBackOnTime() {
        val record = place("""{"id":"h","title":"T","blocks":[{"type":"text","value":"v"}]}""")
        val until = System.currentTimeMillis() + 60_000
        AgentWidgetStore.updateState(context, record.id) { it.copy(hidden = mapOf("a" to until, "b" to 1L)) }
        AgentWidgetJobService.scheduleRedraw(context)
        assertEquals(until, context.getSystemService(JobScheduler::class.java)!!.getPendingJob(AgentWidgetJobService.JOB_REDRAW)!!.extras.getLong("at"))
    }

    @Test
    fun anUndoSavedAfterALaterTapStillRefreshesThePage() = runBlocking {
        MockWebServer().use { server ->
            val app = signedInApp(Credentials(server.url("/").toString(), AuthMode.Token("test")))
            val record = AgentWidgetStore.createOrUpdate(
                context, reversible.copy(binding = todayWidget.binding), app.dashboardRegistry.activeId()!!, "default",
            )
            AgentWidgetStore.bind(context, appWidgetId, record.id)
            for (i in 0..1) {
                nextTap()
                AgentWidgetProvider().onReceive(context, tap(inflate(appWidgetId).findViewById(R.id.agent_repeat_first)))
            }
            val undo = jobs().single { it.extras.containsKey("undo") }.extras
            val key = undo.getString("page_key")!!
            val write = launch(Dispatchers.IO) { AgentWidgetJobService.savePage(context, app, undo) }
            requireNotNull(server.takeRequest(3, java.util.concurrent.TimeUnit.SECONDS))
            // A later tap takes the key while the Undo is on its way.
            val later = System.currentTimeMillis() + 5
            AgentWidgetStore.updateState(context, record.id) {
                it.copy(saving = mapOf(key to later), undoing = emptyMap(), hidden = mapOf(key to later + 60_000))
            }
            server.enqueue(MockResponse().setBody("{}"))
            write.join()
            val state = AgentWidgetStore.get(context, record.id)!!.state
            assertEquals(mapOf(key to later), state.saving)
            assertTrue(state.hidden.isEmpty())
            assertEquals(1, afterSave(record).size)
        }
    }

    @Test
    fun aSavedChoiceRetiresOlderOnesOnOtherWidgetsOfThePage() = runBlocking {
        MockWebServer().use { server ->
            val app = signedInApp(Credentials(server.url("/").toString(), AuthMode.Token("test")))
            val dashboard = app.dashboardRegistry.activeId()!!
            fun widget(i: Int, spec: AgentWidgetSpec, profile: String = "default") =
                AgentWidgetStore.createOrUpdate(context, spec.copy(title = "Day $i"), dashboard, profile).also { AgentWidgetStore.bind(context, appWidgetId + i, it.id) }
            fun state(record: AgentWidgetRecord) = AgentWidgetStore.get(context, record.id)!!.state
            val elsewhere = AgentWidgetParse.parse(AgentWidgetParse.toJson(reversible).toString().replace("\"today\"", "\"garden\""))!!
            val tapped = widget(0, reversible)
            val bound = reversible.copy(binding = AgentWidgetBinding.Page("today"))
            val same = widget(1, bound)
            val newer = widget(2, bound)
            val others = listOf(widget(3, reversible, "ada"), widget(4, elsewhere))
            val key = "tick.a"
            fun offer(page: String) = AgentWidgetLogic.actionKey(AgentWidgetAction.Page(page, key, "done", null, "a"))
            val now = System.currentTimeMillis()
            fun waiting(record: AgentWidgetRecord, page: String, at: Long) = AgentWidgetStore.updateState(context, record.id) {
                it.copy(
                    saving = mapOf(key to at, "tick.b" to at), undoing = mapOf(key to at, "tick.b" to at),
                    offers = mapOf(offer(page) to at, "another" to at),
                )
            }
            waiting(same, "today", now)
            waiting(newer, "today", now + 60_000)
            waiting(others[0], "today", now)
            waiting(others[1], "garden", now)
            val before = (others + same + newer).associateWith(::state)
            nextTap()
            AgentWidgetProvider().onReceive(context, tap(inflate(appWidgetId).findViewById(R.id.agent_repeat_first)))
            val save = PersistableBundle(jobs().single { it.extras.containsKey("page_key") }.extras)
            // Not saved yet, so nothing is taken from the other widgets.
            for ((record, state) in before) assertEquals(state, state(record))
            server.enqueue(MockResponse().setResponseCode(500))
            AgentWidgetJobService.savePage(context, app, save)
            for ((record, state) in before) assertEquals(state, state(record))
            assertTrue(afterSave(same).isEmpty())

            AgentWidgetStore.updateState(context, tapped.id) { it.copy(saving = mapOf(key to save.getLong("started"))) }
            server.enqueue(MockResponse().setBody("{}"))
            AgentWidgetJobService.savePage(context, app, save)
            assertEquals(setOf("tick.b"), state(same).saving.keys)
            assertEquals(setOf("tick.b"), state(same).undoing.keys)
            assertEquals(setOf("another"), state(same).offers.keys)
            for (record in others) assertEquals(before[record], state(record))
            assertEquals(before[newer], state(newer).copy(reread = 0L))
            assertTrue(state(same).reread > 0 && state(newer).reread > 0)
            // Both read the page again, also the one that lost no choice. The others show another page or profile.
            assertEquals(listOf(1, 1), listOf(same, newer).map { afterSave(it).size })
            assertTrue(others.all { afterSave(it).isEmpty() })

            // The older save and its Undo may still run, but no longer write.
            for (undo in listOf(false, true)) AgentWidgetJobService.savePage(context, app, PersistableBundle().apply {
                putString(AgentWidgetProvider.EXTRA_WIDGET_ID, same.id)
                putString(AgentWidgetProvider.EXTRA_NONCE, same.nonce)
                putString("page_key", key)
                putString("page", "today")
                putLong("started", now)
                if (undo) putString("undo", "a")
            })
            assertEquals(2, server.requestCount)
        }
    }

    private val dayChoice = AgentWidgetParse.parse(
        """{"title":"Day","blocks":[{"id":"save","type":"button","label":"Save","action":
           {"kind":"page","page":"day","key":"choice","value":"$.day","undo":"before $.day"}}]}""",
    )!!

    @Test
    fun aSavedChoiceRetiresOffersTheWidgetNoLongerShows() = runBlocking {
        for (sameWidget in listOf(false, true)) for (deleted in listOf(false, true)) {
            if (sameWidget && deleted) continue
            MockWebServer().use { server ->
                val app = signedInApp(Credentials(server.url("/").toString(), AuthMode.Token("test")))
                val dashboard = app.dashboardRegistry.activeId()!!
                fun widget(title: String, day: String) = AgentWidgetStore.createOrUpdate(
                    context, dayChoice.copy(title = title, data = buildJsonObject { put("day", day) }), dashboard, "default",
                )
                fun button(id: String) = AgentWidgetLogic.button(AgentWidgetStore.get(context, id)!!, "save")!!
                fun shows(id: String, day: String) = AgentWidgetStore.updateState(context, id) {
                    it.copy(data = buildJsonObject { put("day", day) }, hidden = emptyMap())
                }
                fun offered(id: String) = AgentWidgetStore.get(context, id)!!.let { it.state.offer(button(id).action as AgentWidgetAction.Page) }
                suspend fun save(id: String) {
                    context.getSystemService(JobScheduler::class.java)!!.cancelAll()
                    AgentWidgetJobService.runAction(context, AgentWidgetStore.get(context, id)!!, button(id))
                    val extras = PersistableBundle(jobs().single { it.extras.containsKey("page_key") }.extras)
                    AgentWidgetJobService.savePage(context, app, extras)
                }
                server.enqueue(MockResponse().setBody("{}"))
                val first = widget("One $sameWidget $deleted", "Mon").id
                save(first)
                assertNotNull(offered(first))
                shows(first, "Tue")
                Thread.sleep(2)

                val second = if (sameWidget) first else widget("Two $deleted", "Fri").id
                server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                    override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                        if (deleted) AgentWidgetStore.delete(context, second)
                        return MockResponse().setBody("{}")
                    }
                }
                save(second)
                if (sameWidget) assertNotNull(offered(first))
                shows(first, "Mon")
                assertNull("same widget: $sameWidget, deleted: $deleted", offered(first))
            }
        }
    }

    @Test
    fun anEditDuringASaveStillReadsThePageAgain() = runBlocking {
        for (status in listOf(200, 500)) MockWebServer().use { server ->
            val app = signedInApp(Credentials(server.url("/").toString(), AuthMode.Token("test")))
            val spec = dayChoice.copy(title = "Edited $status", binding = AgentWidgetBinding.Page("day"))
            val id = AgentWidgetStore.createOrUpdate(context, spec, app.dashboardRegistry.activeId()!!, "default").id
            val record = AgentWidgetStore.updateState(context, id) { it.copy(data = buildJsonObject { put("day", "Mon") }) }!!
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                    val saved = AgentWidgetStore.get(context, id)!!.spec
                    AgentWidgetStore.updateSpec(context, id, saved.copy(blocks = saved.blocks.map { (it as AgentWidgetBlock.Button).copy(label = "Keep") }))
                    return MockResponse().setResponseCode(status).setBody("{}")
                }
            }
            AgentWidgetJobService.runAction(context, record, AgentWidgetLogic.button(record, "save")!!)
            val extras = PersistableBundle(jobs().single { it.extras.containsKey("page_key") }.extras)
            context.getSystemService(JobScheduler::class.java)!!.cancelAll()
            AgentWidgetJobService.savePage(context, app, extras)
            assertTrue(AgentWidgetStore.get(context, id)!!.state.saving.isEmpty())
            assertEquals(if (status == 200) 1 else 0, afterSave(record).size)
        }
    }

    @Test
    fun aSavedChoiceCancelsAnOlderUndoOnItsOwnWidget() = runBlocking {
        MockWebServer().use { server ->
            val app = signedInApp(Credentials(server.url("/").toString(), AuthMode.Token("test")))
            val spec = dayChoice.copy(title = "Undo", data = buildJsonObject { put("day", "Mon") })
            val record = AgentWidgetStore.createOrUpdate(context, spec, app.dashboardRegistry.activeId()!!, "default")
            AgentWidgetJobService.runAction(context, record, AgentWidgetLogic.button(record, "save")!!)
            val save = PersistableBundle(jobs().single { it.extras.containsKey("page_key") }.extras)
            val key = save.getString("page_key")!!
            // The Undo of an earlier choice was tapped after this one, and waits behind it.
            val earlier = save.getLong("started") - 1_000
            val undo = PersistableBundle(save).apply { putLong("started", earlier); putString("undo", "before Fri"); putString("page", "day") }
            AgentWidgetStore.updateState(context, record.id) { it.copy(undoing = mapOf(key to earlier)) }
            repeat(2) { server.enqueue(MockResponse().setBody("{}")) }
            AgentWidgetJobService.savePage(context, app, save)
            AgentWidgetJobService.savePage(context, app, undo)
            assertEquals(1, server.requestCount)
            assertTrue(AgentWidgetStore.get(context, record.id)!!.state.undoing.isEmpty())
        }
    }

    @Test
    fun theRereadAfterASaveKeepsAnotherSavesError() = runBlocking {
        MockWebServer().use { server ->
            val app = signedInApp(Credentials(server.url("/").toString(), AuthMode.Token("test")))
            val spec = dayChoice.copy(title = "Error", binding = AgentWidgetBinding.Page("day"))
            val id = AgentWidgetStore.createOrUpdate(context, spec, app.dashboardRegistry.activeId()!!, "default").id
            val record = AgentWidgetStore.updateState(context, id) { it.copy(data = buildJsonObject { put("day", "Mon") }) }!!
            fun error() = AgentWidgetStore.get(context, id)!!.state.error
            AgentWidgetJobService.runAction(context, record, AgentWidgetLogic.button(record, "save")!!)
            val save = PersistableBundle(jobs().single { it.extras.containsKey("page_key") }.extras)
            context.getSystemService(JobScheduler::class.java)!!.cancelAll()
            AgentWidgetStore.updateState(context, id) { it.copy(error = "Another save failed") }
            server.enqueue(MockResponse().setBody("{}"))
            AgentWidgetJobService.savePage(context, app, save)
            val kept = afterSave(record).single().extras.getString("keep_error")
            repeat(2) { server.enqueue(MockResponse().setBody("""{"data":{"day":"Tue"}}""")) }
            AgentWidgetRefresh.refresh(context, app, id, keepError = kept)
            assertEquals("Another save failed", error())
            AgentWidgetRefresh.refresh(context, app, id)
            assertNull(error())
        }
    }

    @Test
    fun aRereadThatCannotStartAfterASaveSaysSo() = runBlocking {
        MockWebServer().use { server ->
            val app = signedInApp(Credentials(server.url("/").toString(), AuthMode.Token("test")))
            val records = List(2) {
                AgentWidgetStore.createOrUpdate(
                    context, reversible.copy(title = "Day $it", binding = todayWidget.binding), app.dashboardRegistry.activeId()!!, "default",
                ).also { record -> AgentWidgetStore.bind(context, appWidgetId + it, record.id) }
            }
            AgentWidgetProvider().onReceive(context, tap(inflate(appWidgetId).findViewById(R.id.agent_repeat_first)))
            val save = jobs().single()
            val scheduler = Shadows.shadowOf(context.getSystemService(JobScheduler::class.java)!!)
            for (id in 42200 until 42700) scheduler.failOnJob(id)
            server.enqueue(MockResponse().setBody("{}"))
            AgentWidgetJobService.savePage(context, app, save.extras)
            for ((i, record) in records.withIndex()) {
                val state = AgentWidgetStore.get(context, record.id)!!.state
                assertTrue(state.saving.isEmpty())
                assertEquals("Couldn't refresh. Tap to try again.", state.error)
                assertTrue(inflate(appWidgetId + i).findViewById<TextView>(R.id.widget_agent_footer).text.contains("Couldn't refresh"))
            }
        }
    }

    @Test
    fun aManualRefreshIsOnlyForTheWidgetThatWasTapped() {
        val spec = AgentWidgetParse.parse("""{"title":"Day","blocks":[{"type":"button","label":"Again","action":{"kind":"refresh"}}]}""")!!
        val record = AgentWidgetStore.createOrUpdate(context, spec, "dash", "default")
        AgentWidgetStore.bind(context, appWidgetId, record.id)
        val scheduler = context.getSystemService(JobScheduler::class.java)!!
        for (view in listOf(R.id.widget_agent_footer, R.id.agent_button_label)) {
            scheduler.cancel(AgentWidgetJobService.JOB_ID_REFRESH_NOW)
            AgentWidgetProvider().onReceive(context, tap(inflate(appWidgetId).findViewById(view)))
            val job = scheduler.getPendingJob(AgentWidgetJobService.JOB_ID_REFRESH_NOW)!!
            assertEquals(record.nonce, job.extras.getString(AgentWidgetProvider.EXTRA_NONCE))
            assertTrue(job.extras.getBoolean("manual"))
        }
    }

    @Test
    fun bindingWithoutAgeSchedulesAmberFromTheLastSuccessfulFetch() {
        val now = System.currentTimeMillis()
        val saved = AgentWidgetStore.createOrUpdate(context, todayWidget.copy(refreshMinutes = 30), "dash", "default")
        AgentWidgetStore.bind(context, appWidgetId, saved.id)
        AgentWidgetStore.updateState(context, saved.id) { it.copy(updatedAt = now) }
        AgentWidgetJobService.scheduleRedraw(context)
        val job = context.getSystemService(JobScheduler::class.java)!!.getPendingJob(AgentWidgetJobService.JOB_REDRAW)!!
        assertNull(job.requiredNetwork)
        assertEquals(now + 90 * 60_000, job.extras.getLong("at"))
        fun footer() = inflate(appWidgetId).findViewById<TextView>(R.id.widget_agent_footer)
        val fresh = footer()
        assertNull(fresh.contentDescription)
        AgentWidgetStore.updateState(context, saved.id) { it.copy(updatedAt = now - 90 * 60_000) }
        val root = inflate(appWidgetId)
        val old = root.findViewById<TextView>(R.id.widget_agent_footer)
        assertTrue(old.contentDescription.endsWith("out of date"))
        assertTrue(old.currentTextColor != fresh.currentTextColor)
        AgentWidgetStore.updateSpec(context, saved.id, saved.spec.copy(binding = null))
        assertNull(footer().contentDescription)
        AgentWidgetStore.delete(context, saved.id)
        AgentWidgetProvider.views(context, appWidgetId).reapply(context, root)
        assertNull(old.contentDescription)
    }

    @Test
    fun oldDataTurnsAmberOnACardWithNoJob() {
        val now = System.currentTimeMillis() / 1000
        fun status(checked: Long): TextView {
            val spec = AgentWidgetParse.parse("""{"id":"made-up","title":"T","chat":true,
                "colors":{"background":"#081120","text":"#F1F4F8"},
                "max_age":{"time":"$.checked_at","minutes":120,"headline":"Can't see it all"},"data":{"checked_at":$checked},
                "blocks":[{"type":"text","style":"headline","value":"All clear"}]}""")!!
            val saved = AgentWidgetStore.createOrUpdate(context, spec, "dash", "default")
            AgentWidgetStore.bind(context, appWidgetId, saved.id)
            return inflate(appWidgetId).findViewById(R.id.widget_agent_status)
        }
        val fresh = status(now)
        val old = status(now - 5 * 3600)
        assertNull(fresh.contentDescription)
        assertTrue(old.contentDescription.endsWith("out of date"))
        assertEquals(android.graphics.Color.rgb(255, 179, 46), old.currentTextColor)
        assertTrue(old.currentTextColor != fresh.currentTextColor)
    }

    @Test
    fun quoteIsSerifItalicInItsOwnColourAndAnOrdinaryLineIsNot() {
        fun root(data: String, quote: String = "#ECC88A"): View {
            val spec = AgentWidgetParse.parse("""{"id":"line","title":"T","colors":{"background":"#081120","text":"#F1F4F8","quote":"$quote"},
                "data":$data,"blocks":[{"type":"text","style":"$.line_style","value":"$.line"}]}""")!!
            val saved = AgentWidgetStore.createOrUpdate(context, spec, "dash", "default")
            AgentWidgetStore.bind(context, appWidgetId, saved.id)
            return inflate(appWidgetId)
        }
        fun View.text(id: Int) = findViewById<TextView>(id)
        val said = root("""{"line":"Calm seas","line_style":"quote"}""")
        val quote = said.text(R.id.agent_text_quote)
        assertEquals("Calm seas", quote.text.toString())
        assertEquals(View.VISIBLE, quote.visibility)
        assertEquals(android.graphics.Color.parseColor("#ECC88A"), quote.currentTextColor)
        assertEquals(android.graphics.Typeface.ITALIC, org.robolectric.Shadows.shadowOf(quote.typeface).fontDescription.style)
        assertEquals(View.GONE, said.text(R.id.agent_text_value).visibility)
        val plain = root("""{"line":"Nothing needs you."}""")
        assertEquals("Nothing needs you.", plain.text(R.id.agent_text_value).text.toString())
        assertEquals(View.GONE, plain.text(R.id.agent_text_quote).visibility)
        // A colour too close to the background falls back to the text colour.
        val dim = root("""{"line":"Calm seas","line_style":"quote"}""", "#0B1526").text(R.id.agent_text_quote)
        assertEquals(android.graphics.Color.parseColor("#F1F4F8"), dim.currentTextColor)
    }

    @Test
    fun checkedTimeIncludesYesterdayAndFallsBackToFetchInAmber() {
        val now = System.currentTimeMillis()
        val checked = now / 1000 - 86400
        val age = AgentWidgetSpec.MaxAge("$.at", 120)
        val spec = todayWidget.copy(chat = true, maxAge = age)
        val saved = AgentWidgetStore.createOrUpdate(context, spec, "dash", "default")
        AgentWidgetStore.bind(context, appWidgetId, saved.id)
        fun status(data: String): TextView {
            AgentWidgetStore.updateState(context, saved.id) { it.copy(updatedAt = now, data = AgentWidgetParse.data(data)) }
            return inflate(appWidgetId).findViewById(R.id.widget_agent_status)
        }
        val date = java.util.Date(checked * 1000)
        val time = android.text.format.DateFormat.getTimeFormat(context)
        val yesterday = status("""{"at":$checked}""")
        assertEquals("Updated " + android.text.format.DateFormat.getDateFormat(context).format(date) + " " +
            time.format(date), yesterday.text)
        assertTrue(yesterday.contentDescription.endsWith("out of date"))
        val missing = status("""{"at":"unknown"}""")
        assertEquals("Updated " + time.format(java.util.Date(now)), missing.text)
        assertEquals(yesterday.currentTextColor, missing.currentTextColor)
        for (background in listOf("#FFFFFF", "#061427", "#858585")) {
            val palette = AgentWidgetColors(context, mapOf("background" to background))
            for (old in listOf(false, true)) {
                val ink = palette.status(old)
                assertTrue(androidx.core.graphics.ColorUtils.calculateContrast(ink, palette.background) >= 4.5)
                for (sample in listOf(android.graphics.Color.WHITE, android.graphics.Color.BLACK)) {
                    assertTrue(androidx.core.graphics.ColorUtils.calculateContrast(ink, palette.backing(ink, sample)) >= 4.5)
                }
            }
        }
    }

    @Test
    fun ageRedrawSurvivesRebootWithoutANetworkConstraint() {
        val now = System.currentTimeMillis()
        val aged = spec.copy(maxAge = AgentWidgetSpec.MaxAge("$.checked_at", 120),
            data = AgentWidgetParse.data("""{"checked_at":${now / 1000}}"""))
        val record = AgentWidgetStore.createOrUpdate(context, aged, "dash", "default")
        AgentWidgetStore.bind(context, appWidgetId, record.id)
        AgentWidgetJobService.schedulePeriodic(context)
        val job = context.getSystemService(JobScheduler::class.java)!!.getPendingJob(AgentWidgetJobService.JOB_REDRAW)!!
        assertTrue(job.isPersisted)
        AgentWidgetProvider().onReceive(context, Intent(Intent.ACTION_TIME_CHANGED))
        assertTrue(job !== context.getSystemService(JobScheduler::class.java)!!.getPendingJob(job.id))
        assertNull(job.requiredNetwork)
        assertEquals(now / 1000 * 1000 + 7_200_000, job.extras.getLong("at"))
    }

    @Test
    fun chatTapCarriesOnlyTheSavedDashboardAndProfile() {
        val record = AgentWidgetStore.createOrUpdate(context, spec.copy(chat = true), "dash", "garden")
        AgentWidgetStore.bind(context, appWidgetId, record.id)
        val chat = inflate(appWidgetId).findViewById<View>(R.id.widget_agent_chat)
        assertEquals("Open Bot Chat", chat.contentDescription)
        val intent = tap(chat)
        val provider = AgentWidgetProvider()
        BotLinkBus.consume()
        provider.onReceive(context, Intent(intent).putExtra(AgentWidgetProvider.EXTRA_NONCE, "old"))
        assertNull(BotLinkBus.pending.value)
        provider.onReceive(context, intent)
        assertEquals(ConduitBotLink("garden", "dash"), BotLinkBus.pending.value)
        BotLinkBus.consume()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun picturesUseTheSignedInFileOnceAndCropFromTheBottom() = runBlocking {
        val source = android.graphics.Bitmap.createBitmap(800, 800, android.graphics.Bitmap.Config.ARGB_8888)
        source.eraseColor(android.graphics.Color.RED)
        android.graphics.Canvas(source).drawRect(0f, 400f, 800f, 800f, android.graphics.Paint())
        val bytes = java.io.ByteArrayOutputStream().apply { source.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, this) }.toByteArray()
        assertNull(AgentWidgetPictures.decode(ByteArray(3_000_000)))
        assertNull(AgentWidgetPictures.decode(byteArrayOf(1)))
        MockWebServer().use { server ->
            val credentials = Credentials(server.url("/").toString(), AuthMode.Token("test"), profile = "other")
            val app = signedInApp(credentials)
            val registry = app.dashboardRegistry
            val picture = spec.copy(pictures = mapOf("dim" to "~/art/dim.png"), picture = "dim")
            val record = AgentWidgetStore.createOrUpdate(context, picture, registry.activeId()!!, "garden")
            server.enqueue(MockResponse().setBody("""{"dataUrl":"data:image/png;base64,${java.util.Base64.getEncoder().encodeToString(bytes)}"}"""))
            AgentWidgetPictures.fetch(context, app, record.copy(dashboardId = "other"))
            assertEquals(0, server.requestCount)
            repeat(2) { AgentWidgetPictures.fetch(context, app, record) }
            assertEquals(1, server.requestCount)
            val request = server.takeRequest().requestUrl!!
            assertEquals("~/art/dim.png", request.queryParameter("path"))
            assertEquals("garden", request.queryParameter("profile"))
            val loaded = AgentWidgetPictures.cached(context, record)!!
            val size = SizeF(330f, 120f)
            val bitmap = AgentWidgetPictures.crops(loaded, listOf(size), 1f, 1_000_000).getValue(size)
            assertEquals(120, bitmap.height)
            assertEquals(android.graphics.Color.RED, bitmap.getPixel(100, 119))
            val cached = java.io.File(AgentWidgetStore.pictureDir(context, record.id), "dim")
            cached.setLastModified(1)
            server.enqueue(MockResponse().setResponseCode(503))
            repeat(2) { AgentWidgetPictures.fetch(context, app, record) }
            assertEquals(2, server.requestCount)
            cached.setLastModified(System.currentTimeMillis() - 3_600_001)
            assertFalse(AgentWidgetPictures.fetch(context, app, record))
            val launcher = object : ContextWrapper(context) {
                override fun getApplicationContext(): Context = app
            }
            assertEquals(android.graphics.Color.RED, AgentWidgetPictures.cached(launcher, record)!!.getPixel(0, 0))
            // An edit elsewhere keeps the picture for offline use. Another path or profile doesn't.
            val renamed = AgentWidgetStore.updateSpec(context, record.id, record.spec.copy(title = "Evening"))!!
            assertNotNull(AgentWidgetPictures.cached(context, renamed))
            AgentWidgetStore.createOrUpdate(context, renamed.spec.copy(title = "Night"), record.dashboardId, "garden")
            assertTrue(cached.exists())
            AgentWidgetStore.updateSpec(context, record.id, picture.copy(pictures = mapOf("dim" to "~/art/new.png")))
            assertFalse(cached.exists())
            AgentWidgetStore.delete(context, record.id)
            assertNull(AgentWidgetPictures.cached(context, record))

            val next = AgentWidgetStore.createOrUpdate(context, picture, registry.activeId()!!, "garden")
            repeat(3) { server.enqueue(MockResponse().setResponseCode(404)) }
            repeat(2) { AgentWidgetPictures.fetch(context, app, next) }
            assertEquals(3, server.requestCount)
            java.io.File(AgentWidgetStore.pictureDir(context, next.id), "dim").setLastModified(System.currentTimeMillis() - 3_600_001)
            AgentWidgetPictures.fetch(context, app, next)
            assertEquals(4, server.requestCount)
            AgentWidgetPictures.fetch(context, app, next, retry = true)
            assertEquals(5, server.requestCount)
        }
    }

    @Test
    @Config(sdk = [28, 35])
    fun customColorsKeepTextReadableAndHighlightPrimaryChoices() {
        val themed = AgentWidgetParse.parse(
            """{"title":"Today","colors":{"background":"#101010","text":"#111111","accent":"#F8CA80","button":"#123"},
               "blocks":[{"type":"button","label":"Done","primary":true,"action":{"kind":"refresh"}},
               {"type":"progress","value":"0.6"}]}""",
        )!!
        assertFalse("button" in themed.colors)
        assertEquals(themed, AgentWidgetParse.fromJson(AgentWidgetParse.toJson(themed)))
        val record = AgentWidgetStore.createOrUpdate(context, themed, "dash", "default")
        AgentWidgetStore.bind(context, appWidgetId, record.id)
        val root = inflate(appWidgetId)
        assertEquals(android.graphics.Color.WHITE, root.findViewById<TextView>(R.id.widget_agent_title).currentTextColor)
        val button = root.findViewById<TextView>(R.id.agent_button_label)
        assertEquals(android.graphics.Color.BLACK, button.currentTextColor)
        val accent = 0xfff8ca80.toInt()
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            assertEquals(accent, button.backgroundTintList!!.defaultColor)
            assertTrue(button.background is android.graphics.drawable.GradientDrawable)
        } else {
            val fill = root.findViewById<ImageView>(R.id.agent_button_label_fill)
            assertEquals(PorterDuffColorFilter(accent, PorterDuff.Mode.SRC_ATOP), fill.colorFilter)
            assertTrue(fill.drawable is android.graphics.drawable.GradientDrawable)
        }
        assertEquals(View.VISIBLE, root.findViewById<ImageView>(R.id.agent_progress_color).visibility)
        val footer = root.findViewById<TextView>(R.id.widget_agent_footer)
        assertTrue(androidx.core.graphics.ColorUtils.calculateContrast(footer.currentTextColor, 0xff101010.toInt()) >= 4.5)
    }

    @Test
    @Config(sdk = [28, 35], qualifiers = "night")
    fun aPrimaryButtonWithoutCustomColoursUsesTheWidgetAccent() {
        val plain = AgentWidgetParse.parse(
            """{"title":"Today","blocks":[{"type":"button","label":"Done","primary":true,"action":{"kind":"refresh"}}]}""",
        )!!
        val record = AgentWidgetStore.createOrUpdate(context, plain, "dash", "default")
        AgentWidgetStore.bind(context, appWidgetId, record.id)
        val root = inflate(appWidgetId)
        val button = root.findViewById<TextView>(R.id.agent_button_label)
        val accent = context.getColor(R.color.widget_agent_accent)
        assertTrue(androidx.core.graphics.ColorUtils.calculateContrast(button.currentTextColor, accent) >= 4.5)
        if (android.os.Build.VERSION.SDK_INT >= 31) assertEquals(accent, button.backgroundTintList!!.defaultColor)
        else assertEquals(PorterDuffColorFilter(accent, PorterDuff.Mode.SRC_ATOP), root.findViewById<ImageView>(R.id.agent_button_label_fill).colorFilter)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun coverAndTallPlacementsFitCompleteBlocks() {
        val layout = AgentWidgetParse.parse(
            """{"title":"Today","chat":true,"data":{"first":[{"title":"Book dentist"}],"items":[{"id":"a"},{"id":"b"}]},
              "blocks":[{"type":"repeat","style":"headline","items":"$.first","text":"$.title","buttons":[
                {"label":"Tuesday","action":{"kind":"refresh"}},{"label":"Thursday","action":{"kind":"refresh"}}]},
              {"type":"text","value":"Morning"},{"type":"text","value":"Evening"},
              {"type":"repeat","items":"$.items","text":"Water the plants","buttons":[
                {"label":"Done","action":{"kind":"page","page":"today","key":"tick.$.id","value":"done"}}]},
              {"type":"progress","value":"0.4"},{"type":"progress","value":"0.8"},
              {"type":"text","style":"headline","value":"Tomorrow"}]}""",
        )!!
        assertEquals(layout, AgentWidgetParse.fromJson(AgentWidgetParse.toJson(layout)))
        val record = AgentWidgetStore.createOrUpdate(context, layout, "dash", "default")
        AgentWidgetStore.bind(context, appWidgetId, record.id)
        fun fit(height: Int): ViewGroup {
            AppWidgetManager.getInstance(context).updateAppWidgetOptions(appWidgetId, Bundle().apply {
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 330)
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, height)
            })
            val root = inflate(appWidgetId)
            fun exact(dp: Int) = View.MeasureSpec.makeMeasureSpec(dp, View.MeasureSpec.EXACTLY)
            root.measure(exact(330), exact(height))
            root.layout(0, 0, 330, height)
            val blocks = root.findViewById<ViewGroup>(R.id.widget_agent_blocks)
            assertTrue(blocks.getChildAt(blocks.childCount - 1).bottom <= blocks.height)
            assertEquals(48, root.findViewById<View>(R.id.widget_agent_chat).height)
            return blocks
        }
        val cover = fit(260)
        val short = inflate(appWidgetId)
        assertEquals("Make the widget taller to see more", short.findViewById<TextView>(R.id.widget_agent_status).text)
        assertNull(short.findViewById<View>(R.id.agent_progress_color))
        val top = cover.getChildAt(0)
        assertEquals("Book dentist", top.findViewById<TextView>(R.id.agent_headline).text)
        for (id in listOf(R.id.agent_repeat_first, R.id.agent_repeat_second)) {
            val button = top.findViewById<TextView>(id)
            assertEquals(button.paint.measureText(button.text.toString()) + 36f, button.width.toFloat(), 1f)
        }
        assertEquals("Evening", cover.getChildAt(2).findViewById<TextView>(R.id.agent_text_value).text)
        assertTrue(cover.childCount < 8)
        val tall = fit(450)
        val plain = tall.getChildAt(3)
        val bounds = android.graphics.Rect()
        val button = plain.findViewById<View>(R.id.agent_repeat_first)
        button.getDrawingRect(bounds)
        (plain as ViewGroup).offsetDescendantRectToMyCoords(button, bounds)
        assertTrue(plain.findViewById<View>(R.id.agent_repeat_text).right <= bounds.left)
        assertEquals(80, tall.getChildAt(6).findViewById<ProgressBar>(R.id.agent_progress_bar).progress)

        // Longer choices can still use the full row on the cover screen.
        val first = layout.blocks.first() as AgentWidgetBlock.Repeat
        val longer = first.copy(buttons = first.buttons.map { it.copy(label = it.label + " afternoon") })
        AgentWidgetStore.updateSpec(context, record.id, layout.copy(blocks = listOf(longer) + layout.blocks.drop(1)))
        val wide = fit(260).getChildAt(0)
        assertTrue(wide.findViewById<View>(R.id.agent_repeat_first).width > 140)
        assertTrue(wide.findViewById<View>(R.id.agent_repeat_second).width > 140)
    }

    @Test
    fun lockedPageRefreshLeavesStateUntouchedAndReadsUseTheSavedProfile() = runBlocking {
        MockWebServer().use { server ->
            val credentials = Credentials(server.url("/").toString(), AuthMode.Token("test"), profile = "other")
            val app = signedInApp(credentials)
            val registry = app.dashboardRegistry
            val record = AgentWidgetStore.createOrUpdate(context, todayWidget, registry.activeId()!!, "garden")
            app.appLock.lockIfNeeded(credentials.copy(requireBiometric = true))
            AgentWidgetRefresh.refresh(context, app, record.id)
            assertEquals(record.state, AgentWidgetStore.get(context, record.id)!!.state)
            assertEquals(0, server.requestCount)
            val pulse = AgentWidgetBlock.Text("pulse", null, "", AgentWidgetBinding.Pulse)
            val legacy = AgentWidgetStore.createOrUpdate(context, spec.copy(blocks = listOf(pulse)), registry.activeId()!!, "other")
            server.enqueue(MockResponse().setBody("""{"cards":[]}"""))
            AgentWidgetRefresh.refresh(context, app, legacy.id)
            assertTrue(AgentWidgetStore.get(context, legacy.id)!!.state.updatedAt > 0)
            assertTrue(server.takeRequest().path!!.contains("pulse"))
            app.appLock.unlocked()
            assertNull(AgentWidgetRefresh.pages(app, record))
            server.enqueue(MockResponse().setBody("""{"data":{"items":[]}}"""))
            AgentWidgetRefresh.refresh(context, app, record.id, unlock = true)
            assertEquals("garden", server.takeRequest().requestUrl!!.queryParameter("profile"))
            assertTrue(AgentWidgetStore.get(context, record.id)!!.shown.blocks.isEmpty())
            val checked = AgentWidgetStore.get(context, record.id)!!.state.updatedAt
            registry.signOutActive()
            AgentWidgetRefresh.refresh(context, app, record.id)
            assertEquals(checked, AgentWidgetStore.get(context, record.id)!!.state.updatedAt)
            assertEquals("Sign in to this widget's dashboard", AgentWidgetStore.get(context, record.id)!!.state.error)
            val button = (record.shown.blocks.first() as AgentWidgetBlock.Repeat).buttons.first()
            AgentWidgetStore.updateState(context, record.id) { it.copy(data = null, error = null) }
            AgentWidgetJobService.runAction(context, record, button)
            AgentWidgetJobService.savePage(context, app, jobs().single().extras)
            assertEquals("Sign in to this widget's dashboard", AgentWidgetStore.get(context, record.id)!!.state.error)
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    @Config(sdk = [28, 35])
    fun placementsPairPortraitWidthWithTallHeightAndPreferReportedSizes() {
        val options = Bundle().apply {
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 330)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 500)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 130)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 450)
        }
        assertEquals(listOf(SizeF(500f, 130f), SizeF(330f, 450f)), AgentWidgetProvider.placementSizes(options))
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            val sizes = ArrayList((1..6).map { SizeF(330f, 200f + it * 10) })
            options.putParcelableArrayList(AppWidgetManager.OPTION_APPWIDGET_SIZES, sizes)
            assertEquals(sizes.take(4), AgentWidgetProvider.placementSizes(options))
        }
        val record = AgentWidgetStore.createOrUpdate(context, todayWidget, "dash", "default")
        AgentWidgetStore.bind(context, appWidgetId, record.id)
        AppWidgetManager.getInstance(context).updateAppWidgetOptions(appWidgetId, options)
        assertTrue(rows().childCount > 0)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun densePictureCropsShareThePixelBudget() {
        val image = android.graphics.Bitmap.createBitmap(1600, 1800, android.graphics.Bitmap.Config.ARGB_8888)
        val sizes = listOf(SizeF(330f, 260f), SizeF(660f, 520f), SizeF(500f, 200f))
        val crops = AgentWidgetPictures.crops(image, sizes, 3f, 1_000_000)
        assertTrue(crops.values.distinct().sumOf { it.width * it.height } <= 1_001_000)
        assertTrue(crops[sizes.first()] === crops[sizes[1]])
        val single = AgentWidgetPictures.crops(image, sizes.take(1), 3f, 1_000_000).values.single()
        assertEquals(990, single.width)
        assertEquals(780, single.height)
    }

    @Test
    @Config(sdk = [28, 35])
    fun lightButtonsKeepUndoAndChatDark() {
        val light = reversible.copy(chat = true, colors = mapOf("button" to "#FFFFFF", "background" to "#FFFFFF"))
        val record = AgentWidgetStore.createOrUpdate(context, light, "dash", "default")
        AgentWidgetStore.bind(context, appWidgetId, record.id)
        AgentWidgetProvider().onReceive(context, tap(rows().findViewById(R.id.agent_repeat_first)))
        val root = inflate(appWidgetId)
        val undo = root.findViewById<TextView>(R.id.agent_repeat_first)
        assertEquals(android.graphics.Color.BLACK, undo.currentTextColor)
        val chat = root.findViewById<ImageView>(R.id.widget_agent_chat)
        assertEquals(PorterDuffColorFilter(android.graphics.Color.BLACK, PorterDuff.Mode.SRC_ATOP), chat.colorFilter)
        assertTrue(root.findViewById<ImageView>(R.id.widget_agent_fill).drawable is android.graphics.drawable.GradientDrawable)
    }

    @Test
    @Config(sdk = [28, 35])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun pictureContrastFollowsThePictureAndFadesOnlyWhenShort() {
        val dark = AgentWidgetColors.palette(context, emptyMap(), picture = true)!!
        assertEquals(android.graphics.Color.WHITE, dark.text)
        val light = AgentWidgetColors(context, mapOf("background" to "#FFFFFF", "text" to "#000000"))
        val quoted = AgentWidgetColors(context, mapOf("background" to "#FFFFFF", "text" to "#000000", "quote" to "#6B6B6B"))
        assertEquals(android.graphics.Color.parseColor("#6B6B6B"), quoted.quote)
        for (colors in listOf(dark, light, quoted)) {
            val source = if (colors === dark) android.graphics.Color.WHITE else android.graphics.Color.BLACK
            fun shaded(fade: Boolean) = android.graphics.Bitmap.createBitmap(300, 200, android.graphics.Bitmap.Config.ARGB_8888).apply {
                eraseColor(source)
                AgentWidgetPictures.shade(this, 300f, colors, fade)
            }
            val left = shaded(false)
            val right = shaded(true)
            assertEquals(colors.background, right.getPixel(150, 199))
            if (android.os.Build.VERSION.SDK_INT < 31) assertEquals(0, left.getPixel(0, 0))
            for (bitmap in listOf(left, right)) {
                for (x in listOf(24, 150, 275)) for (y in listOf(10, 100, 190)) {
                    for (ink in listOf(colors.text, colors.secondary, colors.quote)) {
                        assertTrue(androidx.core.graphics.ColorUtils.calculateContrast(ink, bitmap.getPixel(x, y)) >= 4.6)
                    }
                }
            }
            assertEquals(left.getPixel(24, 10), right.getPixel(275, 10))
            assertEquals(left.getPixel(275, 10), left.getPixel(275, 190))
            assertTrue(right.getPixel(275, 10) != right.getPixel(275, 190))
        }
    }

    @Test
    fun offlineHealthUsesTheWidgetScheduleAndLeavesThePageAlone() = runBlocking {
        val app = ConduitApp()
        val mixed = todayWidget.copy(health = setOf(WidgetTotal.STEPS))
        val saved = AgentWidgetStore.createOrUpdate(context, mixed, "other", "other")
        AgentWidgetStore.bind(context, appWidgetId, saved.id)
        AgentWidgetJobService.schedulePeriodic(context)
        AgentWidgetJobService.refreshNow(context, saved.id)
        val scheduler = context.getSystemService(JobScheduler::class.java)!!
        for (id in listOf(AgentWidgetJobService.JOB_ID_REFRESH, AgentWidgetJobService.JOB_ID_REFRESH_NOW)) {
            assertNull(scheduler.getPendingJob(id)!!.requiredNetwork)
        }
        AgentWidgetJobService.catchUpWhenOnline(context)
        assertNotNull(scheduler.getPendingJob(AgentWidgetJobService.JOB_ONLINE)!!.requiredNetwork)
        val midnight = java.time.LocalDate.now().plusDays(1).atStartOfDay(java.time.ZoneId.systemDefault())
        assertEquals(midnight.toInstant().toEpochMilli(), scheduler.getPendingJob(AgentWidgetJobService.JOB_REDRAW)!!.extras.getLong("at"))
        val source = FakeSource().apply { sum = 321.0 }
        suspend fun sweep(manual: Boolean = false) = AgentWidgetRefresh.refresh(context, app, online = false, manual = manual) {
            AgentWidgetHealth.read(it, mixed.health, source, System.currentTimeMillis(), java.time.ZoneId.systemDefault())
        }
        AgentWidgetRefresh.refresh(context, app, online = false) {
            AgentWidgetHealth.read(it, mixed.health, null, System.currentTimeMillis(), java.time.ZoneId.systemDefault())
        }
        sweep()
        sweep()
        val state = AgentWidgetStore.get(context, saved.id)!!.state
        assertEquals(321.0, state.health!!.totals["steps"]?.value)
        assertEquals(saved.state, state.copy(health = null))
        app.appLock.lockIfNeeded(Credentials("https://example.test", AuthMode.Token("test"), requireBiometric = true))
        sweep(manual = true)
        assertEquals(1, source.bucketCalls.size)
    }

    @Test
    fun pageAndLocalReadFailuresAreIndependent() = runBlocking {
        MockWebServer().use { server ->
            val app = signedInApp(Credentials(server.url("/").toString(), AuthMode.Token("test")))
            val mixed = todayWidget.copy(
                health = setOf(WidgetTotal.STEPS),
                blocks = todayWidget.blocks + AgentWidgetBlock.Stat("food", "Food", "$.kcal", null, null, null, null),
            )
            val saved = AgentWidgetStore.createOrUpdate(context, mixed, app.dashboardRegistry.activeId()!!, "default")
            val source = FakeSource().apply { sum = 123456.0 }
            suspend fun refresh(): AgentWidgetState {
                AgentWidgetRefresh.refresh(context, app, saved.id, manual = true) {
                    AgentWidgetHealth.read(it, mixed.health, source, System.currentTimeMillis(), java.time.ZoneId.systemDefault())
                }
                return AgentWidgetStore.get(context, saved.id)!!.state
            }
            server.enqueue(MockResponse().setResponseCode(503))
            val failed = refresh()
            assertEquals(0L, failed.updatedAt)
            assertTrue(failed.triedAt > 0)
            assertEquals(123456.0, failed.health!!.totals["steps"]?.value)
            assertNotNull(failed.error)
            source.onRead = { error("Private reading") }
            server.enqueue(MockResponse().setBody("""{"data":{"kcal":370,"unused":"${"x".repeat(17000)}"}}"""))
            val updated = refresh()
            assertNull(updated.error)
            assertEquals("370", updated.data!!["kcal"].toString())
            assertEquals(failed.health.totals, updated.health!!.totals)
            assertEquals(2, server.requestCount)
            assertFalse(server.takeRequest().path.orEmpty().contains("123456"))
            source.onRead = { AgentWidgetStore.updateState(context, saved.id) { it.copy(error = "Save failed") } }
            server.enqueue(MockResponse().setBody("""{"data":{"kcal":371}}"""))
            assertEquals("Save failed", refresh().error)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun deniedHealthAccessOpensTheWidgetSettings() = runBlocking {
        val mixed = todayWidget.copy(health = setOf(WidgetTotal.STEPS), tap = AgentWidgetTap.Chat)
        val record = AgentWidgetStore.createOrUpdate(context, mixed, "dash", "default")
        AgentWidgetStore.bind(context, appWidgetId, record.id)
        val health = AgentWidgetHealth.read(record, emptySet(), null, System.currentTimeMillis(), java.time.ZoneId.systemDefault())
        AgentWidgetRefresh.saveHealth(context, record, health)
        val root = inflate(appWidgetId).findViewById<View>(R.id.widget_agent_root)
        AgentWidgetProvider().onReceive(context, tap(root))
        assertEquals(ConduitBotLink("default", "dash"), BotLinkBus.pending.value)
        BotLinkBus.consume()
        val line = inflate(appWidgetId).findViewById<TextView>(R.id.widget_agent_health)
        assertEquals(View.VISIBLE, line.visibility)
        assertEquals("Allow health access", line.text.toString())
        line.textSize = 26f
        line.measure(View.MeasureSpec.makeMeasureSpec(150, View.MeasureSpec.EXACTLY), 0)
        assertTrue(line.measuredHeight > 48)
        assertEquals(AgentWidgetProvider.TAP_TITLE, tap(line).getStringExtra(AgentWidgetProvider.EXTRA_TAP))
    }

    @Test
    fun widgetBodyOpensOnlyTheTargetThatWasDrawn() {
        val record = AgentWidgetStore.createOrUpdate(context, spec, "dash", "garden")
        AgentWidgetStore.bind(context, appWidgetId, record.id)
        val app = org.robolectric.Shadows.shadowOf(RuntimeEnvironment.getApplication())
        val provider = AgentWidgetProvider()
        fun draw(target: AgentWidgetTap?, label: String): Intent {
            AgentWidgetStore.updateSpec(context, record.id, spec.copy(tap = target))
            val root = inflate(appWidgetId).findViewById<View>(R.id.widget_agent_root)
            assertNull(root.contentDescription)
            if (target != null) assertEquals(label, target.label)
            return tap(root)
        }
        val settings = draw(null, "Open widget settings")
        assertEquals(AgentWidgetProvider.TAP_TITLE, settings.getStringExtra(AgentWidgetProvider.EXTRA_TAP))
        provider.onReceive(context, settings)
        assertEquals("conduit://widget-agent/${record.id}", app.nextStartedActivity.dataString)

        val page = draw(AgentWidgetTap.Page("today"), "Tap opens Live Page \"today\"")
        provider.onReceive(context, Intent(page).putExtra(AgentWidgetProvider.EXTRA_NONCE, "old"))
        provider.onReceive(context, Intent(page).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId + 1))
        assertNull(AgentWidgetOpenBus.page.value)
        assertNull(app.nextStartedActivity)
        provider.onReceive(context, page)
        val request = AgentWidgetOpenBus.page.value!!
        assertEquals("garden", request.record(context)!!.profile)
        assertEquals("dash", request.record(context)!!.dashboardId)
        assertNull(app.nextStartedActivity.data)
        provider.onReceive(context, page)
        assertTrue(request === AgentWidgetOpenBus.page.value)
        assertNull(app.nextStartedActivity.data)
        AgentWidgetOpenBus.page.value = null

        val chat = draw(AgentWidgetTap.Chat, "Tap opens Bot Chat")
        assertNull(request.record(context))
        provider.onReceive(context, page)
        assertNull(app.nextStartedActivity)
        provider.onReceive(context, chat)
        assertEquals(ConduitBotLink("garden", "dash"), BotLinkBus.pending.value)
        BotLinkBus.consume()
        assertNull(app.nextStartedActivity.data)
        val url = "https://example.com/today"
        val link = draw(AgentWidgetTap.Open(url), "Tap opens $url")
        provider.onReceive(context, link)
        assertEquals(url, app.nextStartedActivity.dataString)
        AgentWidgetStore.delete(context, record.id)
        provider.onReceive(context, link)
        assertEquals("conduit://widget-agent/${record.id}", app.nextStartedActivity.dataString)
    }

    @Test
    fun pageTapKeepsInputAndRefreshSeparateAndUsesTheSavedProfile() = runBlocking {
        MockWebServer().use { server ->
            val app = signedInApp(Credentials(server.url("/").toString(), AuthMode.Token("test"), profile = "other"))
            val target = AgentWidgetParse.parse("""{"title":"Today","tap":{"kind":"page","page":"today"},
                "blocks":[{"type":"input","placeholder":"Ask"}]}""")!!
            val saved = AgentWidgetStore.createOrUpdate(context, target, app.dashboardRegistry.activeId()!!, "garden")
            AgentWidgetStore.bind(context, appWidgetId, saved.id)
            val view = inflate(appWidgetId)
            val input = tap(view.findViewById(R.id.agent_input_hint))
            AgentWidgetProvider().onReceive(context, input)
            val launch = org.robolectric.Shadows.shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity
            assertEquals("conduit://widget-agent/${saved.id}", launch.dataString)
            val footer = tap(view.findViewById(R.id.widget_agent_footer))
            assertEquals(AgentWidgetProvider.TAP_REFRESH, footer.getStringExtra(AgentWidgetProvider.EXTRA_TAP))
            assertNull(AgentWidgetRefresh.pages(app, saved.copy(dashboardId = "other"), readOnly = true))
            server.enqueue(MockResponse().setBody("""{"page":{"id":"today","title":"Today","current":1}}"""))
            server.enqueue(MockResponse().setBody("<p>Today</p>"))
            val api = AgentWidgetRefresh.pages(app, saved, readOnly = true)!!
            server.enqueue(MockResponse().setBody("""{"data":{}}"""))
            server.enqueue(MockResponse().setBody("{}"))
            api.open("today").storage.call("set", "done", "true")
            for (method in listOf("GET", "GET", "GET", "PUT")) {
                val request = server.takeRequest()
                assertEquals(method, request.method)
                assertEquals("garden", request.requestUrl!!.queryParameter("profile"))
            }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun weekdayButtonsStackAtEveryFontScaleAndMissingTitlesAreSpoken() {
        val item = todayWidget.blocks.single() as AgentWidgetBlock.Repeat
        for (scale in listOf(1f, 1.5f, 2f)) {
            val config = android.content.res.Configuration(context.resources.configuration).apply { fontScale = scale }
            val scaled = context.createConfigurationContext(config)
            val long = item.copy(buttons = item.buttons.map { it.copy(label = "Wednesday") })
            assertTrue(AgentWidgetProvider.stackButtons(scaled, 240, long))
            assertFalse(AgentWidgetProvider.stackButtons(scaled, 650, item))
        }
        val data = AgentWidgetParse.data("""{"items":[{"id":"a","due":"Morning"}]}""")
        val record = AgentWidgetStore.createOrUpdate(context, todayWidget.copy(data = data), "dash", "default")
        AgentWidgetStore.bind(context, appWidgetId, record.id)
        val row = rows()
        assertEquals("…", row.findViewById<TextView>(R.id.agent_repeat_text).text)
        assertEquals("Done, Morning", row.findViewById<View>(R.id.agent_repeat_first).contentDescription)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun longLabelsKeepReadableTypeAndTheirFullSpokenText() {
        val label = "Move to next Thursday after breakfast"
        val spec = AgentWidgetParse.parse("""{"title":"Day","data":{"items":[{"name":"Walk"}]},"blocks":[
            {"type":"repeat","width":80,"items":"$.items","text":"$.name","buttons":[
              {"label":"$label","action":{"kind":"refresh"}},{"label":"Keep","action":{"kind":"refresh"}}]}]}""")!!
        val button = layout(spec, 200, 300).findViewById<TextView>(R.id.agent_repeat_first)
        assertTrue(button.textSize >= 11f)
        assertEquals(2, button.lineCount)
        assertTrue(button.layout.getEllipsisCount(1) > 0)
        assertEquals("$label, Walk", button.contentDescription)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun pageButtonsAndConditionalBlocksFitBeforeAndAfterSaving() {
        val spec = AgentWidgetParse.parse("""{"title":"Today","blocks":[
            {"type":"button","label":"Save","action":{"kind":"page","page":"today","key":"day","value":"done"}},
            {"type":"stat","value":"$.food","empty":"No food","hide_if":"$.hidden"},
            {"type":"text","value":"Tomorrow"},{"type":"text","value":"Evening"}]}""")!!
        val saved = AgentWidgetStore.createOrUpdate(context, spec, "dash", "default")
        AgentWidgetStore.bind(context, appWidgetId, saved.id)
        AppWidgetManager.getInstance(context).updateAppWidgetOptions(appWidgetId, Bundle().apply {
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 330)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 120)
        })
        val first = rows()
        assertTrue(first.childCount in 1..3)
        AgentWidgetProvider().onReceive(context, tap(first.findViewById(R.id.agent_repeat_first)))
        assertEquals(1, jobs().size)
        assertEquals(first.childCount, rows().childCount)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun halvesKeepTheirSpaceAndHiddenNeighboursGiveItBack() {
        val spec = AgentWidgetParse.parse("""{"title":"Day","blocks":[
            {"type":"text","value":"Hidden","show_if":"$.none"},
            {"type":"text","value":"First","beside":true},
            {"type":"text","value":"Second","beside":true},
            {"type":"text","value":"Other","side":"right","show_if":"$.on"}]}""")!!
        val wide = layout(spec, 721, 300)
        val a = wide.findViewById<ViewGroup>(R.id.agent_half_0)
        val b = wide.findViewById<ViewGroup>(R.id.agent_half_1)
        assertTrue(b.left - a.right >= 24)
        assertEquals(0, b.childCount)
        assertEquals(1, a.childCount)
        val first = a.findViewById<ViewGroup>(R.id.agent_cell_0).getChildAt(0)
        assertTrue(kotlin.math.abs(a.width / 2 - 4 - first.width) <= 1)
        val narrow = layout(spec.copy(data = AgentWidgetParse.data("""{"on":true}""")), 378, 300)
        assertNull(narrow.findViewById<View>(R.id.agent_half_1))
        assertEquals(2, narrow.findViewById<ViewGroup>(R.id.widget_agent_blocks).childCount)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(sdk = [28, 35])
    fun besideStacksWhenTheTextWouldBeCut() {
        val spec = AgentWidgetParse.parse("""{"title":"Day","blocks":[
            {"type":"button","label":"Wednesday","action":{"kind":"refresh"}},
            {"type":"button","label":"Thursday","beside":true,"action":{"kind":"refresh"}},
            {"type":"counter","label":"Cups"}]}""")!!
        val narrow = layout(spec, 180, 300)
        assertNull(narrow.findViewById<View>(R.id.agent_cell_0))
        assertTrue(narrow.findViewById<View>(R.id.agent_button_label).height >= 48)
        assertTrue(narrow.findViewById<View>(R.id.agent_counter_plus).height >= 48)
        assertNotNull(layout(spec, 378, 300).findViewById<View>(R.id.agent_cell_0))
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun chatSharesTheLastLineAndUndoKeepsTheHeadingInPlace() {
        val spec = AgentWidgetParse.parse("""{"title":"Day","chat":true,"blocks":[
            {"type":"text","style":"headline","value":"Today"},
            {"type":"repeat","items":"$.items","text":"Read","buttons":[
                {"label":"Done","action":{"kind":"page","page":"day","key":"done","value":"yes","undo":"no"}}]},
            {"type":"text","place":"bottom","side":"right","value":"Steps"},
            {"type":"progress","place":"bottom","side":"right","beside":true,"value":0.5}],"data":{"items":[{}]}}""")!!
        val record = AgentWidgetRecord("day", spec, "dash", "default")
        for (rtl in listOf(false, true)) for (scale in listOf(1f, 1.5f)) for (width in listOf(378, 721)) {
            val ctx = context.createConfigurationContext(android.content.res.Configuration(context.resources.configuration).apply {
                fontScale = scale
                setLayoutDirection(if (rtl) java.util.Locale.forLanguageTag("ar") else java.util.Locale.US)
            })
            ctx.applicationInfo.flags = ctx.applicationInfo.flags or android.content.pm.ApplicationInfo.FLAG_SUPPORTS_RTL
            fun draw(state: AgentWidgetState) = drawPlacement(ctx, record.copy(state = state), width, 300)
            fun ViewGroup.bounds(id: Int) = android.graphics.Rect().also {
                val v = findViewById<View>(id)
                v.getDrawingRect(it)
                offsetDescendantRectToMyCoords(v, it)
            }
            val root = draw(record.state)
            val status = root.bounds(R.id.widget_agent_status)
            val chat = root.bounds(R.id.widget_agent_chat)
            val foot = root.bounds(R.id.agent_chat_line)
            assertEquals(48, chat.width())
            assertEquals(48, chat.height())
            assertEquals(14, if (rtl) chat.left else width - chat.right)
            assertEquals(8, if (rtl) foot.left - chat.right else chat.left - foot.right)
            assertTrue(kotlin.math.abs(chat.centerY() - foot.centerY()) <= 1)
            assertEquals(48, status.height())
            val note = root.findViewById<TextView>(R.id.widget_agent_status)
            assertTrue(note.paddingTop + note.layout.height <= root.bounds(R.id.widget_agent_title).top)
            assertEquals("refresh", tap(root.findViewById(R.id.widget_agent_status)).getStringExtra(AgentWidgetProvider.EXTRA_TAP))
            assertEquals("chat", tap(root.findViewById(R.id.widget_agent_chat)).getStringExtra(AgentWidgetProvider.EXTRA_TAP))
            if (width == 721) assertEquals(chat.bottom, root.bounds(R.id.agent_foot_1).bottom)

            val undo = mapOf(doneToken to System.currentTimeMillis())
            val saving = draw(AgentWidgetState(offers = undo))
            assertEquals(root.bounds(R.id.agent_headline).top, saving.bounds(R.id.agent_headline).top)
            assertEquals(chat, saving.bounds(R.id.widget_agent_chat))
            assertEquals(View.VISIBLE, saving.findViewById<View>(R.id.agent_chat_line).visibility)
            val error = draw(AgentWidgetState(error = "Try again", health = AgentWidgetHealth("", "", 0, emptyMap(), true)))
            assertEquals("Try again", error.findViewById<TextView>(R.id.widget_agent_status).text)
            assertTrue(error.bounds(R.id.widget_agent_health).height() >= 48)
            assertTrue(error.findViewById<View>(R.id.widget_agent_health).isClickable)
            val short = drawPlacement(ctx, record.copy(state = AgentWidgetState(offers = undo)), width, 110)
            assertEquals("Undo", short.findViewById<TextView>(R.id.agent_repeat_first).text)
            assertTrue(short.bounds(R.id.agent_repeat_first).bottom <= 110)
            assertTrue(short.bounds(R.id.agent_repeat_first).height() >= 48)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun chatKeepsItsRowWhenTheFootWouldBeCutOrHasButtons() {
        for (block in listOf(
            """{"type":"stat","value":"123456","place":"bottom"}""",
            """{"type":"repeat","items":"$.rows","place":"bottom","text":"Read",
                "buttons":[{"label":"Done","action":{"kind":"refresh"}}]}""",
        )) {
            val spec = AgentWidgetParse.parse("""{"title":"Day","chat":true,"data":{"rows":[{}]},"blocks":[$block]}""")!!
            val root = layout(spec, 180, 260)
            assertEquals(View.VISIBLE, root.findViewById<View>(R.id.widget_agent_status).visibility)
            assertEquals(48, root.findViewById<View>(R.id.widget_agent_chat).width)
            assertEquals(View.INVISIBLE, root.findViewById<View>(R.id.widget_agent_footer).visibility)
            assertEquals(48, root.findViewById<View>(R.id.widget_agent_status).height)
        }
    }

    @Test
    fun widgetAndHealthTimesFollowThePhoneClock() {
        val spec = AgentWidgetParse.parse("""{"title":"Day","health":["steps"],
            "blocks":[{"type":"text","value":"$.health.as_of"}]}""")!!
        val record = AgentWidgetStore.createOrUpdate(context, spec, "dash", "default")
        AgentWidgetStore.bind(context, appWidgetId, record.id)
        val zone = java.time.ZoneId.systemDefault()
        val at = java.time.LocalDate.now(zone).atTime(15, 7).atZone(zone).toInstant().toEpochMilli()
        val health = AgentWidgetHealth(AgentWidgetLogic.today(at), zone.id, at + 1,
            mapOf("steps" to AgentWidgetHealth.Reading(120.0, at)), false)
        AgentWidgetStore.updateState(context, record.id) { it.copy(health = health) }
        for (mode in listOf("12", "24")) {
            android.provider.Settings.System.putString(context.contentResolver, android.provider.Settings.System.TIME_12_24, mode)
            val view = inflate(appWidgetId)
            val time = android.text.format.DateFormat.getTimeFormat(context).format(java.util.Date(at))
            assertTrue(time.startsWith(if (mode == "24") "15:07" else "3:07"))
            assertEquals("Updated $time", view.findViewById<TextView>(R.id.widget_agent_footer).text)
            assertEquals(time, view.findViewById<TextView>(R.id.agent_text_value).text)
        }
    }

    private fun drawPlacement(
        ctx: Context, record: AgentWidgetRecord, width: Int, height: Int,
        icons: Map<String, android.graphics.Bitmap> = emptyMap(),
    ): ViewGroup {
        val size = SizeF(width.toFloat(), height.toFloat())
        val views = AgentWidgetProvider.placement(ctx, appWidgetId, record, record.shown, size, null, 0, null, icons)
        val root = views.apply(ctx, FrameLayout(ctx)) as ViewGroup
        root.layoutDirection = ctx.resources.configuration.layoutDirection
        fun exact(n: Int) = View.MeasureSpec.makeMeasureSpec(n, View.MeasureSpec.EXACTLY)
        root.measure(exact(width), exact(height))
        root.layout(0, 0, width, height)
        return root
    }

    @Test
    @Config(sdk = [26, 35])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun pillsFitTheirWordsInsideSeparateTouchTargets() {
        val spec = AgentWidgetParse.parse("""{"title":"Day","chat":true,"colors":{"button":"#254670"},
            "data":{"items":[{}]},"blocks":[
            {"type":"repeat","items":"$.items","style":"headline","text":"Choose","buttons":[
                {"label":"Yes","action":{"kind":"refresh"}},{"label":"Friday","action":{"kind":"refresh"}}]},
            {"type":"repeat","items":"$.items","text":"Water the plants","buttons":[
                {"label":"Done","action":{"kind":"refresh"}}]},
            {"type":"repeat","items":"$.items","text":"Read","buttons":[
                {"label":"Done","action":{"kind":"page","page":"day","key":"done","value":"yes","undo":"no"}}]}]}""")!!
        for (rtl in listOf(false, true)) for (scale in listOf(1f, 1.5f, 2f)) {
            val config = android.content.res.Configuration(context.resources.configuration).apply {
                fontScale = scale
                setLayoutDirection(if (rtl) java.util.Locale.forLanguageTag("ar") else java.util.Locale.US)
            }
            val ctx = context.createConfigurationContext(config)
            ctx.applicationInfo.flags = ctx.applicationInfo.flags or android.content.pm.ApplicationInfo.FLAG_SUPPORTS_RTL
            val undo = mapOf(doneToken to System.currentTimeMillis())
            val record = AgentWidgetRecord("day", spec, "dash", "default", state = AgentWidgetState(offers = undo))
            val root = drawPlacement(ctx, record, 500, 450)
            val chat = root.findViewById<View>(R.id.widget_agent_chat)
            assertEquals(48, chat.width)
            assertEquals(48, chat.height)
            fun bounds(view: View) = android.graphics.Rect().also {
                view.getDrawingRect(it)
                root.offsetDescendantRectToMyCoords(view, it)
            }
            fun pill(label: String, padding: Int): android.graphics.Rect {
                val button = root.descendants.filterIsInstance<TextView>().single { it.text == label }
                val info = "$label $scale rtl=$rtl"
                assertTrue(info, button.isClickable && button.width >= 48 && button.height >= 48)
                val minimum = if (padding == 18) 72f else 48f
                assertEquals(info, maxOf(minimum, button.paint.measureText(label) + 2 * padding), button.width.toFloat(), 2f)
                val image = android.graphics.Bitmap.createBitmap(button.width, button.height, android.graphics.Bitmap.Config.ARGB_8888)
                (button.parent as View).draw(android.graphics.Canvas(image))
                val painted = (0 until image.height).filter { image.getPixel(image.width / 2, it) != 0 }
                assertEquals(info, 7, painted.first())
                assertEquals(info, image.height - 8, painted.last())
                if (scale == 1f) assertEquals(info, 34, painted.size)
                assertTrue(info, painted.size >= button.layout.height)
                return bounds(button)
            }
            val first = pill("Yes", 18)
            val next = pill("Friday", 18)
            assertEquals(4, if (rtl) first.left - next.right else next.left - first.right)
            val done = pill("Done", 14)
            val edge = bounds(chat)
            assertEquals(if (rtl) edge.left else edge.right, if (rtl) done.left else done.right)
            assertFalse(android.graphics.Rect.intersects(edge, pill("Undo", 14)))
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aTallerWideWidgetKeepsTheFirstItemOfEitherHalf() {
        val fern = "Water the ferns"
        val room = "Is the spare room free for the whole weekend?"
        val styles = listOf("plain", "headline")
        for (leftOnTop in listOf(true, false)) for (left in styles) for (right in styles) {
            fun look(style: String, top: Boolean) = (if (style == "headline") "\"style\":\"headline\"," else "") + if (top) "" else "\"place\":\"bottom\","
            val spec = AgentWidgetParse.parse("""{"title":"Day","data":{"items":[{}]},"blocks":[
                {"type":"repeat",${look(left, leftOnTop)}"items":"$.items","text":"$fern","caption":"On the balcony","buttons":[{"label":"Done","action":{"kind":"refresh"}}]},
                {"type":"repeat","side":"right",${look(right, !leftOnTop)}"items":"$.items","text":"$room","caption":"From the neighbours","buttons":[
                    {"label":"Monday","action":{"kind":"refresh"}},{"label":"Unquestionably","action":{"kind":"refresh"}}]}]}""")!!
            val record = AgentWidgetRecord("day", spec, "dash", "default")
            val shown = (131..420 step 4).map { height ->
                val words = drawPlacement(context, record, 640, height).descendants.filterIsInstance<TextView>()
                    .filter { it.width > 0 && it.onScreen() }.map { it.text.toString() }.toList()
                listOf(words.any { fern in it }, "Done" in words, words.any { room in it }, "Monday" in words)
            }
            val case = "left on top $leftOnTop, $left and $right: $shown"
            assertTrue(case, shown.last().all { it })
            assertTrue(case, shown.zipWithNext().all { (a, b) -> a.indices.all { !a[it] || b[it] } })
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun placementsKeepControlsInsideTheirHalf() {
        val sizes = listOf(180 to 110, 250 to 130, 330 to 180, 347 to 381, 378 to 300, 721 to 300)
        val spec = AgentWidgetParse.parse("""{"title":"Day","chat":true,"health":["steps"],
            "data":{"items":[{"name":"Choose a day"}]},"blocks":[
            {"type":"repeat","items":"$.items","text":"$.name","style":"headline","buttons":[
                {"label":"Wednesday","action":{"kind":"refresh"}},{"label":"Sunday","action":{"kind":"refresh"}}]},
            {"type":"text","side":"right","value":"Walk"},
            {"type":"text","side":"right","beside":true,"value":"Read"},
            {"type":"repeat","items":"$.items","text":"Read","buttons":[
                {"label":"Done","action":{"kind":"page","page":"day","key":"done","value":"yes","undo":"no"}}]}]}""")!!
        val ids = setOf(R.id.widget_agent_chat, R.id.widget_agent_health,
            R.id.agent_repeat_first, R.id.agent_repeat_second)
        for (rtl in listOf(false, true)) for (dark in listOf(false, true)) for (scale in listOf(1f, 1.5f, 2f)) {
            val config = android.content.res.Configuration(context.resources.configuration).apply {
                fontScale = scale
                uiMode = if (dark) UI_MODE_NIGHT_YES else UI_MODE_NIGHT_NO
                setLayoutDirection(if (rtl) java.util.Locale.forLanguageTag("ar") else java.util.Locale.US)
            }
            val ctx = context.createConfigurationContext(config)
            // RemoteViews run in a launcher which supports mirrored layouts.
            ctx.applicationInfo.flags = ctx.applicationInfo.flags or android.content.pm.ApplicationInfo.FLAG_SUPPORTS_RTL
            assertEquals(scale, ctx.resources.configuration.fontScale)
            assertEquals(dark, ctx.resources.configuration.uiMode and 0x30 == UI_MODE_NIGHT_YES)
            for ((width, height) in sizes) {
                val now = System.currentTimeMillis()
                val state = AgentWidgetState(
                    offers = mapOf(doneToken to now),
                    health = AgentWidgetHealth("", "", now, emptyMap(), true),
                )
                val record = AgentWidgetRecord("day", spec, "dash", "default", state = state)
                val root = drawPlacement(ctx, record, width, height)
                val case = "${width}x$height rtl=$rtl dark=$dark scale=$scale"
                val controls = root.descendants.filter { it.id in ids && it.width > 0 && it.visibility == View.VISIBLE }.toList()
                val footer = root.findViewById<View>(R.id.widget_agent_status)
                assertTrue(case, footer.isClickable && footer.visibility == View.VISIBLE)
                assertTrue(case, controls.size + 1 >= if (height >= 300) 5 else 3)
                assertTrue(case, controls.any { it.id == R.id.widget_agent_chat })
                assertTrue(case, controls.any { it.id == R.id.widget_agent_health })
                if (height >= 300 && scale == 1f) {
                    assertTrue(case, controls.filterIsInstance<TextView>().any { it.text == "Undo" })
                }
                for (view in controls) {
                    val rect = android.graphics.Rect()
                    view.getDrawingRect(rect)
                    root.offsetDescendantRectToMyCoords(view, rect)
                    val info = "$case ${ctx.resources.getResourceEntryName(view.id)} $rect"
                    assertTrue(info, rect.width() >= 48 && rect.height() >= 48)
                    assertTrue(info, rect.left >= 0 && rect.right <= width && rect.bottom <= height)
                    if (width >= 560) assertTrue(info, rect.right <= width / 2 - 11 || rect.left >= width / 2 + 12)
                    if (view is TextView) {
                        val text = view.layout
                        for (i in 0 until text.lineCount) {
                            assertEquals(info, 0, text.getEllipsisCount(i))
                            if (i > 0) assertTrue(info, view.text[text.getLineStart(i) - 1].isWhitespace())
                        }
                    }
                }
                if (width >= 560) {
                    val a = root.findViewById<View>(R.id.agent_half_0)
                    val b = root.findViewById<View>(R.id.agent_half_1)
                    assertEquals("$case root=${root.layoutDirection} half=${a.layoutDirection}", rtl, a.left > b.left)
                    assertTrue(case, maxOf(a.left, b.left) - minOf(a.right, b.right) >= 24)
                }
            }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun bottomReservesRoomAfterFirstActionAndWidthsReturnWhenStacked() {
        val spec = AgentWidgetParse.parse("""{"title":"Day","data":{"items":[{"title":"Choose"}]},"blocks":[
            {"type":"repeat","items":"$.items","text":"$.title","width":40,"buttons":[
                {"label":"Yes","action":{"kind":"refresh"}},{"label":"No","action":{"kind":"refresh"}}]},
            {"type":"text","value":"Extra","style":"headline"},
            {"type":"text","value":"Last","place":"bottom","width":60}]}""")!!
        assertEquals(spec, AgentWidgetParse.fromJson(AgentWidgetParse.toJson(spec)))
        val tall = layout(spec, 378, 300).findViewById<ViewGroup>(R.id.widget_agent_blocks)
        val bottom = tall.getChildAt(tall.childCount - 1)
        assertEquals(tall.height, bottom.bottom)
        assertEquals("Last", bottom.findViewById<TextView>(R.id.agent_text_value).text)
        assertTrue(bottom.findViewById<View>(R.id.agent_text_value).width in 204..210)
        val short = layout(spec, 180, 110)
        assertTrue(short.findViewById<View>(R.id.agent_repeat_first).width >= 48)
        assertEquals("Last", short.findViewById<TextView>(R.id.agent_text_value).text)
        assertNull(short.findViewById<View>(R.id.agent_headline)?.takeIf { it.visibility == View.VISIBLE })
        val pair = AgentWidgetParse.parse("""{"title":"Day","blocks":[
            {"type":"button","label":"Wednesday","width":40,"action":{"kind":"refresh"}},
            {"type":"button","label":"Sunday","beside":true,"action":{"kind":"refresh"}}]}""")!!
        assertEquals(152, layout(pair, 180, 250).findViewById<View>(R.id.agent_button_label).width)
    }

    @Test
    fun aHeadlineGetsRoomBeforeTheRestOfTheFoot() {
        val spec = AgentWidgetParse.parse("""{"title":"Day","data":{"items":[{"title":"Books"}]},"blocks":[
            {"type":"text","value":"Noted","style":"headline"},
            {"type":"repeat","place":"bottom","items":"$.items","text":"$.title","buttons":[
                {"label":"Done","action":{"kind":"refresh"}}]},
            {"type":"button","place":"bottom","label":"More","action":{"kind":"refresh"}}]}""")!!
        fun shown(height: Int) = (layout(spec, 260, height) as ViewGroup).descendants.filterIsInstance<TextView>()
            .filter { it.width > 0 && it.visibility == View.VISIBLE && it.text.isNotEmpty() }.map { it.text.toString() }.toSet()
        assertTrue(shown(300).containsAll(setOf("Noted", "Books", "Done", "More")))
        val short = (300 downTo 100 step 5).map(::shown).first { "More" !in it }
        assertTrue(short.toString(), short.containsAll(setOf("Noted", "Books", "Done")))
    }

    @Test
    fun resizeFetchesOnlyThePictureForThePlacement() = runBlocking {
        MockWebServer().use { server ->
            val app = signedInApp(Credentials(server.url("/").toString(), AuthMode.Token("test")))
            val art = spec.copy(picture = "day", pictureWide = "wide",
                pictures = mapOf("day" to "~/day.png", "wide" to "~/wide.png", "unused" to "~/other.png"))
            val saved = AgentWidgetStore.createOrUpdate(context, art, app.dashboardRegistry.activeId()!!, "default")
            AgentWidgetStore.bind(context, appWidgetId, saved.id)
            for ((width, path) in listOf(721 to "~/wide.png", 378 to "~/day.png")) {
                AppWidgetManager.getInstance(context).updateAppWidgetOptions(appWidgetId, Bundle().apply {
                    putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, width)
                })
                server.enqueue(MockResponse().setResponseCode(404))
                AgentWidgetPictures.fetch(context, app, AgentWidgetStore.get(context, saved.id)!!)
                assertEquals(path, server.takeRequest().requestUrl!!.queryParameter("path"))
            }
            assertEquals(2, server.requestCount)
            val manager = AppWidgetManager.getInstance(context)
            val other = org.robolectric.Shadows.shadowOf(manager).createWidget(AgentWidgetProvider::class.java, R.layout.widget_agent)
            AgentWidgetStore.bind(context, other, saved.id)
            manager.updateAppWidgetOptions(other, Bundle().apply { putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 600) })
            repeat(2) { server.enqueue(MockResponse().setResponseCode(404)) }
            AgentWidgetPictures.fetch(context, app, AgentWidgetStore.get(context, saved.id)!!, retry = true)
            assertEquals(4, server.requestCount)
            assertEquals(setOf("~/day.png", "~/wide.png"), List(2) { server.takeRequest().requestUrl!!.queryParameter("path") }.toSet())
            val fallback = art.copy(
                data = AgentWidgetParse.data("""{"time":${System.currentTimeMillis() / 1000}}"""),
                maxAge = AgentWidgetSpec.MaxAge("$.time", picture = "unused", pictureWide = "absent"),
            )
            assertEquals("unused", fallback.oldPicture(true))
            assertTrue(permissions(fallback).any { it.contains("absent") })
            AgentWidgetStore.updateSpec(context, saved.id, fallback)
            repeat(3) { server.enqueue(MockResponse().setResponseCode(404)) }
            AgentWidgetPictures.fetch(context, app, AgentWidgetStore.get(context, saved.id)!!, retry = true)
            assertEquals(setOf("~/day.png", "~/wide.png", "~/other.png"),
                List(3) { server.takeRequest().requestUrl!!.queryParameter("path") }.toSet())
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun shadingPreservesDarkArtAndAveragesBusyCells() {
        val colors = AgentWidgetColors.palette(context, emptyMap(), true)!!
        val bitmap = android.graphics.Bitmap.createBitmap(320, 160, android.graphics.Bitmap.Config.ARGB_8888)
        val dim = 0xff172838.toInt()
        bitmap.eraseColor(dim)
        for (x in 160 until 320) for (y in 0 until 160) {
            bitmap.setPixel(x, y, if (x < 240 && (x + y) % 2 == 0) dim else android.graphics.Color.WHITE)
        }
        AgentWidgetPictures.shade(bitmap, 320f, colors, false)
        assertEquals(dim, bitmap.getPixel(60, 80))
        assertTrue(bitmap.getPixel(200, 80) != dim)
        for (y in 0 until 160) for (x in 255 until 320) {
            assertTrue(androidx.core.graphics.ColorUtils.calculateContrast(colors.secondary, bitmap.getPixel(x, y)) >= 4.6)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun iconsUseLocalTotalsAndFallBackToTheOrdinaryBar() {
        val spec = AgentWidgetParse.parse("""{"title":"Day","health":["steps"],"pictures":{"track":"~/track.png"},
            "data":{"health":{"steps":9000}},"blocks":[
            {"type":"progress","value":"0.4","icon":{"picture":"track","value":"$.health.steps","frames":11,"max":10000}},
            {"type":"stat","beside":true,"value":"8","icon":{"picture":"track","value":2,"frames":11}},
            {"type":"text","beside":true,"value":"Walk","icon":{"picture":"track","value":3,"frames":11}}]}""")!!
        val record = AgentWidgetRecord("day", spec, "dash", "default")
        assertFalse("$.health" in AgentWidgetLogic.dataPrompt(spec, "Day"))
        assertNull(AgentWidgetPictures.frames(record, record.shown)["b0"])
        val now = System.currentTimeMillis()
        val health = AgentWidgetHealth(AgentWidgetLogic.today(now), java.time.ZoneId.systemDefault().id, now,
            mapOf("steps" to AgentWidgetHealth.Reading(3999.9, now)), false)
        val updated = record.copy(state = AgentWidgetState(health = health))
        val frames = AgentWidgetPictures.frames(updated, updated.shown)
        assertEquals(4, frames.getValue("b0").index)
        val strip = android.graphics.Bitmap.createBitmap(220, 10, android.graphics.Bitmap.Config.ARGB_8888)
        strip.eraseColor(android.graphics.Color.RED)
        val icons = AgentWidgetPictures.icons(frames, mapOf("track" to strip), 2f, 10000)
        assertEquals(3, icons.size)
        assertTrue(icons.values.all { it.width == 20 && it.height == 10 })
        fun draw(images: Map<String, android.graphics.Bitmap>) = AgentWidgetProvider.placement(context,
            appWidgetId, updated, updated.shown, SizeF(378f, 300f), null, 0, null, images)
            .apply(context, FrameLayout(context)) as ViewGroup
        val root = draw(icons)
        assertEquals(3, root.descendants.count { it.id == R.id.agent_icon })
        assertEquals(View.GONE, root.findViewById<View>(R.id.agent_progress_bar).visibility)
        assertEquals(View.VISIBLE, draw(emptyMap()).findViewById<View>(R.id.agent_progress_bar).visibility)
        assertNotNull(root.findViewById<View>(R.id.agent_cell_2))
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun twelveBlocksAcrossFourPlacementsStayInsideTheBitmapBudget() {
        val blocks = (1..12).joinToString { n ->
            when (n % 3) {
                0 -> """{"type":"chart","series":[{"points":[1,2,3]}]}"""
                1 -> """{"type":"progress","value":"0.5"}"""
                else -> """{"type":"stat","value":"3","icon":{"picture":"meter","frames":2,"value":1}}"""
            }
        }
        val spec = AgentWidgetParse.parse("""{"title":"Day","picture":"sky","picture_wide":"lake",
            "pictures":{"sky":"~/sky.png","lake":"~/lake.png","meter":"~/meter.png"},"blocks":[$blocks]}""")!!
        val saved = AgentWidgetStore.createOrUpdate(context, spec, "dash", "default")
        AgentWidgetStore.bind(context, appWidgetId, saved.id)
        val dir = AgentWidgetStore.pictureDir(context, saved.id).apply { mkdirs() }
        val image = android.graphics.Bitmap.createBitmap(1200, 1500, android.graphics.Bitmap.Config.ARGB_8888)
        for (name in spec.pictures.keys) java.io.File(dir, name).outputStream().use {
            image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }
        AppWidgetManager.getInstance(context).updateAppWidgetOptions(appWidgetId, Bundle().apply {
            putParcelableArrayList(AppWidgetManager.OPTION_APPWIDGET_SIZES,
                arrayListOf(SizeF(347f, 950f), SizeF(378f, 900f), SizeF(721f, 900f), SizeF(800f, 950f)))
        })
        val views = AgentWidgetProvider.views(context, appWidgetId)
        val memory = ReflectionHelpers.callInstanceMethod<Number>(views, "estimateMemoryUsage").toInt()
        val metrics = context.resources.displayMetrics
        val budget = minOf(1_000_000, metrics.widthPixels * metrics.heightPixels / 2)
        assertTrue("$memory bytes for $budget pixels", memory in 1..budget * 4)
        val bars = (1..12).joinToString { """{"type":"progress","value":${it / 12.0}}""" }
        val full = AgentWidgetParse.parse("""{"title":"Day","colors":{"accent":"#FFFFFF"},"blocks":[$bars]}""")!!
        AgentWidgetStore.updateSpec(context, saved.id, full)
        val strips = AgentWidgetProvider.views(context, appWidgetId)
        val bytes = ReflectionHelpers.callInstanceMethod<Number>(strips, "estimateMemoryUsage").toInt()
        assertTrue("$bytes bytes for 12 bars", bytes in 1..12 * 300 * 8 * 4)
        val parcel = android.os.Parcel.obtain()
        try {
            views.writeToParcel(parcel, 0)
            assertTrue("Parcel size ${parcel.dataSize()}", parcel.dataSize() < 1_000_000)
        } finally {
            parcel.recycle()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun repeatKeepsItsHalfAndFirstActionBeatsBottomContent() {
        val tasks = todayWidget.copy(layout = mapOf(todayWidget.blocks.first().id to AgentWidgetSpec.Layout(right = true)))
        assertNull(layout(tasks, 559, 300).findViewById<View>(R.id.agent_half_1))
        val wide = layout(tasks, 560, 300)
        assertEquals(0, wide.findViewById<ViewGroup>(R.id.agent_half_0).childCount)
        val end = wide.findViewById<ViewGroup>(R.id.agent_half_1)
        assertEquals(2, end.childCount)
        assertEquals(R.id.agent_half_0, end.accessibilityTraversalAfter)
        val spec = AgentWidgetParse.parse("""{"title":"Day","data":{"items":[{"id":"a"}]},"blocks":[
            {"type":"text","value":"Extra","style":"headline"},
            {"type":"repeat","items":"$.items","text":"Water","buttons":[
                {"label":"Done","action":{"kind":"page","page":"day","key":"task.$.id","value":"yes"}}]},
            {"type":"button","place":"bottom","label":"More","action":{"kind":"refresh"}}]}""")!!
        val short = layout(spec, 180, 110)
        assertEquals("Done", short.findViewById<TextView>(R.id.agent_repeat_first).text)
        assertNull(short.findViewById<View>(R.id.agent_button_label))
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun shortWidgetsKeepTheFirstRepeatOrAskForMoreRoom() {
        val spec = AgentWidgetParse.parse("""{"title":"Garden","chat":true,"data":{"question":[{}],"tasks":[{},{}]},
            "blocks":[
              {"type":"repeat","style":"headline","max":1,"items":"$.question","width":75,
               "text":"When should we plant the seeds?","caption":"Choose a day","buttons":[
                 {"label":"Tuesday","action":{"kind":"refresh"}},{"label":"Friday","action":{"kind":"refresh"}}]},
              {"type":"repeat","place":"bottom","max":2,"items":"$.tasks","text":"Water the plants",
               "buttons":[{"label":"Done","action":{"kind":"refresh"}}]},
              {"type":"text","place":"bottom","value":"Pick mint"},
              {"type":"text","side":"right","value":"Weather"}]}""")!!
        val record = AgentWidgetRecord("day", spec, "dash", "default")
        for (scale in listOf(1f, 1.5f)) for (width in listOf(180, 610)) {
            val config = android.content.res.Configuration(context.resources.configuration).apply { fontScale = scale }
            val ctx = context.createConfigurationContext(config)
            val root = drawPlacement(ctx, record, width, 150)
            val text = root.descendants.filterIsInstance<TextView>().filter { it.width > 0 }.toList()
            val case = "$width at $scale"
            assertFalse(case, text.any { it.text == "Done" })
            // Answers need room for the whole question. Without it, the widget asks to be made taller.
            val answers = width == 610 && scale == 1f
            if (answers) {
                assertTrue(case, text.single { it.text.startsWith("When") }.whole())
                assertFalse(case, text.any { it.text == "Choose a day" })
            } else {
                assertFalse(case, text.any { it.text == "Tuesday" || it.text == "Friday" })
                assertTrue(case, text.any { it.text.startsWith("Make t") })
            }
            for (label in if (answers) listOf("Tuesday", "Friday") else emptyList()) {
                val button = text.single { it.text == label }
                assertTrue(case, button.height >= 48 && button.width >= 48)
                val bounds = android.graphics.Rect()
                button.getDrawingRect(bounds)
                val blocks = root.findViewById<ViewGroup>(R.id.widget_agent_blocks)
                blocks.offsetDescendantRectToMyCoords(button, bounds)
                assertTrue(case, bounds.top >= 0 && bounds.bottom <= blocks.height)
            }
            val tiny = drawPlacement(ctx, record, width, 90)
            assertTrue(case, (tiny.findViewById<View>(R.id.agent_repeat_first)?.width ?: 0) == 0)
            assertFalse(case, tiny.descendants.filterIsInstance<TextView>().any { it.text == "Pick mint" })
            assertTrue(case, tiny.findViewById<TextView>(R.id.widget_agent_status).text.toString() in
                listOf("Make taller for more", "Make the widget taller to see more"))
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun headlineButtonsAndOrdinaryItemsShareTheStartEdge() {
        val spec = AgentWidgetParse.parse("""{"title":"Day","data":{"items":[{}]},"blocks":[
            {"type":"repeat","items":"$.items","style":"headline","width":75,"text":"Choose a day",
             "buttons":[{"label":"Tuesday","action":{"kind":"refresh"}},{"label":"Friday","action":{"kind":"refresh"}}]},
            {"type":"repeat","items":"$.items","text":"Water the plants",
             "buttons":[{"label":"Done","action":{"kind":"refresh"}}]}]}""")!!
        context.applicationInfo.flags = context.applicationInfo.flags or android.content.pm.ApplicationInfo.FLAG_SUPPORTS_RTL
        for (rtl in listOf(false, true)) {
            val config = android.content.res.Configuration(context.resources.configuration).apply {
                setLayoutDirection(if (rtl) java.util.Locale.forLanguageTag("ar") else java.util.Locale.US)
            }
            val ctx = context.createConfigurationContext(config)
            val record = AgentWidgetRecord("day", spec, "dash", "default")
            val root = drawPlacement(ctx, record, 378, 300)
            fun start(text: String): Int {
                val view = root.descendants.filterIsInstance<TextView>().single { it.width > 0 && it.text == text }
                val rect = android.graphics.Rect()
                view.getDrawingRect(rect)
                root.offsetDescendantRectToMyCoords(view, rect)
                return if (rtl) root.width - rect.right else rect.left
            }
            assertEquals(14, start("Choose a day"))
            assertEquals(start("Choose a day"), start("Tuesday"))
            assertEquals(start("Choose a day"), start("Water the plants"))
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun feetStayLevelAndMoveOnlyAfterTheLastOfferExpires() {
        val spec = AgentWidgetParse.parse("""{"title":"Day","chat":true,"blocks":[
            {"type":"repeat","items":"$.items","text":"$.title","place":"bottom","buttons":[
              {"label":"Done","action":{"kind":"page","page":"day","key":"tick.$.id","value":"1","undo":"0"}}]},
            {"type":"text","side":"right","place":"bottom","value":"Sun"},
            {"type":"text","side":"right","place":"bottom","beside":true,"value":"Mon"},
            {"type":"text","side":"right","place":"bottom","beside":true,"value":"Tue"},
            {"type":"text","side":"auto","place":"bottom","value":"Walk"},
            {"type":"text","side":"auto","place":"bottom","beside":true,"value":"Eat"}]}""")!!
        assertEquals(spec, AgentWidgetParse.fromJson(AgentWidgetParse.toJson(spec)))
        for (rtl in listOf(false, true)) for (scale in listOf(1f, 1.5f)) for (width in listOf(378, 600, 721)) {
            val ctx = context.createConfigurationContext(android.content.res.Configuration(context.resources.configuration).apply {
                fontScale = scale
                setLayoutDirection(if (rtl) java.util.Locale.forLanguageTag("ar") else java.util.Locale.US)
            })
            ctx.applicationInfo.flags = ctx.applicationInfo.flags or android.content.pm.ApplicationInfo.FLAG_SUPPORTS_RTL
            val now = System.currentTimeMillis()
            val offer = AgentWidgetLogic.actionKey(AgentWidgetAction.Page("day", "tick.a", "1", null, "0"))
            for (age in listOf(-1, 100, 10_000)) {
                val state = AgentWidgetState(data = todayWidget.data,
                    offers = if (age < 0) emptyMap() else mapOf(offer to now - age),
                    hidden = if (age < 0) emptyMap() else mapOf("tick.a" to now + 60_000, "tick.b" to now + 60_000))
                val root = drawPlacement(ctx, AgentWidgetRecord("day", spec, "dash", "default", state = state), width, 300)
                val words = root.descendants.filterIsInstance<TextView>().map { it.text.toString() }.toList()
                assertEquals(if (age < 0) 2 else 0, words.count { it == "Done" })
                assertEquals(age == 100, "Undo" in words)
                assertTrue(root.findViewById<View>(R.id.agent_chat_line).width > 0)
                if (width < 560) {
                    assertTrue(words.indexOf("Sun") < words.indexOf("Walk"))
                } else {
                    val start = root.findViewById<ViewGroup>(R.id.agent_foot_0)
                    val end = root.findViewById<ViewGroup>(R.id.agent_foot_1)
                    assertEquals(start.top, end.top)
                    assertEquals(rtl, start.paddingLeft > end.paddingLeft)
                    val totals = if (age == 10_000) start else end
                    val text = totals.descendants.filterIsInstance<TextView>().map { it.text.toString() }.toList()
                    assertTrue(text.containsAll(listOf("Walk", "Eat")))
                    assertEquals(if (age == 10_000) 1 else 2, end.childCount)
                }
            }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(sdk = [26, 35])
    fun aHeadlineWithoutButtonsGetsAThirdLineOnlyWhenNoRowIsLost() {
        val question = "Should the garden order move to Thursday?"
        fun record(title: String, item: Boolean) = AgentWidgetRecord("day", AgentWidgetParse.parse("""{"title":"Garden","show_title":false,
            "chat":true,"data":{"main":[{}],"dates":[{"title":"Books"},{"title":"Permit"}]},"blocks":[
            ${if (item) """{"type":"repeat","style":"headline","width":70,"items":"$.main","text":"$title","caption":"Garden order"}"""
            else """{"type":"text","style":"headline","width":70,"value":"$title"}"""},
            {"type":"repeat","place":"bottom","items":"$.dates","text":"$.title","caption":"Friday",
             "buttons":[{"label":"Done","action":{"kind":"refresh"}}]},
            {"type":"text","side":"right","place":"bottom","value":"Rain later"}]}""")!!, "dash", "default")
        for (width in listOf(330, 600)) for (item in listOf(true, false)) {
            var two = 0
            var three = 0
            for (height in 160..420 step 5) {
                fun rows(title: String): Pair<Set<String>, TextView?> {
                    val text = drawPlacement(context, record(title, item), width, height).descendants.filterIsInstance<TextView>()
                        .filter { it.width > 0 && it.visibility == View.VISIBLE && it.text.isNotEmpty() }.toList()
                    val headline = text.firstOrNull { it.id == R.id.agent_headline }
                    return text.map { it.text.toString() }.filterNot { it == title }.toSet() to headline
                }
                // This title needs only two lines, so it shows which rows belong.
                val (kept, plain) = rows("Should the garden order move")
                val (now, headline) = rows(question)
                assertEquals("$width x $height", kept, now)
                assertEquals("$width x $height", plain == null, headline == null)
                when (headline?.lineCount) {
                    2 -> two++
                    3 -> {
                        three++
                        assertEquals("$width x $height", 0, headline.layout.getEllipsisCount(2))
                    }
                }
                if (height == 420) assertEquals("$width", 3, headline?.lineCount)
            }
            assertTrue("$width item=$item two=$two three=$three", two > 0 && three > 0)
        }
    }

    /** A full wide or narrow day whose question has two answers. */
    private fun questionViews(title: String, width: Int, height: Int): List<TextView> {
        val spec = AgentWidgetParse.parse("""{"title":"Garden","show_title":false,"chat":true,
            "data":{"main":[{}],"dates":[{"title":"Books"},{"title":"Permit"}]},"blocks":[
            {"type":"repeat","style":"headline","width":70,"items":"$.main","text":"$title",
             "buttons":[{"label":"Yes, move it","action":{"kind":"refresh"}},{"label":"Not yet","action":{"kind":"refresh"}}]},
            {"type":"text","width":70,"value":"One more waiting"},
            {"type":"repeat","place":"bottom","items":"$.dates","text":"$.title","caption":"Friday",
             "buttons":[{"label":"Done","action":{"kind":"refresh"}}]},
            {"type":"text","side":"right","place":"bottom","value":"Rain later"}]}""")!!
        return drawPlacement(context, AgentWidgetRecord("day", spec, "dash", "default"), width, height).descendants
            .filterIsInstance<TextView>().filter { it.width > 0 && it.onScreen() && it.text.isNotEmpty() }.toList()
    }

    private fun View.onScreen(): Boolean = visibility == View.VISIBLE && (parent as? View)?.onScreen() != false

    private fun TextView.whole() = (0 until layout.lineCount).all { layout.getEllipsisCount(it) == 0 }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(sdk = [26, 35])
    fun aQuestionTakesAThirdLineFromTheLastRow() {
        val question = "Reschedule Wednesday's appointment?"
        val text = questionViews(question, 600, 300)
        val words = text.map { it.text.toString() }
        val headline = text.single { it.id == R.id.agent_headline }
        assertEquals(question, headline.text.toString())
        assertEquals(3, headline.lineCount)
        assertTrue(headline.whole())
        assertTrue("$words", words.containsAll(listOf("Yes, move it", "Not yet", "Books", "Permit")))
        // The ordinary line gives way, not the question's answers or the dated rows.
        assertTrue("One more waiting" in questionViews("Reschedule the appointment?", 600, 300).map { it.text.toString() })
        assertFalse("One more waiting" in words)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(sdk = [26, 35])
    fun answersNeverShowUnderACutQuestion() {
        val question = "Reschedule Wednesday's appointment?"
        for (width in listOf(250, 330, 600)) {
            var hidden = 0
            for (height in 60..420 step 5) {
                val text = questionViews(question, width, height)
                val answers = text.count { it.text.toString() in listOf("Yes, move it", "Not yet") }
                val title = text.firstOrNull { it.text.toString() == question }
                assertTrue("$width x $height", answers == 0 || answers == 2 && title?.whole() == true)
                assertTrue("$width x $height", text.count { it.text.toString() == question } <= 1)
                if (title != null && answers == 0) hidden++
            }
            assertTrue("$width", hidden > 0)
            assertEquals("$width", 2, questionViews(question, width, 420).count { it.text.toString() in listOf("Yes, move it", "Not yet") })
        }
        val long = "Should the garden order move to Thursday because the delivery van is being repaired all week?"
        val text = questionViews(long, 600, 420).map { it.text.toString() }
        assertTrue(long in text && "Books" in text)
        assertFalse("Yes, move it" in text || "Not yet" in text)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(sdk = [26, 35])
    fun aTallerWideWidgetNeverShowsLess() {
        val spec = AgentWidgetParse.parse("""{"title":"Day","show_title":false,"chat":true,
            "data":{"main":[{}],"dates":[{"title":"Books"},{"title":"Permit"}]},"blocks":[
            {"type":"repeat","style":"headline","width":70,"items":"$.main","text":"Ring the dentist back","caption":"By 5 pm today",
             "buttons":[{"label":"Done","action":{"kind":"refresh"}}]},
            {"type":"repeat","place":"bottom","items":"$.dates","text":"$.title","caption":"Friday",
             "buttons":[{"label":"Done","action":{"kind":"refresh"}}]},
            {"type":"stat","side":"right","place":"bottom","value":"19 / 12","caption":"Today"},
            {"type":"stat","side":"auto","place":"bottom","value":"6,240","caption":"steps"}]}""")!!
        val record = AgentWidgetRecord("day", spec, "dash", "default")
        var shown = 0
        for (height in 180..340 step 5) {
            val root = drawPlacement(context, record, 600, height)
            val words = root.descendants.filterIsInstance<TextView>().map { it.text.toString() }.toSet()
            val now = listOf("Ring the dentist back", "Books", "Permit", "19 / 12", "6,240").count { it in words }
            assertTrue("$height shows $now after $shown", now >= shown)
            assertTrue(root.findViewById<View>(R.id.widget_agent_chat).width >= 48)
            shown = now
        }
        assertEquals(5, shown)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(sdk = [26, 35])
    fun narrowWeatherBorrowsSpaceOnlyAtTheFoot() {
        val spec = AgentWidgetParse.parse("""{"title":"Day","chat":true,"blocks":[
            {"type":"text","value":"Tasks"},{"type":"text","side":"right","value":"Forecast"},
            {"type":"text","side":"right","place":"bottom","value":"31 / 17, rain 70%"},
            {"type":"text","side":"right","place":"bottom","beside":true,"value":"30 / 16, rain 70%"},
            {"type":"text","side":"right","place":"bottom","beside":true,"value":"29 / 15, rain 70%"},
            {"type":"stat","side":"auto","place":"bottom","value":"6,240","caption":"steps"},
            {"type":"stat","side":"auto","place":"bottom","beside":true,"value":"1,265","caption":"of 1,750 cal"}]}""")!!
        val tile = android.graphics.Bitmap.createBitmap(40, 40, android.graphics.Bitmap.Config.ARGB_8888)
        val icons = spec.blocks.drop(2).associate { it.id to tile }
        val record = AgentWidgetRecord("day", spec, "dash", "default")
        val root = drawPlacement(context, record, 600, 300, icons)
        assertEquals(root.findViewById<View>(R.id.agent_half_0).width, root.findViewById<View>(R.id.agent_half_1).width)
        val end = root.findViewById<View>(R.id.agent_foot_1)
        assertTrue(end.width - end.paddingLeft > root.findViewById<View>(R.id.agent_half_1).width)
        val weather = root.findViewById<ViewGroup>(R.id.agent_chat_line).descendants.filterIsInstance<TextView>()
            .filter { "rain" in it.text }.toList()
        assertEquals(3, weather.size)
        assertTrue(weather.all { it.lineCount == 2 })
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun neighbouringLinesKeepTheirColumnsBesideChat() {
        val spec = AgentWidgetParse.parse("""{"title":"Day","chat":true,"blocks":[
            {"type":"text","side":"right","place":"bottom","value":"Today"},
            {"type":"text","side":"right","place":"bottom","beside":true,"value":"Mon"},
            {"type":"text","side":"right","place":"bottom","beside":true,"value":"Tue"},
            {"type":"stat","side":"right","place":"bottom","value":"6240","caption":"steps"},
            {"type":"text","side":"right","place":"bottom","beside":true,"value":"1,240 of 1,750 kcal"}]}""")!!
        val record = AgentWidgetRecord("day", spec, "dash", "default")
        val tile = android.graphics.Bitmap.createBitmap(40, 40, android.graphics.Bitmap.Config.ARGB_8888)
        val icons = spec.blocks.associate { it.id to tile }
        for (rtl in listOf(false, true)) for (width in listOf(378, 600, 721)) {
            val config = android.content.res.Configuration(context.resources.configuration).apply {
                setLayoutDirection(if (rtl) java.util.Locale.forLanguageTag("ar") else java.util.Locale.US)
            }
            val ctx = context.createConfigurationContext(config)
            ctx.applicationInfo.flags = ctx.applicationInfo.flags or android.content.pm.ApplicationInfo.FLAG_SUPPORTS_RTL
            val root = drawPlacement(ctx, record, width, 300, icons)
            fun start(word: String): Int {
                val view = root.descendants.filterIsInstance<TextView>().single { it.text == word }
                val rect = android.graphics.Rect()
                view.getDrawingRect(rect)
                root.offsetDescendantRectToMyCoords(view, rect)
                for (i in 0 until view.lineCount) assertEquals(word, 0, view.layout.getEllipsisCount(i))
                return if (rtl) width - rect.right else rect.left
            }
            val case = "$width rtl=$rtl"
            assertEquals(case, start("Today"), start("6240"))
            assertEquals(case, start("Mon"), start("1,240 of 1,750 kcal"))
            assertTrue(case, start("Tue") > start("Mon"))
            assertTrue(case, root.findViewById<View>(R.id.agent_chat_line).width > 0)
        }
        // With no icon, a five-digit stat needs half of the space left by chat.
        val number = spec.blocks[3] as AgentWidgetBlock.Stat
        val larger = spec.copy(blocks = spec.blocks.map { if (it == number) number.copy(value = "12345") else it })
        val root = drawPlacement(context, record.copy(spec = larger), 600, 300)
        val line = root.findViewById<ViewGroup>(R.id.agent_chat_line)
        val first = line.findViewById<ViewGroup>(R.id.agent_cell_0).getChildAt(0)
        assertEquals(line.width / 2 - 4, first.width)
        assertEquals(0, first.findViewById<TextView>(R.id.agent_stat_value).layout.getEllipsisCount(0))
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun atMostFourNeighboursFitOnALine() {
        val blocks = (1..5).joinToString { """{"type":"text","value":"$it","beside":true}""" }
        val spec = AgentWidgetParse.parse("""{"title":"Day","blocks":[$blocks]}""")!!
        val lines = layout(spec, 378, 300).findViewById<ViewGroup>(R.id.widget_agent_blocks)
        assertEquals(2, lines.childCount)
        val last = lines.getChildAt(0).findViewById<ViewGroup>(R.id.agent_cell_3)
        assertEquals("4", last.findViewById<TextView>(R.id.agent_text_value).text)
        assertEquals("5", lines.getChildAt(1).findViewById<TextView>(R.id.agent_text_value).text)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(sdk = [26, 35])
    fun badgeIsAsWideAsItsWordsAndReadableInEveryTone() {
        val spec = AgentWidgetParse.parse("""{"title":"Shop","blocks":[
            {"type":"badge","text":"Open","tone":"good"},{"type":"badge","text":"Busy","tone":"warn"},
            {"type":"badge","text":"Down","tone":"bad"},{"type":"badge","text":"Unknown","tone":"purple"},
            {"type":"badge","text":"","tone":"bad"},{"type":"badge","text":"Closed for the whole of the long weekend"}]}""")!!
        val record = AgentWidgetRecord("shop", spec, "dash", "default")
        fun badges(root: View) = (root as ViewGroup).descendants.filter { it.id == R.id.agent_badge }.map { it as TextView }.toList()
        fun fill(badge: TextView) = (badge.background as android.graphics.drawable.GradientDrawable).color!!.defaultColor
        fun check(drawn: List<TextView>) {
            assertEquals(listOf("Open", "Busy", "Down", "Unknown", "…"), drawn.take(5).map { it.text.toString() })
            assertEquals(4, drawn.map(::fill).toSet().size)
            assertEquals(1, drawn.drop(3).map(::fill).toSet().size)
            for (badge in drawn) {
                assertTrue(androidx.core.graphics.ColorUtils.calculateContrast(badge.currentTextColor, fill(badge)) >= 4.5)
                assertFalse(badge.isClickable)
            }
        }
        for (night in listOf(UI_MODE_NIGHT_NO, UI_MODE_NIGHT_YES)) {
            val ctx = context.createConfigurationContext(
                android.content.res.Configuration(context.resources.configuration).apply { uiMode = night })
            val drawn = badges(drawPlacement(ctx, record, 150, 600))
            check(drawn)
            val open = drawn.first()
            assertEquals(open.paint.measureText("Open") + 20, open.width.toFloat(), 2f)
            val long = drawn.last()
            assertEquals(1, long.lineCount)
            assertTrue(long.layout.getEllipsisCount(0) > 0)
            assertTrue(long.right <= (long.parent as View).width)
        }
        check(badges(layout(spec.copy(colors = mapOf("background" to "#858585", "text" to "#FFFFFF")), 300, 600)))
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun badgeAndCountdownShareALine() {
        val today = java.time.LocalDate.now()
        val spec = AgentWidgetParse.parse("""{"title":"Shop","blocks":[{"type":"badge","text":"Open"},
            {"type":"countdown","date":"$today","beside":true}]}""")!!
        val lines = layout(spec, 300, 300).findViewById<ViewGroup>(R.id.widget_agent_blocks)
        assertEquals(1, lines.childCount)
        assertEquals("Open", lines.findViewById<ViewGroup>(R.id.agent_cell_0).findViewById<TextView>(R.id.agent_badge).text)
        assertEquals("Today", lines.findViewById<ViewGroup>(R.id.agent_cell_1).findViewById<TextView>(R.id.agent_text_value).text)
    }

    @Test
    @Config(sdk = [26, 35])
    fun countdownWordsComeFromAndroidInTheAppsLanguage() {
        val zone = java.time.ZoneId.systemDefault()
        val now = java.time.LocalDate.of(2027, 3, 14).atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        fun words(vararg dates: String) = dates.map { date ->
            val spec = AgentWidgetParse.parse("""{"title":"T","blocks":[{"type":"countdown","date":"$date","style":"headline"}]}""")!!
            (AgentWidgetLogic.filled(spec, null, now = now).blocks.single() as AgentWidgetBlock.Text).also { assertTrue(it.headline) }.value
        }
        val dates = arrayOf("2027-03-14", "2027-03-15", "2027-03-13", "2027-03-26", "2027-03-11")
        assertEquals(listOf("Today", "Tomorrow", "Yesterday", "In 12 days", "3 days ago"), words(*dates))
        assertTrue(words("+999999999-12-31").single().matches(Regex("In [0-9,]+ days")))
        val before = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.forLanguageTag("es-ES"))
            assertEquals(listOf("Hoy", "Mañana", "Ayer", "Dentro de 12 días", "Hace 3 días"), words(*dates))
        } finally {
            java.util.Locale.setDefault(before)
        }
    }

    @Test
    fun onlyACountdownAddsAMidnightRedraw() {
        val scheduler = context.getSystemService(JobScheduler::class.java)!!
        fun place(block: String) {
            val spec = AgentWidgetParse.parse("""{"id":"day","title":"Day","blocks":[$block]}""")!!
            val saved = AgentWidgetStore.createOrUpdate(context, spec, "dash", "default")
            AgentWidgetStore.bind(context, appWidgetId, saved.id)
            AgentWidgetJobService.scheduleRedraw(context)
        }
        place("""{"type":"text","value":"Hi"}""")
        assertNull(scheduler.getPendingJob(AgentWidgetJobService.JOB_REDRAW))
        place("""{"type":"countdown","date":"2027-03-14"}""")
        val midnight = java.time.LocalDate.now().plusDays(1).atStartOfDay(java.time.ZoneId.systemDefault())
        assertEquals(midnight.toInstant().toEpochMilli(), scheduler.getPendingJob(AgentWidgetJobService.JOB_REDRAW)!!.extras.getLong("at"))
    }
}
