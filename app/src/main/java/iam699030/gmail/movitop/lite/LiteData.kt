package iam699030.gmail.movitop.lite

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.IntBuffer
import java.nio.LongBuffer
import java.nio.ShortBuffer
import java.nio.channels.FileChannel

/**
 * Read-only view of `lite_router.bin` (written by build_lite_router.py — keep
 * the two in sync, including [VERSION]).
 *
 * The file is memory-mapped rather than read into the Java heap: the OS pages
 * in only what a query touches and can drop those pages again under memory
 * pressure, which is what lets the lite engine run on 1GB-RAM, 32-bit devices
 * where the full MOTIS engine can't. All accessors are absolute reads, so one
 * instance is safe to share between threads.
 */
class LiteData private constructor(private val buf: ByteBuffer) {

    val baseEpochDay: Int
    val numDays: Int
    val stopCount: Int
    val routeCount: Int
    val patternCount: Int
    val tripCount: Int
    val serviceCount: Int
    val stringCount: Int
    val cityCount: Int
    val streetCount: Int

    private val offsets = LongArray(SECTION_COUNT)

    init {
        val magic = ByteArray(4).also { for (i in 0 until 4) it[i] = buf.get(i) }
        if (String(magic, Charsets.US_ASCII) != MAGIC) throw IOException("Not a lite_router.bin file")
        val version = buf.getInt(4)
        if (version != VERSION) throw IOException("lite_router.bin version $version, expected $VERSION")
        baseEpochDay = buf.getInt(8)
        numDays = buf.getInt(12)
        stopCount = buf.getInt(16)
        routeCount = buf.getInt(20)
        patternCount = buf.getInt(24)
        tripCount = buf.getInt(28)
        serviceCount = buf.getInt(32)
        stringCount = buf.getInt(36)
        cityCount = buf.getInt(40)
        streetCount = buf.getInt(44)
        // footpath count (48) and pattern-stop count (52) are implied by the CSR arrays.
        for (i in 0 until SECTION_COUNT) offsets[i] = buf.getLong(HEADER_FIXED_BYTES + 8 * i)
    }

    private fun ints(section: Int): IntBuffer = view(section).asIntBuffer()
    private fun shorts(section: Int): ShortBuffer = view(section).asShortBuffer()
    private fun longs(section: Int): LongBuffer = view(section).asLongBuffer()
    private fun view(section: Int): ByteBuffer {
        val dup = buf.duplicate()
        dup.position(offsets[section].toInt())
        return dup.slice().order(ByteOrder.LITTLE_ENDIAN)
    }

    private val stringOffsets = ints(S_STRINGS_OFFSETS)
    private val stringBlobOffset = offsets[S_STRINGS_BLOB].toInt()
    private val stringCache = arrayOfNulls<String>(stringCount)

    private val stopLat = ints(S_STOP_LAT)
    private val stopLon = ints(S_STOP_LON)
    private val stopName = ints(S_STOP_NAME)
    private val stopCode = ints(S_STOP_CODE)
    private val stopGtfsId = ints(S_STOP_GTFS_ID)
    private val stopCity = ints(S_STOP_CITY)
    private val stopPatStart = ints(S_STOP_PAT_START)
    private val stopPatPattern = ints(S_STOP_PAT_PATTERN)
    private val stopPatPos = ints(S_STOP_PAT_POS)
    private val fpStart = ints(S_FP_START)
    private val fpTo = ints(S_FP_TO)
    private val fpSec = shorts(S_FP_SEC)
    private val routeShort = ints(S_ROUTE_SHORT)
    private val routeLong = ints(S_ROUTE_LONG)
    private val routeAgency = ints(S_ROUTE_AGENCY)
    private val routeColor = ints(S_ROUTE_COLOR)
    private val routeType = ints(S_ROUTE_TYPE)
    private val patRoute = ints(S_PAT_ROUTE)
    private val patHeadsign = ints(S_PAT_HEADSIGN)
    private val patNStops = ints(S_PAT_NSTOPS)
    private val patStopsOff = ints(S_PAT_STOPS_OFF)
    private val patNTrips = ints(S_PAT_NTRIPS)
    private val patFirstTrip = ints(S_PAT_FIRST_TRIP)
    private val patTimesOff = ints(S_PAT_TIMES_OFF)
    private val patStops = ints(S_PAT_STOPS)
    private val patFlagsOffset = offsets[S_PAT_FLAGS].toInt()
    private val tripService = shorts(S_TRIP_SERVICE)
    private val times = shorts(S_TIMES)
    private val serviceMask = longs(S_SERVICE_MASK)
    private val cityName = ints(S_CITY_NAME)
    private val cityLat = ints(S_CITY_LAT)
    private val cityLon = ints(S_CITY_LON)
    private val cityNStops = ints(S_CITY_NSTOPS)
    private val streetName = ints(S_STREET_NAME)
    private val streetCity = ints(S_STREET_CITY)
    private val streetLat = ints(S_STREET_LAT)
    private val streetLon = ints(S_STREET_LON)
    private val stopNameEn = ints(S_STOP_NAME_EN)
    private val cityNameEn = ints(S_CITY_NAME_EN)
    private val tripIdSorted = ints(S_TRIP_ID_SORTED)
    private val tripIdSortedTrip = ints(S_TRIP_ID_SORTED_TRIP)

    fun string(id: Int): String? {
        if (id < 0 || id >= stringCount) return null
        stringCache[id]?.let { return it }
        val start = stringOffsets.get(id)
        val end = stringOffsets.get(id + 1)
        val bytes = ByteArray(end - start)
        for (i in bytes.indices) bytes[i] = buf.get(stringBlobOffset + start + i)
        return String(bytes, Charsets.UTF_8).also { stringCache[id] = it }
    }

    // --- stops ---------------------------------------------------------------
    fun stopLat(s: Int): Double = stopLat.get(s) / 1e6
    fun stopLon(s: Int): Double = stopLon.get(s) / 1e6
    fun stopLatE6(s: Int): Int = stopLat.get(s)
    fun stopLonE6(s: Int): Int = stopLon.get(s)
    fun stopName(s: Int): String = string(stopName.get(s)).orEmpty()
    /** English stop name from the feed's translations, when it has one. */
    fun stopNameEnglish(s: Int): String? = string(stopNameEn.get(s))
    fun stopCode(s: Int): Int = stopCode.get(s)
    fun stopGtfsId(s: Int): Int = stopGtfsId.get(s)
    fun stopCity(s: Int): Int = stopCity.get(s)

    fun stopPatternsStart(s: Int): Int = stopPatStart.get(s)
    fun stopPatternsEnd(s: Int): Int = stopPatStart.get(s + 1)
    fun stopPatternAt(entry: Int): Int = stopPatPattern.get(entry)
    fun stopPatternPosAt(entry: Int): Int = stopPatPos.get(entry)

    fun footpathsStart(s: Int): Int = fpStart.get(s)
    fun footpathsEnd(s: Int): Int = fpStart.get(s + 1)
    fun footpathTo(entry: Int): Int = fpTo.get(entry)
    fun footpathSeconds(entry: Int): Int = fpSec.get(entry).toInt() and 0xFFFF

    // --- routes / patterns / trips -------------------------------------------
    fun routeShortName(r: Int): String? = string(routeShort.get(r))
    fun routeLongName(r: Int): String? = string(routeLong.get(r))
    fun routeAgency(r: Int): String? = string(routeAgency.get(r))
    /** 0xRRGGBB, or -1 when the feed has no color for this route. */
    fun routeColor(r: Int): Int = routeColor.get(r)
    fun routeType(r: Int): Int = routeType.get(r)

    fun patternRoute(p: Int): Int = patRoute.get(p)
    fun patternHeadsign(p: Int): String? = string(patHeadsign.get(p))
    fun patternStopCount(p: Int): Int = patNStops.get(p)
    fun patternStop(p: Int, pos: Int): Int = patStops.get(patStopsOff.get(p) + pos)
    fun patternFlags(p: Int, pos: Int): Int = buf.get(patFlagsOffset + patStopsOff.get(p) + pos).toInt()
    fun patternTripCount(p: Int): Int = patNTrips.get(p)
    fun patternFirstTrip(p: Int): Int = patFirstTrip.get(p)

    /** Minute-of-service-day this pattern's [trip]-th trip (0-based inside the pattern) is at [pos]. */
    fun time(p: Int, trip: Int, pos: Int): Int =
        times.get(patTimesOff.get(p) + trip * patNStops.get(p) + pos).toInt() and 0xFFFF

    fun tripService(globalTrip: Int): Int = tripService.get(globalTrip).toInt() and 0xFFFF

    /** Whether [service] runs on day index [day] (days since [baseEpochDay]). */
    fun serviceActive(service: Int, day: Int): Boolean {
        if (day < 0 || day >= numDays || day >= 64) return false
        return (serviceMask.get(service) ushr day) and 1L == 1L
    }

    /** Global trip index of the GTFS [tripId], or -1. */
    fun tripIndex(tripId: String): Int {
        var lo = 0
        var hi = tripCount - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val c = string(tripIdSorted.get(mid)).orEmpty().compareTo(tripId)
            when {
                c < 0 -> lo = mid + 1
                c > 0 -> hi = mid - 1
                else -> return tripIdSortedTrip.get(mid)
            }
        }
        return -1
    }

    /** The pattern a global trip index belongs to (patterns own consecutive trip ranges). */
    fun patternOfTrip(globalTrip: Int): Int {
        var lo = 0
        var hi = patternCount - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (patFirstTrip.get(mid) <= globalTrip) lo = mid else hi = mid - 1
        }
        return lo
    }

    // --- geocoding index -----------------------------------------------------
    fun cityName(c: Int): String = string(cityName.get(c)).orEmpty()
    fun cityNameEnglish(c: Int): String? = string(cityNameEn.get(c))
    fun cityLat(c: Int): Double = cityLat.get(c) / 1e6
    fun cityLon(c: Int): Double = cityLon.get(c) / 1e6
    fun cityStopCount(c: Int): Int = cityNStops.get(c)
    fun streetName(st: Int): String = string(streetName.get(st)).orEmpty()
    fun streetCity(st: Int): Int = streetCity.get(st)
    fun streetLat(st: Int): Double = streetLat.get(st) / 1e6
    fun streetLon(st: Int): Double = streetLon.get(st) / 1e6

    companion object {
        const val MAGIC = "MVLR"
        const val VERSION = 1
        const val FLAG_NO_PICKUP = 1
        const val FLAG_NO_DROPOFF = 2

        private const val HEADER_FIXED_BYTES = 4 + 4 + 4 + 4 + 10 * 4
        private const val SECTION_COUNT = 43

        // Same order as SECTIONS in build_lite_router.py.
        private const val S_STRINGS_OFFSETS = 0
        private const val S_STRINGS_BLOB = 1
        private const val S_STOP_LAT = 2
        private const val S_STOP_LON = 3
        private const val S_STOP_NAME = 4
        private const val S_STOP_CODE = 5
        private const val S_STOP_GTFS_ID = 6
        private const val S_STOP_CITY = 7
        private const val S_STOP_PAT_START = 8
        private const val S_STOP_PAT_PATTERN = 9
        private const val S_STOP_PAT_POS = 10
        private const val S_FP_START = 11
        private const val S_FP_TO = 12
        private const val S_FP_SEC = 13
        private const val S_ROUTE_SHORT = 14
        private const val S_ROUTE_LONG = 15
        private const val S_ROUTE_AGENCY = 16
        private const val S_ROUTE_COLOR = 17
        private const val S_ROUTE_TYPE = 18
        private const val S_PAT_ROUTE = 19
        private const val S_PAT_HEADSIGN = 20
        private const val S_PAT_NSTOPS = 21
        private const val S_PAT_STOPS_OFF = 22
        private const val S_PAT_NTRIPS = 23
        private const val S_PAT_FIRST_TRIP = 24
        private const val S_PAT_TIMES_OFF = 25
        private const val S_PAT_STOPS = 26
        private const val S_PAT_FLAGS = 27
        private const val S_TRIP_SERVICE = 28
        private const val S_TIMES = 29
        private const val S_SERVICE_MASK = 30
        private const val S_CITY_NAME = 31
        private const val S_CITY_LAT = 32
        private const val S_CITY_LON = 33
        private const val S_CITY_NSTOPS = 34
        private const val S_STREET_NAME = 35
        private const val S_STREET_CITY = 36
        private const val S_STREET_LAT = 37
        private const val S_STREET_LON = 38
        private const val S_STOP_NAME_EN = 39
        private const val S_CITY_NAME_EN = 40
        private const val S_TRIP_ID_SORTED = 41
        private const val S_TRIP_ID_SORTED_TRIP = 42

        /** Memory-maps [file]. Throws [IOException] if it is missing, truncated or the wrong version. */
        fun open(file: File): LiteData {
            RandomAccessFile(file, "r").use { raf ->
                val mapped = raf.channel.map(FileChannel.MapMode.READ_ONLY, 0, raf.length())
                mapped.order(ByteOrder.LITTLE_ENDIAN)
                // The mapping stays valid after the channel is closed.
                return LiteData(mapped)
            }
        }
    }
}
