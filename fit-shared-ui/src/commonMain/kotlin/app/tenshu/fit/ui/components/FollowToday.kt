package app.tenshu.fit.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle

/**
 * Runs a view model's `followToday` while the screen is up.
 *
 * ⚠ Scoped to STARTED: returning from the background restarts the collection, whose first emission
 * is the date right now, and a backgrounded app does not wake every minute for a screen nobody sees.
 */
@Composable
internal fun FollowToday(viewModel: Any, follow: suspend () -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(viewModel, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { follow() }
    }
}
