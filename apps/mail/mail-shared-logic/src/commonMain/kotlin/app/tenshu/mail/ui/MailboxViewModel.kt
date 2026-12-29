package app.tenshu.mail.ui

import app.tenshu.mail.model.AccountAnswer
import app.tenshu.mail.model.MailAccountInfo
import app.tenshu.mail.model.MailAccountSetup
import app.tenshu.mail.model.MailSendingSetup
import app.tenshu.mail.model.MailDiscovery
import app.tenshu.mail.model.MailAccountSetups
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.tenshu.mail.data.MailImportScan
import app.tenshu.mail.data.MailImportSource
import app.tenshu.mail.data.MailImportSummary
import app.tenshu.mail.data.MailImporter
import app.tenshu.mail.data.MailRepository
import app.tenshu.mail.data.MailSyncSummary
import app.tenshu.mail.model.AddressAnswer
import app.tenshu.mail.model.AddressRegistration
import app.tenshu.mail.model.MailConversation
import app.tenshu.mail.model.MailLabelInfo
import app.tenshu.mail.model.MailMessageSummary
import app.tenshu.mail.model.MailThreads
import app.tenshu.mail.model.MailResult
import app.tenshu.mail.model.MailboxFolder
import androidx.paging.PagingData
import androidx.paging.cachedIn
import androidx.paging.map
import app.tenshu.error.ErrorCopyKey
import app.tenshu.mail.model.MailIndexReadiness
import app.tenshu.mail.model.MailViewTotal
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailLabel
import org.tenshu.mail.MailOrigin
import org.tenshu.mail.common.canonicalMailAddress

data class MailboxUiState(
    /** The folder being viewed, when [label] is `null`. */
    val folder: String = MailFolder.INBOX,
    /** The label being viewed (a label id, or `MailLabel.STARRED`), or `null` for a folder view. */
    val label: String? = null,
    val folders: List<MailboxFolder> = MailThreads.folders(emptyList()),
    /** The labels of kind `LABEL`, as a tree. */
    val labels: List<MailLabelInfo> = emptyList(),
    /** The user folders, as a tree. */
    val userFolders: List<MailLabelInfo> = emptyList(),
    /**
     * The sidebar's numbers have not been answered yet. ⚠ Says nothing of the rows: those are
     * [MailboxViewModel.conversations], paged, and their own load state tells loading from empty.
     */
    val loading: Boolean = true,
    val syncing: Boolean = false,
    /** The last exchange the user asked for, until dismissed. */
    val lastSync: MailSyncSummary? = null,
    /** Counts the exchanges answered, so two equal [lastSync] reports are still two. */
    val syncReport: Long = 0,
    /** The import running now, so far; `null` when none is. */
    val importing: MailImportSummary? = null,
    /** The last import, once it has ended, until dismissed. */
    val lastImport: MailImportSummary? = null,
    /**
     * The address a file about to be imported was most likely exported from, while the user is
     * asked whether it is theirs (§3.9 *The user's own addresses*); `null` when nothing is asked.
     */
    val importQuestion: String? = null,
    /** The internet addresses the user has said are theirs, lower-cased. */
    val ownAddresses: Set<String> = emptySet(),
    /** The last change to [ownAddresses] could not be made. */
    val ownAddressRefused: Boolean = false,
    /** The addresses the user registered to receive internet mail at (§3.10 *The inbox*). */
    val receivingAddresses: Set<String> = emptySet(),
    /** A registration is on its way to the mail server. */
    val registering: Boolean = false,
    /** How the last registration ended, until the dialog opens again; `null` when none has. */
    val registration: AddressRegistration? = null,
    /** The address of the registration on its way, or of the last one. */
    val registrationAddress: String? = null,
    /** With [AddressRegistration.LIMIT]: the address the account holds, as the user wrote it if it is listed here. */
    val heldAddress: String? = null,
    /** How many registrations have ended: a new one is told apart from the last even when both end alike. */
    val registrations: Int = 0,
    /** The accounts at other providers whose mail is mirrored here (§3.11), by address; `null` until read. */
    val accounts: List<MailAccountInfo>? = null,
    /** An account is being signed in to. */
    val addingAccount: Boolean = false,
    /** How the last add ended, until the dialog opens again; `null` when none has. */
    val accountAnswer: AccountAnswer? = null,
    /** How many adds have ended: the dialog clears its form after each one that added. */
    val accountAdds: Int = 0,
    /** The last removal could not be made. */
    val accountRemoveFailed: Boolean = false,
    /** An account's outgoing server is being signed in to. */
    val settingSending: Boolean = false,
    /** How the last set-up of an account's sending ended; `null` while none has, or the dialog is fresh. */
    val sendingAnswer: AccountAnswer? = null,
    /** What Control found for the add form's domain (§3.11 step 2); only used for that same domain. */
    val accountDiscovery: MailDiscovery? = null,
    /** Why the last import did not start or was not as asked, or `null`. */
    val importNote: ImportNote? = null,
    val problem: MailProblem? = null,
    /**
     * How many messages "Mark all as read" would mark in the view ([MailActions.unreadInView]), from
     * the view's totals (`MailViewTotals.unread`): the same messages, counted by Control.
     */
    val unreadInView: Int = 0,
    /**
     * Whether Control's thread index is built (`mail-mailbox-thread-index.md` §10.3). ⚠⚠ Until it
     * is, the rows and the counts are only what the build has reached: the screen says the mail is
     * being made ready, never "Nothing here" and never a count of nothing.
     */
    val index: MailIndexReadiness = MailIndexReadiness.PREPARING,
    /**
     * The user chose, with the build [MailIndexReadiness.STALLED], to see what the index holds
     * ([MailboxViewModel.showMailSoFar]): the rows and counts are shown, said to be incomplete.
     */
    val showingMailSoFar: Boolean = false,
) {
    /** The view a conversation is opened from. */
    val view: MailView get() = label?.let(MailView::Label) ?: MailView.Folder(folder)

    /**
     * Whether the rows, the sidebar's counts and "Mark all as read" are shown at all. ⚠ While
     * `false` the counts are withheld ([folders] carries none), not zero.
     */
    val mailShown: Boolean get() = index == MailIndexReadiness.READY || showingMailSoFar

    /** The rows and counts are shown, but the index is not built: some mail may be missing from them. */
    val mailIncomplete: Boolean get() = mailShown && index != MailIndexReadiness.READY
}

/**
 * The folder list, the label list, and the conversation rows of the folder or label being viewed.
 *
 * ## ⚠⚠ What it reads (`mail-mailbox-thread-index.md` §5.4, MR-2)
 *
 * Never every message. The rows are [conversations], a page at a time from the thread index Control
 * keeps; the sidebar and "Mark all as read"'s number are the index's per-view totals. A row's
 * actions read **their thread** when they run ([MailRepository.threadMessages]), and "Mark all as
 * read" reads the view's unread messages when it runs. Names and the user's own addresses are
 * applied to each page here, so renaming a contact reloads no page.
 *
 * ## ⚠ What a row's actions act on (`mail-private-email-service.md` §3.9)
 *
 *  - **Label, star:** every message the row stands for ([MailActions.rowMessages]). A label moves
 *    nothing, so it may reach the messages a folder row borrows (the user's own replies in an Inbox
 *    conversation), and the conversation then appears whole in the label view.
 *  - **Move, read, delete:** only the messages in the folder being viewed, or in a label view the
 *    labelled ones ([MailActions.viewMessages]). Archiving an Inbox conversation must not take the
 *    user's own replies out of Sent.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MailboxViewModel(
    private val repository: MailRepository,
    /**
     * Where a page's read runs ([MailRepository.conversationsPaged]). The iOS shell passes a
     * background dispatcher: over the route-1 store a page is a store query, and Paging calls it
     * from the collector's scope, the main thread there.
     */
    pagingReadContext: CoroutineContext = EmptyCoroutineContext,
    /** What a build's lease is read against (§10.3); a test lets one run out. */
    private val clock: MailClock = MailClock,
) : ViewModel() {

    private val _uiState = MutableStateFlow(MailboxUiState())
    val uiState: StateFlow<MailboxUiState> = _uiState.asStateFlow()

    private var totals: List<MailViewTotal> = emptyList()
    private var allLabels: List<MailLabelInfo> = emptyList()
    private var labelsAnswered = false
    private var pendingImport: MailImportSource? = null
    private var pendingOwn: Set<String> = emptySet()
    /** Whether the file being imported carries Gmail labels in English (`MailImportScan`). */
    private var pendingLabels = false
    /** The file carries Gmail labels in another language, which are not imported. */
    private var pendingLabelsLeftOut = false

    /**
     * The rows of the folder or label being viewed, a page at a time, named and without the user
     * among their people.
     *
     * ⚠⚠ `cachedIn` sits **downstream of the view's `flatMapLatest`**, as Drive's sorted listing has
     * it (`core-paging-scroll-restoration.md` §4.1): another folder is another query and starts at
     * the top; a change inside the folder is a new generation `cachedIn` forwards, and leaving the
     * screen and coming back keeps the loaded pages. ⚠ Names are applied **after** it, so they never
     * rebuild a `Pager`: a contact renamed is a new mapping over the pages already loaded.
     */
    val conversations: Flow<PagingData<MailConversation>> = combine(
        _uiState.map { MailView.of(it) }.distinctUntilChanged()
            .flatMapLatest { view ->
                when (view) {
                    is MailView.Folder -> repository.conversationsPaged(view.folder, null, pagingReadContext)
                    is MailView.Label -> repository.conversationsPaged(MailFolder.INBOX, view.labelId, pagingReadContext)
                }.map { pages -> pages.map { row -> rowsView = view; row } }
            }
            .cachedIn(viewModelScope),
        combine(
            repository.contacts().map { contacts -> contacts.associate { it.fingerprint to it.name } },
            _uiState.map { it.ownAddresses }.distinctUntilChanged(),
        ) { names, own -> names to own }.distinctUntilChanged(),
    ) { pages, (names, own) ->
        pages.map { row -> MailThreads.withoutUser(MailThreads.named(row, names), own) }
    }

    init {
        viewModelScope.launch {
            repository.viewTotals().collect {
                totals = it
                _uiState.update { state -> state.copy(loading = false) }
                render()
            }
        }
        viewModelScope.launch {
            // ⚠⚠ A build under way is not an empty mailbox (§10.3). A build alive at its last
            // reading is PREPARING until its lease runs out; then, with nothing new from Control,
            // STALLED: the screen stops promising and offers what is there (`showMailSoFar`).
            // ⚠⚠ Starts with "no state row": a read that never answers (Control unreachable, or
            // refusing the read) must still reach STALLED after the grace, not spin for ever.
            val askedAt = clock.nowMs()
            repository.threadIndexState().onStart { emit(null) }.collectLatest { state ->
                index(MailIndexReadiness.of(state, clock.nowMs(), askedAt))
                if (_uiState.value.index == MailIndexReadiness.PREPARING) {
                    clock.waitUntil(MailIndexReadiness.deadline(state, askedAt))
                    index(MailIndexReadiness.of(state, clock.nowMs(), askedAt))
                }
            }
        }
        viewModelScope.launch {
            repository.ownAddresses().collect { own ->
                _uiState.update { it.copy(ownAddresses = own) }
                render()
            }
        }
        viewModelScope.launch {
            repository.receivingAddresses().collect { receiving ->
                _uiState.update { it.copy(receivingAddresses = receiving) }
            }
        }
        viewModelScope.launch {
            repository.accounts().collect { accounts ->
                _uiState.update { it.copy(accounts = accounts.sortedBy { account -> account.address.lowercase() }) }
            }
        }
        viewModelScope.launch {
            repository.labels().collect {
                allLabels = it
                labelsAnswered = true
                render()
            }
        }
        // D15: Control checks the inbox when Mail opens, not only on its timer (§3.10 *When devices check*).
        refresh()
    }

    /**
     * With the build [MailIndexReadiness.STALLED]: show the rows and counts the index holds, said
     * to be incomplete. The way out of a build that does not finish: the next start of Control
     * builds again, and the mailbox is whole once that build is stamped.
     */
    fun showMailSoFar() {
        _uiState.update { it.copy(showingMailSoFar = true) }
        render()
    }

    private fun index(readiness: MailIndexReadiness) {
        _uiState.update { it.copy(index = readiness) }
        render()
    }

    fun selectFolder(folder: String) {
        _uiState.update { it.copy(folder = folder, label = null) }
        render()
    }

    /** View [labelId]: a label, or `MailLabel.STARRED`. */
    fun selectLabel(labelId: String) {
        _uiState.update { it.copy(label = labelId) }
        render()
    }

    /** Deliver what is owed and collect what arrived, now. */
    fun refresh() {
        if (_uiState.value.syncing) return
        _uiState.update { it.copy(syncing = true) }
        viewModelScope.launch {
            when (val result = repository.sync()) {
                is MailResult.Success -> _uiState.update { it.copy(syncing = false, lastSync = result.value, syncReport = it.syncReport + 1) }
                is MailResult.Failure -> _uiState.update { it.copy(syncing = false, problem = MailProblem.of(MailAction.SYNC, result)) }
            }
        }
    }

    /**
     * Import the mail in [source] (`MailImporter`). One import at a time: a second while one runs
     * is ignored. It runs in the mailbox's scope, so it goes on while panes open and close.
     */
    fun importMail(source: MailImportSource) {
        if (_uiState.value.importing != null || pendingImport != null) return
        _uiState.update { it.copy(importing = MailImportSummary(0, 0, 0), lastImport = null, importNote = null) }
        viewModelScope.launch {
            // First ask about the mailbox the file came from: once imported, a message's filing
            // stays (its key is its bytes), so the question must come before.
            val scan = try {
                withContext(Dispatchers.Default) { MailImporter.scan(source) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                MailImportScan(likelyOwnAddress = null, gmailLabelsInEnglish = false)
            }
            val likely = scan.likelyOwnAddress
            pendingLabels = scan.gmailLabelsInEnglish
            pendingLabelsLeftOut = scan.gmailLabelsSeen && !scan.gmailLabelsInEnglish
            // ⚠⚠ Never import without the list: a message's filing stays once imported, so a
            // failed read would file the user's own mail as received for good.
            val own = repository.readOwnAddresses()
            when {
                own == null -> _uiState.update { it.copy(importing = null, importNote = ImportNote.ADDRESSES_UNREADABLE) }
                likely != null && likely !in own -> {
                    pendingImport = source
                    pendingOwn = own
                    _uiState.update { it.copy(importing = null, importQuestion = likely) }
                }
                else -> runImport(source, own)
            }
        }
    }

    /** The answer to [MailboxUiState.importQuestion]: [mine] adds the address first. Then imports. */
    fun answerImportQuestion(mine: Boolean) {
        val source = pendingImport ?: return
        val address = _uiState.value.importQuestion ?: return
        _uiState.update { it.copy(importQuestion = null, importing = MailImportSummary(0, 0, 0)) }
        viewModelScope.launch {
            // ⚠ The answer is used for this import whether or not it could be saved.
            val own = if (mine) pendingOwn + address else pendingOwn
            if (mine && !repository.setOwnAddress(address, true)) _uiState.update { it.copy(importNote = ImportNote.ADDRESS_NOT_SAVED) }
            pendingImport = null
            runImport(source, own)
        }
    }

    /** Leave the question unanswered: nothing is imported. */
    fun cancelImport() {
        pendingImport = null
        _uiState.update { it.copy(importQuestion = null, importing = null) }
    }

    /** Add [address] to the user's own addresses, or take it off. */
    fun setOwnAddress(address: String, own: Boolean) {
        viewModelScope.launch {
            val ok = repository.setOwnAddress(address, own)
            _uiState.update { it.copy(ownAddressRefused = !ok) }
        }
    }

    private suspend fun runImport(source: MailImportSource, own: Set<String>) {
        val labels = pendingLabels
        val summary = try {
            // Off the main thread: splitting a large export is real work.
            withContext(Dispatchers.Default) {
                MailImporter { bytes, flags -> repository.importMessage(bytes, own, labels, flags) }
                    .import(source) { progress -> _uiState.update { it.copy(importing = progress) } }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // The file could not be read on: what was imported stays, the rest is counted as failed.
            val sofar = _uiState.value.importing ?: MailImportSummary(0, 0, 0)
            sofar.copy(failed = sofar.failed + 1)
        }
        val leftOut = pendingLabelsLeftOut
        _uiState.update {
            it.copy(importing = null, lastImport = summary, importNote = it.importNote ?: ImportNote.LABELS_NOT_IMPORTED.takeIf { leftOut })
        }
    }

    fun dismissImport() = _uiState.update { it.copy(lastImport = null, importNote = null) }

    /** The addresses dialog opens afresh: an old refusal is not this one's. */
    fun openOwnAddresses() = _uiState.update { it.copy(ownAddressRefused = false) }

    /** The domain the receiving dialog offers: the user types the name before it. */
    val receivingDomain: String get() = repository.receivingDomain

    /** Register [address] to receive internet mail at. One at a time: a second tap while one is on its way does nothing. */
    fun registerAddress(address: String) {
        if (_uiState.value.registering) return
        _uiState.update { it.copy(registering = true, registration = null, registrationAddress = address) }
        viewModelScope.launch {
            val answer = try {
                repository.registerAddress(address)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                AddressAnswer(AddressRegistration.FAILED)
            }
            _uiState.update { state ->
                // The registry names an address in its canonical form, `anab@` for `ana.b@`.
                val held = answer.heldAddress?.let { held -> state.receivingAddresses.firstOrNull { canonicalMailAddress(it) == held } ?: held }
                state.copy(registering = false, registration = answer.outcome, heldAddress = held, registrations = state.registrations + 1)
            }
        }
    }

    /** Takes [address] off the registry; one registry change at a time, as [registerAddress]. */
    fun releaseAddress(address: String) {
        if (_uiState.value.registering) return
        // No address to put back in the field if the dialog reopens mid-way: this is not a registration.
        _uiState.update { it.copy(registering = true, registration = null, registrationAddress = null) }
        viewModelScope.launch {
            val outcome = try {
                repository.releaseAddress(address)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                AddressRegistration.FAILED
            }
            _uiState.update { it.copy(registering = false, registration = outcome, registrations = it.registrations + 1) }
        }
    }

    /**
     * Replaces the inbox key and registers every receiving address under the new one; one registry
     * change at a time, as [registerAddress]. Asked for behind a confirmation in the dialog.
     */
    fun rotateInboxKey() {
        if (_uiState.value.registering) return
        _uiState.update { it.copy(registering = true, registration = null, registrationAddress = null) }
        viewModelScope.launch {
            val outcome = try {
                repository.rotateInboxKey()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                AddressRegistration.FAILED
            }
            _uiState.update { it.copy(registering = false, registration = outcome, registrations = it.registrations + 1) }
        }
    }

    /** The receiving dialog opens afresh: the last registration's outcome is not this one's. */
    fun openReceivingAddresses() = _uiState.update { it.copy(registration = null) }

    /**
     * Signs in to [setup]'s server and adds the account if that worked; then mirrors at once, so its
     * mail starts to arrive now. One at a time. ⚠ [password] goes to the repository and nowhere
     * else: never into the UI state.
     */
    fun addAccount(setup: MailAccountSetup, password: String) {
        if (_uiState.value.addingAccount) return
        _uiState.update { it.copy(addingAccount = true, accountAnswer = null) }
        viewModelScope.launch {
            val answer = try {
                repository.addAccount(setup, password)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                AccountAnswer.FAILED
            }
            _uiState.update { it.copy(addingAccount = false, accountAnswer = answer, accountAdds = it.accountAdds + 1) }
            if (answer == AccountAnswer.ADDED) repository.mirrorAccounts()
        }
    }

    private var discovering: kotlinx.coroutines.Job? = null

    /**
     * Looks up [address]'s servers by its domain, once the user has stopped typing it; the answer
     * replaces the last one. A domain whose servers are built in, or no domain, asks nothing.
     */
    fun discoverAccount(address: String) {
        discovering?.cancel()
        val domain = address.trim().substringAfterLast('@', "").lowercase()
        if ('.' !in domain || MailAccountSetups.isKnownDomain(address)) return
        if (_uiState.value.accountDiscovery?.domain == domain) return
        discovering = viewModelScope.launch {
            kotlinx.coroutines.delay(DISCOVERY_PAUSE_MS)
            val found = try {
                repository.discoverServers(address)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            _uiState.update { it.copy(accountDiscovery = found) }
        }
    }

    /**
     * Signs in to [sending] with the account's own login and, if that worked, sends from the
     * account through it (§3.11 *Sending from an account*). One at a time.
     */
    fun setAccountSending(accountId: String, sending: MailSendingSetup) {
        if (_uiState.value.settingSending) return
        _uiState.update { it.copy(settingSending = true, sendingAnswer = null) }
        viewModelScope.launch {
            val answer = try {
                repository.setAccountSending(accountId, sending)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                AccountAnswer.FAILED
            }
            _uiState.update { it.copy(settingSending = false, sendingAnswer = answer) }
        }
    }

    /** The sending form opens afresh: the last set-up's outcome is not this one's. */
    fun openSending() = _uiState.update { if (it.settingSending) it else it.copy(sendingAnswer = null) }

    /** Removes the account; its mail stays, in Archive. Asked for behind a confirmation. */
    fun removeAccount(accountId: String) {
        _uiState.update { it.copy(accountRemoveFailed = false) }
        viewModelScope.launch {
            val failed = try {
                repository.removeAccount(accountId) is MailResult.Failure
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                true
            }
            _uiState.update { it.copy(accountRemoveFailed = failed) }
        }
    }

    /**
     * The accounts dialog opens afresh: the last add's outcome is not this one's. ⚠ Unless that add
     * is still going: closed and reopened mid-way, the dialog must still say how it ended.
     */
    fun openAccounts() = _uiState.update { if (it.addingAccount) it else it.copy(accountAnswer = null, accountRemoveFailed = false) }

    fun archive(threadId: String) = moveTo(threadId, MailFolder.ARCHIVE)

    fun trash(threadId: String) = moveTo(threadId, MailFolder.TRASH)

    /** Move what the row shows here to [folder]: a system folder or a user folder. */
    fun moveTo(threadId: String, folder: String) = onThread(MailAction.MOVE, threadId) { thread, view ->
        MailActions.move(repository, MailActions.viewMessages(thread, threadId, view), folder)
    }

    fun setRead(threadId: String, read: Boolean) = onThread(MailAction.MARK, threadId) { thread, view ->
        // Marking a row unread marks only its newest message: one unread message is what makes
        // the row unread, and marking every one would bury which was new.
        val ids = MailActions.viewMessages(thread, threadId, view).map { it.messageId }
        repository.setRead(if (read) ids else ids.takeLast(1), read)
    }

    /**
     * "Mark all as read": every unread message the folder or label being viewed counts, the ones
     * its unread number is made of ([MailActions.unreadInView]). The UI asks first, naming
     * [MailboxUiState.unreadInView]. ⚠ Read when the user confirms, not from a list held here
     * (there is none): mail that arrived after the question was asked is marked too.
     */
    fun markAllRead() {
        val state = _uiState.value
        if (state.unreadInView == 0) return
        act(MailAction.MARK) {
            val ids = repository.unreadInView(state.folder, state.label) ?: return@act MailResult.Failure(ErrorCopyKey.UNEXPECTED)
            if (ids.isEmpty()) MailResult.Success(Unit) else repository.setRead(ids, true)
        }
    }

    /** ⚠ For good, on every device. The UI asks first. */
    fun deleteForever(threadId: String) = onThread(MailAction.DELETE, threadId) { thread, view ->
        repository.delete(MailActions.viewMessages(thread, threadId, view).map { it.messageId })
    }

    /**
     * Star the row's messages, or unstar them if any is starred. [key] is the row's
     * (`MailConversation.key`): in Drafts a row is one draft, not its thread, which [threadId] names.
     */
    fun toggleStar(key: String, threadId: String) = onThread(MailAction.LABEL, threadId) { thread, view ->
        MailActions.toggleStar(repository, rowMessages(thread, key, view))
    }

    /**
     * The labels the "Label as…" dialog starts from: those every message of the row [key] (of the
     * thread [threadId]) carries. `null` when its thread could not be read: the dialog must not open
     * on a guess, since what it starts from is what it takes off.
     */
    suspend fun labelsOnRow(key: String, threadId: String): Set<String>? {
        val view = shownView()
        val thread = repository.threadMessages(threadId) ?: return null
        return MailActions.labelsOnAll(rowMessages(thread, key, view))
    }

    /**
     * "Label as…": put [add] on the messages of the row [key] (of the thread [threadId]) and take
     * [remove] off them, then, with [alsoArchive], archive what the row shows here. ⚠ Both sets are
     * taken from one read of the thread, before the first write: unlabelling the label being viewed
     * takes the messages out of the view.
     */
    fun labelAs(key: String, threadId: String, add: Set<String>, remove: Set<String>, alsoArchive: Boolean) =
        onThread(MailAction.LABEL, threadId) { thread, view ->
            val row = rowMessages(thread, key, view)
            val here = if (view == DRAFTS) row else MailActions.viewMessages(thread, threadId, view)
            val labelled = MailActions.label(repository, row, add, remove)
            if (labelled is MailResult.Failure || !alsoArchive) labelled else MailActions.move(repository, here, MailFolder.ARCHIVE)
        }

    // ── labels and folders ───────────────────────────────────────────────────

    fun createLabel(kind: String, name: String, color: String, parentId: String?) = act(MailAction.EDIT_LABEL) {
        repository.createLabel(repository.newLabelId(), kind, name.trim(), color, parentId)
    }

    fun updateLabel(labelId: String, name: String, color: String, notify: Boolean) = act(MailAction.EDIT_LABEL) {
        repository.updateLabel(labelId, name.trim(), color, notify)
    }

    /** ⚠ For good. A folder's mail then shows under Archive. The UI asks first. */
    fun deleteLabel(labelId: String) {
        val state = _uiState.value
        if (state.label == labelId || (state.label == null && state.folder == labelId)) selectFolder(MailFolder.INBOX)
        act(MailAction.EDIT_LABEL) { repository.deleteLabel(labelId) }
    }

    /** Move a label or folder one place up (`-1`) or down (`+1`) among its siblings. */
    fun moveLabel(labelId: String, by: Int) = act(MailAction.EDIT_LABEL) {
        val label = allLabels.firstOrNull { it.labelId == labelId } ?: return@act MailResult.Success(Unit)
        val siblings = allLabels.filter { it.kind == label.kind && it.parentId == label.parentId }
            .sortedWith(compareBy<MailLabelInfo> { it.order }.thenBy { it.labelId })
        val at = siblings.indexOfFirst { it.labelId == labelId }
        when {
            by < 0 && at > 0 -> repository.reorderLabel(labelId, siblings[at - 1].labelId)
            by > 0 && at + 2 < siblings.size -> repository.reorderLabel(labelId, siblings[at + 2].labelId)
            by > 0 && at + 1 < siblings.size -> repository.reorderLabel(labelId, null)
            else -> MailResult.Success(Unit)
        }
    }

    fun dismissProblem() = _uiState.update { it.copy(problem = null) }

    /**
     * The composer closed with [done]. A close the user did not ask for (the draft is gone, its body
     * is not here, or it is HTML) is said on the problem line, so the composer never vanishes unexplained.
     */
    /**
     * The composer of the draft [messageId] closed with [done]. A draft kept by closing is made
     * openable on the user's other devices now, from here because this outlives the composer.
     */
    fun composerClosed(done: ComposeDone, messageId: String) {
        if (done in UNASKED_CLOSES) _uiState.update { it.copy(problem = MailProblem.DraftNotOpened(done)) }
        if (done == ComposeDone.SAVED) viewModelScope.launch { repository.publishDraft(messageId) }
    }

    fun dismissSync() = _uiState.update { it.copy(lastSync = null) }

    /** Dismisses report [report] ([MailboxUiState.syncReport]) only: a newer one stays. */
    fun dismissSync(report: Long) = _uiState.update { if (it.syncReport == report) it.copy(lastSync = null) else it }

    /**
     * Run a row action over its thread, read now: a listing carries the row, not its messages'
     * folders, origins, drafts and labels, which [MailActions] needs (`mail-mailbox-thread-index.md` §5.4). ⚠ The view is taken
     * when the user acts, before the read suspends: what the action means must not change with a
     * folder switch made while it reads. A thread that cannot be read fails the action; it never
     * acts on an empty list as if the thread were empty.
     */
    private fun onThread(action: MailAction, threadId: String, op: suspend (List<MailMessageSummary>, MailView) -> MailResult<Unit>) {
        val view = shownView()
        act(action) {
            val thread = repository.threadMessages(threadId) ?: return@act MailResult.Failure(ErrorCopyKey.UNEXPECTED)
            op(thread, view)
        }
    }

    /** The messages of the row [key] in [thread]: one draft in Drafts, else what the thread's row stands for. */
    private fun rowMessages(thread: List<MailMessageSummary>, key: String, view: MailView): List<MailMessageSummary> =
        if (view == DRAFTS) thread.filter { it.messageId == key }
        else MailActions.rowMessages(thread, key, view)

    /**
     * The view of the rows the list last received, which a row action acts in.
     *
     * ⚠⚠ Not the view selected: after a folder switch the list keeps drawing the previous folder's
     * rows until the new folder's first page arrives, and an action on one of those rows must mean
     * what it meant where it was drawn ("Delete forever" in Inbox must not delete the thread's
     * trashed messages). Set as each page passes to the list, so it follows the rows, not the switch.
     */
    @kotlin.concurrent.Volatile
    private var rowsView: MailView? = null

    private fun shownView(): MailView = rowsView ?: _uiState.value.view

    private fun act(action: MailAction, op: suspend () -> MailResult<Unit>) {
        viewModelScope.launch {
            val result = op()
            if (result is MailResult.Failure) _uiState.update { it.copy(problem = MailProblem.of(action, result)) }
        }
    }

    private fun render() = _uiState.update { state ->
        val userFolders = MailThreads.tree(allLabels.filter { it.kind == MailLabel.Kind.FOLDER })
        val labels = MailThreads.tree(allLabels.filter { it.kind == MailLabel.Kind.LABEL })
        // A label that is gone (deleted on another device) leaves its view.
        val label = state.label?.takeIf { it == MailLabel.STARRED || labels.any { l -> l.labelId == it } || !labelsAnswered }
        val folder = if (state.folder in MailFolder.ALL || MailFolder.isSystemShaped(state.folder) || userFolders.any { it.labelId == state.folder }) {
            state.folder
        } else {
            MailFolder.ARCHIVE
        }
        // ⚠⚠ No counts from an index not yet built: they are what the build has reached (§10.3).
        val shownTotals = if (state.mailShown) totals else emptyList()
        state.copy(
            folder = folder,
            label = label,
            folders = MailThreads.foldersFromTotals(shownTotals, userFolders),
            labels = labels,
            userFolders = userFolders,
            unreadInView = shownTotals.firstOrNull { it.label == (label != null) && it.viewId == (label ?: folder) }?.unread ?: 0,
        )
    }
}

/** Why an import did not start, or did not use the user's answer as asked. */
enum class ImportNote {
    /** The user's own addresses could not be read, so nothing was imported. */
    ADDRESSES_UNREADABLE,

    /** The address the user said was theirs was used for the import but could not be saved. */
    ADDRESS_NOT_SAVED,

    /**
     * The file's Gmail labels are in a language other than English, so the labels the user made
     * were not imported: Gmail's own pseudo-labels could not be told from them.
     */
    LABELS_NOT_IMPORTED,
}

/** Where a conversation is being looked at from: a folder, or a label (Starred included). */
sealed interface MailView {
    data class Folder(val folder: String) : MailView
    data class Label(val labelId: String) : MailView

    companion object {
        /** The view [state] shows. */
        fun of(state: MailboxUiState): MailView = state.view
    }
}

private val DRAFTS: MailView = MailView.Folder(MailFolder.DRAFTS)

/** How long the add form's address must stay unchanged before its domain is looked up. */
private const val DISCOVERY_PAUSE_MS = 700L

/**
 * The row and conversation actions both view models share (`mail-private-email-service.md` §3.9,
 * *What a conversation's actions act on*). ⚠ One copy of the rule, so the list and the open
 * conversation can never act on different messages.
 */
object MailActions {

    /** The messages a row for [threadId] stands for in [view], oldest first. */
    fun rowMessages(all: List<MailMessageSummary>, threadId: String, view: MailView): List<MailMessageSummary> = when (view) {
        is MailView.Folder -> MailThreads.counted(all, threadId, view.folder)
        is MailView.Label -> MailThreads.countedInLabel(all, threadId, view.labelId)
    }

    /**
     * The messages a move, a mark or a delete acts on: those **in the folder being viewed**, or in a
     * label view the labelled ones, oldest first.
     */
    fun viewMessages(all: List<MailMessageSummary>, threadId: String, view: MailView): List<MailMessageSummary> = when (view) {
        is MailView.Folder -> all.filter { it.threadId == threadId && it.folder == view.folder }
            .sortedWith(compareBy<MailMessageSummary> { it.atEpochMs }.thenBy { it.messageId })
        is MailView.Label -> MailThreads.countedInLabel(all, threadId, view.labelId)
    }

    /**
     * The unread messages [view] counts: in a folder those in it, in a label view the labelled ones
     * outside Trash. The same messages the folder's unread number and its rows' unread mark count.
     */
    fun unreadInView(all: List<MailMessageSummary>, view: MailView): List<MailMessageSummary> = when (view) {
        is MailView.Folder -> all.filter { !it.read && it.folder == view.folder }
        is MailView.Label -> all.filter { !it.read && view.labelId in it.labels && it.folder !in MailThreads.OUTSIDE_LABEL_VIEWS }
    }

    /** The labels every one of [messages] carries. */
    fun labelsOnAll(messages: List<MailMessageSummary>): Set<String> =
        if (messages.isEmpty()) emptySet() else messages.map { it.labels }.reduce { a, b -> a intersect b }

    /** Put [add] on [messages] where missing, take [remove] off where present. Stops at the first failure. */
    suspend fun label(repository: MailRepository, messages: List<MailMessageSummary>, add: Set<String>, remove: Set<String>): MailResult<Unit> {
        for (labelId in add) {
            val ids = messages.filter { labelId !in it.labels }.map { it.messageId }
            if (ids.isNotEmpty()) repository.applyLabel(ids, labelId).let { if (it is MailResult.Failure) return it }
        }
        for (labelId in remove) {
            val ids = messages.filter { labelId in it.labels }.map { it.messageId }
            if (ids.isNotEmpty()) repository.removeLabel(ids, labelId).let { if (it is MailResult.Failure) return it }
        }
        return MailResult.Success(Unit)
    }

    /** Starred if any of [messages] is: then unstar every one, else star every one. */
    suspend fun toggleStar(repository: MailRepository, messages: List<MailMessageSummary>): MailResult<Unit> =
        if (messages.any { MailLabel.STARRED in it.labels }) {
            label(repository, messages, add = emptySet(), remove = setOf(MailLabel.STARRED))
        } else {
            label(repository, messages, add = setOf(MailLabel.STARRED), remove = emptySet())
        }

    /**
     * Move [messages] to [folder], skipping those already there and those [folder] cannot hold.
     * ⚠⚠ A label view, Archive or a user folder can hold received mail, the user's own replies and
     * drafts together, and the service refuses a message the folder does not allow (Sent takes
     * no received mail, Inbox none of the user's own, only Trash takes a draft). The repository
     * stops at the first refusal, so moving the whole set would move part of it and then fail.
     */
    suspend fun move(repository: MailRepository, messages: List<MailMessageSummary>, folder: String): MailResult<Unit> {
        val movable = messages.filter { it.folder != folder && allows(folder, it) }.map { it.messageId }
        return if (movable.isEmpty()) MailResult.Success(Unit) else repository.move(movable, folder)
    }

    /** Whether [folder] may hold [message]: the service's own rule, `MailFolder.isAllowed`. */
    fun allows(folder: String, message: MailMessageSummary): Boolean = MailFolder.isAllowed(
        origin = if (message.own) MailOrigin.OWN else MailOrigin.RECEIVED,
        // Only whether it was ever sent matters to the rule.
        sentAtEpochMs = if (message.draft) 0L else 1L,
        folder = folder,
    )

    /**
     * The folders "Move to…" offers for [messages]: Inbox for received mail, Sent for sent mail,
     * Archive, Spam for received mail, Trash, and every user folder, minus the one they are all in already.
     */
    fun moveTargets(messages: List<MailMessageSummary>, userFolders: List<MailLabelInfo>): List<String> {
        val here = messages.map { it.folder }.toSet()
        val system = buildList {
            if (messages.any { !it.own }) add(MailFolder.INBOX)
            if (messages.any { it.own && !it.draft }) add(MailFolder.SENT)
            add(MailFolder.ARCHIVE)
            if (messages.any { !it.own }) add(MailFolder.SPAM)
            add(MailFolder.TRASH)
        }
        return (system + userFolders.map { it.labelId }).filterNot { here.size == 1 && it in here }
    }
}

/** How a composer can close without the user asking it to. */
private val UNASKED_CLOSES = setOf(ComposeDone.MISSING, ComposeDone.BODY_NOT_HERE, ComposeDone.FORMATTED)
