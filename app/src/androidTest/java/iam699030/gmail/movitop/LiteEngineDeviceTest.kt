package iam699030.gmail.movitop

import android.os.ParcelFileDescriptor
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import iam699030.gmail.movitop.data.RealMotisRepository
import iam699030.gmail.movitop.data.TransportMode
import iam699030.gmail.movitop.data.TripTime
import iam699030.gmail.movitop.lite.LiteEngine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Calendar
import java.util.TimeZone

/**
 * End-to-end check of the lite engine on a real Android runtime (CI runs it
 * on a 32-bit emulator): the data is pushed to /data/local/tmp/lite_router.bin
 * by the workflow, copied into the app's data dir, and then the same
 * repository the screens use plans real trips through it.
 */
@RunWith(AndroidJUnit4::class)
class LiteEngineDeviceTest {

    companion object {
        private const val PUSHED_DATA = "/data/local/tmp/lite_router.bin"

        @JvmStatic
        @BeforeClass
        fun installData() {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val context = instrumentation.targetContext
            val target = LiteEngine.dataFile(context)
            target.parentFile?.mkdirs()
            // The app process can't read /data/local/tmp itself; the shell can.
            val pfd = instrumentation.uiAutomation.executeShellCommand("cat $PUSHED_DATA")
            ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
                target.outputStream().use { input.copyTo(it) }
            }
            LiteEngine.reload()
        }
    }

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    /** Next weekday (Sun-Thu in Israel) at 08:00 local time. */
    private fun nextWeekdayMorning(): Long {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("Asia/Jerusalem"))
        cal.add(Calendar.DAY_OF_MONTH, 1)
        while (cal.get(Calendar.DAY_OF_WEEK) == Calendar.FRIDAY || cal.get(Calendar.DAY_OF_WEEK) == Calendar.SATURDAY) {
            cal.add(Calendar.DAY_OF_MONTH, 1)
        }
        cal.set(Calendar.HOUR_OF_DAY, 8)
        cal.set(Calendar.MINUTE, 0)
        return cal.timeInMillis
    }

    @Test
    fun liteEngineIsSelectedAndHasData() {
        assertTrue("lite engine expected on this build/device", EngineSupport.isLite(context))
        assertTrue(MotisForegroundService.hasOfflineData(context))
    }

    @Test
    fun placeSearchFindsCitiesAndStreets(): Unit = runBlocking {
        val repo = RealMotisRepository(context)
        val city = repo.geocodePlaces("מודיעין עילית")
        assertTrue("no city hits", city.any { it.lat != 0.0 })
        val street = repo.geocodePlaces("רבי עקיבא בני ברק")
        assertTrue("no street hits", street.any { it.lat != 0.0 && it.name.contains("עקיבא") })
    }

    @Test
    fun transitRouteWithDetailAndNavigationSteps(): Unit = runBlocking {
        val repo = RealMotisRepository(context)
        val tripTime = TripTime(nextWeekdayMorning())
        val options = repo.getRoutes("מודיעין עילית", "בני ברק", tripTime)
        val transit = options.filter { it.mode == TransportMode.TRANSIT }
        assertTrue("no transit options: $options", transit.isNotEmpty())
        assertTrue("no taxi option", options.any { it.mode == TransportMode.TAXI })

        val detail = repo.getRouteDetail("מודיעין עילית", "בני ברק", transit.first(), tripTime)
        assertTrue(detail.steps.isNotEmpty())
        assertTrue(detail.polyline.size >= 2)
        assertTrue(detail.navigationSteps.any { it is iam699030.gmail.movitop.nav.NavigationStep.Ride })
    }

    @Test
    fun arriveBySearchWorks(): Unit = runBlocking {
        val repo = RealMotisRepository(context)
        val options = repo.getRoutes("ירושלים", "בית שמש", TripTime(nextWeekdayMorning() + 4 * 3_600_000L, arriveBy = true))
        assertTrue(options.any { it.mode == TransportMode.TRANSIT })
    }

    @Test
    fun mapStopsAndStopDepartures(): Unit = runBlocking {
        val repo = RealMotisRepository(context)
        val stops = repo.stopsInBounds(
            iam699030.gmail.movitop.data.GeoPoint(31.92, 35.02),
            iam699030.gmail.movitop.data.GeoPoint(31.95, 35.05)
        )
        assertTrue("no stops in Modiin Illit viewport", stops.isNotEmpty())
        // Departures depend on the current time (none on Shabbat) — just make sure it doesn't fail.
        repo.departuresAtStop(stops.first().stopId, stops.first().point)
        repo.nearbyDepartures(stops.first().point)
    }

    @Test
    fun mainScreenStartsWithTheLiteEngine() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            Thread.sleep(4000)
            scenario.onActivity { activity -> assertTrue(!activity.isFinishing) }
        }
    }

    @Test
    fun settingsScreenOpens() {
        ActivityScenario.launch(SettingsActivity::class.java).use { scenario ->
            Thread.sleep(1500)
            scenario.onActivity { activity -> assertTrue(!activity.isFinishing) }
        }
    }
}
