package app.tenshu.photos.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import app.tenshu.photos.model.Photo

/**
 * Photos' back stack and the rows its routes point at, held for as long as the activity's
 * `ViewModelStore` lives: across a rotation or any other configuration change. Drive's
 * `rememberDriveBackStack` is the same shape.
 *
 * ⚠⚠ **The stack and its cargo are ONE holder, never two lifetimes.** A route is an address
 * ([Destination]): [Destination.Viewer] over [PhotoCollection.Fixed] names [viewerPhotos], over
 * [PhotoCollection.Edited] names [editedPhotos], and [Destination.Editor] needs [editingPhoto]. A
 * stack that survived a rotation while these stayed in `remember` would reopen the viewer on an empty
 * list. [editOverlay] rides along for its own reason: without it a viewer over the feed redraws a
 * just-redacted photograph as it was until the feed reloads.
 *
 * ⚠⚠ **Retained, deliberately not `rememberSaveable`.** The cargo is `List<Photo>`, which has no
 * place in a saved-state `Bundle` (it can exceed the Binder limit and crash the app when stopped), and
 * a stack restored after process death without it would be the same empty viewer. After process death
 * Photos opens at the feed. ⚠ The nav entries' own view models (`KmpNavHost`'s `ViewModelStore`
 * decorator) survive a rotation too, but not every exit this holder survives: when a blank takes the
 * nav host out of composition they are cleared and rebuilt, while the stack stays. Harmless, as each
 * entry rebuilds its own.
 *
 * ⚠ What a test pins is this holder (`PhotosNavStateTest`), not that `App` reads from it: `App` wires
 * real services, and no test composes it. Putting the shell's stack back in `remember` stays green;
 * Drive's has the same gap.
 */
class PhotosNavState : ViewModel() {
    val backStack: SnapshotStateList<Destination> = mutableStateListOf(Destination.Feed)

    /** The rows a [PhotoCollection.Fixed] viewer pages over, captured at the tap. */
    var viewerPhotos: List<Photo> by mutableStateOf(emptyList())

    /** The copy the editor just saved, paged by a [PhotoCollection.Edited] viewer (ED-1). */
    var editedPhotos: List<Photo> by mutableStateOf(emptyList())

    /** The photograph [Destination.Editor] is open on (ED-1). */
    var editingPhoto: Photo? by mutableStateOf(null)

    /** ED-3: photos whose edit was saved or reverted, by path, laid over every list until it catches up. */
    var editOverlay: Map<String, Photo> by mutableStateOf(emptyMap())
}

@Composable
fun rememberPhotosNavState(): PhotosNavState = viewModel { PhotosNavState() }
