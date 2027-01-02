package app.conduit.android.launch

import android.annotation.SuppressLint
import android.app.Activity
import android.location.GnssStatus
import android.location.LocationManager
import android.location.OnNmeaMessageListener
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import app.conduit.android.data.tr
import org.json.JSONArray
import org.json.JSONObject

/**
 * The phone's GNSS receiver for an open mini app: which satellites it sees
 * and the raw NMEA sentences it hears. Each is its own stream until stopped;
 * the page was allowed to read raw satellite data first.
 */
internal class MiniAppRawGnss(private val activity: Activity) {

    /** Sends the satellites in view now, as `{ time, count, usedInFix, satellites: [...] }`, whenever the receiver reports a change. */
    @SuppressLint("MissingPermission") // Checked by MiniAppDevice (precise location) before this is called.
    fun watchStatus(send: (JSONObject) -> Unit): () -> Unit {
        val manager = manager()
        val callback = object : GnssStatus.Callback() {
            override fun onSatelliteStatusChanged(status: GnssStatus) {
                send(statusJson(status))
            }
        }
        val started = runCatching {
            if (Build.VERSION.SDK_INT >= 30) {
                manager.registerGnssStatusCallback(ContextCompat.getMainExecutor(activity), callback)
            } else {
                manager.registerGnssStatusCallback(callback, Handler(Looper.getMainLooper()))
            }
        }.getOrDefault(false)
        if (!started) throw MiniAppRefusal(tr("This phone can't read its satellite data"))
        return { runCatching { manager.unregisterGnssStatusCallback(callback) } }
    }

    /** Sends each raw NMEA sentence, as `{ sentence, time }`, until stopped. */
    @SuppressLint("MissingPermission") // Checked by MiniAppDevice (precise location) before this is called.
    fun watchNmea(send: (JSONObject) -> Unit): () -> Unit {
        val manager = manager()
        val listener = OnNmeaMessageListener { sentence, time ->
            send(JSONObject().put("sentence", sentence).put("time", time))
        }
        val started = runCatching {
            if (Build.VERSION.SDK_INT >= 30) {
                manager.addNmeaListener(ContextCompat.getMainExecutor(activity), listener)
            } else {
                manager.addNmeaListener(listener, Handler(Looper.getMainLooper()))
            }
        }.getOrDefault(false)
        if (!started) throw MiniAppRefusal(tr("This phone can't read its satellite data"))
        return { runCatching { manager.removeNmeaListener(listener) } }
    }

    private fun manager(): LocationManager =
        activity.getSystemService(LocationManager::class.java) ?: throw MiniAppRefusal(tr("This phone has no satellite navigation"))

    companion object {
        /** [status] as the page sees it: one entry per satellite, and how many took part in a fix. */
        internal fun statusJson(status: GnssStatus): JSONObject {
            val satellites = JSONArray()
            var used = 0
            for (i in 0 until status.satelliteCount) {
                if (status.usedInFix(i)) used++
                satellites.put(
                    JSONObject()
                        .put("svid", status.getSvid(i))
                        .put("constellation", constellation(status.getConstellationType(i)))
                        .put("azimuth", status.getAzimuthDegrees(i).toDouble())
                        .put("elevation", status.getElevationDegrees(i).toDouble())
                        .put("cn0", status.getCn0DbHz(i).toDouble())
                        .put("usedInFix", status.usedInFix(i)),
                )
            }
            return JSONObject()
                .put("time", System.currentTimeMillis())
                .put("count", status.satelliteCount)
                .put("usedInFix", used)
                .put("satellites", satellites)
        }

        private fun constellation(type: Int): String = when (type) {
            GnssStatus.CONSTELLATION_GPS -> "gps"
            GnssStatus.CONSTELLATION_SBAS -> "sbas"
            GnssStatus.CONSTELLATION_GLONASS -> "glonass"
            GnssStatus.CONSTELLATION_QZSS -> "qzss"
            GnssStatus.CONSTELLATION_BEIDOU -> "beidou"
            GnssStatus.CONSTELLATION_GALILEO -> "galileo"
            GnssStatus.CONSTELLATION_IRNSS -> "irnss"
            else -> "unknown"
        }
    }
}
