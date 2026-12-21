package app.conduit.android.launch

import android.appwidget.AppWidgetManager
import android.content.Context
import app.conduit.android.ConduitApp
import app.conduit.android.data.AgentWidgetLogic
import app.conduit.android.data.AgentWidgetStore
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Bounded real-time tick loop for interactive home-screen widgets (games like
 * Flappy Bird / Snake, live timers, animations). Runs on [ConduitApp.appScope]
 * while the user is actively interacting, and auto-pauses after idle timeout,
 * `stop_tick`, widget removal, or App Lock so battery is never wasted.
 */
object AgentWidgetTicker {
    private const val FAST_IDLE_TIMEOUT_MS = 45_000L
    private const val SLOW_IDLE_TIMEOUT_MS = 60 * 60_000L

    private val jobs = ConcurrentHashMap<String, Job>()
    private val lastTouch = ConcurrentHashMap<String, Long>()
    private val inAppPreview = ConcurrentHashMap.newKeySet<String>()

    fun setInAppPreview(context: Context, widgetId: String, active: Boolean) {
        if (active) {
            inAppPreview.add(widgetId)
        } else {
            inAppPreview.remove(widgetId)
            if (AgentWidgetStore.get(context, widgetId)?.appWidgetId == null) stop(widgetId)
        }
    }

    fun touch(widgetId: String, now: Long = System.currentTimeMillis()) {
        lastTouch[widgetId] = now
    }

    fun isRunning(widgetId: String): Boolean = jobs[widgetId]?.isActive == true

    fun start(context: Context, widgetId: String) {
        val app = context.applicationContext as? ConduitApp ?: return
        val record = AgentWidgetStore.get(context, widgetId) ?: return
        val tickMs = (record.spec.tickMs ?: 200).coerceIn(120, 5_000).toLong()
        if (record.spec.onTick.isEmpty()) return
        val nonce = record.nonce
        touch(widgetId)
        jobs.remove(widgetId)?.cancel()

        val job = app.appScope.launch {
            val idleLimit = if (tickMs < 900L) FAST_IDLE_TIMEOUT_MS else SLOW_IDLE_TIMEOUT_MS
            try {
                while (isActive) {
                    delay(tickMs)
                    if (AgentWidgetProvider.isLocked(app)) break
                    val current = AgentWidgetStore.get(app, widgetId)
                    if (current == null || current.nonce != nonce) break
                    if (current.appWidgetId == null && !inAppPreview.contains(widgetId)) break
                    val last = lastTouch[widgetId] ?: 0L
                    if (System.currentTimeMillis() - last > idleLimit) break
                    var shouldStop = false
                    val updated = AgentWidgetStore.updateState(app, widgetId, nonce) { st ->
                        val (nextState, res) = AgentWidgetLogic.runTick(current.spec, st)
                        if (res.stopTick) shouldStop = true
                        nextState
                    } ?: break
                    updated.appWidgetId?.let { placement ->
                        AppWidgetManager.getInstance(app).updateAppWidget(placement, AgentWidgetProvider.views(app, placement))
                    }
                    if (shouldStop) break
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // Stop cleanly on any unexpected launcher/IPC error.
            } finally {
                jobs.remove(widgetId, coroutineContext[Job])
            }
        }
        jobs[widgetId] = job
    }

    fun stop(widgetId: String) {
        jobs.remove(widgetId)?.cancel()
    }

    fun stopAll() {
        jobs.keys.toList().forEach { jobs.remove(it)?.cancel() }
    }
}
