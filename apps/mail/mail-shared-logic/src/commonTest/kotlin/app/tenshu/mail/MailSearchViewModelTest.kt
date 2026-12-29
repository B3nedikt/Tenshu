package app.tenshu.mail

import app.tenshu.mail.data.MailRepository
import app.tenshu.mail.data.MailSyncSummary
import app.tenshu.mail.model.MailContactOption
import app.tenshu.mail.model.MailLabelInfo
import app.tenshu.mail.model.MailMessageDetail
import app.tenshu.mail.model.MailMessageSummary
import app.tenshu.mail.model.MailPerson
import app.tenshu.mail.model.MailResult
import app.tenshu.mail.model.MailSearchEntry
import app.tenshu.mail.ui.InMemoryMailRecentSearches
import app.tenshu.mail.model.MailSearchFilter
import app.tenshu.mail.ui.MailSearchPhase
import app.tenshu.mail.ui.MailSearchViewModel
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.setMain
import org.tenshu.mail.MailFolder
import org.tenshu.mail.test.MailTestWorld
import org.tenshu.viewmodel.test.vmTest

/** The search field's view model: the debounce, an empty query, no results, and the real read. */
@OptIn(ExperimentalCoroutinesApi::class)
class MailSearchViewModelTest {

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    /** Serves [searchable] alone, and counts how often the bodies are read. */
    private class SearchOnlyRepository(initial: List<MailSearchEntry>) : MailRepository {
        val entries = MutableStateFlow(initial)
        var reads = 0

        override fun searchable(): Flow<List<MailSearchEntry>> = entries.onStart { reads++ }

        override fun messages(): Flow<List<MailMessageSummary>> = error("not read by search")
        override fun conversationsPaged(folder: String, label: String?, readContext: kotlin.coroutines.CoroutineContext): Flow<androidx.paging.PagingData<app.tenshu.mail.model.MailConversation>> = error("not read by search")
        override fun viewTotals(): Flow<List<app.tenshu.mail.model.MailViewTotal>> = error("not read by search")
        override fun threadIndexState(): Flow<app.tenshu.mail.model.MailIndexState?> = error("not read by search")
        override suspend fun threadMessages(threadId: String): List<MailMessageSummary>? = error("not read by search")
        override suspend fun unreadInView(folder: String, label: String?): List<String>? = error("not read by search")
        override fun watchMessage(messageId: String): Flow<MailMessageSummary?> = error("not read by search")
        override fun thread(threadId: String): Flow<List<MailMessageDetail>> = error("not read by search")
        override fun contacts(): Flow<List<MailContactOption>> = error("not read by search")
        override fun imagesAlwaysFrom(): Flow<Set<String>> = error("not read by search")
        override suspend fun publishDraft(messageId: String) = error("search writes nothing")
        override suspend fun setImagesAlwaysFrom(fingerprint: String, always: Boolean): Boolean = error("search writes nothing")
        override suspend fun message(messageId: String): MailMessageDetail? = error("not read by search")
        override fun newDraftId(): String = error("not used by search")
        override suspend fun saveDraft(messageId: String, recipients: List<String>, subject: String, body: String, threadId: String?, fromAccountId: String?, replyToMessageId: String?): MailResult<Unit> = error("search writes nothing")
        override suspend fun send(messageId: String): MailResult<Unit> = error("search writes nothing")
        override suspend fun move(messageIds: List<String>, folder: String): MailResult<Unit> = error("search writes nothing")
        override suspend fun setRead(messageIds: List<String>, read: Boolean): MailResult<Unit> = error("search writes nothing")
        override suspend fun delete(messageIds: List<String>): MailResult<Unit> = error("search writes nothing")
        override suspend fun addAttachment(messageId: String, fileName: String, mimeType: String, bytes: ByteArray): MailResult<Unit> = error("search writes nothing")
        override suspend fun removeAttachment(messageId: String, attachmentId: String): MailResult<Unit> = error("search writes nothing")
        override suspend fun importMessage(bytes: ByteArray, ownAddresses: Set<String>, gmailLabels: Boolean, thunderbirdFlags: Int?): MailResult<Boolean> = error("search writes nothing")
        val own = MutableStateFlow<Set<String>>(emptySet())
        override fun ownAddresses(): Flow<Set<String>> = own
        override suspend fun readOwnAddresses(): Set<String>? = error("search reads no addresses")
        override suspend fun setOwnAddress(address: String, own: Boolean): Boolean = error("search writes nothing")
        override fun receivingAddresses(): Flow<Set<String>> = kotlinx.coroutines.flow.emptyFlow()
        override suspend fun registerAddress(address: String): app.tenshu.mail.model.AddressAnswer = error("search writes nothing")
        override suspend fun releaseAddress(address: String): app.tenshu.mail.model.AddressRegistration = error("search writes nothing")
        override suspend fun rotateInboxKey(): app.tenshu.mail.model.AddressRegistration = error("search writes nothing")
        override suspend fun attachmentData(attachmentId: String): MailResult<ByteArray?> = error("not read by search")
        override suspend fun sync(): MailResult<MailSyncSummary> = error("search exchanges nothing")
        override fun accounts(): Flow<List<app.tenshu.mail.model.MailAccountInfo>> = error("not read by search")
        override suspend fun addAccount(setup: app.tenshu.mail.model.MailAccountSetup, password: String): app.tenshu.mail.model.AccountAnswer = error("search writes nothing")
        override suspend fun setAccountSending(accountId: String, sending: app.tenshu.mail.model.MailSendingSetup): app.tenshu.mail.model.AccountAnswer = error("search writes nothing")
        override suspend fun removeAccount(accountId: String): MailResult<Unit> = error("search writes nothing")
        override suspend fun mirrorAccounts(): MailResult<Unit> = error("search writes nothing")
        override fun labels(): Flow<List<MailLabelInfo>> = error("not read by search")
        override fun newLabelId(): String = error("not used by search")
        override suspend fun createLabel(labelId: String, kind: String, name: String, color: String, parentId: String?): MailResult<Unit> = error("search writes nothing")
        override suspend fun updateLabel(labelId: String, name: String, color: String, notify: Boolean): MailResult<Unit> = error("search writes nothing")
        override suspend fun deleteLabel(labelId: String): MailResult<Unit> = error("search writes nothing")
        override suspend fun reorderLabel(labelId: String, beforeLabelId: String?): MailResult<Unit> = error("search writes nothing")
        override suspend fun applyLabel(messageIds: List<String>, labelId: String): MailResult<Unit> = error("search writes nothing")
        override suspend fun removeLabel(messageIds: List<String>, labelId: String): MailResult<Unit> = error("search writes nothing")
    }

    /** Matching on the test's own dispatcher, so virtual time drives all of it. */
    private fun search(repository: MailRepository) = MailSearchViewModel(repository, compute = Dispatchers.Main)

    private fun entry(id: String, subject: String, body: String = "", at: Long = 1_000, folder: String = MailFolder.INBOX) = MailSearchEntry(
        summary = MailMessageSummary(
            messageId = id, threadId = id, own = false, sender = MailPerson("fp-ana", "", "Ana"), recipients = emptyList(),
            subject = subject, preview = body.take(200), atEpochMs = at, folder = folder, read = true, draft = false, attachmentCount = 0,
        ),
        body = body,
    )

    private val mailbox = listOf(
        entry("m1", "Lunch on Friday", body = "Are you free at noon?", at = 1_000),
        entry("m2", "Invoice", body = "Lunch receipt attached", at = 2_000, folder = MailFolder.ARCHIVE),
    )

    @Test
    fun a_burst_of_keystrokes_is_one_read_after_the_debounce() = vmTest { vms ->
        val repository = SearchOnlyRepository(mailbox)
        val search = vms.own(search(repository))

        search.onQueryChanged("l")
        search.onQueryChanged("lu")
        search.onQueryChanged("lunch")
        assertEquals("lunch", search.uiState.value.query)
        assertEquals(MailSearchPhase.SEARCHING, search.uiState.value.phase)
        advanceTimeBy(MailSearchViewModel.DEBOUNCE_MS - 1)
        runCurrent()
        assertEquals(0, repository.reads, "the mailbox was read before the typing stopped")

        advanceTimeBy(2)
        runCurrent()
        val state = search.uiState.value
        assertEquals(MailSearchPhase.ANSWERED, state.phase)
        assertEquals(1, repository.reads)
        // Newest first, across folders.
        assertEquals(listOf("m2" to MailFolder.ARCHIVE, "m1" to MailFolder.INBOX), state.results.map { it.conversation.threadId to it.folder })
    }

    @Test
    fun an_empty_query_reads_nothing_and_clears_at_once() = vmTest { vms ->
        val repository = SearchOnlyRepository(mailbox)
        val search = vms.own(search(repository))
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(0, repository.reads, "an empty field read the bodies")
        assertEquals(MailSearchPhase.IDLE, search.uiState.value.phase)

        search.onQueryChanged("invoice")
        advanceTimeBy(MailSearchViewModel.DEBOUNCE_MS + 1)
        runCurrent()
        assertEquals(1, search.uiState.value.results.size)

        search.onQueryChanged("   ")
        val cleared = search.uiState.value
        assertEquals(MailSearchPhase.IDLE, cleared.phase)
        assertTrue(cleared.results.isEmpty() && !cleared.active, "a blank field still shows results")

        // A mailbox change inside the debounce window must not bring the old results back.
        repository.entries.update { it + entry("m3", "Another invoice", at = 3_000) }
        runCurrent()
        assertTrue(search.uiState.value.results.isEmpty())
        advanceTimeBy(MailSearchViewModel.DEBOUNCE_MS + 1)
        runCurrent()
        assertEquals(MailSearchPhase.IDLE, search.uiState.value.phase)
    }

    @Test
    fun the_same_query_typed_again_right_after_clearing_is_searched_again() = vmTest { vms ->
        val search = vms.own(search(SearchOnlyRepository(mailbox)))
        search.onQueryChanged("invoice")
        advanceTimeBy(MailSearchViewModel.DEBOUNCE_MS + 1)
        runCurrent()
        search.clear()
        search.onQueryChanged("invoice")
        advanceTimeBy(MailSearchViewModel.DEBOUNCE_MS + 1)
        runCurrent()
        assertEquals(MailSearchPhase.ANSWERED, search.uiState.value.phase)
        assertEquals(1, search.uiState.value.results.size)
    }

    @Test
    fun a_query_nothing_matches_is_answered_with_no_results() = vmTest { vms ->
        val search = vms.own(search(SearchOnlyRepository(mailbox)))
        search.onQueryChanged("zebra")
        advanceTimeBy(MailSearchViewModel.DEBOUNCE_MS + 1)
        runCurrent()
        val state = search.uiState.value
        assertEquals(MailSearchPhase.ANSWERED, state.phase)
        assertTrue(state.results.isEmpty())
        assertTrue(state.active, "no results is still a search, not the folder")
    }

    @Test
    fun refining_a_query_reads_no_body_again_and_keeps_the_last_results_until_its_own_arrive() = vmTest { vms ->
        val repository = SearchOnlyRepository(mailbox)
        val search = vms.own(search(repository))
        search.onQueryChanged("lunch")
        advanceTimeBy(MailSearchViewModel.DEBOUNCE_MS + 1)
        runCurrent()
        assertEquals(2, search.uiState.value.results.size)

        search.onQueryChanged("lunch receipt")
        val waiting = search.uiState.value
        assertEquals(MailSearchPhase.SEARCHING, waiting.phase, "the old results were presented as the new query's answer")
        assertEquals(2, waiting.results.size)
        assertEquals("lunch", waiting.answeredQuery)

        advanceTimeBy(MailSearchViewModel.DEBOUNCE_MS + 1)
        runCurrent()
        val answered = search.uiState.value
        assertEquals(MailSearchPhase.ANSWERED, answered.phase)
        assertEquals(listOf("m2"), answered.results.map { it.conversation.threadId })
        assertEquals(1, repository.reads, "refining the query read every body again")
    }

    @Test
    fun results_follow_the_mailbox_while_the_query_stands() = vmTest { vms ->
        val repository = SearchOnlyRepository(mailbox)
        val search = vms.own(search(repository))
        search.onQueryChanged("invoice")
        advanceTimeBy(MailSearchViewModel.DEBOUNCE_MS + 1)
        runCurrent()
        repository.entries.update { it + entry("m3", "Second invoice", at = 3_000) }
        runCurrent()
        assertEquals(listOf("m3", "m2"), search.uiState.value.results.map { it.conversation.threadId })
        assertEquals(1, repository.reads, "a change re-read the whole mailbox instead of following it")
    }

    /** A result names the people, never the user, by the list's rule; a note to self is left with none, for the screen to call "You". */
    @Test
    fun a_result_leaves_out_the_users_own_addresses() = vmTest { vms ->
        val me = MailPerson("", "me@example.org", "Me")
        val bo = MailPerson("", "bo@example.com", "Bo")
        fun from(id: String, thread: String, sender: MailPerson, at: Long) = MailSearchEntry(
            summary = MailMessageSummary(
                messageId = id, threadId = thread, own = false, sender = sender, recipients = emptyList(),
                subject = "Picnic", preview = "", atEpochMs = at, folder = MailFolder.INBOX, read = true, draft = false, attachmentCount = 0,
            ),
            body = "",
        )
        val repository = SearchOnlyRepository(
            listOf(from("a1", "talk", bo, 1_000), from("a2", "talk", me, 2_000), from("n1", "note", me, 3_000)),
        )
        val search = vms.own(search(repository))
        search.onQueryChanged("picnic")
        advanceTimeBy(MailSearchViewModel.DEBOUNCE_MS + 1)
        runCurrent()
        fun people() = search.uiState.value.results.associate { it.conversation.threadId to it.conversation.participants }
        assertEquals(mapOf("note" to listOf(me), "talk" to listOf(me, bo)), people(), "no own address is known yet")

        // Marking an address the user's own changes the standing results, without a new query.
        repository.own.value = setOf("me@example.org")
        runCurrent()
        assertEquals(mapOf("note" to emptyList(), "talk" to listOf(bo)), people())
        assertEquals(1, repository.reads, "an own-address change read the bodies again")
    }

    @Test
    fun the_real_repository_finds_a_message_by_its_body_and_by_its_recipient() = vmTest { vms ->
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        world.introduce(alice, bob)
        alice.namePerson(bob, "Bob Brückner")
        val aliceMail = alice.repository()
        val bobMail = bob.repository()
        val id = aliceMail.newDraftId()
        val body = "x".repeat(300) + " the hidden word is marzipan"
        assertIs<MailResult.Success<Unit>>(aliceMail.saveDraft(id, listOf(bob.fingerprint), "Hello", body))
        assertIs<MailResult.Success<Unit>>(aliceMail.send(id))
        assertIs<MailResult.Success<MailSyncSummary>>(aliceMail.sync())
        assertIs<MailResult.Success<MailSyncSummary>>(bobMail.sync())

        val bobSearch = vms.own(search(bobMail))
        bobSearch.onQueryChanged("MARZIPAN")
        advanceTimeBy(MailSearchViewModel.DEBOUNCE_MS + 1)
        val received = bobSearch.uiState.first { it.results.isNotEmpty() }.results.single()
        assertEquals(MailFolder.INBOX, received.folder)

        val aliceSearch = vms.own(search(aliceMail))
        aliceSearch.onQueryChanged("bruckner")
        advanceTimeBy(MailSearchViewModel.DEBOUNCE_MS + 1)
        val sent = aliceSearch.uiState.first { it.results.isNotEmpty() }.results.single()
        assertEquals(MailFolder.SENT, sent.folder)
        assertEquals(id, sent.conversation.latest.messageId)
    }

    @Test
    fun a_filter_is_a_new_question_and_its_answer_is_only_the_matches_that_have_it() = vmTest { vms ->
        val unreadLunch = entry("m3", "Lunch again", at = 3_000).let { it.copy(summary = it.summary.copy(read = false)) }
        val search = vms.own(search(SearchOnlyRepository(mailbox + unreadLunch)))
        search.onQueryChanged("lunch")
        advanceTimeBy(MailSearchViewModel.DEBOUNCE_MS + 1)
        runCurrent()
        assertEquals(3, search.uiState.value.results.size)

        search.toggleFilter(MailSearchFilter.UNREAD)
        assertEquals(MailSearchPhase.SEARCHING, search.uiState.value.phase, "the old results do not answer the chip")
        advanceTimeBy(MailSearchViewModel.DEBOUNCE_MS + 1)
        runCurrent()
        assertEquals(MailSearchPhase.ANSWERED, search.uiState.value.phase)
        assertEquals(listOf("m3"), search.uiState.value.results.map { it.conversation.threadId })

        search.toggleFilter(MailSearchFilter.UNREAD)
        advanceTimeBy(MailSearchViewModel.DEBOUNCE_MS + 1)
        runCurrent()
        assertEquals(3, search.uiState.value.results.size)
    }

    @Test
    fun typing_the_field_empty_keeps_the_search_open_and_closing_it_starts_over() = vmTest { vms ->
        val search = vms.own(search(SearchOnlyRepository(mailbox)))
        search.setExpanded(true)
        assertTrue(search.uiState.value.expanded)
        search.onQueryChanged("lunch")
        search.toggleFilter(MailSearchFilter.STARRED)
        search.onQueryChanged("")
        assertTrue(search.uiState.value.expanded, "an empty field is still the search screen")
        assertEquals(setOf(MailSearchFilter.STARRED), search.uiState.value.filters)

        search.setExpanded(false)
        val closed = search.uiState.value
        assertTrue(!closed.expanded && closed.filters.isEmpty() && closed.query.isEmpty())
    }

    @Test
    fun a_search_is_remembered_when_submitted_or_a_result_is_opened_never_per_keystroke() = vmTest { vms ->
        val recent = InMemoryMailRecentSearches()
        val search = vms.own(MailSearchViewModel(SearchOnlyRepository(mailbox), compute = Dispatchers.Main, recent = recent))
        search.onQueryChanged("l")
        search.onQueryChanged("lunch")
        assertTrue(search.uiState.value.recent.isEmpty())

        search.onSearch()
        assertEquals(listOf("lunch"), search.uiState.value.recent)
        search.onQueryChanged("invoice")
        search.onResultOpened()
        assertEquals(listOf("invoice", "lunch"), search.uiState.value.recent)

        search.searchAgain("lunch")
        assertEquals("lunch", search.uiState.value.query)
        assertEquals(listOf("lunch", "invoice"), search.uiState.value.recent)
        search.forgetRecent("invoice")
        assertEquals(listOf("lunch"), search.uiState.value.recent)
        search.clearRecent()
        assertTrue(search.uiState.value.recent.isEmpty())
    }
}
