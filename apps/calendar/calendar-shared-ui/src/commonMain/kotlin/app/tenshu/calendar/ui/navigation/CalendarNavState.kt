package app.tenshu.calendar.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import app.tenshu.ui.navigation.enterFromAnotherApp
import org.tenshu.calendar.common.recurrence.ResolvedOccurrence

/**
 * Calendar's back stack and the occurrence its editor route points at, held for as long as the
 * activity's `ViewModelStore` lives: across a rotation or any other configuration change. Photos'
 * `PhotosNavState` and Drive's `rememberDriveBackStack` are the same shape.
 *
 * ⚠⚠ **The stack and its cargo are ONE holder, never two lifetimes.** [Destination.Editor.Existing]
 * is an address, and the occurrence it opens is [openedOccurrence]. A stack that survived a rotation
 * while the occurrence stayed in `remember` would find the slot empty, and the editor entry pops
 * itself rather than render an empty form: the user would land on the calendar anyway.
 *
 * ⚠⚠ **Retained, deliberately not `rememberSaveable`.** A [ResolvedOccurrence] has no place in a
 * saved-state `Bundle`, and a stack restored after process death without it would be the same
 * popped editor. After process death Calendar opens at [Destination.Calendar].
 *
 * ⚠ What a test pins is this holder (`CalendarNavStateTest`), not that `App` reads from it: `App`
 * wires real services, and no test composes it. Putting the shell's stack back in `remember` stays
 * green; Photos and Drive have the same gap.
 */
class CalendarNavState : ViewModel() {
    val backStack: SnapshotStateList<Destination> = mutableStateListOf(Destination.Calendar)

    /** The occurrence [Destination.Editor.Existing] is open on. See `App` for why the shell holds it. */
    var openedOccurrence: ResolvedOccurrence? by mutableStateOf(null)

    /**
     * The reminder payload this holder has already navigated for.
     *
     * ⚠⚠ A rotation recreates the activity, which reads the SAME launch intent and hands `App` the
     * same payload again. With the stack retained, opening it a second time would truncate whatever
     * the user had moved on to and put the editor back up. A different payload is a new tap.
     */
    var handledTapPayload: String? = null

    /**
     * Opens [occurrence] in the editor over the calendar (a reminder tap): truncates to the calendar,
     * then pushes, so a second tap replaces the first editor rather than burying it.
     *
     * ⚠ After [openFromAnotherApp] the bottom entry is an editor, not the calendar (CO-D11), and
     * truncating to it would leave two editors against one [openedOccurrence] slot.
     */
    fun openOverCalendar(occurrence: ResolvedOccurrence) {
        openedOccurrence = occurrence
        while (backStack.size > 1) backStack.removeLastOrNull()
        if (backStack.lastOrNull() != Destination.Calendar) backStack.enterFromAnotherApp(Destination.Calendar)
        backStack.add(Destination.Editor.Existing(occurrence.eventId, occurrence.recurrenceId))
    }

    /**
     * Opens [occurrence] because another app asked for it (`control-cross-app-open.md` CO-D11): the
     * editor becomes the **only** entry, with its occurrence written to the slot first.
     *
     * ⚠⚠ Not the reminder path's truncate-and-push. That keeps [Destination.Calendar] underneath,
     * so back from a Mia citation landed on the month instead of returning to Mia.
     */
    fun openFromAnotherApp(occurrence: ResolvedOccurrence) {
        openedOccurrence = occurrence
        backStack.enterFromAnotherApp(Destination.Editor.Existing(occurrence.eventId, occurrence.recurrenceId))
    }
}

@Composable
fun rememberCalendarNavState(): CalendarNavState = viewModel { CalendarNavState() }
