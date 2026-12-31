package app.conduit.android.launch

import android.app.Activity
import android.app.AlertDialog
import android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
import app.conduit.android.ConduitApp
import app.conduit.android.data.MiniAppFeature
import app.conduit.android.data.MiniAppRecord
import app.conduit.android.data.MiniAppStore
import app.conduit.android.data.MiniAppStore.Slot
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import kotlin.coroutines.resume
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/**
 * `hermes.device` for one open mini app: what its page may use of the phone,
 * one [MiniAppFeature] at a time, each only after the user allowed it for this
 * app. The answer is kept with the app ([MiniAppRecord.permissions]). What
 * goes on, like a brighter screen, ends when the page stops it or loads again,
 * when the app closes, or when the user takes the permission back.
 */
class MiniAppDevice(private val activity: Activity, private val loaded: MiniAppRecord) {
    private class Running(val call: String, val stop: () -> Unit)

    private val calls = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val asking = Mutex()

    /** One per feature: starting it again replaces the last one, so a page can't pile them up. */
    private val running = mutableMapOf<MiniAppFeature, Running>()

    /** One message from the page: `{id, device, options}` starts a feature, `{stop: id}` ends what that call started. */
    fun receive(message: JSONObject, reply: (JSONObject) -> Unit) {
        val call = message.optString("id")
        if (message.has("stop")) return stop(running.keys.filter { running[it]?.call == message.optString("stop") })
        val feature = MiniAppFeature.entries.firstOrNull { it.id == message.optString("device") } ?: return
        calls.launch {
            val refused = asking.withLock { refusal(feature) }
            if (refused == null) {
                stop(listOf(feature))
                running[feature] = Running(call, start(feature, message.optJSONObject("options") ?: JSONObject()))
            }
            reply(JSONObject().put("id", call).put("ok", refused == null).put("text", refused).put("stops", true))
        }
    }

    /** The page loads again, or the app closes: nothing it asked for or started goes on. */
    fun reset() {
        calls.coroutineContext.cancelChildren()
        stop(running.keys.toList())
    }

    /** Ends what the user no longer allows. */
    fun stopRevoked() {
        val allowed = MiniAppStore.get(activity, loaded.id)?.permissions.orEmpty()
        stop(running.keys.filter { allowed[it.id] != true })
    }

    private fun stop(features: List<MiniAppFeature>) = features.forEach { running.remove(it)?.stop?.invoke() }

    /**
     * Why the app may not use [feature] now, or null. Asks the user the first
     * time, then checks everything again. All on the main thread, so nothing
     * changes between the last check and the start.
     */
    private suspend fun refusal(feature: MiniAppFeature): String? {
        while (true) {
            val slot = MiniAppStore.slot(activity, loaded.id)
            if (slot == Slot.Unreadable) return tr("Conduit can't read this app right now. Try again.")
            val record = (slot as? Slot.Saved)?.record?.takeIf { it.instance == loaded.instance } ?: return tr("This app was removed")
            if (MiniAppAsk.locked(activity.application as ConduitApp, record)) return tr("Open Conduit and unlock it, then try again")
            when (record.permissions[feature.id]) {
                true -> return null
                false -> return tr("This app isn't allowed to do that. You can allow it in Settings > Mini apps.")
                null -> {
                    val allowed = ask(feature, record.spec.title)
                    val saved = MiniAppStore.setPermission(activity, record.id, record.instance, feature, allowed)
                    if (!saved) return tr("Couldn’t save that change. Try again.")
                }
            }
        }
    }

    private suspend fun ask(feature: MiniAppFeature, title: String): Boolean = suspendCancellableCoroutine { answer ->
        // Two quick taps can both arrive.
        fun done(allowed: Boolean) {
            if (answer.isActive) answer.resume(allowed)
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(trf("Allow “%s” to do this?", title))
            .setMessage(feature.label())
            .setPositiveButton(tr("Allow")) { _, _ -> done(true) }
            .setNegativeButton(tr("Deny")) { _, _ -> done(false) }
            .setOnCancelListener { done(false) }
            .create()
        dialog.setCanceledOnTouchOutside(false)
        dialog.show()
        // A page could ask just as its own button in the same place is tapped, or cover this with an alert() of its own.
        val allow = dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply { isEnabled = false }
        val enable = Runnable { allow.isEnabled = true }
        allow.viewTreeObserver.addOnWindowFocusChangeListener { inFront ->
            allow.removeCallbacks(enable)
            allow.isEnabled = false
            if (inFront) allow.postDelayed(enable, ALLOW_DELAY_MS)
        }
        answer.invokeOnCancellation { dialog.dismiss() }
    }

    /** Starts [feature]; the result ends it. */
    private fun start(feature: MiniAppFeature, options: JSONObject): () -> Unit = when (feature) {
        MiniAppFeature.BRIGHTNESS -> {
            // Never fully dark, which would look like the phone is off. NaN gives the least too.
            val level = options.optDouble("level", 1.0).let { if (it > MIN_BRIGHTNESS) minOf(it, 1.0) else MIN_BRIGHTNESS }
            setBrightness(level.toFloat());
            { setBrightness(BRIGHTNESS_OVERRIDE_NONE) }
        }
    }

    private fun setBrightness(level: Float) {
        activity.window.attributes = activity.window.attributes.apply { screenBrightness = level }
    }

    private companion object {
        const val ALLOW_DELAY_MS = 500L
        const val MIN_BRIGHTNESS = 0.05
    }
}
