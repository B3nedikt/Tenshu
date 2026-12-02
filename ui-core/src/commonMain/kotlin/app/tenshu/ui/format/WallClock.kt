package app.tenshu.ui.format

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.datetime.TimeZone

/** The instant and the zone a screen renders relative times and calendar dates against. */
data class WallClock(val nowMs: Long, val timeZone: TimeZone)

/**
 * The wall clock: emitted on collection, then every [interval].
 *
 * ⚠ [zone] is a function because the zone can change while this runs; it is read on every tick.
 */
fun wallClockUpdates(
    clock: Clock = Clock.System,
    zone: () -> TimeZone = ::currentSystemZone,
    interval: Duration = 1.minutes,
): Flow<WallClock> = flow {
    while (true) {
        emit(WallClock(clock.now().toEpochMilliseconds(), zone()))
        delay(interval)
    }
}

/**
 * The wall clock, kept current while the screen is up.
 *
 * ⚠ Scoped to STARTED: returning from the background restarts the collection, whose first emission
 * is the time right now, and a backgrounded app does not wake every minute for a screen nobody sees.
 */
@Composable
fun rememberWallClock(
    clock: Clock = Clock.System,
    zone: () -> TimeZone = ::currentSystemZone,
    interval: Duration = 1.minutes,
): State<WallClock> {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val initial = remember(clock, zone) { WallClock(clock.now().toEpochMilliseconds(), zone()) }
    return produceState(initial, lifecycle, clock, zone, interval) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            wallClockUpdates(clock, zone, interval).collect { value = it }
        }
    }
}

/** The zone the operating system is in now, even if the runtime cached an earlier answer. */
expect fun currentSystemZone(): TimeZone
