package iam699030.gmail.movitop.nav

import android.os.SystemClock
import iam699030.gmail.movitop.data.GeoPoint
import iam699030.gmail.movitop.data.ReminderSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class NavState(
    val stepIndex: Int,
    val step: NavigationStep?,
    val distanceToTargetMeters: Double? = null,
    val usingGps: Boolean = false,
    val finished: Boolean = false,
    /**
     * Stops left until the alight stop on the current [NavigationStep.Ride] —
     * matched from GPS when a fresh fix exists, otherwise estimated from the
     * time elapsed on the ride (see [NavState.stopsEstimated]).
     */
    val ridingStopsRemaining: Int? = null,
    /** True when [ridingStopsRemaining] comes from the schedule estimate rather than GPS. */
    val stopsEstimated: Boolean = false,
    /** Last known GPS fix, carried across step transitions — the live-nav map's position marker. */
    val currentPosition: GeoPoint? = null,
    /** False on devices with no GPS (or no permission) — the UI then explains schedule mode. */
    val gpsSupported: Boolean = true
)

data class ReminderEvent(val stopsRemaining: Int, val alightStopName: String)

/**
 * Drives progress through a [NavigationStep] list. Hybrid by design (per
 * product decision): when a recent GPS fix is close enough to the current
 * step's target, it advances immediately; otherwise a per-step schedule
 * countdown (walking-speed / leg duration estimates) advances it instead, so
 * navigation still works with GPS off or unsupported. A manual next/back is
 * always available regardless of mode.
 *
 * The engine owns its own coroutine scope rather than borrowing an
 * Activity's: a nav session deliberately outlives LiveNavigationActivity
 * (Back is a soft-exit, see [PendingNavigation]), and on a GPS-less device
 * the schedule countdown is the only thing that moves the trip forward — if
 * it lived on the Activity's lifecycleScope it would die on soft-exit and
 * restart from zero on return. Countdowns are tracked as absolute deadlines
 * on the monotonic clock for the same reason. Call [stop] to end it.
 */
class NavigationEngine(
    val steps: List<NavigationStep>,
    private val locationTracker: LocationTracker?,
    private var reminderSettings: ReminderSettings = ReminderSettings()
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow(
        NavState(
            stepIndex = 0,
            step = steps.firstOrNull(),
            finished = steps.isEmpty(),
            gpsSupported = locationTracker != null
        )
    )
    val state: StateFlow<NavState> = _state.asStateFlow()

    private val _stepChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    /** Emits once per step transition — the UI vibrates on this (no TTS yet). */
    val stepChanged: SharedFlow<Unit> = _stepChanged

    /**
     * Emits once when the configured get-off reminder threshold is crossed on
     * a Ride step. Replays the latest event so a reminder that fired while
     * the live-nav screen was closed (soft-exit) is still shown when it is
     * reopened — the consumer calls [consumeReminder] after handling it.
     */
    private val _reminderFired = MutableSharedFlow<ReminderEvent>(replay = 1, extraBufferCapacity = 1)
    val reminderFired: SharedFlow<ReminderEvent> = _reminderFired

    private var scheduleJob: Job? = null
    private var started = false
    private var lastGpsPoint: GeoPoint? = null
    private var lastGpsAtMs = 0L
    private var stepStartedAtMs = SystemClock.elapsedRealtime()
    private var lastMatchedStopIndex = -1
    private var reminderFiredForStep = false

    /** Pushed live from the in-screen reminder settings dialog. */
    fun updateReminderSettings(settings: ReminderSettings) {
        reminderSettings = settings
    }

    /** Starts the schedule countdown. Idempotent — reopening the screen must not restart it. */
    fun start() {
        if (started) return
        started = true
        stepStartedAtMs = SystemClock.elapsedRealtime()
        runScheduleForCurrentStep()
    }

    /**
     * Collects GPS fixes until the calling coroutine is cancelled. Call this
     * from a lifecycle-gated scope (e.g. inside `repeatOnLifecycle(STARTED)`)
     * so location polling actually pauses while the screen/app is
     * backgrounded, unlike the schedule countdown, which keeps running on
     * the engine's own scope since it represents real elapsed time.
     */
    suspend fun trackGps() {
        val tracker = locationTracker ?: return
        tracker.updates().collectLatest { point ->
            lastGpsPoint = point
            lastGpsAtMs = SystemClock.elapsedRealtime()
            onGpsPoint(point)
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun consumeReminder() {
        _reminderFired.resetReplayCache()
    }

    fun manualAdvance() {
        val current = _state.value
        if (current.finished) return
        moveTo(current.stepIndex + 1)
    }

    fun manualBack() {
        val current = _state.value
        if (current.stepIndex == 0 && !current.finished) return
        moveTo((current.stepIndex - if (current.finished) 0 else 1).coerceAtLeast(0))
    }

    /** Jumps straight to [index] — used by the step-overview screen's "tap to jump" action. */
    fun jumpTo(index: Int) {
        if (index < 0 || index >= steps.size) return
        moveTo(index)
    }

    private fun hasFreshGps(): Boolean =
        lastGpsPoint != null && SystemClock.elapsedRealtime() - lastGpsAtMs <= GPS_STALE_AFTER_MS

    private fun onGpsPoint(point: GeoPoint) {
        val current = _state.value
        val step = current.step ?: return
        val distance = haversineMeters(point, step.point)
        _state.value = current.copy(distanceToTargetMeters = distance, usingGps = true, currentPosition = point)

        if (step is NavigationStep.Ride && step.stops.isNotEmpty()) {
            trackRideProgress(point, step)
        }

        if (step.advanceMode() == AdvanceMode.GPS && distance <= thresholdFor(step)) {
            moveTo(current.stepIndex + 1)
        }
    }

    /**
     * Advances [lastMatchedStopIndex] as GPS passes [step]'s stops. Looks at
     * every not-yet-passed stop, not just the next one: at bus speed with a
     * 2s fix interval a short stop spacing can be skipped between two fixes,
     * which used to freeze the counter for the rest of the ride.
     */
    private fun trackRideProgress(point: GeoPoint, step: NavigationStep.Ride) {
        var matched = lastMatchedStopIndex
        for (i in (lastMatchedStopIndex + 1) until step.stops.size) {
            if (haversineMeters(point, step.stops[i].point) <= RIDE_STOP_PROXIMITY_METERS) matched = i
        }
        if (matched > lastMatchedStopIndex) lastMatchedStopIndex = matched
        if (lastMatchedStopIndex < 0) return
        publishRideProgress(step, estimated = false)
    }

    /** Schedule-only fallback for [trackRideProgress]: spreads the ride's stops evenly over its duration. */
    private fun estimateRideProgress(step: NavigationStep.Ride) {
        if (step.stops.isEmpty() || step.estimatedSeconds <= 0 || hasFreshGps()) return
        val elapsedMs = SystemClock.elapsedRealtime() - stepStartedAtMs
        val fraction = (elapsedMs / (step.estimatedSeconds * 1000.0)).coerceIn(0.0, 1.0)
        val passed = (fraction * step.stops.size).toInt().coerceAtMost(step.stops.size - 1)
        if (passed - 1 > lastMatchedStopIndex) lastMatchedStopIndex = passed - 1
        publishRideProgress(step, estimated = true)
    }

    private fun publishRideProgress(step: NavigationStep.Ride, estimated: Boolean) {
        val remaining = (step.stops.size - 1 - lastMatchedStopIndex).coerceAtLeast(0)
        _state.value = _state.value.copy(ridingStopsRemaining = remaining, stopsEstimated = estimated)
        // "<=" rather than "==": GPS can skip stops and the schedule estimate
        // moves in whole steps, either of which could jump straight past the
        // exact configured count and silently never fire the reminder.
        if (reminderSettings.enabled && !reminderFiredForStep && remaining <= reminderSettings.stopsBefore) {
            reminderFiredForStep = true
            _reminderFired.tryEmit(ReminderEvent(remaining, step.alightStopName))
        }
    }

    private fun runScheduleForCurrentStep() {
        scheduleJob?.cancel()
        val step = _state.value.step ?: return
        if (step.advanceMode() != AdvanceMode.GPS || step.estimatedSeconds <= 0) return

        val deadline = stepStartedAtMs + step.estimatedSeconds * 1000L
        scheduleJob = scope.launch {
            if (step is NavigationStep.Ride) {
                while (isActive && SystemClock.elapsedRealtime() < deadline) {
                    if (_state.value.step !== step) return@launch
                    estimateRideProgress(step)
                    delay(minOf(RIDE_ESTIMATE_TICK_MS, (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(1L)))
                }
            } else {
                delay((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
            }
            // Only fire if GPS hasn't already moved us on and we're still on this step.
            if (_state.value.step === step) {
                moveTo(_state.value.stepIndex + 1)
            }
        }
    }

    private fun moveTo(index: Int) {
        scheduleJob?.cancel()
        lastMatchedStopIndex = -1
        reminderFiredForStep = false
        stepStartedAtMs = SystemClock.elapsedRealtime()
        if (index >= steps.size) {
            _state.value = _state.value.copy(finished = true, step = null, ridingStopsRemaining = null)
            return
        }
        _state.value = NavState(
            stepIndex = index,
            step = steps[index],
            usingGps = hasFreshGps(),
            currentPosition = lastGpsPoint,
            gpsSupported = locationTracker != null
        )
        _stepChanged.tryEmit(Unit)
        runScheduleForCurrentStep()
    }

    private fun thresholdFor(step: NavigationStep): Double = when (step) {
        is NavigationStep.Walk -> 20.0
        else -> 35.0
    }

    /** Ends the session for good — cancels the countdown and the engine's scope. */
    fun stop() {
        scheduleJob?.cancel()
        scope.cancel()
    }

    private companion object {
        /** Reuses [thresholdFor]'s non-walk GPS-proximity threshold for matching a ride stop. */
        const val RIDE_STOP_PROXIMITY_METERS = 35.0
        /** Older than this, a GPS fix no longer suppresses the schedule-based stop estimate. */
        const val GPS_STALE_AFTER_MS = 30_000L
        const val RIDE_ESTIMATE_TICK_MS = 5_000L
    }
}
