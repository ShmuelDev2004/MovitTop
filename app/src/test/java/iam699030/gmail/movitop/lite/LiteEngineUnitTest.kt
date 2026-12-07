package iam699030.gmail.movitop.lite

import iam699030.gmail.movitop.data.api.PolylineDecoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LiteEngineUnitTest {

    @Test
    fun searchKeyIgnoresSpellingVariants() {
        assertEquals(LiteGeocoder.key("קריית שמונה"), LiteGeocoder.key("קרית-שמונה"))
        assertEquals(LiteGeocoder.key("בי\"ס"), LiteGeocoder.key("בי''ס"))
        assertEquals(LiteGeocoder.key("ירושלים"), LiteGeocoder.key("ירושלם"))
    }

    @Test
    fun strictKeyKeepsMatresLectionis() {
        assertTrue(LiteGeocoder.strictKey("אילת") != LiteGeocoder.strictKey("אילות"))
    }

    @Test
    fun matchScoreRanksExactAbovePrefixAbovePartial() {
        val q = LiteGeocoder.key("בני ברק")
        val exact = LiteGeocoder.matchScore(LiteGeocoder.key("בני ברק"), q)
        val prefix = LiteGeocoder.matchScore(LiteGeocoder.key("בני ברק מזרח"), q)
        val none = LiteGeocoder.matchScore(LiteGeocoder.key("רמת גן"), q)
        assertTrue(exact > prefix)
        assertTrue(prefix > 0)
        assertEquals(0, none)
    }

    @Test
    fun polylineRoundTripsThroughTheAppDecoder() {
        val points = listOf(
            LiteMotisApi.Point(31.9339, 35.0378),
            LiteMotisApi.Point(32.0853, 34.7818),
            LiteMotisApi.Point(29.5577, 34.9519)
        )
        val decoded = PolylineDecoder.decode(LiteMotisApi.encodePolyline(points), 7)
        assertEquals(points.size, decoded.size)
        points.zip(decoded).forEach { (a, b) ->
            assertEquals(a.lat, b.lat, 1e-6)
            assertEquals(a.lon, b.lon, 1e-6)
        }
    }

    @Test
    fun routeTypesMapToMotisModes() {
        assertEquals("BUS", LiteMotisApi.modeName(3))
        assertEquals("RAIL", LiteMotisApi.modeName(2))
        assertEquals("TRAM", LiteMotisApi.modeName(0))
    }
}
