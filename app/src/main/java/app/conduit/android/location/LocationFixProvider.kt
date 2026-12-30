package app.conduit.android.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.core.location.LocationListenerCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.Executor
import kotlin.coroutines.resume

/**
 * Takes one position with the platform's LocationManager (no Google Play services
 * needed), after iOS `LocationFixProvider`, and names the area on the phone
 * (Geocoder). Runtime permission is the caller's: this only reads what the phone
 * allows right now.
 */
class LocationFixProvider(private val context: Context) {

    /** What Android lets this app read now. */
    enum class Access { NONE, APPROXIMATE, PRECISE }

    fun access(): Access = when {
        granted(Manifest.permission.ACCESS_FINE_LOCATION) -> Access.PRECISE
        granted(Manifest.permission.ACCESS_COARSE_LOCATION) -> Access.APPROXIMATE
        else -> Access.NONE
    }

    private fun granted(permission: String) = ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    /**
     * Whether Android lets this app use location in the background ("all
     * the time"), which geofences and Walking past need. Before API 29 the
     * fine permission implied it, so fine granted counts as granted there.
     */
    fun backgroundGranted(): Boolean =
        if (Build.VERSION.SDK_INT < 29) {
            access() == Access.PRECISE
        } else {
            granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        }

    /** A fresh position, or the last one the phone knows when none comes in [timeoutMs]; null when there is none or no permission. */
    @SuppressLint("MissingPermission")
    suspend fun currentFix(timeoutMs: Long = 12_000): LocationRawFix? {
        if (access() == Access.NONE) return null
        val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        val provider = bestProvider(manager) ?: return null
        val fresh: Location? = if (Build.VERSION.SDK_INT >= 30) {
            withTimeoutOrNull(timeoutMs) { suspendCancellableCoroutine { cont ->
                val cancel = CancellationSignal()
                cont.invokeOnCancellation { cancel.cancel() }
                manager.getCurrentLocation(provider, cancel, Executor { it.run() }) { cont.resume(it) }
            } }
        } else {
            null
        }
        val location = fresh ?: runCatching { manager.getLastKnownLocation(provider) }.getOrNull()
        return location?.let {
            LocationRawFix(
                latitude = it.latitude,
                longitude = it.longitude,
                accuracy = if (it.hasAccuracy()) it.accuracy.toDouble().coerceAtLeast(0.0) else 100.0,
                timestampMillis = it.time,
                speed = if (it.hasSpeed()) it.speed.toDouble() else null,
                course = if (it.hasBearing()) it.bearing.toDouble() else null,
            )
        }
    }

    /** Gives [onFix] each new position, at most one every [everyMs], until the result is called; null when location is off or not allowed. */
    @SuppressLint("MissingPermission")
    fun watch(precise: Boolean, everyMs: Long, onFix: (Location) -> Unit): (() -> Unit)? {
        if (access() == Access.NONE) return null
        val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        val provider = bestProvider(manager, precise && access() == Access.PRECISE) ?: return null
        val listener = LocationListenerCompat { onFix(it) }
        manager.requestLocationUpdates(provider, everyMs, 0f, listener, Looper.getMainLooper())
        return { manager.removeUpdates(listener) }
    }

    private fun bestProvider(manager: LocationManager, precise: Boolean = access() == Access.PRECISE): String? {
        val candidates = buildList {
            if (Build.VERSION.SDK_INT >= 31) add(LocationManager.FUSED_PROVIDER)
            if (precise) add(LocationManager.GPS_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
            if (!precise && access() == Access.PRECISE) add(LocationManager.GPS_PROVIDER)
        }
        return candidates.firstOrNull { runCatching { manager.isProviderEnabled(it) }.getOrDefault(false) }
    }

    /** Neighbourhood, city and country for a position, from the phone's own geocoder; null when it has none. */
    suspend fun area(latitude: Double, longitude: Double): LocationArea? = withContext(Dispatchers.IO) {
        if (!Geocoder.isPresent()) return@withContext null
        val geocoder = Geocoder(context, Locale.getDefault())
        val address: Address? = try {
            if (Build.VERSION.SDK_INT >= 33) {
                withTimeoutOrNull(6_000) { suspendCancellableCoroutine { cont ->
                    geocoder.getFromLocation(latitude, longitude, 1, object : Geocoder.GeocodeListener {
                        override fun onGeocode(addresses: MutableList<Address>) { cont.resume(addresses.firstOrNull()) }
                        override fun onError(errorMessage: String?) { cont.resume(null) }
                    })
                } }
            } else {
                @Suppress("DEPRECATION")
                geocoder.getFromLocation(latitude, longitude, 1)?.firstOrNull()
            }
        } catch (e: Exception) {
            null
        }
        address?.let {
            LocationArea(
                name = it.subLocality ?: it.featureName?.takeIf { f -> f != it.thoroughfare },
                locality = it.locality,
                region = it.adminArea,
                country = it.countryName,
                countryCode = it.countryCode,
            ).takeUnless { a -> a.isEmpty }
        }
    }
}
