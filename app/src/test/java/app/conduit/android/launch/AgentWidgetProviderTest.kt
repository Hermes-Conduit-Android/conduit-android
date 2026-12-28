package app.conduit.android.launch

import android.app.Application
import android.app.job.JobScheduler
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.drawable.BitmapDrawable
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import app.conduit.android.R
import app.conduit.android.data.AgentWidgetAction
import app.conduit.android.data.AgentWidgetLogic
import app.conduit.android.data.AgentWidgetParse
import app.conduit.android.data.AgentWidgetRecord
import app.conduit.android.data.AgentWidgetState
import app.conduit.android.data.AgentWidgetStore
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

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
        assertEquals(appWidgetId, AgentWidgetStore.get(context, mine.id)!!.appWidgetId)
        assertNull(theirs.appWidgetId)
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
        return view.findViewById(R.id.widget_agent_blocks)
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
}
