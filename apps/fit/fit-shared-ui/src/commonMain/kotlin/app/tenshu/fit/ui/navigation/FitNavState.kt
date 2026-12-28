package app.tenshu.fit.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel

/**
 * Fit's back stack, held for as long as the activity's `ViewModelStore` lives: across a
 * rotation or any other configuration change. Photos' `PhotosNavState` and Drive's
 * `rememberDriveBackStack` are the same shape.
 *
 * ⚠⚠ **Retained, deliberately not `rememberSaveable`.** The stack then shares one lifetime with
 * the nav entries' view models, so a destination is never restored without its view model, and no
 * route has to fit a saved-state `Bundle`. After process death Fit opens at
 * [Destination.Home].
 *
 * ⚠ A draft under review is found again either way: the shell re-adds [Destination.RecordSummary]
 * from the recording engine's state whenever it is missing from the stack.
 *
 * ⚠ What a test pins is this holder (`FitNavStateTest`), not that `App` reads from it: `App`
 * wires real services, and no test composes it. Putting the shell's stack back in `remember` stays
 * green; Photos and Drive have the same gap.
 */
class FitNavState : ViewModel() {
    val backStack: SnapshotStateList<Destination> = mutableStateListOf(Destination.Home)
}

@Composable
fun rememberFitNavState(): FitNavState = viewModel { FitNavState() }
