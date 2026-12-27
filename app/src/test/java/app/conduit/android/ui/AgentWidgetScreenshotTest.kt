package app.conduit.android.ui

import android.app.Application
import android.appwidget.AppWidgetManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import android.view.View
import android.widget.FrameLayout
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.activity.ComponentActivity
import app.conduit.android.R
import app.conduit.android.data.AgentWidgetParse
import app.conduit.android.data.AgentWidgetSpec
import app.conduit.android.data.AgentWidgetState
import app.conduit.android.data.AgentWidgetStore
import app.conduit.android.data.todayWidget
import app.conduit.android.launch.AgentWidgetProvider
import app.conduit.android.ui.theme.ConduitColors
import java.io.File
import java.io.FileOutputStream
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Renders the agent-built widget surfaces to PNGs under
 * `app/build/agent-widget-screenshots/` for the pull request: the chat card,
 * the pinned home-screen widget, and the widget's page. Not an assertion
 * suite; the behaviour tests live in AgentWidgetTest / AgentWidgetProviderTest.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h640dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AgentWidgetScreenshotTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val context get() = RuntimeEnvironment.getApplication()
    private val outDir = File("build/agent-widget-screenshots").apply { mkdirs() }

    private val spec = AgentWidgetParse.parse(
        """{
          "id": "server-status",
          "title": "Server status",
          "refresh_minutes": 30,
          "blocks": [
            {"type": "text", "id": "status", "label": "Status", "value": "Checking…",
             "binding": {"kind": "prompt", "prompt": "Is the web app up? Reply with one line."}},
            {"type": "list", "id": "digest", "label": "Overnight",
             "binding": {"kind": "cron", "job": "Morning digest"}},
            {"type": "counter", "id": "water", "label": "Water", "unit": "glasses", "step": 1, "value": 0},
            {"type": "button", "id": "restart", "label": "Restart web app",
             "action": {"kind": "prompt", "prompt": "Restart the web app", "confirm": "Restart the web app?"}}
          ]
        }""",
    )!!

    private val state = AgentWidgetState(
        values = mapOf("status" to "Web app is up · 42 ms", "digest" to ""),
        items = mapOf("digest" to listOf("3 unread emails from Autumn", "Standup at 10:00", "Backup finished 02:14")),
        counters = mapOf("water" to 3),
        updatedAt = java.time.LocalDate.now().atTime(9, 30).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli(),
        callsDate = "2026-12-20",
        callsToday = 2,
    )

    private fun save(bitmap: Bitmap, name: String) {
        FileOutputStream(File(outDir, name)).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** Draws the whole Robolectric window (Compose content included) to a bitmap. */
    private fun captureWindow(name: String) {
        composeRule.waitForIdle()
        val view = composeRule.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width.coerceAtLeast(1), view.height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        save(bitmap, name)
    }

    @Test
    @Config(qualifiers = "w360dp-h860dp-xxhdpi")
    fun chatCard() {
        val cardSpec = AgentWidgetParse.parse(
            """{
              "id": "server-status",
              "title": "Server status",
              "refresh_minutes": 30,
              "blocks": [
                {"type": "text", "id": "status", "label": "Status", "value": "Web app is up · 42 ms",
                 "binding": {"kind": "prompt", "prompt": "Is the web app up? Reply with one line."}},
                {"type": "list", "id": "digest", "label": "Overnight",
                 "binding": {"kind": "cron", "job": "Morning digest"},
                 "items": ["3 unread emails from Autumn", "Standup at 10:00", "Backup finished 02:14"]},
                {"type": "counter", "id": "water", "label": "Water", "unit": "glasses", "step": 1, "value": 3},
                {"type": "button", "id": "restart", "label": "Restart web app",
                 "action": {"kind": "prompt", "prompt": "Restart the web app", "confirm": "Restart the web app?"}}
              ]
            }""",
        )!!
        val markdown = "Here's your widget. It shows the server status, overnight cron output, " +
            "a water counter and a restart button.\n\n" +
            "```conduit-widget\n${AgentWidgetParse.toJson(cardSpec)}\n```\n\n" +
            "Tap **Add to home screen** to pin it."
        composeRule.setContent {
            MaterialTheme(typography = ConduitTypography) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(ConduitColors.Background)
                        .padding(16.dp),
                ) {
                    MarkdownContent(content = markdown)
                }
            }
        }
        captureWindow("chat-card.png")
    }

    /** Draws a pinned widget the way a launcher does. */
    private fun captureWidget(spec: AgentWidgetSpec, state: AgentWidgetState, heightDp: Int, name: String) {
        val record = AgentWidgetStore.createOrUpdate(context, spec, "dash", "ada")
        AgentWidgetStore.updateState(context, record.id) { state }
        val manager = AppWidgetManager.getInstance(context)
        val id = shadowOf(manager).createWidget(AgentWidgetProvider::class.java, R.layout.widget_agent)
        manager.updateAppWidgetOptions(id, Bundle().apply { putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 340) })
        AgentWidgetStore.bind(context, id, record.id)
        val view = AgentWidgetProvider.views(context, id).apply(context, FrameLayout(context))
        val density = context.resources.displayMetrics.density
        val width = (340 * density).toInt()
        val height = (heightDp * density).toInt()
        view.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, width, height)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(0xFF3A4055.toInt())
        view.draw(canvas)
        save(bitmap, name)
    }

    @Test
    fun pageItems() = captureWidget(todayWidget, AgentWidgetState(), 190, "page-items.png")

    @Test
    fun homeScreenWidget() = captureWidget(spec, state, 230, "home-screen-widget.png")

    /** A weight tracker fed by one cron job: a big number, a bar, dots with a smoothed line and a goal, and a plain list. */
    private val weight = AgentWidgetParse.parse(
        """{
          "id": "weight", "title": "Weight", "show_title": false, "refresh_minutes": 60,
          "binding": {"kind": "cron", "job": "weight-widget"},
          "data": {"trend": 73.2, "change": -0.8, "progress": 0.6, "to_go": "3.2 kg to go", "workout": ["Run 6 x 3 min", "Stretch"],
            "scale": [75.1, 74.2, null, 74.9, 74.0, 74.6, null, 73.6, 74.3, 73.4, 73.9, null, 73.1, 73.8, 72.8, 73.3],
            "smooth": [74.8, 74.7, 74.6, 74.6, 74.5, 74.5, 74.4, 74.2, 74.2, 74.0, 74.0, 73.9, 73.7, 73.7, 73.4, 73.2]},
          "blocks": [
            {"type": "stat", "label": "Trend", "value": "$.trend", "unit": "kg", "delta": "$.change", "delta_good": "down", "caption": "since 1 Dec"},
            {"type": "progress", "label": "Next milestone", "value": "$.progress", "start_label": "78", "end_label": "70 kg", "caption": "$.to_go"},
            {"type": "chart", "goal": 72, "series": [{"points": "$.scale", "style": "dots"}, {"points": "$.smooth", "style": "line"}]},
            {"type": "list", "label": "Today", "bullets": false, "items": "$.workout"}
          ]
        }""",
    )!!
    private val weightState = AgentWidgetState(updatedAt = java.time.LocalDate.now().atTime(9, 30).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli())

    @Test
    @Config(qualifiers = "+night")
    fun richWidgetDark() = captureWidget(weight, weightState, 330, "rich-widget-dark.png")

    @Test
    @Config(qualifiers = "+notnight")
    fun richWidgetLight() = captureWidget(weight, weightState, 330, "rich-widget-light.png")

    @Test
    @Config(sdk = [28])
    fun richWidgetBeforeAndroid12() = captureWidget(weight, weightState, 330, "rich-widget-api28.png")

    @Test
    fun richChatCard() {
        composeRule.setContent {
            MaterialTheme(typography = ConduitTypography) {
                Box(Modifier.fillMaxSize().background(ConduitColors.Background).padding(16.dp)) {
                    MarkdownContent(content = "```conduit-widget\n${AgentWidgetParse.toJson(weight)}\n```")
                }
            }
        }
        captureWindow("rich-chat-card.png")
    }

    @Test
    fun widgetPage() {
        val record = AgentWidgetStore.createOrUpdate(context, spec, "dash", "ada")
        AgentWidgetStore.updateState(context, record.id) { state }
        composeRule.setContent {
            MaterialTheme(typography = ConduitTypography) {
                AgentWidgetScreen(widgetId = record.id, onBack = {})
            }
        }
        captureWindow("widget-page.png")
    }
}
