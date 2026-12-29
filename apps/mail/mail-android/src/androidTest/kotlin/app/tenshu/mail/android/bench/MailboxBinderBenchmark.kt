package app.tenshu.mail.android.bench

import android.os.Build
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.tenshu.mail.bench.MailboxProbe
import app.tenshu.mail.bench.MailboxShape
import app.tenshu.mail.bench.SeedMessage
import app.tenshu.mail.bench.isOk
import app.tenshu.mail.bench.ms
import app.tenshu.mail.data.MailRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailLabel
import org.tenshu.mail.common.importedMailMessageId
import java.io.File
import kotlin.time.TimeSource

/**
 * **MR-0 over Binder** (`mail-mailbox-thread-index.md` §2.2, step B): the Mail app's own
 * repository, from its own process, against the Control installed beside it. What only this run
 * can give: every row crossing IPC, the keyset first load's subscribe round trip, and what an
 * import costs per message at size.
 *
 * ⚠⚠ **A throwaway realm only.** Every message seeded here is a real row in Control, and Control
 * syncs what it holds to every device of its realm. So the run refuses unless it is told
 * `-e throwawayRealm yes`, and refuses a mailbox that already holds mail it did not seed. It reads
 * the messages themselves for that, never the derived thread index, which is empty until Control
 * has built it. It creates [STARTED] before the first import and [DONE] (naming the size) only once
 * the seed is complete; a run that finds [STARTED] without [DONE] refuses, because a seed that died
 * partway cannot be resumed and its numbers would be a smaller mailbox's. The runbook says how to
 * make such a realm and how to throw it away.
 *
 * ⚠ **Not a gate**: it returns at once without `-e mailBench`. Seeding is the real import
 * (`importMessage`, a Gmail Takeout entry per message), so it is slow at 100k; `-e mailBenchSeedOnly
 * yes` seeds and stops, and a later run without it measures what is there.
 */
@RunWith(AndroidJUnit4::class)
class MailboxBinderBenchmark {

    @Test
    fun mailbox_over_binder() {
        val args = InstrumentationRegistry.getArguments()
        val size = args.getString("mailBench")?.trim()?.toIntOrNull() ?: return
        check(args.getString("throwawayRealm") == "yes") {
            "refused: this seeds $size messages into the realm Control holds. Run it only on a throwaway realm, " +
                "with -e throwawayRealm yes (mail-mailbox-thread-index.md §2.2)"
        }
        val runs = args.getString("mailBenchRuns")?.toIntOrNull() ?: 3
        val seedOnly = args.getString("mailBenchSeedOnly") == "yes"
        val oldRead = args.getString("mailBenchOld") != "no"
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val report = File(context.getExternalFilesDir(null), "mail-bench-binder-$size.txt")
        fun log(line: String) {
            Log.i(TAG, line)
            report.appendText(line + "\n")
        }
        val repository: MailRepository = GlobalContext.get().get()
        val shape = MailboxShape.of(size)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        log("MAIL-BENCH binder size=$size ${Build.MANUFACTURER} ${Build.MODEL} sdk ${Build.VERSION.SDK_INT} ${shape.describe()}")
        try {
            runBlocking(Dispatchers.Default) {
                seed(repository, shape, ::log)
                if (seedOnly) return@runBlocking
                measure(repository, shape, MailboxProbe(repository, scope, Dispatchers.Main), runs, oldRead) { metric, values, note ->
                    log("MAIL-BENCH binder size=$size metric=$metric runs=${values.joinToString(",") { "%.1f".format(it) }} $note")
                }
            }
        } finally {
            scope.cancel()
        }
    }

    /** Imports [shape] unless this harness already did, then files the Inbox's share there. */
    private suspend fun seed(repository: MailRepository, shape: MailboxShape, log: (String) -> Unit) {
        val labels = repository.labels().first().map { it.name }
        val done = labels.firstOrNull { it.startsWith(DONE_PREFIX) }
        if (done != null) {
            check(done == DONE_PREFIX + shape.messages.size) {
                "refused: this realm was seeded as '$done', not ${shape.messages.size} messages. One size per realm (§2.2)"
            }
            log("MAIL-BENCH binder: the mailbox is this harness's ($done): not seeding again")
            return
        }
        check(STARTED !in labels) {
            "refused: a seed started on this realm and never finished. Throw the realm away and start from a new one (§2.2)"
        }
        // The messages, not viewTotals(): the thread index is derived and empty until Control has built it.
        val held = repository.messages().first()
        check(held.isEmpty()) { "refused: the mailbox already holds mail this harness did not seed (${held.size} messages)" }
        check(repository.createLabel(repository.newLabelId(), MailLabel.Kind.LABEL, STARTED, "", null).isOk())

        val start = TimeSource.Monotonic.markNow()
        var batch = TimeSource.Monotonic.markNow()
        shape.messages.forEachIndexed { n, message ->
            check(repository.importMessage(message.toGmailExport(), setOf(MailboxShape.OWN_ADDRESS), gmailLabels = true).isOk()) {
                "import ${message.ordinal} failed"
            }
            if ((n + 1) % 1_000 == 0) {
                log("MAIL-BENCH binder import ${n + 1}/${shape.messages.size}: last 1000 in ${"%.0f".format(batch.ms())}ms")
                batch = TimeSource.Monotonic.markNow()
            }
        }
        log("MAIL-BENCH binder imported ${shape.messages.size} in ${"%.0f".format(start.ms())}ms")
        // The import files nothing in the Inbox: move the share the shape puts there, as the user would.
        val inbox = shape.messages.filter { it.folder == MailFolder.INBOX }.map { it.importedId() }
        inbox.chunked(200).forEach { check(repository.move(it, MailFolder.INBOX).isOk()) }
        log("MAIL-BENCH binder moved ${inbox.size} to the Inbox")
        check(repository.createLabel(repository.newLabelId(), MailLabel.Kind.LABEL, DONE_PREFIX + shape.messages.size, "", null).isOk())
    }

    private suspend fun measure(
        repository: MailRepository,
        shape: MailboxShape,
        probe: MailboxProbe,
        runs: Int,
        oldRead: Boolean,
        record: (String, List<Double>, String) -> Unit,
    ) {
        suspend fun times(metric: String, block: suspend () -> Double) =
            runCatching { record(metric, (1..runs).map { block() }, "") }
                .onFailure { record(metric, emptyList(), "FAILED ${it::class.simpleName}: ${it.message}") }
        val labelIds = repository.labels().first().associate { it.name to it.labelId }
        val finance = labelIds.getValue("l-finance")

        times("totals.firstAnswer") { probe.totalsFirstAnswer().first }
        times("page.inbox.first") { probe.firstPage(MailFolder.INBOX, null).first }
        times("page.archive.first") { probe.firstPage(MailFolder.ARCHIVE, null).first }
        times("page.label.first") { probe.firstPage(MailFolder.INBOX, finance).first }
        times("page.inbox.viewModel.first") { probe.firstPageThroughViewModel(MailFolder.INBOX, null) }
        // ⚠ The old mailbox's read ships every summary over Binder: at 100k it may fail outright,
        // which is an answer too. `-e mailBenchOld no` skips it.
        if (oldRead) times("old.wholeMailbox.firstAnswer") { probe.wholeMailboxFirstAnswer().first }

        val big = shape.thread(shape.bigThreadId)
        val spam = shape.messages.first { it.folder == MailFolder.SPAM }.importedId()
        probe.openPage(MailFolder.INBOX, null) { page ->
            suspend fun change(metric: String, visible: Boolean, write: suspend () -> Unit) {
                val changes = (1..runs).map { page.change(visible, write) }
                record("$metric.write", changes.map { it.writeMs }, "")
                if (visible) record("$metric.rowsChanged", changes.map { it.rowsMs ?: Double.NaN }, "")
                record("$metric.pageReload", changes.map { it.reloadMs ?: Double.NaN }, "rowsMapped=${changes.map { it.reloadRows }}")
            }
            // Arrivals and labels new to this invocation: a repeat run on the same realm must change
            // something, or every change waits out its timeout and records nothing (the import
            // dedupes on the message's bytes, and a label already applied is no write).
            val nonce = System.currentTimeMillis().toString(36)
            var arrivals = 0
            // An arrival through the import: it files in Archive, and the Inbox row borrows it (rule 2).
            change("change.arrival", visible = true) {
                val next = big.last().arrival(++arrivals, nonce)
                check(repository.importMessage(next.toGmailExport(), setOf(MailboxShape.OWN_ADDRESS), gmailLabels = true).isOk())
            }
            val newest = page.rows.first().latest.messageId
            var read = page.rows.first().latest.read
            change("change.readFlag", visible = true) {
                read = !read
                check(repository.setRead(listOf(newest), read).isOk())
            }
            var labelsMade = 0
            change("change.labelOnBigThread", visible = true) {
                val labelId = repository.newLabelId()
                check(repository.createLabel(labelId, MailLabel.Kind.LABEL, "bench-$nonce-${++labelsMade}", "", null).isOk())
                check(repository.applyLabel(big.map { it.importedId() }, labelId).isOk())
            }
            var spamRead = true
            change("change.readFlagInSpam", visible = false) {
                spamRead = !spamRead
                check(repository.setRead(listOf(spam), spamRead).isOk())
            }
        }
    }

    private fun SeedMessage.importedId(): String = importedMailMessageId(toGmailExport())

    /** A reply arriving after [this], in its thread: newer than anything seeded. */
    private fun SeedMessage.arrival(n: Int, nonce: String): SeedMessage = SeedMessage(
        messageId = "arrival${nonce}x${n}x" + messageId.take(40), threadId = threadId, folder = MailFolder.INBOX,
        atEpochMs = MailboxShape.END_EPOCH_MS + n * 60_000L, own = false, draft = false, read = false,
        correspondent = correspondent, subject = subject, preview = "arrival $n", attachments = 0,
        labels = emptyList(), gmailThread = gmailThread, ordinal = -n,
    )

    private companion object {
        const val TAG = "MAIL-BENCH"

        /** Created before the first import: with no [DONE_PREFIX] label beside it, a seed died. */
        const val STARTED = "mail-bench-seeding"

        /** Created once the seed is complete, followed by its size. */
        const val DONE_PREFIX = "mail-bench-seeded-"
    }
}
