package app.conduit.android.phone

import android.app.NotificationManager
import android.app.UiModeManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import app.conduit.android.ConduitApp
import app.conduit.android.location.SharingStorage
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.math.round

/** On-demand Android device status snapshot (`battery`, `charging`, `low_power`, `carplay`, `audio_route`, `network`, `activity`). */
class AndroidPhoneStatusSource(private val context: Context) : PhoneStatusSource {

    override suspend fun snapshot(nowMs: Long): JsonObject {
        val batt = runCatching { context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }.getOrNull()
        val level = batt?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batt?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val battery = if (level >= 0 && scale > 0) round(level * 100.0 / scale) / 100.0 else null
        val charging = when (batt?.getIntExtra(BatteryManager.EXTRA_STATUS, -1)) {
            BatteryManager.BATTERY_STATUS_CHARGING, BatteryManager.BATTERY_STATUS_FULL -> true
            BatteryManager.BATTERY_STATUS_DISCHARGING, BatteryManager.BATTERY_STATUS_NOT_CHARGING -> false
            else -> null
        }
        val lowPower = (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isPowerSaveMode == true
        val carMode = (context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager)?.currentModeType == Configuration.UI_MODE_TYPE_CAR
        return buildJsonObject {
            put("at", PhoneDates.format(nowMs))
            battery?.let { put("battery", it) }
            charging?.let { put("charging", it) }
            put("low_power", lowPower)
            put("carplay", carMode)
            put("audio_route", currentAudioRoute(carMode))
            put("network", currentNetwork())
            put("activity", "unknown")
        }
    }

    private fun currentAudioRoute(carMode: Boolean): String {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return "other"
        val inCall = audio.mode == AudioManager.MODE_IN_CALL || audio.mode == AudioManager.MODE_IN_COMMUNICATION
        val types = runCatching { audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrNull().orEmpty().map { it.type }.toSet()
        val speakerOn = if (inCall) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audio.communicationDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            } else {
                @Suppress("DEPRECATION")
                audio.isSpeakerphoneOn
            }
        } else false
        return classifyAudioRoute(types, inCall, carMode, speakerOn)
    }

    private fun currentNetwork(): String {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return "none"
        val caps = cm.activeNetwork?.let(cm::getNetworkCapabilities) ?: return "none"
        return classifyNetwork(
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
        )
    }

    companion object {
        private val BT_TYPES = setOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        private val WIRED_TYPES = setOf(AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE)

        fun classifyAudioRoute(outputTypes: Set<Int>, inCall: Boolean, carMode: Boolean, speakerOn: Boolean = false): String {
            val hasBt = outputTypes.any { it in BT_TYPES } ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && AudioDeviceInfo.TYPE_HEARING_AID in outputTypes) ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && (AudioDeviceInfo.TYPE_BLE_HEADSET in outputTypes || AudioDeviceInfo.TYPE_BLE_SPEAKER in outputTypes))
            return when {
                carMode && (hasBt || AudioDeviceInfo.TYPE_USB_DEVICE in outputTypes) -> "car"
                hasBt -> "bluetooth"
                outputTypes.any { it in WIRED_TYPES } -> "headphones"
                inCall && speakerOn -> "speaker"
                inCall && AudioDeviceInfo.TYPE_BUILTIN_EARPIECE in outputTypes -> "receiver"
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER in outputTypes -> "speaker"
                else -> "other"
            }
        }

        fun classifyNetwork(hasInternet: Boolean, hasWifi: Boolean, hasEthernet: Boolean, hasCellular: Boolean): String = when {
            !hasInternet -> "none"
            hasWifi || hasEthernet -> "wifi"
            hasCellular -> "cellular"
            else -> "wifi"
        }
    }
}

/** Combines live Android Do Not Disturb with an optional manual/automation Focus label and `holdCalls` toggle. */
class PhoneFocusStore(
    private val context: Context,
    private val storage: SharingStorage,
    private val now: () -> Long = System::currentTimeMillis,
) {
    fun isSystemDndActive(): Boolean {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return false
        val filter = runCatching { nm.currentInterruptionFilter }.getOrDefault(NotificationManager.INTERRUPTION_FILTER_ALL)
        return filter != NotificationManager.INTERRUPTION_FILTER_ALL && filter != NotificationManager.INTERRUPTION_FILTER_UNKNOWN
    }

    fun manualSnapshot(): PhoneFocusSnapshot? = PhoneFocusSnapshot.load(storage)

    fun saveManual(active: Boolean, label: String?, holdCalls: Boolean): PhoneFocusSnapshot {
        val clean = label?.trim()?.take(PhoneFocusSnapshot.MAX_LABEL_CHARS)?.takeIf { it.isNotEmpty() }
        return PhoneFocusSnapshot(active = active, label = clean, holdCalls = holdCalls, atMillis = now()).also {
            PhoneFocusSnapshot.save(storage, it)
        }
    }

    fun clear() = PhoneFocusSnapshot.clear(storage)

    fun currentSnapshot(): PhoneFocusSnapshot = combine(isSystemDndActive(), manualSnapshot(), now())
    fun shouldHoldIncomingCalls(): Boolean = currentSnapshot().let { it.active && it.holdCalls }

    companion object {
        fun combine(dndActive: Boolean, manual: PhoneFocusSnapshot?, nowMs: Long): PhoneFocusSnapshot {
            val active = dndActive || manual?.active == true
            val label = if (manual?.active == true) {
                manual.label?.takeIf { it.isNotEmpty() }
            } else {
                if (dndActive) "Do Not Disturb" else null
            }
            val atMillis = if (manual != null && manual.active == active && manual.label == label) manual.atMillis else nowMs
            return PhoneFocusSnapshot(active, label, active && manual?.holdCalls == true, atMillis)
        }
    }
}

/** Token-gated exported receiver (`app.conduit.android.action.SET_FOCUS`) for Tasker / Modes & Routines. */
class FocusStateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_SET_FOCUS) return
        val app = context.applicationContext as? ConduitApp ?: return
        fun str(a: String, b: String) = intent.getCharSequenceExtra(a)?.toString() ?: intent.getCharSequenceExtra(b)?.toString()
        val expected = app.shortcutInbox.broadcastAuth.existingToken() ?: return
        val supplied = str(EXTRA_TOKEN, "token")?.trim()?.takeIf(String::isNotEmpty) ?: return
        if (!java.security.MessageDigest.isEqual(expected.toByteArray(), supplied.toByteArray())) return
        val label = str(EXTRA_LABEL, "label")
        val holdCalls = intent.getBooleanExtra(EXTRA_HOLD_CALLS, intent.getBooleanExtra("hold_calls", false))
        val active = when {
            intent.hasExtra(EXTRA_ACTIVE) -> intent.getBooleanExtra(EXTRA_ACTIVE, false)
            intent.hasExtra("active") -> intent.getBooleanExtra("active", false)
            else -> !label.isNullOrBlank() || holdCalls
        }
        app.phoneSyncController.setManualFocus(active, label, holdCalls)
    }

    companion object {
        const val ACTION_SET_FOCUS = "app.conduit.android.action.SET_FOCUS"
        const val EXTRA_TOKEN = "extra_token"
        const val EXTRA_ACTIVE = "extra_active"
        const val EXTRA_LABEL = "extra_label"
        const val EXTRA_HOLD_CALLS = "extra_hold_calls"
    }
}
