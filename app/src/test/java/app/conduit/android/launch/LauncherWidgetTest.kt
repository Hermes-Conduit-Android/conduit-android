package app.conduit.android.launch

import android.app.Application
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.os.Bundle
import android.view.View
import app.conduit.android.MainActivity
import app.conduit.android.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.math.roundToInt

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35], qualifiers = "hdpi", application = Application::class)
class LauncherWidgetTest {
    @Test fun placedWidgetResizesAndKeepsItsActions() {
        val app = RuntimeEnvironment.getApplication()
        val manager = AppWidgetManager.getInstance(app)
        val host = shadowOf(manager)
        val widget = host.createWidget(LauncherWidget::class.java, R.layout.widget_launcher)
        val other = host.createWidget(LauncherWidget::class.java, R.layout.widget_launcher_compact)
        val component = ComponentName(app, LauncherWidget::class.java)
        assertEquals(setOf(widget, other), manager.getAppWidgetIds(component).toSet())

        fun resize(height: Int) {
            val options = Bundle().apply {
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 180)
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, height)
            }
            manager.updateAppWidgetOptions(widget, options)
            host.getAppWidgetProviderFor(widget).onAppWidgetOptionsChanged(app, manager, widget, options)
        }

        assertNull(host.getViewFor(widget).findViewById<View>(R.id.widget_title))
        resize(109)
        assertNull(host.getViewFor(widget).findViewById<View>(R.id.widget_title))
        resize(110)
        assertNotNull(host.getViewFor(widget).findViewById<View>(R.id.widget_title))
        assertNull(host.getViewFor(other).findViewById<View>(R.id.widget_title))
        LauncherWidget.refreshAll(app)
        assertNull(host.getViewFor(other).findViewById<View>(R.id.widget_title))
        assertNotNull(host.getViewFor(widget).findViewById<View>(R.id.widget_title))
        assertControls(host.getViewFor(widget), 180, 110)
        resize(56)
        assertNull(host.getViewFor(widget).findViewById<View>(R.id.widget_title))
        assertControls(host.getViewFor(widget), 180, 56)
    }

    private fun assertControls(root: View, width: Int, height: Int) {
        fun px(dp: Int) = (dp * root.resources.displayMetrics.density).roundToInt()
        root.measure(
            View.MeasureSpec.makeMeasureSpec(px(width), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(px(height), View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, px(width), px(height))
        val app = RuntimeEnvironment.getApplication()
        for ((id, link) in listOf(
            R.id.widget_open to WidgetLaunchLink.OPEN,
            R.id.widget_new_chat to WidgetLaunchLink.NEW_CHAT,
            R.id.widget_talk to WidgetLaunchLink.TALK,
        )) {
            val control = root.findViewById<View>(id)
            assertTrue("Widget control is narrower than 48 dp", control.width >= px(48))
            assertTrue("Widget control is shorter than 48 dp", control.height >= px(48))
            assertTrue(control.performClick())
            val intent = shadowOf(app).nextStartedActivity
            assertEquals(ComponentName(app, MainActivity::class.java), intent.component)
            assertEquals(link.url, intent.dataString)
        }
        assertTrue(root.findViewById<View>(R.id.widget_open).contentDescription.isNotBlank())
    }
}
