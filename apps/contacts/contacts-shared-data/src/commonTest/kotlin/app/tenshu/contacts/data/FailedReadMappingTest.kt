package app.tenshu.contacts.data

import kotlinx.coroutines.flow.first
import app.tenshu.contacts.model.Contact
import app.tenshu.contacts.model.OwnProfile
import app.tenshu.contacts.model.OwnProfileRead
import app.tenshu.liststate.ListLoadState
import kotlinx.coroutines.test.runTest
import org.tenshu.contact.test.FakeInviteRelay
import org.tenshu.contact.test.createContactProxy
import org.tenshu.core.GenericError
import org.tenshu.core.TResult
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.toTList
import org.tenshu.preference.RealmSetting
import kotlin.test.Test
import kotlin.test.assertEquals

/** The repository reports a failed read as failed, never as an answer that holds nothing. */
class FailedReadMappingTest {

    private val mira = Contact(personId = "person-mira", displayName = "Mira")

    @Test
    fun aFailedSettingsReadIsAFailedProfile() = runTest {
        val ctx = createContactProxy(FakeInviteRelay(), "failed read test", backgroundScope).proxy.tContext
        val failed: TResult<TList<RealmSetting>> =
            TResult.Failure.create(ctx, GenericError.create(ctx, "Control did not answer"))

        assertEquals(OwnProfileRead.Failed, failed.toOwnProfileRead())
    }

    @Test
    fun anAnsweredEmptyRealmIsTheDefaultProfile() = runTest {
        val ctx = createContactProxy(FakeInviteRelay(), "failed read test", backgroundScope).proxy.tContext
        val answered: TResult<TList<RealmSetting>> =
            TResult.Success.create(ctx, emptyList<RealmSetting>().toTList(ctx))

        assertEquals(OwnProfileRead.Loaded(OwnProfile()), answered.toOwnProfileRead())
    }

    @Test
    fun anyFailedRelationFailsTheAddressBook() {
        val people = ListLoadState.Loaded(listOf(mira))
        val none = ListLoadState.Loaded(emptyList<Nothing>())

        assertEquals(
            ListLoadState.Failed,
            joinedContacts(people, ListLoadState.Failed, none, none),
            "contacts joined without their keys would all read as unverified",
        )
        assertEquals(ListLoadState.Loaded(listOf(mira)), joinedContacts(people, none, none, none))
    }

    @Test
    fun aFailedPhotoReadOnlyLeavesThePhotosOut() {
        val people = ListLoadState.Loaded(listOf(mira))
        val none = ListLoadState.Loaded(emptyList<Nothing>())

        assertEquals(ListLoadState.Loaded(listOf(mira)), joinedContacts(people, none, none, ListLoadState.Failed))
        // Photos still loading do not hold the address book back.
        assertEquals(ListLoadState.Loaded(listOf(mira)), joinedContacts(people, none, none, ListLoadState.Loading))
    }

    /** The repository's composition: a photo read that has not answered yet never holds the list. */
    @Test
    fun anUnansweredPhotoReadDoesNotHoldTheList() = kotlinx.coroutines.test.runTest {
        val people = ListLoadState.Loaded(listOf(mira))
        val none = ListLoadState.Loaded(emptyList<Nothing>())
        val neverAnswers = kotlinx.coroutines.flow.flow<ListLoadState<Pair<String, ByteArray>>> {
            kotlinx.coroutines.awaitCancellation()
        }

        val first = kotlinx.coroutines.withTimeout(5_000) {
            joinedContactsFlow(
                kotlinx.coroutines.flow.flowOf(people),
                kotlinx.coroutines.flow.flowOf(none),
                kotlinx.coroutines.flow.flowOf(none),
                neverAnswers,
            ).first()
        }
        assertEquals(ListLoadState.Loaded(listOf(mira)), first)
    }
}
