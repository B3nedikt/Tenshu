package app.tenshu.timeline.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import app.tenshu.timeline.ui.screens.home.HomeTab

/**
 * Timeline's back stack and the Home surface showing on it, held for as long as the activity's
 * `ViewModelStore` lives: across a rotation or any other configuration change. Photos'
 * `PhotosNavState` and Drive's `rememberDriveBackStack` are the same shape.
 *
 * ⚠⚠ **The stack and [tab] are ONE holder.** Home's three surfaces are shell state, not
 * destinations (see `App`), so a stack that survived a rotation while the tab stayed in `remember`
 * would put the user back on Home's first surface with Places or Activities still selected a
 * moment ago.
 *
 * ⚠⚠ **Retained, deliberately not `rememberSaveable`.** The stack then shares one lifetime with
 * the nav entries' view models, so a destination is never restored without its view model. After
 * process death Timeline opens at [Destination.Home], on [HomeTab.Home].
 *
 * ⚠ What a test pins is this holder (`TimelineNavStateTest`), not that `App` reads from it: `App`
 * wires real services, and no test composes it. Putting the shell's stack back in `remember` stays
 * green; Photos and Drive have the same gap.
 */
class TimelineNavState : ViewModel() {
    val backStack: SnapshotStateList<Destination> = mutableStateListOf(Destination.Home)

    /**
     * Which of Home's surfaces is showing.
     *
     * ⚠⚠ A `MutableState` object, never a plain `var`: `App` hands the state itself into the nav
     * host, because an entry's content lambda is cached on Android and a captured value would freeze.
     */
    val tab: MutableState<HomeTab> = mutableStateOf(HomeTab.Home)
}

@Composable
fun rememberTimelineNavState(): TimelineNavState = viewModel { TimelineNavState() }
