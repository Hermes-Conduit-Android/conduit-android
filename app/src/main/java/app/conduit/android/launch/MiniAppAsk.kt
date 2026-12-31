package app.conduit.android.launch

import app.conduit.android.ConduitApp
import app.conduit.android.data.AgentWidgetLogic
import app.conduit.android.data.AgentWidgetParse
import app.conduit.android.data.MiniAppPhotoException
import app.conduit.android.data.MiniAppPhotos
import app.conduit.android.data.MiniAppRecord
import app.conduit.android.data.MiniAppStore
import app.conduit.android.data.tr
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * One `hermes.ask`, the same whether it comes from Conduit's own viewer or
 * from an installed copy through the local web server. Calls for one app run
 * one at a time (they share a Hermes chat), only while the app is still the
 * instance the page loaded, only on the dashboard it was saved on, and never
 * while that dashboard is behind App Lock. Each is counted against the daily
 * cap before it is sent, and one whose photos can't be read isn't sent or counted.
 */
object MiniAppAsk {
    private val locks = ConcurrentHashMap<String, Mutex>()

    /** True while the app's dashboard (or Conduit as a whole) is behind App Lock. */
    fun locked(app: ConduitApp, record: MiniAppRecord): Boolean {
        if (app.appLock.locked.value) return true
        val saved = app.dashboardRegistry.entry(record.dashboardId)?.credentials() ?: app.credentialStore.load()
        return app.appLock.needsUnlock(saved)
    }

    /** True when the app's dashboard uses App Lock at all, so it must never run outside Conduit. */
    fun guardedByAppLock(app: ConduitApp, record: MiniAppRecord): Boolean =
        (app.dashboardRegistry.entry(record.dashboardId)?.credentials() ?: app.credentialStore.load())?.requireBiometric == true

    /** (ok, reply or a readable error) for [prompt], with its photos in base64, from the page of [loaded]. */
    suspend fun answer(
        app: ConduitApp,
        loaded: MiniAppRecord,
        prompt: String,
        images: List<String> = emptyList(),
        browser: Boolean = false,
    ): Pair<Boolean, String> =
        locks.getOrPut(loaded.id) { Mutex() }.withLock {
            try {
                ask(app, loaded, prompt, images, browser)
            } catch (e: MiniAppPhotoException) {
                false to e.message.orEmpty()
            } catch (_: IOException) {
                false to tr("Couldn't save the app's usage. Try again.")
            }
        }

    private fun isCurrent(app: ConduitApp, loaded: MiniAppRecord): Boolean =
        MiniAppStore.get(app, loaded.id)?.instance == loaded.instance

    private suspend fun ask(
        app: ConduitApp,
        loaded: MiniAppRecord,
        prompt: String,
        images: List<String>,
        browser: Boolean,
    ): Pair<Boolean, String> {
        val slot = withContext(Dispatchers.IO) { MiniAppStore.slot(app, loaded.id) }
        if (slot == MiniAppStore.Slot.Unreadable) return false to tr("Conduit can't read this app right now. Try again.")
        val record = (slot as? MiniAppStore.Slot.Saved)?.record?.takeIf { it.instance == loaded.instance }
            ?: return false to tr("This app was removed")
        // A browser call may have waited for its turn while App Lock was turned on; re-check at dispatch.
        if (browser && guardedByAppLock(app, record)) return false to tr("This app now opens only inside Conduit")
        if (locked(app, record)) return false to tr("Open Conduit and unlock it, then try again")
        fun allowed() = AgentWidgetLogic.ownsDashboard(record.dashboardId, app.dashboardRegistry.activeId()) &&
            isCurrent(app, record) && (!browser || !guardedByAppLock(app, record))
        if (!allowed()) return false to tr("Sign in to the dashboard this app was saved on")
        val text = prompt.trim().take(AgentWidgetParse.MAX_PROMPT)
        if (text.isEmpty()) return false to tr("Nothing to send")
        val photos = withContext(Dispatchers.Default) { MiniAppPhotos.prepare(images) }
        when (withContext(Dispatchers.IO) { MiniAppStore.reserveCall(app, record.id, record.instance) }) {
            MiniAppStore.Reservation.RESERVED -> Unit
            MiniAppStore.Reservation.DAILY_LIMIT -> return false to tr("Daily limit reached")
            MiniAppStore.Reservation.GONE -> return false to tr("This app was removed")
            MiniAppStore.Reservation.NOT_SAVED -> return false to tr("Couldn't save the app's usage. Try again.")
        }
        val reply = MiniAppPrompt.ask(app, record, text, photos) { allowed() }
            ?: return false to tr("The agent didn't answer in time")
        withContext(Dispatchers.IO) {
            MiniAppStore.noteSession(app, record.id, record.instance, reply.sessionId, reply.reused)
        }
        return true to reply.text
    }
}
