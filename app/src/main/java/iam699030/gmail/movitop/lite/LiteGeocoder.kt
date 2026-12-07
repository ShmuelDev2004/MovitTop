package iam699030.gmail.movitop.lite

/**
 * Offline place search for the lite engine: cities, streets (the centroid of
 * the bus stops on them — there's no OSM address data on small devices, so a
 * house number resolves to its street, see cursorrules' "default to the
 * center of the street"), stops by name or by the number printed on the
 * sign, and optionally extra named points (OSM POIs bundled with the app).
 *
 * Matching is forgiving about Hebrew spelling: geresh/quote marks, dashes and
 * the optional matres lectionis (י/ו — "קריית" vs "קרית") are ignored.
 */
class LiteGeocoder(private val data: LiteData) {

    enum class Type { CITY, STREET, STOP, PLACE }

    data class Hit(
        val name: String,
        val lat: Double,
        val lon: Double,
        val type: Type,
        val city: String?,
        val id: String,
        val score: Int
    )

    /** An extra searchable point (e.g. a bundled OSM POI). */
    data class ExtraPlace(val name: String, val lat: Double, val lon: Double, val city: String?)

    @Volatile
    private var index: Index? = null

    private class Index(
        val cityKeys: Array<String>,
        val cityKeysEn: Array<String>,
        val streetKeys: Array<String>,
        val stopKeys: Array<String>,
        val stopKeysEn: Array<String>,
        val extras: List<ExtraPlace>,
        val extraKeys: Array<String>
    )

    @Volatile
    var extraPlaces: List<ExtraPlace> = emptyList()
        set(value) {
            field = value
            index = null
        }

    private fun index(): Index {
        index?.let { return it }
        synchronized(this) {
            index?.let { return it }
            val extras = extraPlaces
            return Index(
                cityKeys = Array(data.cityCount) { key(data.cityName(it)) },
                cityKeysEn = Array(data.cityCount) { key(data.cityNameEnglish(it).orEmpty()) },
                streetKeys = Array(data.streetCount) { key(data.streetName(it)) },
                stopKeys = Array(data.stopCount) { key(data.stopName(it)) },
                stopKeysEn = Array(data.stopCount) { key(data.stopNameEnglish(it).orEmpty()) },
                extras = extras,
                extraKeys = Array(extras.size) { key(extras[it].name) }
            ).also { index = it }
        }
    }

    fun search(query: String, limit: Int = 12): List<Hit> {
        val q = key(query)
        if (q.length < 2) return emptyList()
        val idx = index()
        val hits = ArrayList<Hit>()

        // Stop sign number ("12345").
        val digitsOnly = query.trim()
        if (digitsOnly.length >= 3 && digitsOnly.all { it.isDigit() }) {
            val code = digitsOnly.toIntOrNull()
            if (code != null) {
                for (s in 0 until data.stopCount) {
                    if (data.stopCode(s) == code) hits += stopHit(s, 200)
                }
            }
        }

        // Which city (if any) the query names — the longest match wins, so
        // "מודיעין עילית" beats "מודיעין".
        var cityIdx = -1
        var cityKey = ""
        // Ties (e.g. "אילת"/"אילות", equal once י/ו are ignored) go to the
        // exact spelling, then to the bigger city.
        var cityRank = -1
        for (c in 0 until data.cityCount) {
            for (k in arrayOf(idx.cityKeys[c], idx.cityKeysEn[c])) {
                if (k.isEmpty() || k.length < cityKey.length || !containsWords(q, k)) continue
                val rank = spellingBonus(data.cityName(c), query) * 1000 + data.cityStopCount(c)
                if (k.length > cityKey.length || rank > cityRank) {
                    cityIdx = c
                    cityKey = k
                    cityRank = rank
                }
            }
        }
        val rest = if (cityIdx >= 0) removeWords(q, cityKey) else q
        val restNoNumbers = rest.split(' ').filter { it.isNotEmpty() && !it.any(Char::isDigit) }.joinToString(" ")

        if (cityIdx >= 0 && restNoNumbers.isEmpty()) {
            hits += cityHit(cityIdx, 150 + (if (cityKey == q) 50 else 0) + spellingBonus(data.cityName(cityIdx), query))
        }

        if (cityIdx >= 0 && restNoNumbers.isNotEmpty()) {
            // "street + city" where the street isn't known: the city itself is
            // still a usable answer, ranked below any real street/stop match.
            hits += cityHit(cityIdx, 10)
        }

        if (restNoNumbers.length >= 2) {
            // Streets.
            for (st in 0 until data.streetCount) {
                if (cityIdx >= 0 && data.streetCity(st) != cityIdx) continue
                val score = matchScore(idx.streetKeys[st], restNoNumbers)
                if (score > 0) {
                    val c = data.streetCity(st)
                    val cityName = data.cityName(c)
                    hits += Hit(
                        name = "${data.streetName(st)}, $cityName",
                        lat = data.streetLat(st), lon = data.streetLon(st),
                        type = Type.STREET, city = cityName, id = "street_$st",
                        score = score + (if (cityIdx >= 0) 40 else 0) + citySizeBonus(c)
                    )
                }
            }
            // Stops.
            for (s in 0 until data.stopCount) {
                if (cityIdx >= 0 && data.stopCity(s) != cityIdx) continue
                val score = maxOf(matchScore(idx.stopKeys[s], restNoNumbers), matchScore(idx.stopKeysEn[s], restNoNumbers))
                if (score > 0) hits += stopHit(s, score - 10 + (if (cityIdx >= 0) 30 else 0))
            }
            // Extra named places (POIs).
            val cityName = if (cityIdx >= 0) data.cityName(cityIdx) else null
            idx.extras.forEachIndexed { i, place ->
                val score = matchScore(idx.extraKeys[i], restNoNumbers)
                if (score > 0) {
                    hits += Hit(place.name, place.lat, place.lon, Type.PLACE, place.city ?: cityName, "poi_$i", score - 5)
                }
            }
        }

        // Cities whose name starts with what was typed (autocomplete).
        if (cityIdx < 0 || restNoNumbers.isEmpty()) {
            for (c in 0 until data.cityCount) {
                if (c == cityIdx) continue
                val score = maxOf(matchScore(idx.cityKeys[c], q), matchScore(idx.cityKeysEn[c], q))
                if (score > 0) hits += cityHit(c, score + 20 + citySizeBonus(c) + spellingBonus(data.cityName(c), query))
            }
        }

        return hits.sortedByDescending { it.score }.distinctBy { it.name to (it.lat * 1000).toInt() }.take(limit)
    }

    private fun cityHit(c: Int, score: Int) = Hit(
        name = data.cityName(c), lat = data.cityLat(c), lon = data.cityLon(c),
        type = Type.CITY, city = null, id = "city_$c", score = score
    )

    private fun stopHit(s: Int, score: Int): Hit {
        val c = data.stopCity(s)
        return Hit(
            name = data.stopName(s), lat = data.stopLat(s), lon = data.stopLon(s),
            type = Type.STOP, city = if (c >= 0) data.cityName(c) else null,
            id = stopId(data, s), score = score
        )
    }

    /** Extra points when [name] is spelled exactly as typed (י/ו included), not just loosely equal. */
    private fun spellingBonus(name: String, query: String): Int {
        val n = strictKey(name)
        val q = strictKey(query)
        return when {
            n.isEmpty() -> 0
            n == q -> 40
            containsWords(q, n) -> 20
            else -> 0
        }
    }

    private fun citySizeBonus(c: Int): Int = minOf(30, data.cityStopCount(c) / 20)

    companion object {
        /** MOTIS-style stop id ("il_<gtfs stop_id>") shared by the whole lite API. */
        fun stopId(data: LiteData, s: Int): String = "il_${data.stopGtfsId(s)}"

        /** Normalized, spelling-tolerant search key. */
        fun key(text: String): String {
            val sb = StringBuilder(text.length)
            for (ch in text.lowercase()) {
                when (ch) {
                    '\'', '"', '`', '׳', '״', '’', '‘', '“', '”' -> Unit
                    'י', 'ו' -> Unit
                    '-', '–', '—', '_', '/', '\\', ',', '.', '(', ')', ':' -> sb.append(' ')
                    // Final letters compare equal to their regular forms.
                    'ך' -> sb.append('כ')
                    'ם' -> sb.append('מ')
                    'ן' -> sb.append('נ')
                    'ף' -> sb.append('פ')
                    'ץ' -> sb.append('צ')
                    else -> sb.append(if (ch.isWhitespace()) ' ' else ch)
                }
            }
            return sb.toString().split(' ').filter { it.isNotEmpty() }.joinToString(" ")
        }

        /** Like [key] but keeping י/ו, to tell apart names that only differ in them. */
        fun strictKey(text: String): String =
            key(text.replace('י', '\u0001').replace('ו', '\u0002')).replace('\u0001', 'י').replace('\u0002', 'ו')

        /** [needle] appears in [hay] as whole words. */
        fun containsWords(hay: String, needle: String): Boolean {
            if (needle.isEmpty()) return false
            var from = 0
            while (true) {
                val i = hay.indexOf(needle, from)
                if (i < 0) return false
                val startOk = i == 0 || hay[i - 1] == ' '
                val end = i + needle.length
                val endOk = end == hay.length || hay[end] == ' '
                if (startOk && endOk) return true
                from = i + 1
            }
        }

        fun removeWords(hay: String, needle: String): String =
            (" $hay ").replaceFirst(" $needle ", " ").trim().split(' ').filter { it.isNotEmpty() }.joinToString(" ")

        /** How well [candidate] matches the typed [query] (both normalized); 0 = no match. */
        fun matchScore(candidate: String, query: String): Int {
            if (candidate.isEmpty() || query.isEmpty()) return 0
            if (candidate == query) return 100
            if (candidate.startsWith(query)) return 80
            if (containsWords(candidate, query)) return 70
            if (candidate.contains(" $query")) return 60
            if (query.length >= 3 && candidate.contains(query)) return 40
            // Every typed word is (the start of) some word in the candidate.
            val words = query.split(' ')
            if (words.size > 1) {
                val cw = candidate.split(' ')
                if (words.all { w -> cw.any { it.startsWith(w) } }) return 50
            }
            return 0
        }
    }
}
