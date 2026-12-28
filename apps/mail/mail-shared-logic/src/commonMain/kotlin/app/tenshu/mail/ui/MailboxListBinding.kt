package app.tenshu.mail.ui

import androidx.paging.LoadState
import app.tenshu.mail.model.MailConversation
import app.tenshu.mail.model.MailIndexReadiness
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import org.tenshu.core.paging.TenshuPagingPresenter
import kotlin.coroutines.CoroutineContext

/** What the mailbox's rows are showing: the one thing a non-Compose shell switches on. */
enum class MailListStatus {
    /** No answer yet. ⚠ Not "empty". */
    LOADING,

    /** Answered, and the view lists nothing. */
    EMPTY,

    /** Answered, with rows. */
    LOADED,

    /** The first page could not be read. ⚠ Not "empty": a mailbox that cannot be read is not one with nothing in it. */
    FAILED,

    /**
     * Control is still building the mailbox's index (`mail-mailbox-thread-index.md` §10.3): the
     * rows so far are not the folder's. ⚠ Never "empty", whatever the rows say.
     */
    PREPARING,

    /**
     * The build stopped without finishing ([app.tenshu.mail.model.MailIndexReadiness.STALLED]).
     * The shell says so and offers [MailboxViewModel.showMailSoFar]; after that the status is the
     * rows' own again.
     */
    NOT_READY,
}

/**
 * The mailbox's rows as a **non-Compose** shell draws them (`mail-mailbox-thread-index.md` §5.4):
 * [MailboxViewModel.conversations] collected by a [TenshuPagingPresenter], as Photos' feed does
 * (`PhotosFeedBinding`). Compose gets the same from `collectAsLazyPagingItems()`.
 *
 * ⚠⚠ **[touch] is not optional.** Paging appends only when an access is recorded: a list that
 * draws [rows] without calling [touch] from each row as it appears shows the first 20 rows and
 * never grows (`TenshuPagingPresenter`'s KDoc).
 *
 * ⚠ The presenter is kept private, so Swift names no paging type: only rows, a status and touch.
 */
class MailboxListBinding(
    val viewModel: MailboxViewModel,
    scope: CoroutineScope,
    presenterContext: CoroutineContext = Dispatchers.Main,
) {
    private val presenter = TenshuPagingPresenter<MailConversation>(scope, presenterContext)

    /** The rows loaded so far, in order. Placeholders are off, so an index here is an index for [touch]. */
    val rows: StateFlow<List<MailConversation>> = presenter.snapshot

    val status: StateFlow<MailListStatus> =
        combine(presenter.loadState, presenter.refreshSettled, presenter.snapshot, viewModel.uiState) { states, settled, rows, ui ->
            val refresh = states?.refresh
            when {
                // ⚠⚠ A first page that failed is said first: "getting your mail ready" over a read
                // that cannot succeed would spin for ever.
                rows.isEmpty() && refresh is LoadState.Error -> MailListStatus.FAILED
                // ⚠⚠ Then: an index not yet built answers with what it has reached, rows or none (§10.3).
                !ui.mailShown && ui.index == MailIndexReadiness.STALLED -> MailListStatus.NOT_READY
                !ui.mailShown -> MailListStatus.PREPARING
                rows.isNotEmpty() -> MailListStatus.LOADED
                refresh is LoadState.Error -> MailListStatus.FAILED
                settled && refresh !is LoadState.Loading -> MailListStatus.EMPTY
                else -> MailListStatus.LOADING
            }
        }.stateIn(scope, SharingStarted.Eagerly, MailListStatus.LOADING)

    init {
        presenter.collect(viewModel.conversations)
    }

    /** Record that the row at [index] is on screen: Paging's load trigger. Call it from every row's `onAppear`. */
    fun touch(index: Int) {
        presenter.get(index)
    }

    /** Retry a page that failed, through Paging's own retry. */
    fun retry() {
        presenter.retry()
    }
}
