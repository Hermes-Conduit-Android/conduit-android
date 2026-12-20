package app.conduit.android.ui

import android.app.Application
import android.appwidget.AppWidgetManager
import android.graphics.Bitmap
import android.graphics.Canvas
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
import app.conduit.android.data.AgentWidgetState
import app.conduit.android.data.AgentWidgetStore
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
        updatedAt = System.currentTimeMillis(),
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

    @Test
    fun homeScreenWidget() {
        val record = AgentWidgetStore.createOrUpdate(context, spec, "dash", "ada")
        AgentWidgetStore.updateState(context, record.id) { state }
        val manager = AppWidgetManager.getInstance(context)
        val id = shadowOf(manager).createWidget(AgentWidgetProvider::class.java, R.layout.widget_agent)
        AgentWidgetStore.bind(context, id, record.id)
        val view = AgentWidgetProvider.views(context, id).apply(context, FrameLayout(context))
        val density = context.resources.displayMetrics.density
        val width = (340 * density).toInt()
        val height = (230 * density).toInt()
        view.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, width, height)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(0xFF3A4055.toInt())
        view.draw(canvas)
        save(bitmap, "home-screen-widget.png")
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
