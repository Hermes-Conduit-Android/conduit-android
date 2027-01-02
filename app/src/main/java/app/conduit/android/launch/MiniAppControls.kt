package app.conduit.android.launch

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.print.PrintAttributes
import android.print.PrintManager
import android.provider.AlarmClock
import android.provider.Settings
import android.util.Rational
import android.webkit.WebView
import app.conduit.android.data.MiniAppLimits
import app.conduit.android.data.tr
import org.json.JSONObject

/** Why the phone can't do what the page asked, in words the page shows as they are. */
internal class MiniAppRefusal(message: String) : Exception(message)

/**
 * Small things the phone itself does for an open mini app: locking the
 * rotation, the volume, the battery's state, the flashlight, links and
 * Settings screens, printing the page and a small floating window. Each has
 * its own yes from the user ([app.conduit.android.data.MiniAppFeature]).
 */
internal class MiniAppControls(
    private val activity: Activity,
    private val title: String,
    private val page: () -> WebView?,
) {
    /** Locks the screen to [options] `mode` (portrait, landscape or auto) until the page stops it. */
    fun rotate(options: JSONObject): () -> Unit {
        val mode = when (options.optString("mode", "auto")) {
            "portrait" -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            "landscape" -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            "auto" -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            else -> throw MiniAppRefusal(tr("Rotation can be portrait, landscape or auto"))
        }
        activity.requestedOrientation = mode
        return { activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
    }

    /** Reads (`op: 'get'`, the default) or sets (`op: 'set'`, `level` from 0 to 1) the media volume. */
    fun volume(options: JSONObject): JSONObject {
        val audio = activity.getSystemService(AudioManager::class.java)
            ?: throw MiniAppRefusal(tr("This phone can't change the volume"))
        val stream = AudioManager.STREAM_MUSIC
        val steps = audio.getStreamMaxVolume(stream)
        when (options.optString("op", "get")) {
            "get" -> Unit
            "set" -> {
                val level = options.optDouble("level", Double.NaN)
                if (level.isNaN()) throw MiniAppRefusal(tr("The volume level must be from 0 to 1"))
                try {
                    audio.setStreamVolume(stream, Math.round(level.coerceIn(0.0, 1.0) * steps).toInt(), 0)
                } catch (_: SecurityException) {
                    throw MiniAppRefusal(tr("Do Not Disturb is blocking volume changes on this phone"))
                }
            }
            else -> throw MiniAppRefusal(tr("Volume can be get or set"))
        }
        val step = audio.getStreamVolume(stream)
        return JSONObject()
            .put("level", if (steps > 0) step.toDouble() / steps else 0.0)
            .put("step", step)
            .put("steps", steps)
    }

    /** How full the battery is, whether it's charging and how warm it is. */
    fun battery(): JSONObject {
        val battery = activity.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: throw MiniAppRefusal(tr("The phone didn't say how full its battery is"))
        val level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val status = battery.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val temperature = battery.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        return JSONObject()
            .put("level", if (level in 0..scale && scale > 0) level.toDouble() / scale else JSONObject.NULL)
            .put("charging", status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL)
            .put("plugged", plugged(battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)))
            .put("temperature", if (temperature == Int.MIN_VALUE) JSONObject.NULL else temperature / 10.0)
            .put("health", health(battery.getIntExtra(BatteryManager.EXTRA_HEALTH, -1)))
            .put("technology", battery.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY) ?: JSONObject.NULL)
    }

    /** Turns the flashlight on until the page stops it. Android needs no permission for this one. */
    fun torch(): () -> Unit {
        val manager = activity.getSystemService(CameraManager::class.java)
            ?: throw MiniAppRefusal(tr("This phone has no flashlight"))
        val camera = runCatching {
            manager.cameraIdList.firstOrNull { id ->
                manager.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
        }.getOrNull() ?: throw MiniAppRefusal(tr("This phone has no flashlight"))
        try {
            manager.setTorchMode(camera, true)
        } catch (_: Exception) {
            throw MiniAppRefusal(tr("Couldn't turn the flashlight on. Try again."))
        }
        return { runCatching { manager.setTorchMode(camera, false) } }
    }

    /** Opens `options` `uri` (a web link, phone number, email, text or place) or `page` (a Settings screen). */
    fun open(options: JSONObject): Boolean {
        val intent = when {
            options.has("uri") -> view(options.optString("uri"))
            options.has("page") -> settings(options.optString("page"))
            else -> throw MiniAppRefusal(tr("Say what to open"))
        }
        try {
            activity.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            throw MiniAppRefusal(tr("No app on this phone can open that"))
        } catch (_: SecurityException) {
            throw MiniAppRefusal(tr("Couldn't open that"))
        }
        return true
    }

    /** Opens Android's print dialog for the page, named [options] `name` or after the app. */
    fun print(options: JSONObject): Boolean {
        val view = page() ?: throw MiniAppRefusal(tr("Couldn't print this page. Try again."))
        val name = options.optString("name").trim().take(PRINT_NAME).ifEmpty { title }
        if (!MiniAppPrint.start(activity, view, name)) throw MiniAppRefusal(tr("Couldn't print this page. Try again."))
        return true
    }

    /** Puts the app in a small floating window over other apps, keeping its `aspect` (width over height) if given. */
    fun pip(options: JSONObject): Boolean {
        val params = android.app.PictureInPictureParams.Builder()
        val aspect = options.optDouble("aspect", Double.NaN)
        if (!aspect.isNaN()) {
            val ratio = aspect.coerceIn(MIN_ASPECT, MAX_ASPECT)
            params.setAspectRatio(Rational((ratio * 1000).toInt(), 1000))
        }
        val shown = runCatching { activity.enterPictureInPictureMode(params.build()) }.getOrDefault(false)
        if (!shown) throw MiniAppRefusal(tr("This phone can't show the app in a small window"))
        return true
    }

    /** Opens the phone's Clock app for an alarm at `hour` and `minute`, with an optional `label` and repeating `days`. */
    fun alarm(options: JSONObject): Boolean {
        val hour = options.optInt("hour", -1)
        val minute = options.optInt("minute", -1)
        if (hour !in 0..23 || minute !in 0..59) throw MiniAppRefusal(tr("Say the alarm's hour (0 to 23) and minute"))
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour)
            putExtra(AlarmClock.EXTRA_MINUTES, minute)
            label(options)?.let { putExtra(AlarmClock.EXTRA_MESSAGE, it) }
            days(options)?.let { putIntegerArrayListExtra(AlarmClock.EXTRA_DAYS, it) }
            if (options.optBoolean("skipUi")) putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        }
        return openClock(intent, tr("This phone has no Clock app to set an alarm in"))
    }

    /** Opens the phone's Clock app for a timer of `seconds`, with an optional `label`. */
    fun timer(options: JSONObject): Boolean {
        val seconds = options.optInt("seconds", 0)
        if (seconds !in 1..MAX_TIMER_SECONDS) throw MiniAppRefusal(tr("A timer can be from 1 second to 24 hours"))
        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            label(options)?.let { putExtra(AlarmClock.EXTRA_MESSAGE, it) }
            if (options.optBoolean("skipUi")) putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        }
        return openClock(intent, tr("This phone has no Clock app to set a timer in"))
    }

    private fun label(options: JSONObject): String? =
        options.optString("label").trim().take(MiniAppLimits.MAX_TITLE).takeIf { it.isNotEmpty() }

    /** `days` as Calendar's numbers (1 is Sunday), without repeats; null when none were asked for. */
    private fun days(options: JSONObject): ArrayList<Int>? {
        val given = options.optJSONArray("days") ?: return null
        val values = (0 until given.length()).map { given.optInt(it, 0) }
        if (values.any { it !in 1..7 }) throw MiniAppRefusal(tr("Days are numbers from 1 (Sunday) to 7 (Saturday)"))
        return ArrayList(values.distinct().sorted())
    }

    private fun openClock(intent: Intent, missing: String): Boolean {
        if (intent.resolveActivity(activity.packageManager) == null) throw MiniAppRefusal(missing)
        try {
            activity.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            throw MiniAppRefusal(missing)
        } catch (_: SecurityException) {
            throw MiniAppRefusal(tr("Couldn't open the Clock app"))
        }
        return true
    }

    private fun view(raw: String): Intent {
        val uri = Uri.parse(raw.trim())
        if (uri.scheme?.lowercase() !in URI_SCHEMES) {
            throw MiniAppRefusal(tr("Only web links, phone numbers, email, texts and places can be opened"))
        }
        return Intent(Intent.ACTION_VIEW, uri)
    }

    /** Android's own Settings screens; the page names one, and anything else is refused. */
    private fun settings(name: String): Intent {
        val intent = when (name) {
            "top" -> Intent(Settings.ACTION_SETTINGS)
            "wifi" -> Intent(Settings.ACTION_WIFI_SETTINGS)
            "bluetooth" -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
            "nfc" -> Intent(Settings.ACTION_NFC_SETTINGS)
            "location" -> Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
            "display" -> Intent(Settings.ACTION_DISPLAY_SETTINGS)
            "sound" -> Intent(Settings.ACTION_SOUND_SETTINGS)
            "battery" -> Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS)
            "storage" -> Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS)
            "data" -> Intent(Settings.ACTION_DATA_USAGE_SETTINGS)
            "apps" -> Intent(Settings.ACTION_APPLICATION_SETTINGS)
            "notifications" -> Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName)
            "accessibility" -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            "usage" -> Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
            "keyboard" -> Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)
            "allFiles" -> allFiles()
            else -> throw MiniAppRefusal(tr("Unknown Settings screen"))
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return intent
    }

    /** Android 11's all-files access page for Conduit; Android 10 has no such page. */
    private fun allFiles(): Intent = when {
        Build.VERSION.SDK_INT >= 30 -> Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + activity.packageName))
        Build.VERSION.SDK_INT == 29 -> throw MiniAppRefusal(tr("Android 10 doesn't have an all files setting"))
        else -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + activity.packageName))
    }

    private fun plugged(value: Int): String = when (value) {
        BatteryManager.BATTERY_PLUGGED_AC -> "ac"
        BatteryManager.BATTERY_PLUGGED_USB -> "usb"
        BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"
        BatteryManager.BATTERY_PLUGGED_DOCK -> "dock"
        else -> "none"
    }

    private fun health(value: Int): String = when (value) {
        BatteryManager.BATTERY_HEALTH_GOOD -> "good"
        BatteryManager.BATTERY_HEALTH_OVERHEAT -> "overheat"
        BatteryManager.BATTERY_HEALTH_DEAD -> "dead"
        BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "overvoltage"
        BatteryManager.BATTERY_HEALTH_COLD -> "cold"
        BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE -> "failure"
        else -> "unknown"
    }

    private companion object {
        const val PRINT_NAME = 80
        const val MIN_ASPECT = 0.42
        const val MAX_ASPECT = 2.38
        const val MAX_TIMER_SECONDS = 24 * 60 * 60
        val URI_SCHEMES = setOf("http", "https", "tel", "mailto", "sms", "geo")
    }
}

/** Android's print dialog for a page; replaceable in tests. */
internal object MiniAppPrint {
    @Volatile
    var start: (Activity, WebView, String) -> Boolean = { activity, view, name ->
        val adapter = view.createPrintDocumentAdapter(name)
        val manager = activity.getSystemService(PrintManager::class.java)
        // Android answers null when it couldn't make the job or open its dialog.
        manager != null && manager.print(name, adapter, PrintAttributes.Builder().build()) != null
    }
}
