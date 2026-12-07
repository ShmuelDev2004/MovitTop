package iam699030.gmail.movitop

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import java.io.File

/**
 * Picks which routing engine this device uses.
 *
 *  - [Engine.MOTIS] — the full on-device MOTIS server (libmotis.so, a native
 *    64-bit binary, reading a ~1.7GB graph). Street-accurate walking routes,
 *    but needs a 64-bit Android, plenty of RAM and several GB of storage.
 *  - [Engine.LITE] — the pure-Kotlin engine in [iam699030.gmail.movitop.lite]
 *    (RAPTOR over a ~35MB memory-mapped timetable). Same features in the app —
 *    route search, nearby departures, stop markers, place search, live
 *    navigation — with straight-line walking estimates instead of street
 *    routing. Runs on 32-bit devices, 1GB RAM and small storage.
 *
 * Automatic choice: LITE whenever MOTIS can't run (32-bit-only Android, or an
 * APK built without libmotis.so), on low-RAM devices, or when only lite data
 * is installed. The user can override it in Settings ([setPreference]).
 */
object EngineSupport {

    enum class Engine { MOTIS, LITE }

    enum class Preference { AUTO, LITE, FULL }

    /** Below this much RAM the full engine competes with the app itself for memory. */
    private const val MIN_RAM_FOR_MOTIS_BYTES = 2_500L * 1024 * 1024

    private const val PREFS_NAME = "engine_support"
    private const val KEY_PREFERENCE = "engine_preference"

    /** Whether the native MOTIS engine can run here at all (64-bit ABI and the binary present). */
    fun canRunMotis(context: Context): Boolean =
        Build.SUPPORTED_64_BIT_ABIS.isNotEmpty() &&
            File(context.applicationInfo.nativeLibraryDir, MotisBinaryManager.BINARY_NAME).let { it.isFile && it.length() > 0 }

    @Volatile
    private var lowEndCache: Boolean? = null

    /** Whether the device is small enough that the lite engine is the better default. */
    fun isLowEndDevice(context: Context): Boolean {
        lowEndCache?.let { return it }
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return (am.isLowRamDevice || info.totalMem in 1 until MIN_RAM_FOR_MOTIS_BYTES).also { lowEndCache = it }
    }

    fun engine(context: Context): Engine {
        if (!canRunMotis(context)) return Engine.LITE
        val hasMotisGraph = MotisForegroundService.hasMotisGraph(context)
        val hasLiteData = MotisForegroundService.hasLiteData(context)
        return when (preference(context)) {
            Preference.LITE -> Engine.LITE
            Preference.FULL -> Engine.MOTIS
            Preference.AUTO -> when {
                isLowEndDevice(context) -> Engine.LITE
                !hasMotisGraph && hasLiteData -> Engine.LITE
                else -> Engine.MOTIS
            }
        }
    }

    fun isLite(context: Context): Boolean = engine(context) == Engine.LITE

    fun preference(context: Context): Preference =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_PREFERENCE, null)
            ?.let { runCatching { Preference.valueOf(it) }.getOrNull() }
            ?: Preference.AUTO

    fun setPreference(context: Context, preference: Preference) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_PREFERENCE, preference.name).apply()
    }
}
