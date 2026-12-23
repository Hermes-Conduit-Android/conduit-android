package app.conduit.android.computer

import android.content.Context
import app.conduit.android.push.DashboardRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import java.time.LocalDate

/**
 * Conduit for desktop, offered from here (iOS `OtherAppOffer`). Chats shows a card once, only where no Conduit for
 * desktop has used this Hermes and this phone never paired a computer, after Conduit was used on three days. Sharing
 * its link or closing it retires it for good; Settings > Conduit for desktop is there at any time.
 */
class DesktopOffer(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("conduit_desktop_offer", Context.MODE_PRIVATE)

    /** Whether Chats shows the card now, for the dashboard [request] reaches. */
    suspend fun shouldOffer(request: DashboardRequest?): Boolean {
        val days = noteDayUsed()
        if (retired() || days < DAYS_BEFORE_OFFER) return false
        return desktopSeen(request) == false && !retired()
    }

    /** Notes [today] as a day Conduit was used and answers how many days that makes, counted up to three. */
    fun noteDayUsed(today: LocalDate = LocalDate.now()): Int {
        val days = prefs.getStringSet(DAYS, null).orEmpty()
        if (days.size >= DAYS_BEFORE_OFFER || today.toString() in days) return days.size
        prefs.edit().putStringSet(DAYS, days + today.toString()).apply()
        return days.size + 1
    }

    /** The card was used or closed, or a computer paired from this phone runs Conduit for desktop already. */
    fun retire() = prefs.edit().putBoolean(RETIRED, true).apply()

    private fun retired(): Boolean = prefs.getBoolean(RETIRED, false)

    companion object {
        const val DOWNLOAD_URL = "https://hermesconduit.app/desktop/"
        const val STATUS_PATH = "/api/plugins/conduit_push/link-status"
        private const val DAYS_BEFORE_OFFER = 3
        private const val DAYS = "days"
        private const val RETIRED = "retired"
        private const val STATUS_TIMEOUT_MS = 8_000L

        /** Whether Conduit for desktop has used this Hermes; null when its plugin is older than 0.207 or can't say. */
        suspend fun desktopSeen(request: DashboardRequest?): Boolean? = try {
            withTimeoutOrNull(STATUS_TIMEOUT_MS) { request?.request("GET", STATUS_PATH, "default", emptyList(), null) }?.let(::seen)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

        private fun seen(status: JsonObject): Boolean? {
            val desktop = (status["clients"] as? JsonObject)?.get("desktop") as? JsonObject ?: return null
            fun number(name: String) = (desktop[name] as? JsonPrimitive)?.doubleOrNull
            return number("seen_at") != null || (number("open_sockets") ?: 0.0) > 0
        }
    }
}
