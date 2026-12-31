package app.conduit.android.launch

import android.annotation.SuppressLint
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import app.conduit.android.data.MiniAppFeature
import app.conduit.android.data.tr
import com.google.android.gms.location.ActivityRecognition
import com.google.android.gms.location.ActivityRecognitionResult
import com.google.android.gms.location.DetectedActivity
import org.json.JSONObject

/**
 * The phone's own sensors for one open mini app: the step counter, the light
 * and pressure sensors, the heart-rate sensor of a chest strap or watch, and
 * what the person is doing. Each is a stream of events until the page stops
 * it, the app leaves the screen, or the user takes the permission back.
 * Activity recognition comes from Google Play services.
 *
 * The accelerometer, gyroscope and compass need no bridge: the page reads them
 * from `devicemotion` and `deviceorientation`, which the page stops on
 * visibilitychange ([MiniAppActivity] pauses them while the app isn't shown).
 */
internal class MiniAppSensors(private val activity: Activity) {
    /** The step counter's first reading and the detector's running total, kept across a pause so a count runs from the call's start. */
    private var stepsBase = Float.NaN
    private var stepsCounted = 0f

    /** The page ended this feature's call: its count starts again with the next one. */
    fun ended(feature: MiniAppFeature) {
        if (feature == MiniAppFeature.STEPS) {
            stepsBase = Float.NaN
            stepsCounted = 0f
        }
    }

    /** Starts [feature], sending each reading to [send]; null when this phone can't do it now. */
    fun start(feature: MiniAppFeature, send: (JSONObject) -> Unit): (() -> Unit)? = when (feature) {
        MiniAppFeature.STEPS -> steps(send)
        MiniAppFeature.LIGHT -> watch(Sensor.TYPE_LIGHT, send) { JSONObject().put("lux", it.toDouble()) }
        MiniAppFeature.PRESSURE -> watch(Sensor.TYPE_PRESSURE, send) { JSONObject().put("hPa", it.toDouble()) }
        MiniAppFeature.HEART_RATE -> watch(Sensor.TYPE_HEART_RATE, send) { if (it > 0f) JSONObject().put("bpm", it.toDouble()) else null }
        MiniAppFeature.ACTIVITY -> activityUpdates(send)
        else -> null
    }

    /** A reading of sensor [type], turned into an event by [read] (or null to skip it). Null when there is no such sensor. */
    private fun watch(type: Int, send: (JSONObject) -> Unit, read: (Float) -> JSONObject?): (() -> Unit)? {
        val manager = activity.getSystemService(SensorManager::class.java) ?: return null
        val sensor = manager.getDefaultSensor(type) ?: return null
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val value = event.values.firstOrNull() ?: return
                if (!value.isFinite()) return
                read(value)?.let(send)
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }
        if (!manager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL, Handler(Looper.getMainLooper()))) return null
        return { manager.unregisterListener(listener) }
    }

    /** Steps since the call started, from the counter (steps since boot) or else the detector (one event a step). */
    private fun steps(send: (JSONObject) -> Unit): (() -> Unit)? {
        val manager = activity.getSystemService(SensorManager::class.java) ?: return null
        val counter = manager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)
        val detector = if (counter == null) manager.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR) else null
        val sensor = counter ?: detector ?: return null
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val value = event.values.firstOrNull() ?: return
                if (counter != null) {
                    if (stepsBase.isNaN()) stepsBase = value
                    send(JSONObject().put("steps", (value - stepsBase).coerceAtLeast(0f).toInt()))
                } else {
                    stepsCounted += value.coerceAtLeast(1f)
                    send(JSONObject().put("steps", stepsCounted.toInt()))
                }
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }
        if (!manager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL, Handler(Looper.getMainLooper()))) return null
        return { manager.unregisterListener(listener) }
    }

    /**
     * What the person is doing, from Google Play services' activity recognition.
     * The caller asked for the Conduit yes and Android's ACTIVITY_RECOGNITION
     * permission before starting this ([MiniAppDevice]).
     */
    @SuppressLint("MissingPermission")
    private fun activityUpdates(send: (JSONObject) -> Unit): (() -> Unit)? {
        if (!playServices(activity)) return null
        // Each viewer has its own identity: two open mini apps must not stop each other's updates.
        val id = nextActivityId.getAndIncrement()
        val action = "$ACTION_ACTIVITY$id"
        val intent = Intent(action).setPackage(activity.packageName)
        val pending = runCatching {
            PendingIntent.getBroadcast(activity, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
        }.getOrNull() ?: return null
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val result = runCatching { ActivityRecognitionResult.extractResult(intent) }.getOrNull() ?: return
                val now = result.mostProbableActivity
                send(JSONObject().put("activity", activityName(now.type)).put("confidence", now.confidence))
            }
        }
        ContextCompat.registerReceiver(activity, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
        val task = runCatching { ActivityRecognition.getClient(activity).requestActivityUpdates(UPDATE_MS, pending) }.getOrNull()
        if (task == null) {
            runCatching { activity.unregisterReceiver(receiver) }
            return null
        }
        return {
            runCatching { ActivityRecognition.getClient(activity).removeActivityUpdates(pending) }
            runCatching { activity.unregisterReceiver(receiver) }
        }
    }

    companion object {
        private const val ACTION_ACTIVITY = "app.conduit.android.MINI_APP_ACTIVITY_"
        private val nextActivityId = java.util.concurrent.atomic.AtomicInteger(0)

        /** How often Play services says what the person is doing (it may say less often). */
        private const val UPDATE_MS = 30_000L

        /** Google Play services gives the phone's activity recognition; replaceable in tests. */
        @Volatile
        internal var playServices: (Context) -> Boolean = ::hasPlayServices

        internal fun hasPlayServices(context: Context): Boolean =
            runCatching { context.packageManager.getPackageInfo("com.google.android.gms", 0) }.isSuccess

        internal fun sensor(context: Context, type: Int): Sensor? =
            context.getSystemService(SensorManager::class.java)?.getDefaultSensor(type)

        /** The sensor features this phone's hardware and Play services don't have, so `hermes.device.features` leaves them out. */
        internal fun lacking(context: Context): Set<MiniAppFeature> = buildSet {
            if (sensor(context, Sensor.TYPE_STEP_COUNTER) == null && sensor(context, Sensor.TYPE_STEP_DETECTOR) == null) add(MiniAppFeature.STEPS)
            if (sensor(context, Sensor.TYPE_LIGHT) == null) add(MiniAppFeature.LIGHT)
            if (sensor(context, Sensor.TYPE_PRESSURE) == null) add(MiniAppFeature.PRESSURE)
            // The sensor itself is hidden until the permission is granted, so the hardware is what says yes or no.
            if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_SENSOR_HEART_RATE)) add(MiniAppFeature.HEART_RATE)
            if (!playServices(context)) add(MiniAppFeature.ACTIVITY)
        }

        /** Why this phone can't do [feature], or null when it can. */
        internal fun missing(context: Context, feature: MiniAppFeature): String? = when (feature) {
            MiniAppFeature.STEPS -> if (MiniAppFeature.STEPS in lacking(context)) tr("This phone has no step counter") else null
            MiniAppFeature.LIGHT -> if (MiniAppFeature.LIGHT in lacking(context)) tr("This phone has no light sensor") else null
            MiniAppFeature.PRESSURE -> if (MiniAppFeature.PRESSURE in lacking(context)) tr("This phone has no pressure sensor") else null
            MiniAppFeature.HEART_RATE -> if (MiniAppFeature.HEART_RATE in lacking(context)) tr("This phone has no heart rate sensor") else null
            MiniAppFeature.ACTIVITY -> if (MiniAppFeature.ACTIVITY in lacking(context)) tr("This phone has no Google Play services") else null
            else -> null
        }

        /** What activity recognition calls a detected activity. */
        internal fun activityName(type: Int): String = when (type) {
            DetectedActivity.STILL -> "still"
            DetectedActivity.WALKING -> "walking"
            DetectedActivity.RUNNING -> "running"
            DetectedActivity.ON_FOOT -> "on foot"
            DetectedActivity.ON_BICYCLE -> "on bicycle"
            DetectedActivity.IN_VEHICLE -> "in vehicle"
            DetectedActivity.TILTING -> "tilting"
            else -> "unknown"
        }
    }
}
