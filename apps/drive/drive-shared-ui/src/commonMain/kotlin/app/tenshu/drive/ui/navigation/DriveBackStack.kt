package app.tenshu.drive.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel

private class DriveBackStackHolder : ViewModel() {
    val backStack: SnapshotStateList<Destination> = mutableStateListOf(Destination.Home)
}

/**
 * Drive's back stack, held for as long as the activity's `ViewModelStore` lives: across a rotation
 * or any other configuration change, and across the shell leaving composition for a Control wall.
 *
 * ⚠⚠ **Retained, deliberately not `rememberSaveable`.** The stack and the entries' view models then
 * share one lifetime, so a destination is never restored without its view model. Saved state
 * outlives the process, and three destinations cannot take that:
 * - [Destination.RedeemInvite] carries the raw `K_link` (threat model A25), which would enter the
 *   saved-state `Bundle`.
 * - Its rebuilt view model starts again at *confirm*, and confirming a redeemed link answers
 *   `AlreadyUsed`: the loud T-CI-01 warning that someone else took the invite, about the user's own
 *   redemption.
 * - [Destination.MovePicker] carries the whole selection at every level, which can exceed the
 *   Binder limit and crash the app when it is stopped.
 *
 * After process death Drive opens at Home.
 */
@Composable
fun rememberDriveBackStack(): SnapshotStateList<Destination> =
    viewModel { DriveBackStackHolder() }.backStack
