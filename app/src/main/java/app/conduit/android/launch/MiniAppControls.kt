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
import android.provider.Settings
import android.util.Rational
import android.view.Display
import android.view.WindowManager
import android.webkit.WebView
import app.conduit.android.data.tr
import org.json.JSONArray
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

    /** Keeps the app out of screenshots, screen recordings and the Recents picture (Android's `FLAG_SECURE`) until stopped. */
    fun secure(): () -> Unit {
        val window = activity.window
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        return { window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }

    /**
     * The screen's size, refresh rate and colour: whether it shows HDR, which HDR formats and wide colour.
     * [options] `colorMode` ('standard', 'wide' or 'hdr') asks the window for that colour mode first.
     */
    @Suppress("DEPRECATION")
    fun display(options: JSONObject): JSONObject {
        val window = activity.window
        val mode = options.optString("colorMode").lowercase()
        if (mode.isNotEmpty()) {
            window.colorMode = when (mode) {
                "standard" -> ActivityInfo.COLOR_MODE_DEFAULT
                "wide" -> ActivityInfo.COLOR_MODE_WIDE_COLOR_GAMUT
                "hdr" -> ActivityInfo.COLOR_MODE_HDR
                else -> throw MiniAppRefusal(tr("The colour mode can be standard, wide or hdr"))
            }
        }
        val metrics = activity.resources.displayMetrics
        val display = activity.windowManager.defaultDisplay
        val hdrTypes = JSONArray().apply {
            display.hdrCapabilities?.supportedHdrTypes?.forEach { put(hdrType(it)) }
        }
        return JSONObject()
            .put("width", metrics.widthPixels)
            .put("height", metrics.heightPixels)
            .put("density", metrics.density.toDouble())
            .put("refreshRate", display.mode.refreshRate.toDouble())
            .put("hdr", display.isHdr)
            .put("hdrTypes", hdrTypes)
            .put("wideColorGamut", display.isWideColorGamut)
            .put("colorMode", when (window.colorMode) {
                ActivityInfo.COLOR_MODE_WIDE_COLOR_GAMUT -> "wide"
                ActivityInfo.COLOR_MODE_HDR -> "hdr"
                else -> "standard"
            })
    }

    private fun hdrType(type: Int): String = when (type) {
        Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION -> "dolbyVision"
        Display.HdrCapabilities.HDR_TYPE_HDR10 -> "hdr10"
        Display.HdrCapabilities.HDR_TYPE_HLG -> "hlg"
        Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS -> "hdr10Plus"
        else -> "unknown"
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
