package app.tenshu.mail

import app.tenshu.error.ErrorCopyKey
import app.tenshu.mail.data.NotConnectedMailRepository
import app.tenshu.mail.model.MailResult
import app.tenshu.mail.ui.ComposeViewModel
import app.tenshu.mail.ui.MailAction
import app.tenshu.mail.ui.MailProblem
import app.tenshu.mail.ui.MailboxViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.tenshu.viewmodel.test.withOwnedViewModels
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The mailbox an unprovisioned iOS shell binds (`mail-private-email-service.md` §3.9 *The iOS app*). */
@OptIn(ExperimentalCoroutinesApi::class)
class NotConnectedMailRepositoryTest {

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun readsAnswerEmptyAndTheImportListIsUnreadable() = runTest {
        val repository = NotConnectedMailRepository()
        assertEquals(emptyList(), repository.messages().first())
        assertEquals(emptyList(), repository.thread("t").first())
        assertNull(repository.message("m"))
        // ⚠ `null`, so an import never files mail by an empty list of the user's addresses.
        assertNull(repository.readOwnAddresses())
    }

    @Test
    fun writesFailSayingControlIsNotRunning() = runTest {
        val repository = NotConnectedMailRepository()
        assertEquals(MailResult.Failure(ErrorCopyKey.CONTROL_NOT_RUNNING), repository.send("m"))
        assertEquals(MailResult.Failure(ErrorCopyKey.CONTROL_NOT_RUNNING), repository.sync())
    }

    @Test
    fun theMailboxAnswersEmptyAndItsSyncIsAProblem() = withOwnedViewModels { vms ->
        val mailbox = vms.own(MailboxViewModel(NotConnectedMailRepository()))
        val state = mailbox.uiState.value
        assertFalse(state.loading, "an empty answer is an answer")
        assertTrue(state.folders.all { it.unread == 0 }, "nothing unread in a mailbox that is not there")
        assertEquals(MailProblem.Failed(MailAction.SYNC, ErrorCopyKey.CONTROL_NOT_RUNNING), state.problem)
    }

    @Test
    fun aComposerDoesNotCloseOnASendThatDidNotHappen() = withOwnedViewModels { vms ->
        val composer = vms.own(ComposeViewModel(NotConnectedMailRepository(), reply = null))
        composer.addRecipient("fp")
        composer.send()
        val state = composer.uiState.value
        assertNull(state.done)
        assertEquals(MailProblem.Failed(MailAction.SAVE_DRAFT, ErrorCopyKey.CONTROL_NOT_RUNNING), state.problem)
    }
}
