package iam699030.gmail.movitop.lite

import android.content.Context
import android.util.Log
import iam699030.gmail.movitop.MotisForegroundService
import iam699030.gmail.movitop.data.api.GeocodeDto
import iam699030.gmail.movitop.data.api.MotisApi
import iam699030.gmail.movitop.data.api.PlaceDto
import iam699030.gmail.movitop.data.api.PlanResponseDto
import iam699030.gmail.movitop.data.api.StopTimesResponseDto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader

/**
 * Process-wide holder of the lite engine's data, plus the [MotisApi] the app
 * talks to when [iam699030.gmail.movitop.EngineSupport] picks the lite engine.
 *
 * [api] returns a thin proxy rather than the engine itself, so repositories
 * created before a data import automatically use the newly imported data
 * (see [reload]), and so the CPU-bound routing work runs on a background
 * dispatcher instead of the caller's (often the main) thread.
 */
object LiteEngine {

    private const val TAG = "LiteEngine"
    const val FILE_NAME = "lite_router.bin"

    @Volatile
    private var current: LiteMotisApi? = null
    private var currentFile: File? = null
    private var currentStamp: Long = 0

    fun dataFile(context: Context): File =
        File(MotisForegroundService.motisDataDir(context), "data/$FILE_NAME")

    /** Drops the loaded data so the next call maps the (newly imported) file again. */
    @Synchronized
    fun reload() {
        current = null
        currentFile = null
    }

    @Synchronized
    private fun engine(context: Context): LiteMotisApi {
        val file = dataFile(context.applicationContext)
        val stamp = file.lastModified()
        current?.let { if (currentFile == file && currentStamp == stamp) return it }
        if (!file.isFile) throw IOException("Lite routing data not installed (${file.absolutePath})")
        val t0 = System.currentTimeMillis()
        val data = LiteData.open(file)
        val api = LiteMotisApi(data)
        api.geocoder.extraPlaces = loadPois(context.applicationContext)
        Log.i(TAG, "Loaded ${file.name}: ${data.stopCount} stops, ${data.patternCount} patterns in ${System.currentTimeMillis() - t0}ms")
        current = api
        currentFile = file
        currentStamp = stamp
        return api
    }

    /**
     * A GTFS trip's stops and minute-resolution times ("HH:MM:00", hour may be
     * >= 24 like GTFS), for the line-times screen when its SQLite DB was
     * shipped without the big stop_times table (the lite data package).
     * Null when the lite data isn't installed or doesn't know the trip.
     */
    fun tripStops(context: Context, tripId: String): List<Pair<String, String>>? {
        val data = try {
            engine(context).data
        } catch (e: Exception) {
            Log.w(TAG, "No lite data for trip stops", e)
            return null
        }
        val trip = data.tripIndex(tripId)
        if (trip < 0) return null
        val p = data.patternOfTrip(trip)
        val local = trip - data.patternFirstTrip(p)
        return (0 until data.patternStopCount(p)).map { pos ->
            val minute = data.time(p, local, pos)
            data.stopName(data.patternStop(p, pos)) to "%02d:%02d:00".format(minute / 60, minute % 60)
        }
    }

    /** Loads the data and builds the place-search index ahead of the first query. Never throws. */
    fun warmUp(context: Context) {
        try {
            engine(context).geocoder.search("ירושלים", limit = 1)
        } catch (e: Exception) {
            Log.w(TAG, "Lite engine warm-up failed", e)
        }
    }

    /** Named places from the bundled OSM POI file, searchable by name (fuel stations etc. skipped as noise). */
    private fun loadPois(context: Context): List<LiteGeocoder.ExtraPlace> = try {
        val out = ArrayList<LiteGeocoder.ExtraPlace>()
        context.assets.open("osm_pois.tsv").use { input ->
            BufferedReader(InputStreamReader(input, Charsets.UTF_8)).forEachLine { line ->
                val f = line.split('\t')
                if (f.size < 7 || f[0].length < 3 || f[2] == "fuel") return@forEachLine
                val lat = f[5].toDoubleOrNull() ?: return@forEachLine
                val lon = f[6].toDoubleOrNull() ?: return@forEachLine
                out += LiteGeocoder.ExtraPlace(f[0], lat, lon, f[3].takeIf { it.isNotBlank() })
            }
        }
        out
    } catch (e: Exception) {
        Log.w(TAG, "Could not load POIs for place search", e)
        emptyList()
    }

    /** A [MotisApi] backed by the lite engine — drop-in for the Retrofit client. */
    fun api(context: Context): MotisApi = Proxy(context.applicationContext)

    private class Proxy(private val context: Context) : MotisApi {
        private suspend fun <T> onEngine(block: suspend (LiteMotisApi) -> T): T =
            withContext(Dispatchers.Default) { block(engine(context)) }

        override suspend fun geocode(text: String): List<GeocodeDto> = onEngine { it.geocode(text) }

        override suspend fun plan(
            fromPlace: String,
            toPlace: String,
            time: String,
            transitModes: String,
            directModes: String,
            arriveBy: Boolean,
            maxDirectTime: Int
        ): PlanResponseDto = onEngine { it.plan(fromPlace, toPlace, time, transitModes, directModes, arriveBy, maxDirectTime) }

        override suspend fun stoptimes(center: String, radius: Int, n: Int, arriveBy: Boolean): StopTimesResponseDto =
            onEngine { it.stoptimes(center, radius, n, arriveBy) }

        override suspend fun mapStops(min: String, max: String): List<PlaceDto> = onEngine { it.mapStops(min, max) }

        override suspend fun stoptimesForStop(stopId: String, n: Int, window: Int?, arriveBy: Boolean): StopTimesResponseDto =
            onEngine { it.stoptimesForStop(stopId, n, window, arriveBy) }
    }
}
