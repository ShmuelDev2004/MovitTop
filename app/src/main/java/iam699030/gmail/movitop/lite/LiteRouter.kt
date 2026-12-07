package iam699030.gmail.movitop.lite

import kotlin.math.asin
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A small RAPTOR (round-based public transit routing) implementation over
 * [LiteData] — the routing core of the lite engine used on devices that can't
 * run MOTIS (32-bit, low RAM, low storage).
 *
 * Times inside the router are whole minutes relative to the *query day's*
 * local midnight (so they can be negative or exceed 1440). GTFS times are
 * relative to their own service day, which may be the day before (a 25:10
 * trip) or the day after the query day (a search late in the evening) — every
 * trip lookup checks those three service days.
 *
 * Working arrays are allocated once per router and reused; [route] is
 * synchronized so concurrent searches can't corrupt them.
 */
class LiteRouter(private val data: LiteData) {

    /** A stop reachable on foot from the query point, and how long the walk takes. */
    data class Access(val stop: Int, val walkSeconds: Int)

    sealed interface Leg {
        val depMinute: Int
        val arrMinute: Int
    }

    /** Walking between two stops (stop indices), or from/to the query points when the stop is -1. */
    data class WalkLeg(
        val fromStop: Int,
        val toStop: Int,
        override val depMinute: Int,
        override val arrMinute: Int,
        val walkSeconds: Int
    ) : Leg

    data class RideLeg(
        val pattern: Int,
        val trip: Int,
        /** Service-day offset of the trip relative to the query day (-1, 0, +1). */
        val dayOffset: Int,
        val boardPos: Int,
        val alightPos: Int,
        override val depMinute: Int,
        override val arrMinute: Int
    ) : Leg

    data class Journey(val legs: List<Leg>) {
        val depMinute: Int get() = legs.first().depMinute
        val arrMinute: Int get() = legs.last().arrMinute
        val rides: Int get() = legs.count { it is RideLeg }
        val firstRide: RideLeg? get() = legs.firstOrNull { it is RideLeg } as RideLeg?
    }

    private val n = data.stopCount
    private val arr = Array(MAX_ROUNDS + 1) { IntArray(n) }
    private val parentType = Array(MAX_ROUNDS + 1) { ByteArray(n) }
    private val parentA = Array(MAX_ROUNDS + 1) { IntArray(n) } // pattern, or footpath origin stop
    private val parentTrip = Array(MAX_ROUNDS + 1) { IntArray(n) }
    private val parentBoard = Array(MAX_ROUNDS + 1) { IntArray(n) } // board pos | alight pos << 16
    private val parentDay = Array(MAX_ROUNDS + 1) { ByteArray(n) }
    private val best = IntArray(n)
    // Whether a round's label came from a vehicle (boarding from it then needs transfer slack).
    private val byRide = Array(MAX_ROUNDS + 1) { BooleanArray(n) }
    private val marked = BooleanArray(n)
    private val markedList = IntArray(n)
    private var markedCount = 0
    private val queuedPos = IntArray(data.patternCount)
    private val queuedList = IntArray(data.patternCount)

    /**
     * Earliest-arrival journeys from [access] stops to [egress] stops, leaving
     * no earlier than [departMinute] on [queryEpochDay] (local days since
     * 1970-01-01). Returns the Pareto set over (arrival, number of rides):
     * the fastest journey plus any journey with fewer rides that arrives later.
     */
    @Synchronized
    fun route(
        queryEpochDay: Int,
        departMinute: Int,
        access: List<Access>,
        egress: List<Access>,
        maxDurationMinutes: Int = MAX_DURATION_MINUTES
    ): List<Journey> {
        if (access.isEmpty() || egress.isEmpty()) return emptyList()
        val dayIndex = queryEpochDay - data.baseEpochDay
        val limit = departMinute + maxDurationMinutes

        for (k in 0..MAX_ROUNDS) java.util.Arrays.fill(arr[k], INF)
        java.util.Arrays.fill(parentType[0], P_INHERIT)
        java.util.Arrays.fill(byRide[0], false)
        java.util.Arrays.fill(best, INF)
        java.util.Arrays.fill(marked, false)
        markedCount = 0

        val egressMinutes = IntArray(egress.size) { minutesOf(egress[it].walkSeconds) }
        val egressByStop = HashMap<Int, Int>()
        egress.forEachIndexed { i, e ->
            val prev = egressByStop[e.stop]
            if (prev == null || egressMinutes[i] < prev) egressByStop[e.stop] = egressMinutes[i]
        }

        for (a in access) {
            val t = departMinute + minutesOf(a.walkSeconds)
            if (t < arr[0][a.stop]) {
                arr[0][a.stop] = t
                best[a.stop] = t
                parentType[0][a.stop] = P_ACCESS
                parentA[0][a.stop] = a.walkSeconds
                mark(a.stop)
            }
        }

        val results = ArrayList<Journey>()
        var bestTarget = limit

        for (k in 1..MAX_ROUNDS) {
            // Collect patterns serving stops improved in the previous round, each
            // from the earliest position at which it can be boarded.
            var queued = 0
            for (m in 0 until markedCount) {
                val s = markedList[m]
                marked[s] = false
                for (e in data.stopPatternsStart(s) until data.stopPatternsEnd(s)) {
                    val p = data.stopPatternAt(e)
                    val pos = data.stopPatternPosAt(e)
                    if (queuedPos[p] == 0) {
                        queuedList[queued++] = p
                        queuedPos[p] = pos + 1
                    } else if (pos + 1 < queuedPos[p]) {
                        queuedPos[p] = pos + 1
                    }
                }
            }
            markedCount = 0
            val prev = arr[k - 1]
            val cur = arr[k]
            val prevByRide = byRide[k - 1]
            val curByRide = byRide[k]
            System.arraycopy(prev, 0, cur, 0, n)
            System.arraycopy(prevByRide, 0, curByRide, 0, n)
            java.util.Arrays.fill(parentType[k], P_INHERIT)
            if (queued == 0) break

            // Scan each queued pattern once.
            for (qi in 0 until queued) {
                val p = queuedList[qi]
                val startPos = queuedPos[p] - 1
                queuedPos[p] = 0
                val stopsInPattern = data.patternStopCount(p)
                var trip = -1
                var tripDay = 0
                var boardPos = -1
                for (pos in startPos until stopsInPattern) {
                    val s = data.patternStop(p, pos)
                    val flags = data.patternFlags(p, pos)
                    if (trip >= 0 && flags and LiteData.FLAG_NO_DROPOFF == 0) {
                        val t = data.time(p, trip, pos) + tripDay * DAY
                        if (t < best[s] && t < bestTarget) {
                            cur[s] = t
                            best[s] = t
                            parentType[k][s] = P_RIDE
                            parentA[k][s] = p
                            parentTrip[k][s] = trip
                            parentBoard[k][s] = boardPos or (pos shl 16)
                            parentDay[k][s] = tripDay.toByte()
                            curByRide[s] = true
                            mark(s)
                        }
                    }
                    val reach = prev[s]
                    if (reach < INF && flags and LiteData.FLAG_NO_PICKUP == 0) {
                        val ready = reach + if (prevByRide[s]) TRANSFER_SLACK_MINUTES else 0
                        val current = if (trip >= 0) data.time(p, trip, pos) + tripDay * DAY else INF
                        if (ready < current) {
                            val found = earliestTrip(p, pos, ready, dayIndex)
                            if (found != NO_TRIP) {
                                val ft = (found shr 2).toInt()
                                val fd = (found and 3L).toInt() - 1
                                val dep = data.time(p, ft, pos) + fd * DAY
                                if (dep < current && dep <= limit) {
                                    trip = ft
                                    tripDay = fd
                                    boardPos = pos
                                }
                            }
                        }
                    }
                }
            }

            // Walk transfers from stops reached by a vehicle this round.
            val rideMarked = markedCount
            for (m in 0 until rideMarked) {
                val s = markedList[m]
                val base = cur[s]
                for (e in data.footpathsStart(s) until data.footpathsEnd(s)) {
                    val to = data.footpathTo(e)
                    val t = base + minutesOf(data.footpathSeconds(e))
                    if (t < best[to] && t < bestTarget) {
                        cur[to] = t
                        best[to] = t
                        parentType[k][to] = P_FOOT
                        parentA[k][to] = s
                        parentTrip[k][to] = data.footpathSeconds(e)
                        curByRide[to] = false
                        mark(to)
                    }
                }
            }

            // Did this round reach the destination sooner?
            var roundBest = INF
            var roundStop = -1
            for ((stop, w) in egressByStop) {
                val t = cur[stop]
                if (t < INF && t + w < roundBest) {
                    roundBest = t + w
                    roundStop = stop
                }
            }
            if (roundStop >= 0 && roundBest < bestTarget) {
                bestTarget = roundBest
                reconstruct(k, roundStop, departMinute, egressByStop.getValue(roundStop))?.let { results += it }
            }
            if (markedCount == 0) break
        }
        return results
    }

    private fun mark(s: Int) {
        if (!marked[s]) {
            marked[s] = true
            markedList[markedCount++] = s
        }
    }

    /**
     * The earliest trip of pattern [p] leaving position [pos] at or after
     * [minute] (query-day minutes), packed as `trip shl 2 or (dayOffset + 1)`,
     * or [NO_TRIP].
     */
    private fun earliestTrip(p: Int, pos: Int, minute: Int, dayIndex: Int): Long {
        val tripCount = data.patternTripCount(p)
        val firstTrip = data.patternFirstTrip(p)
        var bestTime = INF
        var bestResult = NO_TRIP
        for (offset in -1..1) {
            val day = dayIndex + offset
            if (day < 0 || day >= data.numDays) continue
            val target = minute - offset * DAY
            // Trips in a pattern never overtake, so times at [pos] are sorted.
            var lo = 0
            var hi = tripCount
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (data.time(p, mid, pos) < target) lo = mid + 1 else hi = mid
            }
            var t = lo
            var scanned = 0
            while (t < tripCount && scanned < MAX_INACTIVE_SCAN) {
                val time = data.time(p, t, pos) + offset * DAY
                if (time >= bestTime) break
                if (data.serviceActive(data.tripService(firstTrip + t), day)) {
                    bestTime = time
                    bestResult = (t.toLong() shl 2) or (offset + 1).toLong()
                    break
                }
                t++
                scanned++
            }
        }
        return bestResult
    }

    private fun reconstruct(round: Int, targetStop: Int, departMinute: Int, egressMinutes: Int): Journey? {
        val legs = ArrayList<Leg>()
        var k = round
        var s = targetStop
        var guard = 0
        while (guard++ < 64) {
            when (parentType[k][s]) {
                P_INHERIT -> {
                    if (k == 0) return null
                    k--
                }
                P_ACCESS -> {
                    val walk = parentA[k][s]
                    legs += WalkLeg(-1, s, departMinute, departMinute + minutesOf(walk), walk)
                    break
                }
                P_FOOT -> {
                    val from = parentA[k][s]
                    legs += WalkLeg(from, s, arr[k][from], arr[k][s], parentTrip[k][s])
                    s = from
                }
                P_RIDE -> {
                    val p = parentA[k][s]
                    val trip = parentTrip[k][s]
                    val day = parentDay[k][s].toInt()
                    val packed = parentBoard[k][s]
                    val boardPos = packed and 0xFFFF
                    val alightPos = packed ushr 16
                    legs += RideLeg(
                        p, trip, day, boardPos, alightPos,
                        data.time(p, trip, boardPos) + day * DAY,
                        data.time(p, trip, alightPos) + day * DAY
                    )
                    s = data.patternStop(p, boardPos)
                    k--
                }
                else -> return null
            }
        }
        legs.reverse()
        val last = legs.last()
        legs += WalkLeg(targetStop, -1, last.arrMinute, last.arrMinute + egressMinutes, egressMinutes * 60)
        return normalize(legs)
    }

    /**
     * Shifts the initial walk so it ends right when the first vehicle leaves
     * (instead of leaving "now" and waiting at the stop), and merges/drops
     * zero-length walks.
     */
    private fun normalize(raw: List<Leg>): Journey {
        val legs = raw.toMutableList()
        val firstRideIndex = legs.indexOfFirst { it is RideLeg }
        if (firstRideIndex > 0) {
            val ride = legs[firstRideIndex]
            var end = ride.depMinute
            for (i in firstRideIndex - 1 downTo 0) {
                val w = legs[i] as WalkLeg
                val dur = w.arrMinute - w.depMinute
                legs[i] = w.copy(depMinute = end - dur, arrMinute = end)
                end -= dur
            }
        }
        return Journey(legs.filter { it !is WalkLeg || it.walkSeconds > 0 || it.fromStop == -1 || it.toStop == -1 })
    }

    companion object {
        const val MAX_ROUNDS = 5
        const val DAY = 1440
        const val INF = Int.MAX_VALUE / 2
        const val TRANSFER_SLACK_MINUTES = 1
        const val MAX_DURATION_MINUTES = 6 * 60
        private const val MAX_INACTIVE_SCAN = 4000
        private const val NO_TRIP = -1L

        private const val P_INHERIT: Byte = 0
        private const val P_ACCESS: Byte = 1
        private const val P_FOOT: Byte = 2
        private const val P_RIDE: Byte = 3

        /** Walking seconds -> whole minutes, rounded up. */
        fun minutesOf(seconds: Int): Int = ceil(seconds / 60.0).toInt()

        private const val EARTH_RADIUS_M = 6_371_000.0

        fun distanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val dLat = Math.toRadians(lat2 - lat1)
            val dLon = Math.toRadians(lon2 - lon1)
            val h = sin(dLat / 2).let { it * it } +
                cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2).let { it * it }
            return 2 * EARTH_RADIUS_M * asin(min(1.0, sqrt(h)))
        }
    }
}
