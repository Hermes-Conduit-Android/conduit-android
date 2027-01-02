package app.conduit.android.launch

import android.app.Activity
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import app.conduit.android.data.MiniAppFeature

/**
 * Whether an open mini app still has its live camera or microphone on. WebView
 * doesn't say, and a page can keep a copy of a stream where no script of
 * Conduit's finds it, so this goes by what Android reports as in use.
 */
internal class MiniAppCapture(activity: Activity) {
    private val cameras = activity.getSystemService(CameraManager::class.java)
    private val audio = activity.getSystemService(AudioManager::class.java)
    private val openCameras = mutableSetOf<String>()
    private var givenAt = -OPENING_MS

    /** What the page was given since it loaded. */
    val allowed = mutableSetOf<MiniAppFeature>()
    var inFront = false

    /** True while Conduit's own scanner is open: its camera isn't the page's. */
    var scanning = false

    /** Called when a camera opens, so the app can check its permissions again once it is on. */
    var opened: (() -> Unit)? = null

    private val watcher = object : CameraManager.AvailabilityCallback() {
        override fun onCameraUnavailable(cameraId: String) {
            // Once the app is left, a camera that opens isn't the page's, unless it was only just given one.
            if (!scanning && (inFront || SystemClock.elapsedRealtime() - givenAt < OPENING_MS)) {
                openCameras += cameraId
                opened?.invoke()
            }
        }

        override fun onCameraAvailable(cameraId: String) {
            openCameras -= cameraId
        }
    }

    fun allow(features: List<MiniAppFeature>) {
        allowed += features
        if (MiniAppFeature.CAMERA !in features) return
        givenAt = SystemClock.elapsedRealtime()
        cameras.registerAvailabilityCallback(watcher, Handler(Looper.getMainLooper()))
    }

    fun isOn(): Boolean = openCameras.isNotEmpty() ||
        MiniAppFeature.MICROPHONE in allowed && audio.activeRecordingConfigurations.isNotEmpty()

    fun reset() = allowed.clear()

    fun close() = cameras.unregisterAvailabilityCallback(watcher)

    private companion object {
        const val OPENING_MS = 3_000L
    }
}
