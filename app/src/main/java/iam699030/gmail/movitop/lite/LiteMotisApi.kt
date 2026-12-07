package iam699030.gmail.movitop.lite

import iam699030.gmail.movitop.data.api.GeocodeDto
import iam699030.gmail.movitop.data.api.ItineraryDto
import iam699030.gmail.movitop.data.api.LegDto
import iam699030.gmail.movitop.data.api.LegGeometryDto
import iam699030.gmail.movitop.data.api.MotisApi
import iam699030.gmail.movitop.data.api.PlaceDto
import iam699030.gmail.movitop.data.api.PlanResponseDto
import iam699030.gmail.movitop.data.api.StopTimeDto
import iam699030.gmail.movitop.data.api.StopTimesResponseDto
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.roundToInt

/**
 * The lite engine, speaking the same [MotisApi] the app already uses for the
 * on-device MOTIS server — so [iam699030.gmail.movitop.data.RealMotisRepository]
 * and every screen above it work unchanged whichever engine is active. Nothing
 * here goes over HTTP: calls are answered in-process from [LiteData].
 *
 * Compared to MOTIS it is deliberately simple: walking/biking/driving use
 * straight-line distance with a detour factor instead of a street graph, and
 * walking legs are straight lines on the map. Transit routing itself (RAPTOR
 * over the full national timetable, up to 4 transfers) is real.
 */
class LiteMotisApi(
    val data: LiteData,
    private val clock: () -> Long = System::currentTimeMillis
) : MotisApi {

    private val router = LiteRouter(data)
    val geocoder = LiteGeocoder(data)
    private val stopIndexById: Map<String, Int> by lazy {
        HashMap<String, Int>(data.stopCount * 2).also { map ->
            for (s in 0 until data.stopCount) map[LiteGeocoder.stopId(data, s)] = s
        }
    }

    // --- geocoding -------------------------------------------------------------

    override suspend fun geocode(text: String): List<GeocodeDto> =
        geocoder.search(text).map { hit ->
            GeocodeDto(
                name = hit.name,
                lat = hit.lat,
                lon = hit.lon,
                id = hit.id,
                type = when (hit.type) {
                    LiteGeocoder.Type.CITY -> "PLACE"
                    LiteGeocoder.Type.STREET -> "STREET"
                    LiteGeocoder.Type.STOP -> "STOP"
                    LiteGeocoder.Type.PLACE -> "PLACE"
                },
                city = hit.city
            )
        }

    // --- trip planning -------------------------------------------------------

    override suspend fun plan(
        fromPlace: String,
        toPlace: String,
        time: String,
        transitModes: String,
        directModes: String,
        arriveBy: Boolean,
        maxDirectTime: Int
    ): PlanResponseDto {
        val from = parsePoint(fromPlace) ?: throw IllegalArgumentException("Unknown place: $fromPlace")
        val to = parsePoint(toPlace) ?: throw IllegalArgumentException("Unknown place: $toPlace")
        val epoch = parseIso(time) ?: clock()

        val itineraries = if (transitModes.isNotBlank()) transitItineraries(from, to, epoch, arriveBy) else emptyList()

        val straight = LiteRouter.distanceMeters(from.lat, from.lon, to.lat, to.lon)
        val direct = directModes.split(',').map { it.trim() }.filter { it.isNotEmpty() }.mapNotNull { mode ->
            val (meters, seconds) = when (mode) {
                "WALK" -> (straight * WALK_DETOUR) to (straight * WALK_SECONDS_PER_STRAIGHT_METER)
                "BIKE" -> (straight * ROAD_DETOUR).let { it to it / BIKE_SPEED_MPS }
                "CAR" -> (straight * ROAD_DETOUR).let { it to it / carSpeedMps(it) + CAR_OVERHEAD_SECONDS }
                else -> return@mapNotNull null
            }
            if (seconds > maxDirectTime) return@mapNotNull null
            val secs = seconds.roundToInt().toLong().coerceAtLeast(60L)
            val start = if (arriveBy) epoch - secs * 1000 else epoch
            val end = start + secs * 1000
            ItineraryDto(
                duration = secs,
                startTime = iso(start),
                endTime = iso(end),
                transfers = 0,
                legs = listOf(
                    LegDto(
                        mode = mode,
                        duration = secs,
                        distance = meters,
                        from = PlaceDto(name = "START", lat = from.lat, lon = from.lon),
                        to = PlaceDto(name = "END", lat = to.lat, lon = to.lon),
                        legGeometry = geometry(listOf(from, to)),
                        startTime = iso(start),
                        endTime = iso(end)
                    )
                )
            )
        }
        return PlanResponseDto(itineraries = itineraries, direct = direct)
    }

    private fun transitItineraries(from: Point, to: Point, epoch: Long, arriveBy: Boolean): List<ItineraryDto> {
        val access = nearbyStops(from)
        val egress = nearbyStops(to)
        if (access.isEmpty() || egress.isEmpty()) return emptyList()
        val (day, minute) = localDayMinute(epoch)

        val found = LinkedHashMap<String, LiteRouter.Journey>()
        // Runs the router repeatedly, each time leaving a little later than the
        // previous best journey did, so the results include the next few
        // departures and not just one trip.
        fun collect(startMinute: Int, wanted: Int, stopWhen: (LiteRouter.Journey) -> Boolean) {
            var t = startMinute
            var runs = 0
            var staleRuns = 0
            while (runs++ < MAX_SEARCH_RUNS && found.size < wanted && staleRuns < 4) {
                val journeys = router.route(day, t, access, egress)
                if (journeys.isEmpty()) break
                var anyNew = false
                for (j in journeys) {
                    if (stopWhen(j)) continue
                    if (found.putIfAbsent(journeyKey(j), j) == null) anyNew = true
                }
                val best = journeys.minByOrNull { score(it) }!!
                if (stopWhen(journeys.minByOrNull { it.arrMinute }!!)) break
                staleRuns = if (anyNew) 0 else staleRuns + 1
                t = maxOf(t + 1 + staleRuns * 2, best.depMinute + 1)
            }
        }

        val chosen: List<LiteRouter.Journey> = if (!arriveBy) {
            collect(minute, wanted = MAX_OPTIONS + 2) { false }
            pruneDominated(found.values.toList()).sortedBy { score(it) }.take(MAX_OPTIONS)
        } else {
            for (lookBack in intArrayOf(90, 180, 360)) {
                found.clear()
                collect(minute - lookBack, wanted = 12) { it.arrMinute > minute }
                if (found.isNotEmpty()) break
            }
            pruneDominated(found.values.filter { it.arrMinute <= minute })
                .sortedWith(compareByDescending<LiteRouter.Journey> { it.depMinute - TRANSFER_PENALTY_MINUTES * (it.rides - 1) })
                .take(MAX_OPTIONS)
        }
        return chosen.map { toItinerary(it, day, from, to) }
    }

    /** Arrival plus a penalty per transfer: a slightly slower trip on one bus beats a 4-change chase. */
    private fun score(j: LiteRouter.Journey): Int = j.arrMinute + TRANSFER_PENALTY_MINUTES * (j.rides - 1).coerceAtLeast(0)

    /** Drops journeys that leave no later, arrive no earlier and change no less than another one. */
    private fun pruneDominated(list: List<LiteRouter.Journey>): List<LiteRouter.Journey> =
        list.filter { a ->
            list.none { b ->
                b !== a && b.depMinute >= a.depMinute && b.arrMinute <= a.arrMinute && b.rides <= a.rides &&
                    (b.depMinute > a.depMinute || b.arrMinute < a.arrMinute || b.rides < a.rides)
            }
        }

    private fun journeyKey(j: LiteRouter.Journey): String =
        j.legs.filterIsInstance<LiteRouter.RideLeg>().joinToString("|") { "${it.pattern}:${it.trip}:${it.dayOffset}" }

    /** Stops within walking distance of [p], nearest first. */
    private fun nearbyStops(p: Point): List<LiteRouter.Access> {
        for (radius in ACCESS_RADII_M) {
            val list = stopsWithin(p, radius).map { (s, d) ->
                LiteRouter.Access(s, (d * WALK_SECONDS_PER_STRAIGHT_METER).roundToInt())
            }
            if (list.size >= MIN_ACCESS_STOPS || radius == ACCESS_RADII_M.last()) {
                return list.take(MAX_ACCESS_STOPS)
            }
        }
        return emptyList()
    }

    private fun stopsWithin(p: Point, radiusMeters: Double): List<Pair<Int, Double>> {
        val dLat = radiusMeters / 111_000.0
        val dLon = radiusMeters / (111_000.0 * Math.cos(Math.toRadians(p.lat)))
        val minLat = ((p.lat - dLat) * 1e6).toInt()
        val maxLat = ((p.lat + dLat) * 1e6).toInt()
        val minLon = ((p.lon - dLon) * 1e6).toInt()
        val maxLon = ((p.lon + dLon) * 1e6).toInt()
        val out = ArrayList<Pair<Int, Double>>()
        for (s in 0 until data.stopCount) {
            val la = data.stopLatE6(s)
            if (la < minLat || la > maxLat) continue
            val lo = data.stopLonE6(s)
            if (lo < minLon || lo > maxLon) continue
            val d = LiteRouter.distanceMeters(p.lat, p.lon, la / 1e6, lo / 1e6)
            if (d <= radiusMeters) out += s to d
        }
        out.sortBy { it.second }
        return out
    }

    private fun toItinerary(j: LiteRouter.Journey, day: Int, from: Point, to: Point): ItineraryDto {
        val legs = j.legs.filterNot { isNegligibleWalk(it, from, to) }.map { leg ->
            when (leg) {
                is LiteRouter.WalkLeg -> walkLegDto(leg, day, from, to)
                is LiteRouter.RideLeg -> rideLegDto(leg, day)
            }
        }
        val start = epochOf(day, j.depMinute)
        val end = epochOf(day, j.arrMinute)
        return ItineraryDto(
            duration = (end - start) / 1000,
            startTime = iso(start),
            endTime = iso(end),
            transfers = (j.rides - 1).coerceAtLeast(0),
            legs = legs
        )
    }

    /** A "walk" of a few meters (e.g. the destination *is* the stop) isn't worth a leg. */
    private fun isNegligibleWalk(leg: LiteRouter.Leg, from: Point, to: Point): Boolean {
        if (leg !is LiteRouter.WalkLeg) return false
        val a = if (leg.fromStop >= 0) Point(data.stopLat(leg.fromStop), data.stopLon(leg.fromStop)) else from
        val b = if (leg.toStop >= 0) Point(data.stopLat(leg.toStop), data.stopLon(leg.toStop)) else to
        return LiteRouter.distanceMeters(a.lat, a.lon, b.lat, b.lon) < NEGLIGIBLE_WALK_METERS
    }

    private fun stopPlace(s: Int, arrival: String? = null, departure: String? = null) = PlaceDto(
        name = data.stopName(s),
        lat = data.stopLat(s),
        lon = data.stopLon(s),
        stopId = LiteGeocoder.stopId(data, s),
        stopCode = data.stopCode(s).takeIf { it > 0 }?.toString(),
        arrival = arrival,
        departure = departure
    )

    private fun walkLegDto(leg: LiteRouter.WalkLeg, day: Int, from: Point, to: Point): LegDto {
        val fromPlace = if (leg.fromStop >= 0) stopPlace(leg.fromStop) else PlaceDto(name = "START", lat = from.lat, lon = from.lon)
        val toPlace = if (leg.toStop >= 0) stopPlace(leg.toStop) else PlaceDto(name = "END", lat = to.lat, lon = to.lon)
        val a = Point(fromPlace.lat!!, fromPlace.lon!!)
        val b = Point(toPlace.lat!!, toPlace.lon!!)
        val start = epochOf(day, leg.depMinute)
        val end = epochOf(day, leg.arrMinute)
        return LegDto(
            mode = "WALK",
            duration = (end - start) / 1000,
            distance = LiteRouter.distanceMeters(a.lat, a.lon, b.lat, b.lon) * WALK_DETOUR,
            from = fromPlace,
            to = toPlace,
            legGeometry = geometry(listOf(a, b)),
            startTime = iso(start),
            endTime = iso(end)
        )
    }

    private fun rideLegDto(leg: LiteRouter.RideLeg, day: Int): LegDto {
        val p = leg.pattern
        val route = data.patternRoute(p)
        val dayShift = leg.dayOffset * LiteRouter.DAY
        val points = ArrayList<Point>()
        val intermediate = ArrayList<PlaceDto>()
        var distance = 0.0
        for (pos in leg.boardPos..leg.alightPos) {
            val s = data.patternStop(p, pos)
            val pt = Point(data.stopLat(s), data.stopLon(s))
            points.lastOrNull()?.let { distance += LiteRouter.distanceMeters(it.lat, it.lon, pt.lat, pt.lon) }
            points += pt
            if (pos > leg.boardPos && pos < leg.alightPos) {
                val t = iso(epochOf(day, data.time(p, leg.trip, pos) + dayShift))
                intermediate += stopPlace(s, arrival = t, departure = t)
            }
        }
        val start = epochOf(day, leg.depMinute)
        val end = epochOf(day, leg.arrMinute)
        val color = data.routeColor(route)
        return LegDto(
            mode = modeName(data.routeType(route)),
            duration = (end - start) / 1000,
            distance = distance,
            from = stopPlace(data.patternStop(p, leg.boardPos), departure = iso(start)),
            to = stopPlace(data.patternStop(p, leg.alightPos), arrival = iso(end)),
            headsign = data.patternHeadsign(p),
            routeShortName = data.routeShortName(route),
            routeLongName = data.routeLongName(route),
            agencyName = data.routeAgency(route),
            legGeometry = geometry(points),
            startTime = iso(start),
            endTime = iso(end),
            routeColor = if (color >= 0) String.format(Locale.US, "%06X", color) else null,
            intermediateStops = intermediate
        )
    }

    // --- departures --------------------------------------------------------

    override suspend fun stoptimes(center: String, radius: Int, n: Int, arriveBy: Boolean): StopTimesResponseDto {
        val p = parsePoint(center) ?: return StopTimesResponseDto(emptyList())
        val stops = stopsWithin(p, radius.toDouble()).map { it.first }
        return StopTimesResponseDto(departures(stops, windowMinutes = NEARBY_WINDOW_MINUTES, n = n, perPattern = 3))
    }

    override suspend fun stoptimesForStop(stopId: String, n: Int, window: Int?, arriveBy: Boolean): StopTimesResponseDto {
        val s = stopIndexById[stopId] ?: return StopTimesResponseDto(emptyList())
        val windowMinutes = window?.let { (it + 59) / 60 } ?: STOP_WINDOW_MINUTES
        return StopTimesResponseDto(departures(listOf(s), windowMinutes, n, perPattern = n), place = stopPlace(s))
    }

    private fun departures(stops: List<Int>, windowMinutes: Int, n: Int, perPattern: Int): List<StopTimeDto> {
        val (day, now) = localDayMinute(clock())
        val dayIndex = day - data.baseEpochDay
        val end = now + windowMinutes
        class Dep(val minute: Int, val stop: Int, val pattern: Int, val trip: Int, val pos: Int)
        val deps = ArrayList<Dep>()
        for (s in stops) {
            for (e in data.stopPatternsStart(s) until data.stopPatternsEnd(s)) {
                val p = data.stopPatternAt(e)
                val pos = data.stopPatternPosAt(e)
                if (pos == data.patternStopCount(p) - 1) continue // a line's last stop: nothing departs
                if (data.patternFlags(p, pos) and LiteData.FLAG_NO_PICKUP != 0) continue
                val tripCount = data.patternTripCount(p)
                val first = data.patternFirstTrip(p)
                var taken = 0
                val local = ArrayList<Dep>()
                for (offset in -1..1) {
                    val d = dayIndex + offset
                    if (d < 0 || d >= data.numDays) continue
                    val target = now - offset * LiteRouter.DAY
                    var lo = 0
                    var hi = tripCount
                    while (lo < hi) {
                        val mid = (lo + hi) ushr 1
                        if (data.time(p, mid, pos) < target) lo = mid + 1 else hi = mid
                    }
                    var t = lo
                    while (t < tripCount) {
                        val m = data.time(p, t, pos) + offset * LiteRouter.DAY
                        if (m > end) break
                        if (data.serviceActive(data.tripService(first + t), d)) local += Dep(m, s, p, t, pos)
                        t++
                    }
                }
                local.sortBy { it.minute }
                for (dep in local) {
                    if (taken++ >= perPattern) break
                    deps += dep
                }
            }
        }
        deps.sortBy { it.minute }
        return deps.take(n).map { dep ->
            val route = data.patternRoute(dep.pattern)
            val color = data.routeColor(route)
            val t = iso(epochOf(day, dep.minute))
            StopTimeDto(
                place = stopPlace(dep.stop, arrival = t, departure = t),
                mode = modeName(data.routeType(route)),
                headsign = data.patternHeadsign(dep.pattern),
                agencyName = data.routeAgency(route),
                routeShortName = data.routeShortName(route),
                routeLongName = data.routeLongName(route),
                routeColor = if (color >= 0) String.format(Locale.US, "%06X", color) else null,
                tripId = "${dep.pattern}_${dep.trip}",
                cancelled = false
            )
        }
    }

    // --- map ---------------------------------------------------------------

    override suspend fun mapStops(min: String, max: String): List<PlaceDto> {
        val a = parsePoint(min) ?: return emptyList()
        val b = parsePoint(max) ?: return emptyList()
        val minLat = (minOf(a.lat, b.lat) * 1e6).toInt()
        val maxLat = (maxOf(a.lat, b.lat) * 1e6).toInt()
        val minLon = (minOf(a.lon, b.lon) * 1e6).toInt()
        val maxLon = (maxOf(a.lon, b.lon) * 1e6).toInt()
        val out = ArrayList<PlaceDto>()
        for (s in 0 until data.stopCount) {
            val la = data.stopLatE6(s)
            if (la < minLat || la > maxLat) continue
            val lo = data.stopLonE6(s)
            if (lo < minLon || lo > maxLon) continue
            out += stopPlace(s)
            if (out.size >= MAX_MAP_STOPS) break
        }
        return out
    }

    // --- helpers -------------------------------------------------------------

    data class Point(val lat: Double, val lon: Double)

    private fun parsePoint(text: String): Point? {
        val parts = text.split(',')
        if (parts.size >= 2) {
            val lat = parts[0].trim().toDoubleOrNull()
            val lon = parts[1].trim().toDoubleOrNull()
            if (lat != null && lon != null) return Point(lat, lon)
        }
        // A free-text place: geocode it ourselves.
        return geocoder.search(text, limit = 1).firstOrNull()?.let { Point(it.lat, it.lon) }
    }

    /** (local epoch day, minute of that day) in the feed's timezone. */
    private fun localDayMinute(epochMillis: Long): Pair<Int, Int> {
        val cal = Calendar.getInstance(ZONE)
        cal.timeInMillis = epochMillis
        val minute = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        val utc = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        utc.clear()
        utc.set(cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH))
        return (utc.timeInMillis / DAY_MILLIS).toInt() to minute
    }

    /** Epoch millis of [minute] (may be <0 or >1440) relative to local midnight of [epochDay]. */
    private fun epochOf(epochDay: Int, minute: Int): Long {
        val cal = Calendar.getInstance(ZONE)
        cal.clear()
        val utc = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        utc.timeInMillis = epochDay * DAY_MILLIS
        cal.set(utc.get(Calendar.YEAR), utc.get(Calendar.MONTH), utc.get(Calendar.DAY_OF_MONTH), 12, 0, 0)
        // GTFS: times are measured from "noon minus 12h", which also keeps DST days right.
        return cal.timeInMillis - 12 * 3_600_000L + minute * 60_000L
    }

    private fun iso(epochMillis: Long): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date(epochMillis))
    }

    private fun parseIso(text: String): Long? = try {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        fmt.parse(text)?.time
    } catch (_: Exception) {
        null
    }

    private fun geometry(points: List<Point>): LegGeometryDto =
        LegGeometryDto(points = encodePolyline(points), precision = 7, length = points.size)

    companion object {
        private val ZONE: TimeZone = TimeZone.getTimeZone("Asia/Jerusalem")
        private const val DAY_MILLIS = 86_400_000L
        private const val MAX_OPTIONS = 4
        private const val MAX_SEARCH_RUNS = 10
        private const val TRANSFER_PENALTY_MINUTES = 10
        private const val NEGLIGIBLE_WALK_METERS = 30.0
        private val ACCESS_RADII_M = doubleArrayOf(800.0, 1500.0, 3000.0)
        private const val MIN_ACCESS_STOPS = 4
        private const val MAX_ACCESS_STOPS = 80
        private const val NEARBY_WINDOW_MINUTES = 3 * 60
        private const val STOP_WINDOW_MINUTES = 2 * 60
        private const val MAX_MAP_STOPS = 1500

        // Straight-line estimates for the street modes (no street graph here).
        // Walking matches LiteRouter's footpaths: 1 s per straight-line meter.
        private const val WALK_SECONDS_PER_STRAIGHT_METER = 1.0
        private const val WALK_DETOUR = 1.25
        private const val ROAD_DETOUR = 1.3
        private const val BIKE_SPEED_MPS = 4.2
        private const val CAR_OVERHEAD_SECONDS = 120.0

        /** Average driving speed by trip length: slow in town, faster on intercity roads. */
        private fun carSpeedMps(meters: Double): Double {
            val kmh = (25.0 + 2.0 * meters / 1000.0).coerceAtMost(80.0)
            return kmh / 3.6
        }

        fun modeName(routeType: Int): String = when (routeType) {
            0, 900 -> "TRAM"
            1, 400, 401, 402 -> "SUBWAY"
            2, in 100..199 -> "RAIL"
            4, 1000 -> "FERRY"
            5, 6, 7, 1300, 1400 -> "CABLE_CAR"
            else -> "BUS"
        }

        /** Google encoded polyline, precision 7 (what MOTIS /api/v1 returns). */
        fun encodePolyline(points: List<Point>): String {
            val sb = StringBuilder()
            var prevLat = 0L
            var prevLon = 0L
            for (p in points) {
                val lat = Math.round(p.lat * 1e7)
                val lon = Math.round(p.lon * 1e7)
                encodeValue(lat - prevLat, sb)
                encodeValue(lon - prevLon, sb)
                prevLat = lat
                prevLon = lon
            }
            return sb.toString()
        }

        private fun encodeValue(value: Long, sb: StringBuilder) {
            var v = if (value < 0) (value shl 1).inv() else value shl 1
            while (v >= 0x20) {
                sb.append(((0x20L or (v and 0x1f)) + 63).toInt().toChar())
                v = v shr 5
            }
            sb.append((v + 63).toInt().toChar())
        }
    }
}
