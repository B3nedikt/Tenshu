package app.tenshu.mail.bench

import androidx.lifecycle.ViewModelStore
import androidx.paging.map
import app.tenshu.mail.data.MailRepository
import app.tenshu.mail.model.MailConversation
import app.tenshu.mail.model.MailResult
import app.tenshu.mail.ui.MailboxListBinding
import app.tenshu.mail.ui.MailboxViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.tenshu.core.paging.TenshuPagingPresenter
import kotlin.coroutines.CoroutineContext
import kotlin.time.TimeSource

/** Whether a write succeeded. */
fun MailResult<*>.isOk(): Boolean = this is MailResult.Success

/** Milliseconds since [mark], as a fraction. */
fun TimeSource.Monotonic.ValueTimeMark.ms(): Double = elapsedNow().inWholeMicroseconds / 1000.0

/**
 * What the mailbox pays through the **repository**, wherever its Control is: in-process on the JVM,
 * in-process on a phone, or over Binder (`mail-mailbox-thread-index.md` §2.1, MR-0). Every number
 * is from a fresh subscription, as a screen opening makes one.
 *
 * @param presenterContext where a paging presenter diffs: the main thread on a device, a dispatcher
 *   of the harness's on the JVM.
 */
class MailboxProbe(
    private val repository: MailRepository,
    private val scope: CoroutineScope,
    private val presenterContext: CoroutineContext,
    private val timeoutMs: Long = 600_000,
) {

    /** The old mailbox's first answer (§2's probe): every message summary, from subscribe to the first emission. */
    suspend fun wholeMailboxFirstAnswer(): Pair<Double, Int> {
        val mark = TimeSource.Monotonic.markNow()
        val rows = withTimeout(timeoutMs) { repository.messages().first() }
        return mark.ms() to rows.size
    }

    /**
     * The old mailbox's complete re-answer after [write] (§2's second column): subscribed and
     * answered first, then the time from [write] to the next emission.
     */
    suspend fun wholeMailboxReanswer(write: suspend () -> Unit): Double = child { child ->
        val answers = MutableStateFlow(0)
        child.launchCollect { repository.messages().collect { answers.update { it + 1 } } }
        withTimeout(timeoutMs) { answers.first { it > 0 } }
        val mark = TimeSource.Monotonic.markNow()
        write()
        withTimeout(timeoutMs) { answers.first { it > 1 } }
        mark.ms()
    }

    /** The sidebar's first answer: every view's totals, from subscribe to the first emission. */
    suspend fun totalsFirstAnswer(): Pair<Double, Int> {
        val mark = TimeSource.Monotonic.markNow()
        val rows = withTimeout(timeoutMs) { repository.viewTotals().first() }
        return mark.ms() to rows.size
    }

    /**
     * The view's first page through the real paged read ([MailRepository.conversationsPaged]),
     * presented as the iOS shell presents it: subscribe to the first rows on the presenter.
     */
    suspend fun firstPage(folder: String, label: String?): Pair<Double, Int> = child { child ->
        val presenter = TenshuPagingPresenter<MailConversation>(child, presenterContext)
        val mark = TimeSource.Monotonic.markNow()
        presenter.collect(repository.conversationsPaged(folder, label))
        val rows = withTimeout(timeoutMs) { presenter.snapshot.first { it.isNotEmpty() } }
        mark.ms() to rows.size
    }

    /**
     * The same through the screen's own view model ([MailboxViewModel] and [MailboxListBinding]),
     * which also subscribes the totals, the labels and the contacts it names rows from.
     */
    suspend fun firstPageThroughViewModel(folder: String, label: String?): Double = child { child ->
        val store = ViewModelStore()
        try {
            val mark = TimeSource.Monotonic.markNow()
            val viewModel = MailboxViewModel(repository).also { store.put("mailbox", it) }
            if (label != null) viewModel.selectLabel(label) else viewModel.selectFolder(folder)
            val binding = MailboxListBinding(viewModel, child, presenterContext)
            withTimeout(timeoutMs) { binding.rows.first { it.isNotEmpty() } }
            mark.ms()
        } finally {
            store.clear()
        }
    }

    /** One view held open, as the screen holds it, to time what a change costs it. */
    suspend fun <R> openPage(folder: String, label: String?, block: suspend (OpenPage) -> R): R = child { child ->
        val page = OpenPage(child, folder, label)
        page.awaitFirst()
        block(page)
    }

    /** What one write cost the open page. */
    class Change(
        /** From the write's start to its return. */
        val writeMs: Double,
        /** From the write's start to the presented rows changing; `null` if they never did. */
        val rowsMs: Double?,
        /** From the write's start to the last row the page's reload mapped; `null` if no reload came. */
        val reloadMs: Double?,
        /** Rows the reload mapped: how big a window it read. */
        val reloadRows: Int,
    )

    inner class OpenPage(scope: CoroutineScope, folder: String, label: String?) {
        private val presenter = TenshuPagingPresenter<MailConversation>(scope, presenterContext)
        private val mapped = MutableStateFlow(0)
        private var lastMapped: TimeSource.Monotonic.ValueTimeMark = TimeSource.Monotonic.markNow()

        init {
            // Every row a load maps passes here, so a reload whose rows look the same (a change in
            // another view: `mail-mailbox-thread-index.md` §10.2) is still seen and timed.
            presenter.collect(
                repository.conversationsPaged(folder, label).map { data ->
                    data.map { row ->
                        lastMapped = TimeSource.Monotonic.markNow()
                        mapped.update { it + 1 }
                        row
                    }
                },
            )
        }

        val rows: List<MailConversation> get() = presenter.snapshot.value

        internal suspend fun awaitFirst() {
            withTimeout(timeoutMs) { presenter.snapshot.first { it.isNotEmpty() } }
            settle()
        }

        /**
         * Runs [write] and times it, the rows changing ([visible]: the change is on the page), and the
         * reload of the page. ⚠ Waits for the page to settle after, so the next change starts clean.
         */
        suspend fun change(visible: Boolean, write: suspend () -> Unit): Change {
            val before = presenter.snapshot.value
            val mappedBefore = mapped.value
            val mark = TimeSource.Monotonic.markNow()
            write()
            val writeMs = mark.ms()
            val rowsMs = if (visible) {
                withTimeoutOrNull(timeoutMs) { presenter.snapshot.first { it != before } }?.let { mark.ms() }
            } else {
                null
            }
            // An invisible change gets a bounded wait, not the full timeout, but one long enough for a
            // phone's reload at 100k: a short one would report a slow reload as none.
            val reloaded = withTimeoutOrNull(if (visible) timeoutMs else INVISIBLE_RELOAD_WAIT_MS) { mapped.first { it > mappedBefore } } != null
            settle()
            val reloadMs = if (reloaded) (mark.ms() - lastMapped.ms()) else null
            return Change(writeMs, rowsMs, reloadMs, mapped.value - mappedBefore)
        }

        /** Until no row has been mapped for [QUIET_MS]. */
        private suspend fun settle() {
            while (true) {
                val seen = mapped.value
                delay(QUIET_MS)
                if (mapped.value == seen) return
            }
        }
    }

    private suspend fun <R> child(block: suspend (CoroutineScope) -> R): R {
        val job = Job(scope.coroutineContext[Job])
        val child = CoroutineScope(scope.coroutineContext + job)
        try {
            return block(child)
        } finally {
            job.cancel()
        }
    }

    private fun CoroutineScope.launchCollect(block: suspend () -> Unit) {
        launch { block() }
    }

    companion object {
        /** How long without a mapped row counts as a settled page. */
        const val QUIET_MS = 300L
        const val INVISIBLE_RELOAD_WAIT_MS = 30_000L
    }
}
