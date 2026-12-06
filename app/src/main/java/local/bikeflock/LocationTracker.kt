package local.bikeflock

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock

/** Platform GPS only (no Play Services). Keeps the latest fix. */
class LocationTracker(context: Context, private val onUpdate: (Location) -> Unit) {
    private val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    @Volatile var last: Location? = null; private set

    private val listener = object : LocationListener {
        override fun onLocationChanged(l: Location) {
            // Prefer GPS; accept network fixes only if we have nothing better and recent.
            val cur = last
            if (cur == null || l.provider == LocationManager.GPS_PROVIDER || ageMs(cur) > 10_000) {
                last = l; onUpdate(l)
            }
        }
        @Deprecated("old API") override fun onStatusChanged(p: String?, s: Int, b: Bundle?) {}
        override fun onProviderEnabled(p: String) {}
        override fun onProviderDisabled(p: String) {}
    }

    @SuppressLint("MissingPermission")
    fun start() {
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            try {
                if (lm.isProviderEnabled(p)) {
                    lm.requestLocationUpdates(p, 1000L, 0f, listener, Looper.getMainLooper())
                    lm.getLastKnownLocation(p)?.let { if (last == null) last = it }
                }
            } catch (_: SecurityException) {
            } catch (_: IllegalArgumentException) {}
        }
    }

    fun stop() = lm.removeUpdates(listener)

    fun gpsEnabled() = try { lm.isProviderEnabled(LocationManager.GPS_PROVIDER) } catch (_: Exception) { false }

    companion object {
        fun ageMs(l: Location) = (SystemClock.elapsedRealtimeNanos() - l.elapsedRealtimeNanos) / 1_000_000
    }
}
