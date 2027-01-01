package app.conduit.android.launch

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import androidx.core.graphics.createBitmap
import app.conduit.android.R
import app.conduit.android.data.MiniAppLimits
import app.conduit.android.data.tr
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Reads one frame of the screen for [MiniAppScreen] and stops at once. It is
 * a foreground service of type `mediaProjection`, which Android 14 and newer
 * require before the projection may be used; the grant it reads with comes
 * from Android's own question, asked before every picture.
 */
class MiniAppScreenService : Service() {
    private val done = AtomicBoolean(false)
    private var thread: HandlerThread? = null
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannel(this)
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        } else {
            0
        }
        val entered = runCatching {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(this), type)
        }.isSuccess
        if (!entered) {
            finish(null)
            return START_NOT_STICKY
        }
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        val resultData = intent?.let { IntentCompat.getParcelableExtra(it, EXTRA_RESULT_DATA, Intent::class.java) }
        if (resultCode != Activity.RESULT_OK || resultData == null) {
            finish(null)
            return START_NOT_STICKY
        }
        val worker = HandlerThread("conduit-mini-app-screen").apply { start() }
        thread = worker
        val handler = Handler(worker.looper)
        handler.postDelayed({ begin(resultCode, resultData, handler) }, SETTLE_DELAY_MS)
        handler.postDelayed({ finish(null) }, TIMEOUT_MS)
        return START_NOT_STICKY
    }

    private fun begin(resultCode: Int, resultData: Intent, handler: Handler) {
        if (done.get()) return
        val manager = getSystemService(MediaProjectionManager::class.java)
        val mediaProjection = runCatching { manager?.getMediaProjection(resultCode, resultData) }.getOrNull()
        if (mediaProjection == null) {
            finish(null)
            return
        }
        projection = mediaProjection
        mediaProjection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                finish(null)
            }
        }, handler)
        val (width, height, densityDpi) = displaySize()
        if (width <= 0 || height <= 0) {
            finish(null)
            return
        }
        val image = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        reader = image
        image.setOnImageAvailableListener({ frame(it) }, handler)
        val virtual = runCatching {
            mediaProjection.createVirtualDisplay(
                DISPLAY_NAME, width, height, densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, image.surface, null, handler,
            )
        }.getOrNull()
        if (virtual == null) {
            finish(null)
            return
        }
        display = virtual
    }

    private fun frame(source: ImageReader) {
        if (done.get()) return
        val shot = runCatching {
            val image = source.acquireLatestImage() ?: return finish(null)
            image.use { picture ->
                val plane = picture.planes.firstOrNull() ?: return finish(null)
                if (plane.pixelStride != PIXEL_STRIDE) return finish(null)
                val pixels = ScreenCaptureStride.stripRowPadding(
                    plane.buffer, picture.width, picture.height, plane.pixelStride, plane.rowStride,
                )
                val full = createBitmap(picture.width, picture.height, Bitmap.Config.ARGB_8888)
                try {
                    full.copyPixelsFromBuffer(ByteBuffer.wrap(pixels))
                    val fitted = fitted(full)
                    try {
                        ByteArrayOutputStream().use { out ->
                            if (!fitted.compress(Bitmap.CompressFormat.PNG, 100, out)) return finish(null)
                            MiniAppScreen.Shot(fitted.width, fitted.height, out.toByteArray())
                        }
                    } finally {
                        if (fitted !== full) fitted.recycle()
                    }
                } finally {
                    full.recycle()
                }
            }
        }.getOrNull()
        finish(shot)
    }

    /** [source] itself when it fits, else a copy scaled to [MiniAppLimits.MAX_SCREENSHOT_SIDE] on its longest side. */
    private fun fitted(source: Bitmap): Bitmap {
        val longest = maxOf(source.width, source.height)
        if (longest <= MiniAppLimits.MAX_SCREENSHOT_SIDE) return source
        val scale = MiniAppLimits.MAX_SCREENSHOT_SIDE.toFloat() / longest
        val width = maxOf(1, (source.width * scale).toInt())
        val height = maxOf(1, (source.height * scale).toInt())
        return Bitmap.createScaledBitmap(source, width, height, true)
    }

    private fun displaySize(): Triple<Int, Int, Int> {
        val metrics = resources.displayMetrics
        val densityDpi = metrics.densityDpi.coerceAtLeast(1)
        val bounds = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            getSystemService(WindowManager::class.java)?.currentWindowMetrics?.bounds
        } else {
            null
        }
        return if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
            Triple(bounds.width(), bounds.height(), densityDpi)
        } else {
            Triple(metrics.widthPixels, metrics.heightPixels, densityDpi)
        }
    }

    private fun finish(shot: MiniAppScreen.Shot?) {
        if (!done.compareAndSet(false, true)) return
        MiniAppScreen.delivered(shot)
        reader?.let { image ->
            runCatching { image.setOnImageAvailableListener(null, null) }
            runCatching { image.close() }
        }
        reader = null
        runCatching { display?.release() }
        display = null
        runCatching { projection?.stop() }
        projection = null
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        stopSelf()
        thread?.quitSafely()
    }

    override fun onDestroy() {
        if (!done.get()) finish(null)
        super.onDestroy()
    }

    companion object {
        const val CHANNEL = "mini_app_screen"
        const val NOTIFICATION_ID = 42220
        private const val DISPLAY_NAME = "ConduitMiniAppScreen"
        private const val PIXEL_STRIDE = 4
        private const val SETTLE_DELAY_MS = 250L
        private const val TIMEOUT_MS = 4_000L
        private const val EXTRA_RESULT_CODE = "result_code"
        private const val EXTRA_RESULT_DATA = "result_data"

        fun intent(context: Context, resultCode: Int, data: Intent): Intent =
            Intent(context, MiniAppScreenService::class.java).apply {
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
            }

        fun ensureChannel(context: Context) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (manager.getNotificationChannel(CHANNEL) != null) return
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, tr("Pictures of the screen"), NotificationManager.IMPORTANCE_LOW).apply {
                    setShowBadge(false)
                    enableLights(false)
                    enableVibration(false)
                    setSound(null, null)
                },
            )
        }

        fun buildNotification(context: Context): Notification =
            NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_conduit)
                .setContentTitle(tr("Capturing screen…"))
                .setOngoing(true)
                .setSilent(true)
                .setShowWhen(false)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .build()
    }
}
