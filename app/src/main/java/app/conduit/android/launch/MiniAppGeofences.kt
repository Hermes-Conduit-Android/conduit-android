package app.conduit.android.launch

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import app.conduit.android.ConduitApp
import app.conduit.android.data.MiniAppFeature
import app.conduit.android.data.MiniAppRecord
import app.conduit.android.data.MiniAppStore
import app.conduit.android.data.tr
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingEvent
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.location.LocationServices
import java.util.UUID
import org.json.JSONObject

/**
 * Places an open mini app watches with Play services geofences: the phone
 * wakes Conduit when it enters or leaves a circle the page drew. Each watch
 * belongs to the page that asked (its app and instance), carries its own
 * request id, and is removed when the page calls its stop function, the app
 * is reloaded or removed, or the user takes the permission back. While the
 * app is left on screen the geofence goes on; with the page gone, a
 * transition is dropped and the geofence removed.
 */
object MiniAppGeofences {
    /** One watched circle; its request id is this page's alone. */
    data class Place(
        val id: String,
        val instance: String,
        val requestId: String,
        val latitude: Double,
        val longitude: Double,
        val radius: Float,
        val enter: Boolean,
        val exit: Boolean,
    )

    private data class Watched(val place: Place, val onEvent: (JSONObject) -> Unit)

    private val watched = LinkedHashMap<String, Watched>()

    /** Adds one geofence with Play services; [done] receives whether it was accepted. Replaceable in tests (Robolectric has no Play services). */
    @Volatile
    var add: (Context, Place, (Boolean) -> Unit) -> Unit = ::addWithPlay

    /** Removes one geofence by its request id. Replaceable in tests. */
    @Volatile
    var remove: (Context, String) -> Unit = ::removeWithPlay

    /** Removes every geofence registered for an app instance. Replaceable in tests. */
    @Volatile
    var clear: (Context, String, String) -> Unit = ::clearWithPlay

    /** Whether App Lock hides the app's transitions. Replaceable in tests. */
    @Volatile
    var locked: (Context, MiniAppRecord) -> Boolean = { context, record ->
        val app = context.applicationContext as? ConduitApp
        app != null && MiniAppAsk.locked(app, record)
    }

    /** A request id no other watch shares. */
    fun newRequestId(): String = "g" + UUID.randomUUID().toString().replace("-", "").take(16)

    /** Starts watching [place] for the page; transitions go to [onEvent] as `{ transition, time }`. */
    fun watch(context: Context, place: Place, onEvent: (JSONObject) -> Unit) {
        val entry = Watched(place, onEvent)
        synchronized(watched) { watched[place.requestId] = entry }
        val app = context.applicationContext
        add(app, place) { ok ->
            if (!ok) {
                val still = synchronized(watched) { watched[place.requestId] === entry }
                if (still) {
                    synchronized(watched) { watched.remove(place.requestId) }
                    onEvent(JSONObject().put("error", tr("Couldn't watch that place. Try again.")))
                }
            }
        }
    }

    /** The page stopped the watch: no more transitions, and the geofence is gone. */
    fun stop(context: Context, place: Place) {
        synchronized(watched) { watched.remove(place.requestId) }
        remove(context.applicationContext, place.requestId)
    }

    /** The app left, was replaced or lost the permission: every watch it had ends. */
    fun forget(context: Context, id: String, instance: String) {
        synchronized(watched) {
            watched.entries.removeAll { it.value.place.id == id && it.value.place.instance == instance }
        }
        clear(context.applicationContext, id, instance)
    }

    /** A watched place fired for the app [id] (its [instance]): handed to its page when still allowed and unlocked. */
    fun transition(context: Context, id: String, instance: String, requestId: String, enter: Boolean, time: Long) {
        val entry = synchronized(watched) { watched[requestId] }
        if (entry == null || entry.place.id != id || entry.place.instance != instance) {
            remove(context.applicationContext, requestId) // A geofence from a page that is gone.
            return
        }
        val record = MiniAppStore.get(context, id)?.takeIf { it.instance == instance }
        if (record == null || record.permissions[MiniAppFeature.GEOFENCE.id] != true) {
            synchronized(watched) { watched.remove(requestId) }
            remove(context.applicationContext, requestId)
            return
        }
        if (locked(context, record)) return
        entry.onEvent(JSONObject().put("transition", if (enter) "enter" else "exit").put("time", time))
    }

    @SuppressLint("MissingPermission") // Checked by MiniAppDevice (geofence: precise location and all-the-time location) before this is called.
    private fun addWithPlay(context: Context, place: Place, done: (Boolean) -> Unit) {
        val start = runCatching {
            val types = (if (place.enter) Geofence.GEOFENCE_TRANSITION_ENTER else 0) or
                (if (place.exit) Geofence.GEOFENCE_TRANSITION_EXIT else 0)
            val geofence = Geofence.Builder()
                .setRequestId(place.requestId)
                .setCircularRegion(place.latitude, place.longitude, place.radius)
                .setExpirationDuration(Geofence.NEVER_EXPIRE)
                .setTransitionTypes(types)
                .build()
            val request = GeofencingRequest.Builder()
                .setInitialTrigger(0)
                .addGeofences(listOf(geofence))
                .build()
            LocationServices.getGeofencingClient(context)
                .addGeofences(request, pendingIntent(context, place.id, place.instance))
                .addOnSuccessListener { done(true) }
                .addOnFailureListener { done(false) }
        }.isSuccess
        if (!start) done(false)
    }

    private fun removeWithPlay(context: Context, requestId: String) {
        runCatching { LocationServices.getGeofencingClient(context).removeGeofences(listOf(requestId)) }
    }

    private fun clearWithPlay(context: Context, id: String, instance: String) {
        if (!MiniAppAccess.playServices(context)) return
        runCatching { LocationServices.getGeofencingClient(context).removeGeofences(pendingIntent(context, id, instance)) }
    }

    private fun pendingIntent(context: Context, id: String, instance: String): PendingIntent {
        val intent = Intent(context, MiniAppGeofenceReceiver::class.java)
            .setData(
                Uri.Builder().scheme("conduit-miniapp").authority("geofence")
                    .appendPath(id).appendPath(instance).build(),
            )
            .putExtra(MiniAppGeofenceReceiver.EXTRA_ID, id)
            .putExtra(MiniAppGeofenceReceiver.EXTRA_INSTANCE, instance)
        return PendingIntent.getBroadcast(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}

/** A place a mini app watched was entered or left: Play services wakes Conduit for it. */
class MiniAppGeofenceReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val event = GeofencingEvent.fromIntent(intent) ?: return
        if (event.hasError()) return
        val transition = event.geofenceTransition
        val enter = transition == Geofence.GEOFENCE_TRANSITION_ENTER
        if (!enter && transition != Geofence.GEOFENCE_TRANSITION_EXIT) return
        val id = intent.getStringExtra(EXTRA_ID) ?: return
        val instance = intent.getStringExtra(EXTRA_INSTANCE) ?: return
        val time = event.triggeringLocation?.time ?: System.currentTimeMillis()
        event.triggeringGeofences.orEmpty().forEach { geofence ->
            MiniAppGeofences.transition(context.applicationContext, id, instance, geofence.requestId, enter, time)
        }
    }

    companion object {
        const val EXTRA_ID = "app.conduit.android.miniapp.GEOFENCE_ID"
        const val EXTRA_INSTANCE = "app.conduit.android.miniapp.GEOFENCE_INSTANCE"
    }
}
