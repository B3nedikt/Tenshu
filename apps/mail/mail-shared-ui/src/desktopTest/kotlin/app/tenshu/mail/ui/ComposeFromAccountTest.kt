package app.tenshu.mail.ui

import app.tenshu.mail.model.MailAccountInfo
import app.tenshu.mail.model.MailSendingSetup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.tenshu.mail.MailAccount
import org.tenshu.mail.MailFolder
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/** The composer's From and its recipients (`mail-private-email-service.md` §3.11 *Sending from an account*). */
@OptIn(ExperimentalCoroutinesApi::class)
class ComposeFromAccountTest {

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private val sending = MailSendingSetup("smtp.example.org", 465, MailAccount.Security.TLS)

    private fun repository() = FakeMailRepository().apply {
        storedAccounts.value = listOf(
            MailAccountInfo("a0", "ann@example.org", "imap.example.org", 993, MailAccount.Security.TLS, "ann", sending),
            MailAccountInfo("a1", "old@example.net", "imap.example.net", 993, MailAccount.Security.TLS, "old"),
        )
    }

    @Test
    fun onlyAccountsThatCanSendAreSenders_andTheMessageGoesFromTheOneChosen() = runTest {
        val repository = repository()
        val composer = ComposeViewModel(repository, autosaveDelayMs = 3_600_000)
        assertEquals(listOf("a0"), composer.uiState.value.senders.map { it.accountId })

        composer.setFrom("a0")
        assertFalse(composer.addAddress("not an address"))
        composer.addAddress("bob@example.com")
        composer.setSubject("Hello")
        composer.send()

        assertEquals(ComposeDone.SENT, composer.uiState.value.done)
        assertEquals("a0", repository.draftsFrom[composer.messageId])
        val sent = repository.message(composer.messageId)!!
        assertEquals(MailFolder.SENT, sent.summary.folder)
        assertEquals(listOf("bob@example.com"), sent.summary.recipients.map { it.address })
    }

    @Test
    fun aContactOnMailFromAnAccountIsRefusedBeforeAnythingIsWritten() = runTest {
        val repository = repository()
        val composer = ComposeViewModel(repository, autosaveDelayMs = 3_600_000)
        composer.addRecipient("fp-ana")
        composer.setFrom("a0")
        composer.send()

        assertEquals(MailProblem.RecipientsDoNotFitSender, composer.uiState.value.problem)
        assertNull(composer.uiState.value.done)
        assertNull(repository.message(composer.messageId))

        // And an address on Tenshu mail, the other way round.
        val tenshu = ComposeViewModel(repository, autosaveDelayMs = 3_600_000)
        tenshu.setFrom("a0")
        tenshu.addAddress("bob@example.com")
        tenshu.setFrom(null)
        tenshu.send()
        assertEquals(MailProblem.RecipientsDoNotFitSender, tenshu.uiState.value.problem)
    }

    @Test
    fun aReplyStartsFromTheAccountItAnswers() = runTest {
        val repository = repository()
        val reply = MailReply("t1", listOf("bob@example.com"), "Re: Hi", fromAccountId = "a0", replyToMessageId = "m-parent")
        val composer = ComposeViewModel(repository, reply = reply, autosaveDelayMs = 3_600_000)

        assertEquals("a0", composer.uiState.value.from)
        composer.setBody("Thanks")
        composer.send()
        assertEquals(ComposeDone.SENT, composer.uiState.value.done)
        assertEquals("a0", repository.draftsFrom[composer.messageId])
    }
}
