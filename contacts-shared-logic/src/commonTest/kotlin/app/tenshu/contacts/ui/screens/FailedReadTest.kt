package app.tenshu.contacts.ui.screens

import app.tenshu.contacts.data.ContactsRepository
import app.tenshu.contacts.data.MockContactsRepository
import app.tenshu.contacts.model.Contact
import app.tenshu.contacts.model.OwnProfile
import app.tenshu.contacts.model.OwnProfileRead
import app.tenshu.contacts.ui.screens.detail.ContactDetailViewModel
import app.tenshu.contacts.ui.screens.list.ContactListViewModel
import app.tenshu.contacts.ui.screens.profile.ProfileViewModel
import app.tenshu.liststate.ListLoadState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.tenshu.viewmodel.test.vmTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A read that failed says nothing about the user's data. Seen on an emulator with Control frozen:
 * the profile card said "No name set" to someone whose name was saved, because the failure had
 * been folded into the default profile.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class FailedReadTest {

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    /** Reads whose outcomes the test sends. */
    private class ScriptedReads(
        private val delegate: ContactsRepository = MockContactsRepository(),
    ) : ContactsRepository by delegate {
        val people = MutableSharedFlow<ListLoadState<Contact>>(replay = 1)
        val profile = MutableSharedFlow<OwnProfileRead>(replay = 1)

        override fun contacts(): Flow<ListLoadState<Contact>> = people

        override fun ownProfile(): Flow<OwnProfileRead> = profile
    }

    private val mira = Contact(personId = "person-mira", displayName = "Mira")

    @Test
    fun aFailedListReadIsNotAnEmptyAddressBook() = vmTest { vms ->
        val reads = ScriptedReads()
        val vm = vms.own(ContactListViewModel(reads))

        reads.people.emit(ListLoadState.Failed)

        assertTrue(vm.uiState.value.loadFailed)
        assertFalse(vm.uiState.value.loaded)
        assertFalse(vm.uiState.value.isEmpty, "a failure must not render as \"No contacts yet\"")
    }

    @Test
    fun theListRecoversWhenTheRetriedReadAnswers() = vmTest { vms ->
        val reads = ScriptedReads()
        val vm = vms.own(ContactListViewModel(reads))
        reads.people.emit(ListLoadState.Failed)

        reads.people.emit(ListLoadState.Loaded(listOf(mira)))

        assertTrue(vm.uiState.value.loaded)
        assertFalse(vm.uiState.value.loadFailed)
        assertEquals(listOf(mira), vm.uiState.value.contacts)
    }

    @Test
    fun aLaterFailureKeepsTheRowsAnEarlierReadAnswered() = vmTest { vms ->
        val reads = ScriptedReads()
        val vm = vms.own(ContactListViewModel(reads))
        reads.people.emit(ListLoadState.Loaded(listOf(mira)))

        reads.people.emit(ListLoadState.Failed)

        assertEquals(listOf(mira), vm.uiState.value.contacts)
        assertTrue(vm.uiState.value.loaded)
    }

    @Test
    fun aFailedReadIsNotAMissingContact() = vmTest { vms ->
        val reads = ScriptedReads()
        val vm = vms.own(ContactDetailViewModel(reads, mira.personId))

        reads.people.emit(ListLoadState.Failed)

        assertTrue(vm.uiState.value.loadFailed)
        assertFalse(vm.uiState.value.isMissing, "a failure must not say the contact no longer exists")

        reads.people.emit(ListLoadState.Loaded(listOf(mira)))

        assertEquals(mira, vm.uiState.value.contact)
        assertFalse(vm.uiState.value.loadFailed)
    }

    @Test
    fun aFailedProfileReadIsNotAnUnsetName() = vmTest { vms ->
        val reads = ScriptedReads()
        val vm = vms.own(ProfileViewModel(reads))

        reads.profile.emit(OwnProfileRead.Failed)

        assertTrue(vm.uiState.value.loadFailed)
        assertFalse(vm.uiState.value.loaded, "the card must not show \"No name set\"")
    }

    @Test
    fun theProfileRecoversWhenTheRetriedReadAnswers() = vmTest { vms ->
        val reads = ScriptedReads()
        val vm = vms.own(ProfileViewModel(reads))
        reads.profile.emit(OwnProfileRead.Failed)

        reads.profile.emit(OwnProfileRead.Loaded(OwnProfile(displayName = "Ada")))

        assertTrue(vm.uiState.value.loaded)
        assertFalse(vm.uiState.value.loadFailed)
        assertEquals("Ada", vm.uiState.value.profile.displayName)
    }
}
