package iam699030.gmail.movitop.lite

import android.content.Context
import iam699030.gmail.movitop.EngineSupport
import iam699030.gmail.movitop.data.api.GeocodeDto
import iam699030.gmail.movitop.data.api.MotisApi
import iam699030.gmail.movitop.data.api.PlaceDto
import iam699030.gmail.movitop.data.api.PlanResponseDto
import iam699030.gmail.movitop.data.api.StopTimesResponseDto

/**
 * Routes every call to whichever engine [EngineSupport] picks *at that
 * moment* — so switching engines in Settings, or importing a different data
 * package, takes effect immediately for screens that are already open.
 */
class EngineAwareApi(
    context: Context,
    private val full: MotisApi,
    private val lite: MotisApi = LiteEngine.api(context)
) : MotisApi {

    private val appContext = context.applicationContext

    private fun pick(): MotisApi = if (EngineSupport.isLite(appContext)) lite else full

    override suspend fun geocode(text: String): List<GeocodeDto> = pick().geocode(text)

    override suspend fun plan(
        fromPlace: String,
        toPlace: String,
        time: String,
        transitModes: String,
        directModes: String,
        arriveBy: Boolean,
        maxDirectTime: Int
    ): PlanResponseDto = pick().plan(fromPlace, toPlace, time, transitModes, directModes, arriveBy, maxDirectTime)

    override suspend fun stoptimes(center: String, radius: Int, n: Int, arriveBy: Boolean): StopTimesResponseDto =
        pick().stoptimes(center, radius, n, arriveBy)

    override suspend fun mapStops(min: String, max: String): List<PlaceDto> = pick().mapStops(min, max)

    override suspend fun stoptimesForStop(stopId: String, n: Int, window: Int?, arriveBy: Boolean): StopTimesResponseDto =
        pick().stoptimesForStop(stopId, n, window, arriveBy)
}
