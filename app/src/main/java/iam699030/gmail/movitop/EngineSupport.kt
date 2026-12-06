package iam699030.gmail.movitop

import android.content.Context
import android.os.Build

/**
 * Whether this device can run the on-device MOTIS routing engine at all.
 *
 * MOTIS (libmotis.so) is built exclusively for 64-bit ABIs, and its graph
 * (~1.7 GB for Israel) could not be loaded by a 32-bit process on a 1–2 GB
 * device anyway. Everything else in the app is plain Kotlin and runs fine on
 * 32-bit hardware, so instead of refusing to install there, the APK also
 * ships an empty armeabi-v7a stub library (see build_stub_armeabi_v7a.sh) and
 * the app runs in **limited mode** on such devices:
 *
 *  - works: map, line schedules, Rav-Kav stations and POIs on the map,
 *    manual location selection, settings and data import;
 *  - disabled: route search, nearby departures, transit-stop markers and live
 *    navigation (all of which need MOTIS), with a clear message instead.
 *
 * [Build.SUPPORTED_64_BIT_ABIS] is empty on 32-bit-only devices, including
 * 64-bit-capable CPUs running a 32-bit-only Android build — which is exactly
 * the case where a 64-bit libmotis.so can't be executed.
 */
object EngineSupport {

    /** True when the MOTIS engine can run on this device (a 64-bit ABI is available). */
    val isSupported: Boolean by lazy { Build.SUPPORTED_64_BIT_ABIS.isNotEmpty() }

    /** True on 32-bit devices: route search and navigation are unavailable. */
    val isLimitedMode: Boolean get() = !isSupported

    private const val PREFS_NAME = "engine_support"
    private const val KEY_NOTICE_SEEN = "limited_mode_notice_seen"

    /** Whether the user already opened the limited-mode explanation (so the banner stops reappearing). */
    fun hasSeenLimitedModeNotice(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_NOTICE_SEEN, false)

    fun markLimitedModeNoticeSeen(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_NOTICE_SEEN, true).apply()
    }
}
