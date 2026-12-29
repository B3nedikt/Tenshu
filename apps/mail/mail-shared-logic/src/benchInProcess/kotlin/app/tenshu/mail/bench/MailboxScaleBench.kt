package app.tenshu.mail.bench

import app.tenshu.mail.data.TenshuMailRepository
import app.tenshu.mail.model.MailThreads
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import org.tenshu.contact.client.contactServiceClientModule
import org.tenshu.contact.proxy.initContactService
import org.tenshu.core.common.DefaultTenshuClient
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.proxy.InMemoryFileDatabase
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.common.proxy.db.InMemoryObjectStore
import org.tenshu.core.common.proxy.db.ObjectStore
import org.tenshu.core.common.proxy.db.ReentrantLockDatabaseLock
import org.tenshu.core.common.relation.relationReference
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailLabel
import org.tenshu.mail.MailLabelEntry
import org.tenshu.mail.MailLabelEntryValues
import org.tenshu.mail.MailLabelValues
import org.tenshu.mail.MailMessage
import org.tenshu.mail.MailMessageValues
import org.tenshu.mail.MailOrigin
import org.tenshu.mail.MailParty
import org.tenshu.mail.MailService
import org.tenshu.mail.proxy.impl.rebuildMailThreadIndex
import org.tenshu.mail.proxy.initMailService
import org.tenshu.mail.test.createMailProxy
import org.tenshu.mail.test.environmentFor
import kotlin.random.Random
import kotlin.time.TimeSource

/**
 * MR-0's in-process measurement (`mail-mailbox-thread-index.md` §2.1): one Control and the Mail
 * repository in one process, **no IPC**. Runs on the desktop JVM (`MailboxScaleBenchmarkTest`) and
 * on a phone (`MailboxScaleDeviceBenchmark`); the Binder half is `:mail-android`'s.
 *
 * For each size: a store **with mail and no thread index** (as after the upgrade that brought it),
 * bulk-written; then the old whole-mailbox read; then the index installed and built as a proxy
 * start builds it; then the new reads and the three changes, each timed with the maintainer's own
 * share and the longest store hold.
 *
 * ⚠ The seed writes the rows straight into the store, without the operations, so a 100k seed takes
 * seconds; what an import through the operations costs per message is the Binder run's to time
 * (§2.2, step B). The rows are the ones the operations write, bodies aside: no listing reads a body.
 */
class MailboxScaleBench(
    private val scope: CoroutineScope,
    /** Where a page presenter diffs (a JVM test's single thread, a phone's main thread). */
    private val presenterContext: kotlin.coroutines.CoroutineContext,
    /** A SQLite store for a run, or `null` where only the in-memory one is wanted. */
    private val sqliteStore: (suspend (name: String, scope: CoroutineScope) -> ObjectStore)?,
    private val runs: Int = 3,
    /**
     * Whether to time the old whole-mailbox read. ⚠ On a phone at 30k it does not finish: every
     * answer holds every summary, and the re-answer outlasted its 10-minute timeout on a 512 MB
     * heap. `false` measures the index alone (`-e mailBenchOld no`).
     */
    private val oldRead: Boolean = true,
    /** How long any one answer may take before the run fails. */
    private val timeoutMs: Long = 600_000,
    /**
     * The runtime's total GC time so far, in ms (`0` where it cannot say): a pause inside a store
     * hold reads as a long hold, so every change reports the GC time it overlapped.
     */
    private val gcMs: () -> Long = { 0L },
    private val log: (String) -> Unit = ::println,
) {
    /** One measured line: a metric at a size on a store, every run kept. */
    class Result(val size: Int, val store: String, val metric: String, val runsMs: List<Double>, val note: String = "") {
        val first: Double get() = runsMs.first()
        val median: Double get() = runsMs.sorted()[runsMs.size / 2]
        override fun toString(): String =
            "MAIL-BENCH size=$size store=$store metric=$metric first=${fmt(first)}ms median=${fmt(median)}ms " +
                "runs=${runsMs.joinToString(",") { fmt(it) }}${if (note.isEmpty()) "" else " $note"}"
    }

    val results = ArrayList<Result>()

    private fun step(size: Int, store: String, what: String) = log("MAIL-BENCH size=$size store=$store step $what")

    private fun record(size: Int, store: String, metric: String, runsMs: List<Double>, note: String = "") {
        val result = Result(size, store, metric, runsMs, note)
        results += result
        log(result.toString())
    }

    /**
     * One size on one store. ⚠⚠ In a scope of its own, cancelled at the end: the proxy's sessions and
     * observers live in it, and a run that left them in [scope] kept its whole store reachable, so
     * the next size ran in a heap already full of the last one (a 30k run spent 14 min in full GCs).
     */
    suspend fun run(size: Int, store: String) {
        val runScope = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
        try {
            run(size, store, runScope)
        } finally {
            runScope.cancel()
        }
    }

    private suspend fun run(size: Int, store: String, scope: CoroutineScope) {
        val shape = MailboxShape.of(size)
        log("MAIL-BENCH size=$size store=$store seed ${shape.describe()}")
        val holds = HoldRecorder(ReentrantLockDatabaseLock())
        val objectStore = if (store == SQLITE) sqliteStore!!("mail-bench-$size", scope) else InMemoryObjectStore()
        val proxy = createMailProxy(coroutineScope = scope, objectStore = objectStore, lock = holds, threadIndex = false)
        val seedMark = TimeSource.Monotonic.markNow()
        seed(proxy, shape)
        log("MAIL-BENCH size=$size store=$store seeded in ${fmt(seedMark.ms())}ms")

        val repository = repositoryOver(proxy)
        val probe = MailboxProbe(repository, scope, presenterContext, timeoutMs = timeoutMs)
        val big = shape.thread(shape.bigThreadId)
        val topReceived = big.last { !it.own && it.folder == MailFolder.INBOX }
        var topRead = topReceived.read
        val random = Random(size)

        // ── before the index: the old mailbox (§2's shape) ──────────────────
        if (oldRead) {
            step(size, store, "old whole-mailbox read")
            val old = (1..runs).map { probe.wholeMailboxFirstAnswer() }
            check(old.first().second == size) { "the seed holds ${old.first().second} messages, not $size" }
            record(size, store, "old.wholeMailbox.firstAnswer", old.map { it.first })
            step(size, store, "old re-answer")
            record(size, store, "old.wholeMailbox.reanswerAfterReadFlag", (1..runs).map {
                probe.wholeMailboxReanswer {
                    topRead = !topRead
                    check(repository.setRead(listOf(topReceived.messageId), topRead).isOk())
                }
            })
        }
        record(size, store, "noIndex.arrival.save", (1..runs).map { arrive(proxy, shape, random, timed = true) })

        // ── the first build (§5.3), as a proxy start runs it ────────────────
        step(size, store, "first build")
        var mark = holds.mark()
        var gc = gcMs()
        val build = TimeSource.Monotonic.markNow()
        proxy.sessionContext.initMailService(threadIndexWork = { it() }) { InMemoryFileDatabase() }
        val buildMs = build.ms()
        val buildHolds = holds.since(mark)
        val totals = repository.viewTotals().first()
        record(size, store, "index.firstBuild", listOf(buildMs), "$buildHolds gc=${gcMs() - gc}ms views=${totals.size} listings=${totals.sumOf { it.rows }}")
        // ⚠ The bulk seed is only worth measuring if the index it builds is the one the rules make.
        val every = repository.messages().first()
        for (folder in listOf(MailFolder.INBOX, MailFolder.ARCHIVE, MailFolder.SENT) + shape.userFolders) {
            val expected = MailThreads.conversations(every, folder)
            val total = totals.single { !it.label && it.viewId == folder }
            check(total.rows == expected.size && total.unread == every.count { it.folder == folder && !it.read }) {
                "$folder: the index lists ${total.rows} rows (${total.unread} unread), the rules ${expected.size}"
            }
        }
        mark = holds.mark()
        gc = gcMs()
        val rebuild = TimeSource.Monotonic.markNow()
        proxy.sessionContext.rebuildMailThreadIndex()
        record(size, store, "index.forcedRebuild", listOf(rebuild.ms()), "${holds.since(mark)} gc=${gcMs() - gc}ms (clears the old rows first)")
        val maintainer = TimedObserver.aroundThreadIndex(proxy.sessionContext.proxy)

        // ── first answers ───────────────────────────────────────────────────
        step(size, store, "first answers")
        record(size, store, "totals.firstAnswer", (1..runs).map { probe.totalsFirstAnswer().first })
        val inbox = (1..runs).map { probe.firstPage(MailFolder.INBOX, null) }
        record(size, store, "page.inbox.first", inbox.map { it.first }, "rows=${inbox.first().second}")
        record(size, store, "page.archive.first", (1..runs).map { probe.firstPage(MailFolder.ARCHIVE, null).first })
        record(size, store, "page.label.first", (1..runs).map { probe.firstPage(MailFolder.INBOX, "l-finance").first })
        record(size, store, "page.inbox.viewModel.first", (1..runs).map { probe.firstPageThroughViewModel(MailFolder.INBOX, null) })

        // ── one change, the Inbox open ──────────────────────────────────────
        step(size, store, "changes")
        probe.openPage(MailFolder.INBOX, null) { page ->
            check(page.rows.first().threadId == shape.bigThreadId) { "the big thread is not the Inbox's newest" }
            suspend fun change(metric: String, visible: Boolean, write: suspend () -> Unit) {
                step(size, store, metric)
                val changes = (1..runs).map {
                    maintainer.reset()
                    val m = holds.mark()
                    val gcBefore = gcMs()
                    val change = page.change(visible, write)
                    Measured(change, maintainer.ms, holds.since(m), gcMs() - gcBefore)
                }
                record(size, store, "$metric.write", changes.map { it.change.writeMs })
                record(size, store, "$metric.maintainer", changes.map { it.maintainerMs })
                if (visible) record(size, store, "$metric.rowsChanged", changes.map { it.change.rowsMs ?: Double.NaN })
                record(
                    size, store, "$metric.pageReload", changes.map { it.change.reloadMs ?: Double.NaN },
                    "rowsMapped=${changes.map { it.change.reloadRows }} maxHold=${changes.map { fmt(it.holds.maxMs) }}ms " +
                        "gc=${changes.map { it.gcMs }}ms",
                )
            }
            change("change.arrival", visible = true) { arrive(proxy, shape, random, timed = false) }
            // The newest message of the newest row: its read flag is what the row draws.
            val newest = lastArrival!!
            var newestRead = false
            change("change.readFlag", visible = true) {
                newestRead = !newestRead
                check(repository.setRead(listOf(newest), newestRead).isOk())
            }
            val labels = ArrayDeque(shape.labels)
            change("change.labelOnBigThread", visible = true) {
                check(repository.applyLabel(big.map { it.messageId }, labels.removeFirst()).isOk())
            }
            val spam = shape.messages.first { it.folder == MailFolder.SPAM }
            var spamRead = spam.read
            change("change.readFlagInSpam", visible = false) {
                spamRead = !spamRead
                check(repository.setRead(listOf(spam.messageId), spamRead).isOk())
            }
        }
        log("MAIL-BENCH size=$size store=$store big thread=${big.size} messages")
    }

    /** One message arriving in the Inbox's newest thread, as the inbox drain writes it. Its save's time. */
    private class Measured(val change: MailboxProbe.Change, val maintainerMs: Double, val holds: Holds, val gcMs: Long)

    private var lastArrival: String? = null
    private var arrivedAt = MailboxShape.END_EPOCH_MS

    private fun arrive(proxy: TestProxy, shape: MailboxShape, random: Random, timed: Boolean): Double {
        val ctx = proxy.sessionContext
        arrivedAt += 60_000
        val at = arrivedAt
        val messageId = "arrival-" + random.nextLong().toULong().toString(16).padStart(16, '0')
        lastArrival = messageId
        val values = MailMessageValues(
            messageId = messageId,
            threadId = shape.bigThreadId,
            origin = MailOrigin.RECEIVED,
            parties = listOf(
                MailParty(MailParty.Role.FROM, address = MailboxShape.addressOf(7), displayName = MailboxShape.nameOf(7)),
                MailParty(MailParty.Role.TO, address = MailboxShape.OWN_ADDRESS, displayName = MailboxShape.OWN_NAME),
            ),
            subject = "Re: arrival", preview = "a new message",
            sentAtEpochMs = at, receivedAtEpochMs = at, folder = MailFolder.INBOX, read = false,
        )
        val mark = TimeSource.Monotonic.markNow()
        ctx.saveData(MailMessage.create(ctx.context, values), WriteOrigin.USER)
        return if (timed) mark.ms() else 0.0
    }

    companion object {
        const val MEMORY = "memory"
        const val SQLITE = "sqlite"

        /** The rows the operations write for [shape], straight into the store: no observer runs. */
        fun seed(proxy: TestProxy, shape: MailboxShape) {
            val ctx = proxy.sessionContext
            shape.userFolders.forEach { ctx.saveData(MailLabel.create(ctx.context, MailLabelValues(labelId = it, kind = MailLabel.Kind.FOLDER, name = it))) }
            shape.labels.forEach { ctx.saveData(MailLabel.create(ctx.context, MailLabelValues(labelId = it, kind = MailLabel.Kind.LABEL, name = it))) }
            val messages = ctx.relationReference(MailService.Relations.MESSAGES)
            val entries = ctx.relationReference(MailService.Relations.LABEL_ENTRIES)
            shape.messages.chunked(SEED_CHUNK).forEach { chunk ->
                ctx.database.addAllToArray(messages, chunk.map { MailMessage.create(ctx.context, it.values()) }, WriteOrigin.SYNC_INGEST)
                val applied = chunk.flatMap { message ->
                    message.labels.map { MailLabelEntry.create(ctx.context, MailLabelEntryValues(message.messageId, it, applied = true, byUser = true)) }
                }
                if (applied.isNotEmpty()) ctx.database.addAllToArray(entries, applied, WriteOrigin.SYNC_INGEST)
            }
        }

        private const val SEED_CHUNK = 2_000

        private fun SeedMessage.values() = MailMessageValues(
            messageId = messageId,
            threadId = threadId,
            origin = if (own) MailOrigin.OWN else MailOrigin.RECEIVED,
            parties = listOf(
                MailParty(MailParty.Role.FROM, address = fromAddress, displayName = fromName),
                MailParty(MailParty.Role.TO, address = toAddress, displayName = toName),
            ),
            subject = subject,
            preview = preview,
            attachmentCount = attachments.toLong(),
            editedAtEpochMs = atEpochMs,
            sentAtEpochMs = if (draft) 0L else atEpochMs,
            receivedAtEpochMs = if (own) 0L else atEpochMs,
            folder = folder,
            read = read,
        )

        /** The real repository over [proxy], as `MailTestSupport.repository()` builds it. */
        fun repositoryOver(proxy: TestProxy): TenshuMailRepository {
            proxy.schemaRegistry.registerConfig(contactServiceClientModule)
            proxy.sessionContext.initContactService { InMemoryFileDatabase() }
            var minted = 0
            return TenshuMailRepository(DefaultTenshuClient(environmentFor(proxy)), newMessageId = { "bench-${++minted}" })
        }

        /** The results as §2.1's table: one row per metric, a column per size, `first / median` ms. */
        fun table(results: List<Result>, store: String): String {
            val rows = results.filter { it.store == store }
            val sizes = rows.map { it.size }.distinct().sorted()
            val header = "| Metric ($store, JVM in-process) | " + sizes.joinToString(" | ") { "%,d".format(it) } + " |"
            val rule = "|---|" + sizes.joinToString("") { "---|" }
            val body = rows.map { it.metric }.distinct().joinToString("\n") { metric ->
                "| `$metric` | " + sizes.joinToString(" | ") { size ->
                    rows.firstOrNull { it.size == size && it.metric == metric }?.let { "${fmt(it.first)} / ${fmt(it.median)}" } ?: "–"
                } + " |"
            }
            return "$header\n$rule\n$body"
        }
    }
}

internal fun fmt(ms: Double): String = if (ms.isNaN()) "–" else if (ms >= 100) "%.0f".format(ms) else "%.1f".format(ms)
