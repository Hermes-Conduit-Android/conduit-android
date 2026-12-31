package app.conduit.android.launch

import android.app.Activity
import android.hardware.ConsumerIrManager
import app.conduit.android.data.tr
import org.json.JSONArray
import org.json.JSONObject

/**
 * The phone's infrared emitter for one open mini app, from `hermes.device.ir`:
 * the carrier frequencies it can send and one burst pattern. `TRANSMIT_IR` is
 * an ordinary install permission, so only the user's answer for the app
 * guards it; a phone without an emitter is told so.
 */
internal class MiniAppInfrared(private val activity: Activity) {
    fun ir(options: JSONObject): JSONObject = when (val op = options.optString("op").ifEmpty { SEND }) {
        CARRIERS -> carriers()
        SEND -> send(options)
        else -> throw MiniAppRefusal(tr("Ask to send or for carriers."))
    }

    private fun manager(): ConsumerIrManager {
        val manager = runCatching { activity.applicationContext.getSystemService(ConsumerIrManager::class.java) }.getOrNull()
        if (manager == null || runCatching { manager.hasIrEmitter() }.getOrDefault(false).not()) {
            throw MiniAppRefusal(tr("This phone can't send infrared signals."))
        }
        return manager
    }

    private fun carriers(): JSONObject {
        val items = JSONArray()
        runCatching { manager().carrierFrequencies }.getOrNull().orEmpty().forEach { range ->
            items.put(JSONObject().put("min", range.minFrequency).put("max", range.maxFrequency))
        }
        return JSONObject().put("items", items)
    }

    private fun send(options: JSONObject): JSONObject {
        val carrier = options.optInt("carrierHz", -1)
        if (carrier !in MIN_CARRIER..MAX_CARRIER) {
            throw MiniAppRefusal(tr("Give an infrared frequency in hertz, such as 38000."))
        }
        val pattern = micros(options.optJSONArray("pattern"))
        val manager = manager()
        try {
            manager.transmit(carrier, pattern)
        } catch (_: RuntimeException) {
            throw MiniAppRefusal(tr("Couldn't send that infrared signal."))
        }
        return JSONObject().put("sent", true)
    }

    companion object {
        private const val SEND = "send"
        private const val CARRIERS = "carriers"
        private const val MIN_CARRIER = 20_000
        private const val MAX_CARRIER = 60_000
        private const val MAX_STEPS = 1000
        private const val MAX_TOTAL_MS = 2000

        /**
         * The pattern pages give in milliseconds, as the microseconds Android
         * sends: on and off, starting and ending with on, and under two seconds
         * in all (Android drops longer signals).
         */
        internal fun micros(given: JSONArray?): IntArray {
            val bad = tr("Give the pattern as on and off times in milliseconds, starting and ending with on.")
            if (given == null || given.length() !in 1..MAX_STEPS || given.length() % 2 == 0) throw MiniAppRefusal(bad)
            val pattern = IntArray(given.length())
            var total = 0L
            for (index in 0 until given.length()) {
                val ms = given.optLong(index, -1)
                if (ms < 0 || ms >= MAX_TOTAL_MS) throw MiniAppRefusal(bad)
                total += ms
                if (total >= MAX_TOTAL_MS) throw MiniAppRefusal(tr("Keep the whole pattern under 2 seconds."))
                pattern[index] = (ms * 1000).toInt()
            }
            return pattern
        }
    }
}
