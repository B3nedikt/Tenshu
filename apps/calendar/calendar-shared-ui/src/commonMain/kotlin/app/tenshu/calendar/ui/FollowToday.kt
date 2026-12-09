package app.tenshu.calendar.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.tenshu.calendar.model.todayUpdates
import kotlinx.datetime.TimeZone

/**
 * Keeps [viewModel]'s `today` on the clock while the screen is up.
 *
 * ⚠ Scoped to STARTED: returning from the background restarts the collection, whose first emission
 * is the date right now, and a backgrounded app does not wake every minute for a screen nobody sees.
 */
@Composable
internal fun FollowToday(viewModel: CalendarViewModel) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(viewModel, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            todayUpdates(zone = ::currentSystemZone).collect(viewModel::updateToday)
        }
    }
}

/** The zone the operating system is in now, even if the runtime cached an earlier answer. */
internal expect fun currentSystemZone(): TimeZone
