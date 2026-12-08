package app.tenshu.home.ui.screens.activity

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.tenshu.home.model.CurrentDay
import app.tenshu.home.model.currentDayUpdates
import kotlin.time.Clock
import kotlinx.datetime.TimeZone
import kotlinx.datetime.todayIn

/**
 * The current day, kept on the clock while the screen is up.
 *
 * ⚠ Scoped to STARTED: returning from the background restarts the collection, whose first emission
 * is the day right now, and a backgrounded app does not wake every minute for a screen nobody sees.
 */
@Composable
internal fun rememberCurrentDay(): State<CurrentDay> {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val initial = remember {
        val zone = currentSystemZone()
        CurrentDay(Clock.System.todayIn(zone), zone)
    }
    return produceState(initial, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            currentDayUpdates(zone = ::currentSystemZone).collect { value = it }
        }
    }
}

/** The zone the operating system is in now, even if the runtime cached an earlier answer. */
internal expect fun currentSystemZone(): TimeZone
