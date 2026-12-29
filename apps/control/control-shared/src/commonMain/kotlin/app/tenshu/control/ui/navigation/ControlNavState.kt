package app.tenshu.control.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel

/**
 * Control's back stack, held for as long as the activity's `ViewModelStore` lives: across a
 * rotation or any other configuration change. Photos' `PhotosNavState` and Drive's
 * `rememberDriveBackStack` are the same shape.
 *
 * ⚠⚠ **The start destination seeds the stack once.** `App` detects the landing state on every new
 * composition, a rotation included, and hands the result here; a kept stack ignores it, so a
 * rotation neither drops the user back to Home nor re-opens the notification deep link the
 * recreated activity reads again from its launch intent. The one exception is [adopt]'s: a
 * [Destination.Locked] landing always wins, so a kept stack can never step past unlock.
 *
 * ⚠⚠ **Retained, deliberately not `rememberSaveable`.** Onboarding and account routes carry data
 * that has no place in a saved-state `Bundle`, which outlives the process. After process death
 * Control detects its landing afresh.
 *
 * ⚠ What a test pins is this holder (`ControlNavStateTest`), not that `App` reads from it: `App`
 * wires real services, and no test composes it. Putting the shell's stack back in `remember` stays
 * green; Photos and Drive have the same gap.
 */
class ControlNavState(initialDestination: Destination) : ViewModel() {
    val backStack: SnapshotStateList<Destination> = mutableStateListOf(initialDestination)

    /**
     * Takes a freshly detected [start] destination for a stack that may have been kept: kept as it
     * is, unless [start] is [Destination.Locked] and the stack is not already on the locked screen.
     */
    internal fun adopt(start: Destination) {
        if (start == Destination.Locked && backStack.firstOrNull() != Destination.Locked) {
            backStack.clear()
            backStack.add(Destination.Locked)
        }
    }
}

/**
 * Control's retained nav state. [initialDestination] seeds a new holder; a kept one only checks it
 * through [ControlNavState.adopt], once per composition.
 */
@Composable
fun rememberControlNavState(initialDestination: Destination): ControlNavState {
    val state = viewModel { ControlNavState(initialDestination) }
    remember(state) { state.adopt(initialDestination) }
    return state
}
