package app.tenshu.calendar.ui.navigation

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import kotlinx.datetime.LocalDateTime
import org.tenshu.calendar.common.recurrence.ResolvedOccurrence
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame

/**
 * Turning an Android phone recreates the activity: the composition is torn down and built again, and
 * the activity's `ViewModelStore` is kept. These tests model exactly that pair, the composition going
 * away while the owner stays, which is what used to land Calendar back on the month.
 */
@OptIn(ExperimentalTestApi::class)
class CalendarNavStateTest {

    private class Owner : ViewModelStoreOwner {
        override val viewModelStore = ViewModelStore()
    }

    private val occurrence = ResolvedOccurrence(
        eventId = "dentist",
        calendarId = "personal",
        recurrenceId = "",
        title = "Dentist",
        location = "",
        notes = "",
        startLocal = LocalDateTime(2026, 12, 16, 9, 0),
        endLocal = LocalDateTime(2026, 12, 16, 10, 0),
        zoneId = "Europe/Berlin",
        allDay = false,
        isOverridden = false,
        recurrenceRule = "",
    )

    @Test
    fun theOpenEditorAndItsOccurrenceSurviveTheCompositionBeingRebuilt() = runComposeUiTest {
        val owner = Owner()
        var composed by mutableStateOf(true)
        var state: CalendarNavState? = null
        setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                if (composed) state = rememberCalendarNavState()
            }
        }
        waitForIdle()
        val editor = Destination.Editor.Existing(occurrence.eventId, occurrence.recurrenceId)
        state!!.openedOccurrence = occurrence
        state!!.backStack.add(editor)
        state!!.handledTapPayload = "reminder-payload"

        val before = state
        composed = false
        waitForIdle()
        composed = true
        waitForIdle()

        assertSame(before, state, "the rebuilt composition must be handed the same holder")
        assertEquals(listOf(Destination.Calendar, editor), state!!.backStack.toList())
        // ⚠⚠ The route alone is not enough: an editor route with no occurrence pops itself.
        assertEquals(occurrence, state!!.openedOccurrence)
        // ⚠⚠ And the tap it came from stays handled, so the same payload is not opened again.
        assertEquals("reminder-payload", state!!.handledTapPayload)
    }

    @Test
    fun theSettingsRouteIsKeptWhenTheCompositionIsRebuilt() = runComposeUiTest {
        val owner = Owner()
        var composed by mutableStateOf(true)
        var state: CalendarNavState? = null
        setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                if (composed) state = rememberCalendarNavState()
            }
        }
        waitForIdle()
        state!!.backStack.add(Destination.Settings)
        state!!.backStack.add(Destination.Licences)

        composed = false
        waitForIdle()
        composed = true
        waitForIdle()

        assertEquals(
            listOf(Destination.Calendar, Destination.Settings, Destination.Licences),
            state!!.backStack.toList(),
        )
    }

    @Test
    fun aClearedOwnerStartsAgainAtTheCalendar() = runComposeUiTest {
        val first = Owner()
        var owner by mutableStateOf(first)
        var state: CalendarNavState? = null
        setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                state = rememberCalendarNavState()
            }
        }
        waitForIdle()
        val old = state
        state!!.openedOccurrence = occurrence
        state!!.backStack.add(Destination.Editor.Existing(occurrence.eventId, occurrence.recurrenceId))
        state!!.handledTapPayload = "reminder-payload"

        first.viewModelStore.clear()
        owner = Owner()
        waitForIdle()

        assertNotSame(old, state)
        assertEquals(listOf<Destination>(Destination.Calendar), state!!.backStack.toList())
        assertNull(state!!.openedOccurrence)
        assertNull(state!!.handledTapPayload)
    }

    @Test
    fun anOccurrenceFromAnotherAppIsTheOnlyEntryAndCarriesItsOccurrence() {
        // ⚠⚠ CO-D11: the reminder path keeps the month underneath, and a cross-app open used it, so
        // back from a Mia citation landed on the month instead of returning to Mia.
        val state = CalendarNavState()
        state.backStack.add(Destination.Settings)

        state.openFromAnotherApp(occurrence)

        assertEquals(
            listOf<Destination>(Destination.Editor.Existing(occurrence.eventId, occurrence.recurrenceId)),
            state.backStack.toList(),
        )
        // ⚠⚠ The route alone pops itself: the editor reads its occurrence from this slot.
        assertEquals(occurrence, state.openedOccurrence)
    }

    @Test
    fun aReminderTapOverACrossAppEditorPutsTheCalendarBackUnderneath() {
        // ⚠ Truncating to the cross-app editor left `[Editor(a), Editor(b)]` against one slot.
        val state = CalendarNavState()
        state.openFromAnotherApp(occurrence)
        val other = occurrence.copy(eventId = "physio")

        state.openOverCalendar(other)

        assertEquals(
            listOf(Destination.Calendar, Destination.Editor.Existing(other.eventId, other.recurrenceId)),
            state.backStack.toList(),
        )
        assertEquals(other, state.openedOccurrence)
    }

    @Test
    fun aReminderTapOverTheCalendarKeepsItsOwnRoot() {
        val state = CalendarNavState()
        state.backStack.add(Destination.Settings)
        state.openOverCalendar(occurrence)
        assertEquals(
            listOf(Destination.Calendar, Destination.Editor.Existing(occurrence.eventId, occurrence.recurrenceId)),
            state.backStack.toList(),
        )
    }
}
