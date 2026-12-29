package app.tenshu.contacts.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel

/**
 * Contacts's back stack, held for as long as the activity's `ViewModelStore` lives: across a
 * rotation or any other configuration change. Photos' `PhotosNavState` and Drive's
 * `rememberDriveBackStack` are the same shape.
 *
 * ⚠⚠ **Retained, deliberately not `rememberSaveable`.** The stack then shares one lifetime with
 * the nav entries' view models, so a destination is never restored without its view model, and no
 * route has to fit a saved-state `Bundle`. After process death Contacts opens at
 * [Destination.Contacts].
 *
 * ⚠ The raw stack is what is kept, never `ContactPanes.paneStack`'s fold of it, so a rotation
 * that crosses the list-detail width re-folds the same stack for the new width. The invite sheet
 * and the confirm dialog stay in `remember`: they are dialogs, and close on a rotation.
 *
 * ⚠ What a test pins is this holder (`ContactsNavStateTest`), not that `App` reads from it: `App`
 * wires real services, and no test composes it. Putting the shell's stack back in `remember` stays
 * green; Photos and Drive have the same gap.
 */
class ContactsNavState : ViewModel() {
    val backStack: SnapshotStateList<Destination> = mutableStateListOf(Destination.Contacts)
}

@Composable
fun rememberContactsNavState(): ContactsNavState = viewModel { ContactsNavState() }
