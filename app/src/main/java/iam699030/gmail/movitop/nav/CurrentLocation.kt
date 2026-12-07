package iam699030.gmail.movitop.nav

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import iam699030.gmail.movitop.data.GeoPoint
import iam699030.gmail.movitop.data.GeocodePlace
import iam699030.gmail.movitop.data.ManualLocationRepository
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Single place that decides what "my current location" means, so the home
 * map, the search screen's "my location" row and anything else agree —
 * including on devices with no GPS receiver at all.
 *
 * - Device **with** GPS: live fix (GPS raced against network location, see
 *   [LocationTracker]) for up to [LocationTracker.ONE_SHOT_FIX_TIMEOUT_MS],
 *   then the manual address from Settings.
 * - Device **without** GPS: the manual address from Settings is the primary
 *   source and is returned instantly. Only when none is set, and permission
 *   was already granted, is a short network-location attempt made.
 */
object CurrentLocation {

    enum class Source { LIVE, MANUAL_FALLBACK, MANUAL_NO_GPS }

    data class Result(val point: GeoPoint, val source: Source, val manualPlace: GeocodePlace? = null)

    fun hasGps(context: Context): Boolean = LocationTracker.hasGpsHardware(context)

    fun hasPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    fun manualPlace(context: Context): GeocodePlace? = ManualLocationRepository(context).get()

    /**
     * Whether asking for the location permission is worth interrupting the
     * user for: never on a GPS-less device that already has a manual
     * address (it would add nothing), otherwise only when not yet granted.
     */
    fun shouldRequestPermission(context: Context): Boolean {
        if (hasPermission(context)) return false
        if (!hasGps(context) && manualPlace(context) != null) return false
        return true
    }

    suspend fun resolve(context: Context): Result? {
        val manual = manualPlace(context)
        val gps = hasGps(context)

        if (!gps && manual != null) {
            return Result(GeoPoint(manual.lat, manual.lon), Source.MANUAL_NO_GPS, manual)
        }

        if (hasPermission(context)) {
            val timeout = if (gps) LocationTracker.ONE_SHOT_FIX_TIMEOUT_MS else LocationTracker.NETWORK_ONLY_FIX_TIMEOUT_MS
            val fix = withTimeoutOrNull(timeout) {
                LocationTracker(context.applicationContext).updates(includeNetwork = true).firstOrNull()
            }
            if (fix != null) return Result(fix, Source.LIVE)
        }

        return manual?.let { Result(GeoPoint(it.lat, it.lon), Source.MANUAL_FALLBACK, it) }
    }
}
