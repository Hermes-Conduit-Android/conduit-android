package app.conduit.android.launch

import android.app.Application
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import app.conduit.android.R
import app.conduit.android.data.AgentWidgetAction
import app.conduit.android.data.AgentWidgetLogic
import app.conduit.android.data.AgentWidgetParse
import app.conduit.android.data.AgentWidgetRecord
import app.conduit.android.data.AgentWidgetStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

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
        assertTrue(AgentWidgetStore.isConfirmArmed(context, confirmKey(record.id)))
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
        assertFalse(AgentWidgetStore.isConfirmArmed(context, confirmKey(record.id)))
    }

    private fun confirmKey(widgetId: String, prompt: String = "Restart"): String =
        AgentWidgetStore.confirmKey(appWidgetId, widgetId, "restart", AgentWidgetAction.Prompt(prompt, "Really?"))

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
        assertTrue(AgentWidgetStore.isConfirmArmed(context, confirmKey(record.id)))
        val edited = AgentWidgetParse.parse(AgentWidgetParse.toJson(spec).toString().replace("\"Restart\",\"confirm\"", "\"Wipe the disk\",\"confirm\""))!!
        AgentWidgetStore.updateSpec(context, record.id, edited)
        // The old arm doesn't cover the new prompt: this tap arms it instead of running it.
        AgentWidgetProvider().onReceive(context, buttonTap(record.id))
        assertTrue(AgentWidgetStore.isConfirmArmed(context, confirmKey(record.id, "Wipe the disk")))
    }

    @Test
    fun aTapFromADisplacedPlacementDoesNothing() {
        val record = AgentWidgetStore.createOrUpdate(context, spec, "dash", "ada")
        AgentWidgetStore.bind(context, appWidgetId, record.id)
        val other = org.robolectric.Shadows.shadowOf(AppWidgetManager.getInstance(context))
            .createWidget(AgentWidgetProvider::class.java, R.layout.widget_agent)
        AgentWidgetStore.bind(context, other, record.id)
        AgentWidgetProvider().onReceive(context, buttonTap(record.id, placement = appWidgetId))
        assertFalse(AgentWidgetStore.isConfirmArmed(context, confirmKey(record.id)))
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

    @Test
    fun richKwgtWidgetRendersAndChecklistAndToggleTapsUpdateState() {
        val rich = AgentWidgetParse.parse(
            """{
              "id": "todo-kwgt",
              "title": "Daily",
              "style": {"theme": "clear", "show_header": false, "show_footer": false},
              "blocks": [
                {"type": "row", "id": "r1", "blocks": [
                  {"type": "clock", "id": "clk", "format": "HH:mm"},
                  {"type": "metric", "id": "wx", "label": "Weather", "value": "71°F", "subvalue": "Sunny"}
                ]},
                {"type": "status", "id": "srv", "label": "Proxmox", "detail": "Healthy", "level": "ok"},
                {"type": "progress", "id": "cpu", "label": "CPU", "value": 45, "max": 100},
                {"type": "sparkline", "id": "load", "label": "Load", "values": [10, 20, 35, 25]},
                {"type": "checklist", "id": "todo", "label": "To-Do",
                 "items": [{"id": "i1", "text": "Buy coffee", "done": false}]},
                {"type": "toggle", "id": "dnd", "label": "Focus", "checked": false}
              ]
            }""",
        )!!
        val record = AgentWidgetStore.createOrUpdate(context, rich, "dash", "ada")
        AgentWidgetStore.bind(context, appWidgetId, record.id)

        val view = inflate(appWidgetId)
        assertEquals(View.GONE, view.findViewById<TextView>(R.id.widget_agent_title).visibility)
        val texts = mutableListOf<String>()
        fun collect(v: View) {
            if (v is TextView) texts += v.text.toString()
            if (v is android.view.ViewGroup) for (i in 0 until v.childCount) collect(v.getChildAt(i))
        }
        collect(view)
        assertTrue(texts.contains("71°F"))
        assertTrue(texts.contains("Proxmox"))
        assertTrue(texts.contains("Buy coffee"))
        assertTrue(texts.contains("OFF"))

        // Tap checklist item -> toggles done immediately on-device.
        val checkTap = Intent(context, AgentWidgetProvider::class.java).apply {
            action = AgentWidgetProvider.ACTION_TAP
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
            putExtra(AgentWidgetProvider.EXTRA_WIDGET_ID, record.id)
            putExtra(AgentWidgetProvider.EXTRA_BLOCK_ID, "todo")
            putExtra(AgentWidgetProvider.EXTRA_ITEM_ID, "i1")
            putExtra(AgentWidgetProvider.EXTRA_TAP, AgentWidgetProvider.TAP_CHECK_TOGGLE)
        }
        AgentWidgetProvider().onReceive(context, checkTap)
        assertTrue(AgentWidgetStore.get(context, record.id)!!.state.checklists["todo"]!!.first().done)

        // Tap toggle -> flips to true immediately on-device.
        val toggleTap = Intent(context, AgentWidgetProvider::class.java).apply {
            action = AgentWidgetProvider.ACTION_TAP
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
            putExtra(AgentWidgetProvider.EXTRA_WIDGET_ID, record.id)
            putExtra(AgentWidgetProvider.EXTRA_BLOCK_ID, "dnd")
            putExtra(AgentWidgetProvider.EXTRA_TAP, AgentWidgetProvider.TAP_TOGGLE)
        }
        AgentWidgetProvider().onReceive(context, toggleTap)
        assertTrue(AgentWidgetStore.get(context, record.id)!!.state.toggles["dnd"] == true)
    }

    @Test
    fun canvasTapGridAndCustomButtonsRunEventsWithoutOpeningEditor() {
        val ttt = AgentWidgetParse.parse(
            """{
              "id": "ttt",
              "title": "Tic-Tac-Toe",
              "style": {"theme": "bw", "show_header": false, "show_footer": false},
              "vars": {"board": ["","","","","","","","",""], "moves": 0},
              "events": {
                "cell": [
                  {"op": "set_at", "var": "board", "index": "tap_index", "expr": "'X'"},
                  {"op": "set", "var": "moves", "expr": "moves + 1"}
                ],
                "reset": [
                  {"op": "set", "var": "board", "expr": "['','','','','','','','','']"},
                  {"op": "set", "var": "moves", "expr": "0"}
                ]
              },
              "blocks": [
                {"type": "canvas", "id": "grid", "width": 180, "height": 180,
                 "tap_grid": {"cols": 3, "rows": 3, "event": "cell"},
                 "shapes": [
                   {"type": "repeat", "count": "9", "var": "i", "shapes": [
                     {"type": "text", "x": "(i % 3) * 60 + 30", "y": "floor(i / 3) * 60 + 38", "text": "{{board[i]}}", "align": "center", "size": "24", "bold": true}
                   ]}
                 ]},
                {"type": "button", "id": "reset_btn", "label": "Moves: {{moves}} · Reset", "action": {"kind": "event", "event": "reset"}}
              ]
            }""",
        )!!
        val record = AgentWidgetStore.createOrUpdate(context, ttt, "dash", "ada")
        AgentWidgetStore.bind(context, appWidgetId, record.id)

        // Tap center cell (1, 1) -> tap_index = 4 -> sets board[4] = "X" and moves = 1.
        val cellTap = Intent(context, AgentWidgetProvider::class.java).apply {
            action = AgentWidgetProvider.ACTION_TAP
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
            putExtra(AgentWidgetProvider.EXTRA_WIDGET_ID, record.id)
            putExtra(AgentWidgetProvider.EXTRA_BLOCK_ID, "grid")
            putExtra(AgentWidgetProvider.EXTRA_ITEM_ID, "1,1")
            putExtra(AgentWidgetProvider.EXTRA_TAP, AgentWidgetProvider.TAP_CANVAS_CELL)
        }
        AgentWidgetProvider().onReceive(context, cellTap)
        val afterTap = AgentWidgetStore.get(context, record.id)!!.state
        val board = afterTap.vars["board"] as kotlinx.serialization.json.JsonArray
        assertEquals("X", (board[4] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals(1, app.conduit.android.data.AgentWidgetEngine.toInt(afterTap.vars["moves"]!!))

        // Inflating renders the Canvas bitmap and interpolated button label cleanly.
        val view = inflate(appWidgetId)
        val texts = mutableListOf<String>()
        fun collect(v: View) {
            if (v is TextView) texts += v.text.toString()
            if (v is android.view.ViewGroup) for (i in 0 until v.childCount) collect(v.getChildAt(i))
        }
        collect(view)
        assertTrue(texts.contains("Moves: 1 · Reset"))

        // Tap custom Reset button -> clears board locally.
        val resetTap = Intent(context, AgentWidgetProvider::class.java).apply {
            action = AgentWidgetProvider.ACTION_TAP
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
            putExtra(AgentWidgetProvider.EXTRA_WIDGET_ID, record.id)
            putExtra(AgentWidgetProvider.EXTRA_BLOCK_ID, "reset_btn")
            putExtra(AgentWidgetProvider.EXTRA_TAP, AgentWidgetProvider.TAP_BUTTON)
        }
        AgentWidgetProvider().onReceive(context, resetTap)
        assertEquals(0, app.conduit.android.data.AgentWidgetEngine.toInt(AgentWidgetStore.get(context, record.id)!!.state.vars["moves"]!!))
    }

    @Test
    fun previewToggleWithConfirmRequiresSecondTap() {
        val confirmSpec = AgentWidgetParse.parse(
            """{
              "id": "svc",
              "title": "Service",
              "blocks": [
                {"type": "toggle", "id": "restart", "label": "Service", "checked": false, "on_prompt": "Start service", "confirm": "Really start?"}
              ]
            }""",
        )!!
        val record = AgentWidgetStore.createOrUpdate(context, confirmSpec, "dash", "ada")
        // First tap from detail preview (INVALID_APPWIDGET_ID) arms confirmation without flipping state.
        AgentWidgetProvider.flipToggle(context, record, "restart")
        assertFalse(AgentWidgetStore.get(context, record.id)!!.state.toggles["restart"] == true)
        val key = AgentWidgetStore.confirmKey(AppWidgetManager.INVALID_APPWIDGET_ID, record.id, "restart", "Start service", "Really start?")
        assertTrue(AgentWidgetStore.isConfirmArmed(context, key))

        // Second tap within window flips the toggle and consumes confirmation.
        AgentWidgetProvider.flipToggle(context, AgentWidgetStore.get(context, record.id)!!, "restart")
        assertTrue(AgentWidgetStore.get(context, record.id)!!.state.toggles["restart"] == true)
        assertFalse(AgentWidgetStore.isConfirmArmed(context, key))
    }

    @Test
    fun statusSparklineChecklistAndCanvasExposeAccessibleDescriptions() {
        val a11ySpec = AgentWidgetParse.parse(
            """{
              "id": "a11y",
              "title": "Monitor",
              "blocks": [
                {"type": "status", "id": "srv", "label": "Server", "level": "error"},
                {"type": "sparkline", "id": "load", "label": "Load", "values": [10, 20, 35, 25]},
                {"type": "checklist", "id": "todo", "items": [{"id": "1", "text": "Done task", "done": true}, {"id": "2", "text": "Open task", "done": false}]},
                {"type": "canvas", "id": "grid", "width": 120, "height": 120, "tap_grid": {"cols": 2, "rows": 2, "event": "cell"}, "shapes": []}
              ]
            }""",
        )!!
        val record = AgentWidgetStore.createOrUpdate(context, a11ySpec, "dash", "ada")
        AgentWidgetStore.bind(context, appWidgetId, record.id)
        val view = inflate(appWidgetId)

        val dot = view.findViewById<View>(R.id.agent_status_dot)
        assertEquals("Error", dot.contentDescription?.toString())
        val detail = view.findViewById<TextView>(R.id.agent_status_detail)
        assertEquals("Error", detail.text.toString())

        val chart = view.findViewById<View>(R.id.agent_sparkline_chart)
        val chartDesc = chart.contentDescription?.toString().orEmpty()
        assertTrue(chartDesc.contains("Load") && chartDesc.contains("10") && chartDesc.contains("35") && chartDesc.contains("25"))

        val descriptions = mutableListOf<String>()
        fun collectDesc(v: View) {
            v.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let(descriptions::add)
            if (v is android.view.ViewGroup) for (i in 0 until v.childCount) collectDesc(v.getChildAt(i))
        }
        collectDesc(view)
        assertTrue(descriptions.any { it.contains("Done task") && it.contains("Completed") })
        assertTrue(descriptions.any { it.contains("Open task") && it.contains("Not completed") })
        assertTrue(descriptions.contains("Row 1, column 1"))
        assertTrue(descriptions.contains("Row 2, column 2"))
    }

    @Test
    fun storeV2MigratesLegacyRecordsWithoutOverwritingLegacyKey() {
        val legacyRecord = AgentWidgetRecord(id = "legacy", spec = spec, dashboardId = "dash", profile = "ada", nonce = "n1")
        val prefs = context.getSharedPreferences("conduit_agent_widgets", Context.MODE_PRIVATE)
        val legacyRaw = app.conduit.android.data.AgentWidgetCodec.encodeList(listOf(legacyRecord))
        prefs.edit().putString("records", legacyRaw).commit()

        assertEquals(listOf("legacy"), AgentWidgetStore.all(context).map { it.id })
        AgentWidgetStore.createOrUpdate(context, spec.copy(id = "new-one", title = "New"), "dash", "ada")
        assertEquals(setOf("legacy", "new-one"), AgentWidgetStore.all(context).map { it.id }.toSet())
        // Legacy key stays untouched so an older build rollback cannot erase v2 data.
        assertEquals(legacyRaw, prefs.getString("records", null))
        assertNotNull(prefs.getString("records_v2", null))
    }

    @Test
    fun widgetLevelUrlRefreshReportsFailuresPreservesTimestampAndUpdatesOnUnchangedSuccess() = kotlinx.coroutines.runBlocking {
        val urlSpec = AgentWidgetParse.parse(
            """{
              "id": "wx-url",
              "title": "Weather",
              "refresh": {"kind": "url", "url": "https://example.com/wx.json"},
              "blocks": [
                {"type": "metric", "id": "temp", "label": "Temp", "value": "72°F",
                 "binding": {"kind": "json", "path": "temp", "format": "{value}°F"}}
              ]
            }""",
        )!!
        val initialTime = 5_000L
        val record = AgentWidgetStore.createOrUpdate(context, urlSpec, "dash", "ada")
            .let { AgentWidgetStore.updateState(context, it.id) { st -> st.copy(values = mapOf("temp" to "72°F"), updatedAt = initialTime) }!! }

        // HTTP 500 records an error and preserves the last successful freshness timestamp.
        val http500 = AgentWidgetRefresh.resolve(context, null, record) { AgentWidgetRefresh.UrlFetchResult.Failed("HTTP 500") }
        val after500 = http500.mergeInto(record.state, now = 9_000L)
        assertEquals("HTTP 500", after500.error)
        assertEquals(initialTime, after500.updatedAt)
        assertEquals("HTTP 500", app.conduit.android.ui.refreshStatus(8_000L, record.copy(state = after500), true))

        // Invalid JSON also records an error and preserves updatedAt.
        val badJson = AgentWidgetRefresh.resolve(context, null, record) { AgentWidgetRefresh.UrlFetchResult.Ok("<html>oops</html>") }
        val afterBadJson = badJson.mergeInto(record.state, now = 9_500L)
        assertEquals("Invalid JSON response", afterBadJson.error)
        assertEquals(initialTime, afterBadJson.updatedAt)

        // Successful JSON with unchanged values clears error and advances updatedAt.
        val unchanged = AgentWidgetRefresh.resolve(context, null, record.copy(state = after500)) {
            AgentWidgetRefresh.UrlFetchResult.Ok("""{"temp": 72}""")
        }
        val afterSuccess = unchanged.mergeInto(after500, now = 10_000L)
        assertNull(afterSuccess.error)
        assertEquals(10_000L, afterSuccess.updatedAt)
        assertEquals("72°F", afterSuccess.values["temp"])
        assertEquals("Updated.", app.conduit.android.ui.refreshStatus(9_900L, record.copy(state = afterSuccess), true))
    }

    @Test
    fun checklistPromptQuotaErrorPreservesExistingChecklistItems() = kotlinx.coroutines.runBlocking {
        val checklistSpec = AgentWidgetParse.parse(
            """{
              "id": "todo-quota",
              "title": "Todos",
              "blocks": [
                {"type": "checklist", "id": "todo", "label": "Tasks",
                 "items": [{"id": "t1", "text": "Buy milk", "done": false}, {"id": "t2", "text": "Ship fix", "done": true}],
                 "binding": {"kind": "prompt", "prompt": "Return tasks as JSON"}}
              ]
            }""",
        )!!
        val record = AgentWidgetStore.createOrUpdate(context, checklistSpec, "dash", "ada")
        repeat(AgentWidgetLogic.DAILY_CALL_CAP) { assertTrue(AgentWidgetStore.reserveCall(context, record.id)) }
        val exhausted = AgentWidgetStore.get(context, record.id)!!

        val resolved = AgentWidgetRefresh.resolve(context, null, exhausted)
        val merged = resolved.mergeInto(exhausted.state, now = 20_000L)
        assertEquals("Daily limit reached", merged.error)
        val checklist = checklistSpec.findBlock("todo") as app.conduit.android.data.AgentWidgetBlock.Checklist
        assertEquals(listOf("Buy milk", "Ship fix"), AgentWidgetLogic.checklistItems(checklist, merged).map { it.text })
    }

    @Test
    fun inputPromptActionKeyDetectsConfirmAndPromptChanges() {
        val noConfirm = AgentWidgetParse.parse(
            """{"title":"T","blocks":[{"type":"button","id":"b","label":"Ask","action":{"kind":"input_prompt","prompt":"Run {{input}}"}}]}""",
        )!!
        val withConfirm = AgentWidgetParse.parse(
            """{"title":"T","blocks":[{"type":"button","id":"b","label":"Ask","action":{"kind":"input_prompt","prompt":"Run {{input}}","confirm":"Are you sure?"}}]}""",
        )!!
        val p1 = AgentWidgetJobService.inputPromptPair(noConfirm.findBlock("b"))!!
        val p2 = AgentWidgetJobService.inputPromptPair(withConfirm.findBlock("b"))!!
        assertTrue(AgentWidgetLogic.actionKey(p1.first, p1.second) != AgentWidgetLogic.actionKey(p2.first, p2.second))
    }

    @Test
    fun clearOwnedInFlightClearsStaleJobStatusWithoutDisturbingNewerJob() {
        val job1State = app.conduit.android.data.AgentWidgetState(
            values = mapOf("restart" to "…"),
            running = mapOf("restart" to 1_000L),
        )
        val cleared = AgentWidgetJobService.clearOwnedInFlight(job1State, "restart", 1_000L)
        assertNull(cleared.values["restart"])
        assertNull(cleared.running["restart"])

        val job2State = app.conduit.android.data.AgentWidgetState(
            values = mapOf("restart" to "…"),
            running = mapOf("restart" to 2_000L),
        )
        val untouched = AgentWidgetJobService.clearOwnedInFlight(job2State, "restart", 1_000L)
        assertEquals("…", untouched.values["restart"])
        assertEquals(2_000L, untouched.running["restart"])
    }

    @Test
    fun preflightRejectionPreservesActiveInFlightJobToken() {
        val activeState = app.conduit.android.data.AgentWidgetState(
            values = mapOf("restart" to "…"),
            running = mapOf("restart" to 10_000L),
        )
        // While job 1 is active, a rejected second tap must not overwrite status or drop job 1's token.
        val duringFlight = AgentWidgetJobService.applyPreflightStatus(activeState, "restart", "Daily limit reached", now = 15_000L)
        assertEquals("…", duringFlight.values["restart"])
        assertEquals(10_000L, duringFlight.running["restart"])

        // When no job is active (or a crashed token is stale), preflight rejection surfaces the error.
        val whenIdle = AgentWidgetJobService.applyPreflightStatus(app.conduit.android.data.AgentWidgetState(), "restart", "Daily limit reached", now = 15_000L)
        assertEquals("Daily limit reached", whenIdle.values["restart"])
        assertNull(whenIdle.running["restart"])

        val whenStale = AgentWidgetJobService.applyPreflightStatus(
            activeState, "restart", "Daily limit reached", now = 10_000L + AgentWidgetLogic.ACTION_STALE_MS + 1L,
        )
        assertEquals("Daily limit reached", whenStale.values["restart"])
        assertNull(whenStale.running["restart"])
    }

    @Test
    fun manualRefreshSelectionRequiresMatchingNonce() {
        val old = AgentWidgetStore.createOrUpdate(context, spec, "dash", "ada")
        AgentWidgetStore.delete(context, old.id)
        val replacement = AgentWidgetStore.createOrUpdate(context, spec.copy(title = "Replacement"), "dash", "ada")
        assertEquals(old.id, replacement.id)
        assertTrue(old.nonce != replacement.nonce)

        val selectedOld = AgentWidgetRefresh.selectRecordsForRefresh(listOf(replacement), old.id, old.nonce)
        assertTrue(selectedOld.isEmpty())
        val selectedCurrent = AgentWidgetRefresh.selectRecordsForRefresh(listOf(replacement), replacement.id, replacement.nonce)
        assertEquals(listOf(replacement.id), selectedCurrent.map { it.id })
    }

    @Test
    fun htmlBridgeRevokesAccessWhenActionChangesOrIsRemoved() {
        val htmlSpec = AgentWidgetParse.parse(
            """{
              "id": "game",
              "title": "Game",
              "vars": {"score": 1},
              "blocks": [
                {"type": "button", "id": "play", "label": "Play", "action": {"kind": "html", "title": "V1", "html": "<canvas></canvas>"}}
              ]
            }""",
        )!!
        val record = AgentWidgetStore.createOrUpdate(context, htmlSpec, "dash", "ada")
        val act1 = (htmlSpec.findBlock("play") as app.conduit.android.data.AgentWidgetBlock.Button).action as AgentWidgetAction.Html
        val key1 = AgentWidgetWebActivity.htmlActionKey("play", act1)

        assertNotNull(AgentWidgetWebActivity.canAccessHtmlBridge(context, record.id, record.nonce, "play", key1))
        assertTrue(AgentWidgetWebActivity.writeBridgeVar(context, record.id, record.nonce, "play", key1, "score", "9"))
        assertEquals("9", AgentWidgetStore.get(context, record.id)!!.state.vars["score"].toString())

        // In-place edit replaces the HTML action while keeping the same record nonce: old bridge loses access.
        val edited = AgentWidgetParse.parse(
            """{
              "id": "game",
              "title": "Game",
              "vars": {"score": 1},
              "blocks": [
                {"type": "button", "id": "play", "label": "Play", "action": {"kind": "html", "title": "V2", "html": "<div>new</div>"}}
              ]
            }""",
        )!!
        AgentWidgetStore.updateSpec(context, record.id, edited)
        assertNull(AgentWidgetWebActivity.canAccessHtmlBridge(context, record.id, record.nonce, "play", key1))
        assertFalse(AgentWidgetWebActivity.writeBridgeVar(context, record.id, record.nonce, "play", key1, "score", "99"))
        assertEquals("9", AgentWidgetStore.get(context, record.id)!!.state.vars["score"].toString())
    }

    @Test
    fun checklistTargetKeyDetectsChecklistReplacementOrSyncPromptChange() {
        val a = app.conduit.android.data.AgentWidgetBlock.Checklist("todo", "Groceries", emptyList(), true, null, "Sync A")
        val b = a.copy(syncPrompt = "Sync B")
        val c = a.copy(label = "Work")
        assertTrue(AgentWidgetLogic.checklistTargetKey(a) != AgentWidgetLogic.checklistTargetKey(b))
        assertTrue(AgentWidgetLogic.checklistTargetKey(a) != AgentWidgetLogic.checklistTargetKey(c))
    }

    @Test
    fun promptAdmissionAndReusedSessionReplyAttributionValidateTurnOwnership() {
        val rejected = kotlinx.serialization.json.buildJsonObject { put("status", kotlinx.serialization.json.JsonPrimitive("rejected")) }
        val queued = kotlinx.serialization.json.buildJsonObject { put("status", kotlinx.serialization.json.JsonPrimitive("queued")) }
        val accepted = kotlinx.serialization.json.buildJsonObject { put("status", kotlinx.serialization.json.JsonPrimitive("accepted")) }
        assertFalse(AgentWidgetPrompt.isAcceptedSubmission(rejected, speaksSessionAuthority = false))
        assertFalse(AgentWidgetPrompt.isAcceptedSubmission(queued, speaksSessionAuthority = false))
        assertTrue(AgentWidgetPrompt.isAcceptedSubmission(queued, speaksSessionAuthority = true))
        assertTrue(AgentWidgetPrompt.isAcceptedSubmission(accepted, speaksSessionAuthority = false))

        val turns = listOf(
            AgentWidgetPrompt.AssistantTurn("m1", "Old reply", "Prompt A"),
            AgentWidgetPrompt.AssistantTurn("m2", "Foreign reply", "Other prompt"),
        )
        assertNull(AgentWidgetPrompt.matchingReply(turns, reused = true, baseCount = 1, baseLastKey = "m1" to "Old reply", sentPrompt = "My prompt"))
        val ownTurns = listOf(
            AgentWidgetPrompt.AssistantTurn("m1", "Old reply", "Prompt A"),
            AgentWidgetPrompt.AssistantTurn("m2", "My reply", "My prompt"),
        )
        assertEquals("My reply", AgentWidgetPrompt.matchingReply(ownTurns, reused = true, baseCount = 1, baseLastKey = "m1" to "Old reply", sentPrompt = "My prompt"))
    }

    @Test
    fun stateSyncCapturedRevisionsProtectSiblingBlockEditedBeforeJobStarts() {
        val multiSpec = AgentWidgetParse.parse(
            """{
              "id": "two-lists",
              "title": "Lists",
              "blocks": [
                {"type": "checklist", "id": "a", "items": [{"id": "a1", "text": "Task A", "done": false}], "sync_prompt": "Sync {{change}} {{state}}"},
                {"type": "checklist", "id": "b", "items": [{"id": "b1", "text": "Task B", "done": false}]}
              ]
            }""",
        )!!
        val listA = multiSpec.findBlock("a") as app.conduit.android.data.AgentWidgetBlock.Checklist
        val listB = multiSpec.findBlock("b") as app.conduit.android.data.AgentWidgetBlock.Checklist

        // 1. User toggles A -> snapshot + full revision map captured at queue time.
        val afterA = AgentWidgetLogic.toggleChecklistItem(listA, app.conduit.android.data.AgentWidgetState(), "a1")
        val encodedRevs = AgentWidgetJobService.encodeRevs(afterA.localRevs)
        val capturedRevs = AgentWidgetJobService.decodeRevs(encodedRevs)

        // 2. Before A's sync job starts, user adds an item to sibling checklist B.
        val afterB = AgentWidgetLogic.addChecklistItem(listB, afterA, "New B item")

        // 3. A's job resolves expectedRevs from the captured map (not job-start state).
        val expectedRevs = AgentWidgetJobService.resolveSyncExpectedRevs(afterB.localRevs, capturedRevs, hasStateSnapshot = true)

        // 4. Agent returns old snapshot for B alongside updated A: B keeps its newer item.
        val reply = """{"a":[{"id":"a1","text":"Task A","done":true}],"b":[{"id":"b1","text":"Task B","done":false}]}"""
        val merged = AgentWidgetLogic.applyStructuredReply(multiSpec, afterB, reply, expectedRevs)!!
        assertEquals(listOf("Task B", "New B item"), AgentWidgetLogic.checklistItems(listB, merged).map { it.text })
    }

    @Test
    fun extractAssistantTurnsAndMatchingReplyPreserveFileRefAndSubmissionIdentity() {
        val rows = kotlinx.serialization.json.Json.parseToJsonElement(
            """[
              {"id":"u1","role":"user","content":"@file:/tmp/a.txt\nSummarize"},
              {"id":"a1","role":"assistant","content":"Old summary"},
              {"id":"u2","role":"user","content":"@file:/tmp/b.txt\nSummarize","submission_id":"sub-b"},
              {"id":"a2","role":"assistant","content":"Summary B"}
            ]""",
        ) as kotlinx.serialization.json.JsonArray
        val turns = AgentWidgetPrompt.extractAssistantTurns(rows)
        assertEquals(2, turns.size)
        assertEquals("@file:/tmp/a.txt\nSummarize", turns[0].promptText)
        assertEquals("@file:/tmp/b.txt\nSummarize", turns[1].promptText)
        assertEquals("sub-b", turns[1].submissionId)

        // Matching via submissionId succeeds and rejects a different submissionId.
        assertEquals(
            "Summary B",
            AgentWidgetPrompt.matchingReply(turns, reused = true, baseCount = 1, baseLastKey = "a1" to "Old summary", sentPrompt = "@file:/tmp/b.txt\nSummarize", submissionId = "sub-b"),
        )
        assertNull(
            AgentWidgetPrompt.matchingReply(turns, reused = true, baseCount = 1, baseLastKey = "a1" to "Old summary", sentPrompt = "@file:/tmp/b.txt\nSummarize", submissionId = "sub-other"),
        )

        // Without submissionId, raw @file: text still matches itself and rejects a different file with the same display text.
        val noSubTurns = turns.map { it.copy(submissionId = null) }
        assertEquals(
            "Summary B",
            AgentWidgetPrompt.matchingReply(noSubTurns, reused = true, baseCount = 1, baseLastKey = "a1" to "Old summary", sentPrompt = "@file:/tmp/b.txt\nSummarize"),
        )
        assertNull(
            AgentWidgetPrompt.matchingReply(noSubTurns, reused = true, baseCount = 1, baseLastKey = "a1" to "Old summary", sentPrompt = "@file:/tmp/a.txt\nSummarize"),
        )
    }

    @Test
    fun refreshNowSchedulesDistinctJobsForDifferentWidgets() {
        val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as android.app.job.JobScheduler
        scheduler.cancelAll()
        val w1 = AgentWidgetStore.createOrUpdate(context, spec.copy(id = "w1", title = "One"), "dash", "ada")
        val w2 = AgentWidgetStore.createOrUpdate(context, spec.copy(id = "w2", title = "Two"), "dash", "ada")

        AgentWidgetJobService.refreshNow(context, w1.id, w1.nonce)
        AgentWidgetJobService.refreshNow(context, w2.id, w2.nonce)
        val pending = scheduler.allPendingJobs
        val widgetIds = pending.mapNotNull { it.extras.getString(AgentWidgetProvider.EXTRA_WIDGET_ID) }.toSet()
        assertEquals(setOf("w1", "w2"), widgetIds)
        assertEquals(2, pending.map { it.id }.toSet().size)

        // Repeating refresh on the same widget coalesces onto its existing job id.
        AgentWidgetJobService.refreshNow(context, w1.id, w1.nonce)
        assertEquals(2, scheduler.allPendingJobs.size)
    }

    @Test
    fun topLevelPromptRefreshNullReplySetsErrorAndPreservesTimestamp() = kotlinx.coroutines.runBlocking {
        val promptSpec = AgentWidgetParse.parse(
            """{
              "id": "prompt-refresh",
              "title": "Brief",
              "refresh": {"kind": "prompt", "prompt": "Return JSON"},
              "blocks": [{"type": "text", "id": "note", "value": "Previous"}]
            }""",
        )!!
        val initialTime = 5_000L
        val record = AgentWidgetStore.createOrUpdate(context, promptSpec, "dash", "ada")
            .let { AgentWidgetStore.updateState(context, it.id) { st -> st.copy(updatedAt = initialTime) }!! }

        val resolved = AgentWidgetRefresh.resolve(context, null, record, runPrompt = { _, _, _ -> null })
        val merged = resolved.mergeInto(record.state, now = 9_000L)
        assertEquals("No reply yet — check the chat", merged.error)
        assertEquals(initialTime, merged.updatedAt)
    }
}
