package app.conduit.android.phone

import android.app.AlarmManager
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.provider.AlarmClock
import app.conduit.android.location.SharingStorage
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AndroidPhoneAlarmSourceTest {

    private val app get() = RuntimeEnvironment.getApplication()
    private val shadowAlarms get() = Shadows.shadowOf(app.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
    private val nowMs = 1_750_000_000_000L

    private fun newSource(
        foreground: Boolean = true,
        resolves: (Intent) -> Boolean = { true },
        onStart: (Intent) -> Unit = {},
    ) = AndroidPhoneAlarmSource(
        context = app,
        storage = SharingStorage("test_alarms", app.getSharedPreferences("test_alarms", Context.MODE_PRIVATE), null),
        zoneId = { ZoneId.of("UTC") },
        isForeground = { foreground },
        resolveIntent = resolves,
        startIntent = onStart,
    )

    private suspend inline fun <reified T : Throwable> assertThrows(block: suspend () -> Unit) {
        try {
            block()
            fail("Expected ${T::class.simpleName}")
        } catch (e: Throwable) {
            if (e !is T) throw e
        }
    }

    @Test
    fun manifestDeclaresSetAlarmPermissionAndClockResolutionWorks() {
        val info = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS)
        assertTrue(info.requestedPermissions?.contains("com.android.alarm.permission.SET_ALARM") == true)

        val clock = ComponentName("com.example.clock", "com.example.clock.HandleApiCalls")
        val pm = Shadows.shadowOf(app.packageManager)
        pm.addActivityIfNotPresent(clock)
        pm.addIntentFilterForActivity(clock, IntentFilter(AlarmClock.ACTION_SET_TIMER).apply { addCategory(Intent.CATEGORY_DEFAULT) })
        pm.addIntentFilterForActivity(clock, IntentFilter(AlarmClock.ACTION_SHOW_TIMERS).apply { addCategory(Intent.CATEGORY_DEFAULT) })

        val realResolve = AndroidPhoneAlarmSource(
            context = app,
            storage = SharingStorage("test_pm", app.getSharedPreferences("test_pm", Context.MODE_PRIVATE), null),
            startIntent = {},
        )
        assertTrue(realResolve.hasSystemTimerApp)
        assertTrue(realResolve.canShowSystemTimers)
    }

    @Test
    fun setTimerDelegatesToSystemClockWithoutInternalAlarmFallback() = runTest {
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        val launched = mutableListOf<Intent>()
        val source = newSource(onStart = { launched += it })

        assertFalse(source.canScheduleExactAlarms)
        assertTrue(source.hasSystemTimerApp)
        assertTrue(source.authorized)

        val timer = PhoneChange("ch_timer_1", PhoneChange.Kind.SET_TIMER, fields = PhoneChangeFields(seconds = 300, label = "Tea"))
        val result = source.apply(timer, nowMs)

        assertNull(result.itemId)
        assertEquals(AndroidPhoneAlarmSource.SYSTEM_TIMER_APPLIED_NOTE, result.note)
        val intent = launched.single()
        assertEquals(AlarmClock.ACTION_SET_TIMER, intent.action)
        assertEquals(300, intent.getIntExtra(AlarmClock.EXTRA_LENGTH, -1))
        assertEquals("Tea", intent.getStringExtra(AlarmClock.EXTRA_MESSAGE))
        assertTrue(intent.getBooleanExtra(AlarmClock.EXTRA_SKIP_UI, false))
        assertTrue((intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0)
        assertTrue(shadowAlarms.scheduledAlarms.isEmpty())
        assertTrue(source.activeRecords().isEmpty())
        assertTrue(source.alarms(nowMs, ZoneId.of("UTC")).isEmpty())
    }

    @Test
    fun setTimerFailsHonestlyOnMissingClockLaunchErrorOrBackground() = runTest {
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        val timer = PhoneChange("ch_t", PhoneChange.Kind.SET_TIMER, fields = PhoneChangeFields(seconds = 60))
        var started = false

        assertThrows<PhoneAlarmError.NoClockApp> { newSource(resolves = { false }, onStart = { started = true }).apply(timer, nowMs) }
        assertThrows<PhoneAlarmError.NotOnScreen> { newSource(foreground = false, onStart = { started = true }).apply(timer, nowMs) }
        assertFalse(started)
        assertTrue(shadowAlarms.scheduledAlarms.isEmpty())

        assertThrows<PhoneAlarmError.NoClockApp> { newSource(onStart = { throw ActivityNotFoundException() }).apply(timer, nowMs) }
        assertThrows<PhoneAlarmError.SystemTimerFailed> { newSource(onStart = { throw SecurityException() }).apply(timer, nowMs) }
    }

    @Test
    fun setAlarmStillRequiresExactAlarmsAndOpenSystemTimersRespectsGuards() = runTest {
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        val alarm = PhoneChange("ch_a", PhoneChange.Kind.SET_ALARM, fields = PhoneChangeFields(atMillis = nowMs + 60_000))
        assertThrows<PhoneAlarmError.Denied> { newSource().apply(alarm, nowMs) }

        val launched = mutableListOf<Intent>()
        assertTrue(newSource(foreground = true, onStart = { launched += it }).openSystemTimers())
        assertEquals(AlarmClock.ACTION_SHOW_TIMERS, launched.single().action)
        assertTrue((launched.single().flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0)
        assertFalse(newSource(foreground = false).openSystemTimers())
        assertFalse(newSource(resolves = { false }).openSystemTimers())
    }

    @Test
    fun everyAlarmStaysSetWhileTheHostHearsOfTheNextFifty() = runTest {
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        val source = newSource()
        val start = System.currentTimeMillis()
        val ids = (1..60).map { n ->
            source.apply(PhoneChange("ch_$n", PhoneChange.Kind.SET_ALARM, fields = PhoneChangeFields(atMillis = start + n * 3_600_000L)), start).itemId!!
        }

        assertEquals(ids, source.activeRecords(start).map { it.id })
        assertEquals(60, shadowAlarms.scheduledAlarms.size)
        fun told() = source.alarms(start, ZoneId.of("UTC")).map { it["id"]!!.jsonPrimitive.content }
        assertEquals(ids.take(50), told())
        // One that rang and is still waiting to be stopped doesn't take a place.
        source.onAlarmFired(ids.first(), start + 3_600_000L)
        assertEquals(ids.subList(1, 51), told())
    }
}
