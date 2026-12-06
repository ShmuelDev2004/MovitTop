package iam699030.gmail.movitop.data

/**
 * Fast local prefix matching for Hebrew place names. Supplements MOTIS geocode
 * so suggestions appear instantly while the network request is in flight.
 */
object PlaceSuggestions {

    private val KNOWN_PLACES: List<String> = listOf(
        "ירושלים",
        "תל אביב",
        "תל אביב יפו",
        "חיפה",
        "באר שבע",
        "אשדוד",
        "אשקלון",
        "נתניה",
        "בני ברק",
        "פתח תקווה",
        "ראשון לציון",
        "רמת גן",
        "חולון",
        "בת ים",
        "כפר סבא",
        "הרצליה",
        "רעננה",
        "מודיעין",
        "מודיעין עילית",
        "מודיעין מכבים רעות",
        "בית שמש",
        "ביתר עילית",
        "לוד",
        "רמלה",
        "עפולה",
        "נצרת",
        "עכו",
        "טבריה",
        "צפת",
        "אילת",
        "קריית גת",
        "קריית שמונה",
        "קריית אתא",
        "משך חכמה",
        "בית שמש",
        "Jerusalem",
        "Tel Aviv",
        "Haifa",
        "Modiin Illit",
        "Beitar Illit",
    )

    /**
     * Approximate city-center coordinates for the entries of [KNOWN_PLACES]
     * that have a well-known one. Only used where there is no MOTIS geocoder
     * to resolve a name (32-bit devices, see EngineSupport): there a picked
     * name must carry a real coordinate, otherwise it stays the (0,0)
     * "unresolved" sentinel and e.g. Settings rejects it as a manual location.
     * Places missing here are simply not offered in that mode.
     */
    private val KNOWN_COORDINATES: Map<String, GeoPoint> = mapOf(
        "ירושלים" to GeoPoint(31.7683, 35.2137),
        "תל אביב" to GeoPoint(32.0853, 34.7818),
        "תל אביב יפו" to GeoPoint(32.0853, 34.7818),
        "חיפה" to GeoPoint(32.7940, 34.9896),
        "באר שבע" to GeoPoint(31.2530, 34.7915),
        "אשדוד" to GeoPoint(31.8044, 34.6553),
        "אשקלון" to GeoPoint(31.6688, 34.5743),
        "נתניה" to GeoPoint(32.3215, 34.8532),
        "בני ברק" to GeoPoint(32.0840, 34.8338),
        "פתח תקווה" to GeoPoint(32.0840, 34.8878),
        "ראשון לציון" to GeoPoint(31.9730, 34.7925),
        "רמת גן" to GeoPoint(32.0684, 34.8248),
        "חולון" to GeoPoint(32.0158, 34.7874),
        "בת ים" to GeoPoint(32.0231, 34.7503),
        "כפר סבא" to GeoPoint(32.1750, 34.9070),
        "הרצליה" to GeoPoint(32.1663, 34.8436),
        "רעננה" to GeoPoint(32.1848, 34.8713),
        "מודיעין" to GeoPoint(31.8969, 35.0104),
        "מודיעין מכבים רעות" to GeoPoint(31.8969, 35.0104),
        "מודיעין עילית" to GeoPoint(31.9339, 35.0378),
        "בית שמש" to GeoPoint(31.7469, 34.9882),
        "ביתר עילית" to GeoPoint(31.6964, 35.1167),
        "לוד" to GeoPoint(31.9467, 34.8903),
        "רמלה" to GeoPoint(31.9279, 34.8625),
        "עפולה" to GeoPoint(32.6078, 35.2892),
        "נצרת" to GeoPoint(32.6996, 35.3035),
        "עכו" to GeoPoint(32.9281, 35.0820),
        "טבריה" to GeoPoint(32.7959, 35.5300),
        "צפת" to GeoPoint(32.9646, 35.4960),
        "אילת" to GeoPoint(29.5577, 34.9519),
        "קריית גת" to GeoPoint(31.6100, 34.7642),
        "קריית שמונה" to GeoPoint(33.2075, 35.5706),
        "קריית אתא" to GeoPoint(32.8097, 35.1131),
        "Jerusalem" to GeoPoint(31.7683, 35.2137),
        "Tel Aviv" to GeoPoint(32.0853, 34.7818),
        "Haifa" to GeoPoint(32.7940, 34.9896),
        "Modiin Illit" to GeoPoint(31.9339, 35.0378),
        "Beitar Illit" to GeoPoint(31.6964, 35.1167),
    )

    /** Like [localMatches], but only places with a known coordinate, paired with it. */
    fun localMatchesWithCoordinates(query: String, limit: Int = 8): List<Pair<String, GeoPoint>> =
        localMatches(query, limit = Int.MAX_VALUE)
            .mapNotNull { name -> KNOWN_COORDINATES[name]?.let { name to it } }
            .take(limit)

    fun localMatches(query: String, limit: Int = 8): List<String> {
        val q = query.trim()
        if (q.length < 2) return emptyList()

        return KNOWN_PLACES
            .mapNotNull { place ->
                val score = matchScore(place, q) ?: return@mapNotNull null
                place to score
            }
            .sortedBy { it.second }
            .map { it.first }
            .distinct()
            .take(limit)
    }

    private fun matchScore(place: String, query: String): Int? {
        val placeLower = place.lowercase()
        val queryLower = query.lowercase()
        return when {
            place.equals(query, ignoreCase = true) -> 0
            place.startsWith(query, ignoreCase = true) -> 1
            placeLower.contains(queryLower) -> 10 + placeLower.indexOf(queryLower)
            else -> null
        }
    }
}
