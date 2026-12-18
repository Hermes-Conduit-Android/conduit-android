package app.conduit.android.launch

import android.app.Application
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Intent
import app.conduit.android.R
import app.conduit.android.ui.theme.ThemePreference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.xmlpull.v1.XmlPullParser
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35], application = Application::class)
class WidgetSettingsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val dark = WidgetSettings(WidgetAppearance.DARK, showPrivateContent = true)
    private val light = WidgetSettings(WidgetAppearance.LIGHT)
    private val manager get() = shadowOf(AppWidgetManager.getInstance(app))
    private fun widget(): Int {
        val id = manager.createWidget(LauncherWidget::class.java, R.layout.widget_launcher)
        manager.putWidgetInfo(id, AppWidgetProviderInfo().apply {
            provider = ComponentName(app, LauncherWidget::class.java)
        })
        return id
    }

    @Test fun defaultsAreSafe() {
        assertEquals(WidgetSettings(), WidgetSettingsStore.load(app, 7))
        assertEquals(WidgetAppearance.FOLLOW_APP, WidgetSettings().appearance)
        assertFalse(WidgetSettings().showPrivateContent)
    }

    @Test fun instancesAreIndependentAndPersist() {
        val first = widget()
        val second = widget()
        assertTrue(WidgetSettingsStore.save(app, first, dark))
        assertTrue(WidgetSettingsStore.save(app, second, light))
        assertEquals(dark, WidgetSettingsStore.load(app, first))
        assertEquals(light, WidgetSettingsStore.load(app, second))
        assertFalse(WidgetSettingsStore.save(app, 4242, dark))
    }

    @Test fun invalidIdNeverSaves() {
        assertFalse(WidgetSettingsStore.save(app, AppWidgetManager.INVALID_APPWIDGET_ID, dark))
        assertEquals(WidgetSettings(), WidgetSettingsStore.load(app, AppWidgetManager.INVALID_APPWIDGET_ID))
    }

    @Test fun damagedOrNewerValuesReadAsDefaults() {
        val prefs = app.getSharedPreferences("conduit_widget_settings", 0)
        prefs.edit().putString("widget.1", "not json").putString("widget.2", """{"v":99,"appearance":"dark"}""").commit()
        assertEquals(WidgetSettings(), WidgetSettingsStore.load(app, 1))
        assertEquals(WidgetSettings(), WidgetSettingsStore.load(app, 2))
    }

    @Test fun unknownAppearanceFallsBackToFollowApp() {
        val prefs = app.getSharedPreferences("conduit_widget_settings", 0)
        prefs.edit().putString("widget.1", """{"v":1,"appearance":"neon","private":true}""").commit()
        assertEquals(WidgetSettings(WidgetAppearance.FOLLOW_APP, true), WidgetSettingsStore.load(app, 1))
    }

    @Test fun restoreHandlesOverlapAndClearsPrivacy() {
        val first = widget()
        val second = widget()
        val third = widget()
        assertTrue(WidgetSettingsStore.save(app, first, dark))
        assertTrue(WidgetSettingsStore.save(app, second, light))
        LauncherWidget().onRestored(app, intArrayOf(first, second), intArrayOf(second, third))
        assertEquals(WidgetSettings(), WidgetSettingsStore.load(app, first))
        assertEquals(WidgetSettings(WidgetAppearance.DARK), WidgetSettingsStore.load(app, second))
        assertEquals(light, WidgetSettingsStore.load(app, third))
    }

    @Test fun restoreClearsStaleDestination() {
        val first = widget()
        val second = widget()
        assertTrue(WidgetSettingsStore.save(app, second, dark))
        LauncherWidget().onRestored(app, intArrayOf(first), intArrayOf(second))
        assertEquals(WidgetSettings(), WidgetSettingsStore.load(app, second))
    }

    @Test fun followAppUsesTheAppThemeThenTheDevice() {
        val follow = WidgetSettings()
        assertTrue(follow.isDark(ThemePreference.DARK, systemDark = false))
        assertFalse(follow.isDark(ThemePreference.LIGHT, systemDark = true))
        assertTrue(follow.isDark(ThemePreference.SYSTEM, systemDark = true))
        assertFalse(follow.isDark(ThemePreference.SYSTEM, systemDark = false))
        assertTrue(dark.isDark(ThemePreference.LIGHT, systemDark = false))
        assertFalse(light.isDark(ThemePreference.DARK, systemDark = true))
    }

    private fun configIntent(id: Int) = Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)

    @Test fun configActivityRejectsInvalidAndForeignIds() {
        for (id in listOf(AppWidgetManager.INVALID_APPWIDGET_ID, 4242)) {
            val activity = Robolectric.buildActivity(LauncherWidgetConfigActivity::class.java, configIntent(id)).create().get()
            assertTrue(activity.isFinishing)
            assertEquals(android.app.Activity.RESULT_CANCELED, shadowOf(activity).resultCode)
        }
    }

    @Test fun configActivityIsCanceledUntilSaved() {
        val id = widget()
        val activity = Robolectric.buildActivity(LauncherWidgetConfigActivity::class.java, configIntent(id)).create().get()
        assertFalse(activity.isFinishing)
        assertEquals(android.app.Activity.RESULT_CANCELED, shadowOf(activity).resultCode)
        assertEquals(id, shadowOf(activity).resultIntent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, -1))
        assertEquals(WidgetSettings(), WidgetSettingsStore.load(app, id))
    }

    @Test fun savesAndReconfiguresOnlyWhileTheProviderOwnsTheId() {
        val id = widget()
        val other = widget()
        fun open() = Robolectric.buildActivity(LauncherWidgetConfigActivity::class.java, configIntent(id)).create().get()
        val first = open()
        first.save(id, dark)
        assertEquals(android.app.Activity.RESULT_OK, shadowOf(first).resultCode)
        assertEquals(id, shadowOf(first).resultIntent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, -1))
        val reconfigure = open()
        assertEquals(dark, WidgetSettingsStore.load(app, id))
        reconfigure.save(id, light)
        assertEquals(light, WidgetSettingsStore.load(app, id))
        assertEquals(WidgetSettings(), WidgetSettingsStore.load(app, other))

        val stale = open()
        manager.putWidgetInfo(id, AppWidgetProviderInfo().apply {
            provider = ComponentName("other.package", "OtherProvider")
        })
        stale.save(id, dark)
        assertEquals(android.app.Activity.RESULT_CANCELED, shadowOf(stale).resultCode)
        assertEquals(light, WidgetSettingsStore.load(app, id))
    }

    @Test fun manifestDeclaresConfigurationActivity() {
        val info = app.packageManager.getActivityInfo(
            ComponentName(app, LauncherWidgetConfigActivity::class.java), 0,
        )
        assertTrue(info.exported)
        assertNull(info.permission)
    }

    /** The launcher resolves `configure` as (installed application id, class), debug suffix included. */
    @Test fun providerConfigureResolvesToTheConfigurationActivity() {
        val xml = app.resources.getXml(R.xml.launcher_widget_info)
        while (xml.eventType != XmlPullParser.START_TAG) xml.next()
        val ns = "http://schemas.android.com/apk/res/android"
        val configure = xml.getAttributeValue(ns, "configure")
        assertEquals(LauncherWidgetConfigActivity::class.java.name, configure)
        val features = xml.getAttributeIntValue(ns, "widgetFeatures", 0)
        assertTrue((features and AppWidgetProviderInfo.WIDGET_FEATURE_RECONFIGURABLE) != 0)

        val component = ComponentName(app.packageName, configure)
        val info = app.packageManager.getActivityInfo(component, 0)
        assertTrue(info.exported)
        val intent = Intent(AppWidgetManager.ACTION_APPWIDGET_CONFIGURE).setComponent(component)
        assertEquals(1, app.packageManager.queryIntentActivities(intent, 0).size)
    }
}
