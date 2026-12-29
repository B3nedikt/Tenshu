package org.tenshu.mail.proxy.impl

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.TBoolean
import org.tenshu.core.TString
import org.tenshu.core.collection.list.TList
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.proxy.DataObserver
import org.tenshu.core.common.proxy.ObserverPhase
import org.tenshu.core.common.proxy.Projection
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.common.relation.relationReference
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.entity.optionalFieldValue
import org.tenshu.core.id
import org.tenshu.core.number.TInteger
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.isSubtypeOf
import org.tenshu.mail.MailIndexCodec
import org.tenshu.mail.MailIndexMessage
import org.tenshu.mail.MailLabel
import org.tenshu.mail.MailLabelEntry
import org.tenshu.mail.MailListing
import org.tenshu.mail.MailListingRef
import org.tenshu.mail.MailMessage
import org.tenshu.mail.MailOrigin
import org.tenshu.mail.MailParty
import org.tenshu.mail.MailService
import org.tenshu.mail.MailThreadDigest
import org.tenshu.mail.MailThreadIndex
import org.tenshu.mail.MailThreadIndexState
import org.tenshu.mail.MailThreadRow
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailThreadRules
import org.tenshu.mail.MailView
import org.tenshu.mail.MailViewTotals
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Clock
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * Installs the thread index's maintainer on the proxy's store-wide registry and builds the index
 * if it is missing or stale (`docs/proposals/mail-mailbox-thread-index.md` §5.2, §5.3).
 *
 * One copy per proxy, as Fit's rollups (`core-session-proxy-context.md` SC1a): it reads and writes
 * the store directly, so it belongs to no session, and a row saved through any session or by sync
 * reaches it once.
 *
 * ⚠⚠ The build and the label queue run on [background], never inline: the proxy's initialisation
 * must return before any app gets its first session, and nothing reads the index before MR-2.
 * Production runs them on the proxy's scope; a test passes `{ it() }` to keep them in step.
 */
internal fun SessionContext.installMailThreadIndex(
    background: ((() -> Unit) -> Unit)? = null,
    later: ((Long, () -> Unit) -> Unit)? = null,
) {
    val store = proxy
    val run: (() -> Unit) -> Unit = background ?: { work -> store.scope.launch(Dispatchers.Default) { work() } }
    // ⚠ Production always delays for real; a test that parks [background] passes its own [later]
    // (or none, and no retry is ever due in it).
    val delayed: (Long, () -> Unit) -> Unit = later
        ?: if (background == null) { delayMs, work -> store.scope.launch(Dispatchers.Default) { delay(delayMs); work() } } else { _, _ -> }
    val maintainer = store.observerRegistry.addIfAbsent(
        phase = ObserverPhase.RELATION_MAINTENANCE,
        present = { it is MailThreadIndexMaintainer },
        create = { MailThreadIndexMaintainer(store.caller, run, later = delayed) },
    ) as MailThreadIndexMaintainer
    maintainer.startUp()
}

/**
 * Keeps the mailbox's thread index (`docs/proposals/mail-mailbox-thread-index.md` §5): one
 * [MailThreadDigest] per thread, one [MailView] per view holding **its own** array of
 * [MailListing]s, one per row (§11), one [MailViewTotals] per view,
 * and the [MailThreadIndexState] that says which generation built them and which user folders and
 * labels existed when it did.
 *
 * Every save and delete passes through here, the device's own and every row arriving by sync
 * (the `WorkoutActivityRollupMaintainer` precedent). The rows it writes go **straight to the
 * database**: no observer dispatch, no sync emission. Each device derives its own index.
 *
 * ## The rules
 *
 * - ⚠⚠ **Recompute the thread, never increment.** Every event re-reads what changed from the store
 *   and rebuilds the thread's listings from its digest with [MailThreadRules], the one copy the app
 *   also uses. A re-delivered row therefore changes nothing. Totals move only by the difference
 *   between a thread's old listings (recorded on its digest) and its new ones.
 * - ⚠⚠ **One `database.transaction` per thread.** `saveData` dispatches observers after releasing
 *   the store's lock, so two saves to one thread could both read the old digest; inside one
 *   transaction the second sees the first's digest.
 * - **A message's labels are point reads**, one per label that exists (the entry key is
 *   `messageId|labelId`), so an entry that arrived before its message is found when the message
 *   comes. An entry for a message the store does not hold yet changes nothing.
 * - **A delete reads its thread before the row goes** ([beforeDataDeleted]): `onDataDeleted`
 *   hands only the id.
 * - **A label coming into or going out of existence** recomputes every thread that names it, and
 *   nothing else: a rename or a reorder saves a label that is already in the state's sets.
 *   ⚠⚠ It is **queued**, not done in the event: a delete and a sync arrival call observers inside
 *   their own transaction, where every thread's rebuild would join one long hold. The change is
 *   recorded in the state's `pendingLabels` (in the event's transaction, so a kill cannot lose it)
 *   and worked off on [background], a transaction per thread ([drainPendingLabels]).
 * - ⚠⚠ **One process builds at a time** ([deriveIfStale]): on iOS every first-party app's process
 *   keeps the index over one shared store, and two interleaved builds would list a thread twice.
 * - A failure is logged and left for the next start, never thrown: the proxy's initialisation
 *   must not fail for an index nothing may be reading yet.
 */
@OptIn(ExperimentalAtomicApi::class, ExperimentalUuidApi::class)
internal class MailThreadIndexMaintainer(
    private val sessionContext: SessionContext,
    private val background: (() -> Unit) -> Unit = { it() },
    private val nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    /** Runs the work after the delay given, in ms: how a build left to another run is checked on. */
    private val later: (Long, () -> Unit) -> Unit = { _, _ -> },
) : DataObserver {

    private val database get() = sessionContext.database

    private fun derivedRelation(relationId: String, elementSchemaId: String) = ArrayDatabaseReference(
        arrayId = DataId.RelationDataId.create(context = sessionContext.context, type = TList.ID, relationId = relationId),
        isEntity = false,
        elementSchemaId = elementSchemaId,
    )

    // ⚠ Hand-built: the index relations are not `maintained`, so they have no `RelationSpec`
    // for `relationReference` to derive from. This class is their only writer.
    private val digestsRef = derivedRelation(MailService.Relations.THREAD_DIGESTS, MailThreadDigest.ID)
    private val viewsRef = derivedRelation(MailService.Relations.VIEWS, MailView.ID)

    /**
     * The flat listings relation every view shared before §11 (service v4 to v6, generation 1). No
     * longer in the schema; a build clears what an older Control left in it, so it is never read again.
     */
    private val legacyListingsRef = derivedRelation(LEGACY_LISTINGS_RELATION, MailListing.ID)
    private val totalsRef = derivedRelation(MailService.Relations.VIEW_TOTALS, MailViewTotals.ID)
    private val stateRef = derivedRelation(MailService.Relations.THREAD_INDEX_STATE, MailThreadIndexState.ID)

    private val messagesRef by lazy { sessionContext.relationReference(MailService.Relations.MESSAGES) }
    private val labelsRef by lazy { sessionContext.relationReference(MailService.Relations.LABELS) }
    private val entriesRef by lazy { sessionContext.relationReference(MailService.Relations.LABEL_ENTRIES) }

    /**
     * Message id to the thread it was in, between [beforeDataDeleted] and [onDataDeleted]. Both run
     * inside `deleteData`'s one transaction, so the store's lock orders every access.
     */
    private val deleting = HashMap<String, String>()

    // ── events ───────────────────────────────────────────────────────────────

    override fun onDataSaved(data: Data, origin: WriteOrigin) {
        when {
            data.isOf(MailMessage.ID) -> stringOf(data, MailMessage.Field.MESSAGE_ID)?.let(::messageChanged)
            data.isOf(MailLabelEntry.ID) -> stringOf(data, MailLabelEntry.Field.MESSAGE_ID)?.let(::messageChanged)
            data.isOf(MailLabel.ID) -> {
                val labelId = stringOf(data, MailLabel.Field.LABEL_ID) ?: return
                labelExists(labelId, stringOf(data, MailLabel.Field.KIND).orEmpty())
            }
        }
    }

    override fun beforeDataDeleted(dataId: DataId, origin: WriteOrigin) {
        val id = dataId as? DataId.StringDataId ?: return
        if (id.type.get() != MailMessage.ID) return
        val messageId = id.keyValue.get()
        val threadId = readMessage(messageId)?.threadId ?: return
        database.transaction { deleting[messageId] = threadId }
    }

    override fun onDataDeleted(dataId: DataId, origin: WriteOrigin) {
        val id = dataId as? DataId.StringDataId ?: return
        val key = id.keyValue.get()
        when (id.type.get()) {
            MailMessage.ID -> {
                val threadId = database.transaction { deleting.remove(key) } ?: return
                refreshThreads(mapOf(threadId to setOf(key)))
            }
            // ⚠ A label id never holds `|`, so the message id is everything before the last one.
            MailLabelEntry.ID -> messageChanged(key.substringBeforeLast('|'))
            MailLabel.ID -> labelExists(key, kind = null)
        }
    }

    /** [messageId], or one of its label entries, was written or removed: rebuild its thread from the store. */
    private fun messageChanged(messageId: String) {
        database.transaction {
            val state = readState()?.takeIf { it.building } ?: return@transaction
            // Not stored (yet): an entry that arrived before its message, or a message deleted since.
            val threadId = readMessage(messageId)?.threadId ?: return@transaction
            Writes().also { refreshThread(threadId, setOf(messageId), state, it) }.flush()
        }
    }

    /**
     * A `MailLabel` was saved ([kind] its kind) or deleted ([kind] `null`). Only a change to whether
     * it exists, as a folder or as a label, recomputes anything.
     */
    private fun labelExists(labelId: String, kind: String?) {
        val changed = database.transaction {
            val state = readState()?.takeIf { it.building } ?: return@transaction false
            val folders = if (kind == MailLabel.Kind.FOLDER) state.userFolders + labelId else state.userFolders - labelId
            val labels = if (kind == MailLabel.Kind.LABEL) state.labels + labelId else state.labels - labelId
            if (folders == state.userFolders && labels == state.labels) return@transaction false
            // ⚠ A fresh token per change: a change that lands while the queue is being worked off
            // stays queued, where a bare label id would be taken off with the earlier one.
            writeState(state.copy(userFolders = folders, labels = labels, pending = state.pending + pendingToken(labelId)))
            // A view a page may open before any thread is listed in it: a page of a view with no
            // row fails, where an empty one is empty (§11.1).
            when (kind) {
                MailLabel.Kind.FOLDER -> ensureViews(listOf(MailThreadIndex.ViewKind.FOLDER to labelId))
                MailLabel.Kind.LABEL -> ensureViews(listOf(MailThreadIndex.ViewKind.LABEL to labelId))
            }
            true
        }
        if (changed) scheduleDrain()
    }

    /** Whether a drain is scheduled and has not started: many label changes need one. */
    private val drainScheduled = AtomicBoolean(false)

    private fun scheduleDrain() {
        if (!drainScheduled.compareAndSet(expectedValue = false, newValue = true)) return
        background {
            drainScheduled.store(false)
            guarded("label rebuild") { drainPendingLabels() }
        }
    }

    /**
     * Works off the label queue: for each queued label, every thread that names it rebuilt in a
     * transaction of its own (a label on thousands of threads must not hold the store past the iOS
     * replica's `HOLD_MAX`), then the tokens it saw taken off. A process killed part way leaves
     * them, and the next start works them off again: a rebuild is idempotent.
     */
    internal fun drainPendingLabels() {
        while (true) {
            val state = readState()?.takeIf { it.building } ?: return
            val labelId = state.pending.firstOrNull()?.let(::labelOfToken) ?: return
            val tokens = state.pending.filterTo(HashSet()) { labelOfToken(it) == labelId }
            refreshThreads(threadsNaming(labelId, withEntries = labelId in state.labels))
            database.transaction {
                val now = readState() ?: return@transaction
                writeState(now.copy(pending = now.pending - tokens))
            }
        }
    }

    /** The build if the index needs one, then the label queue a killed process left. */
    fun startUp() {
        background { buildThenDrain() }
    }

    /**
     * ⚠⚠ A build left to another run's live lease is checked on once that lease has run out: if
     * its builder was killed (an OOM in the first build, a swiped-away iOS app reopened within the
     * lease), nothing else would build until the proxy's next start, and the mailbox would say
     * "not ready" until then (`mail-mailbox-thread-index.md` §10.3). A builder still alive has
     * renewed its lease by then, and the check is simply made again.
     */
    private fun buildThenDrain() {
        val leftToUntil = guarded("build") { deriveIfStale() }
        guarded("label rebuild") { drainPendingLabels() }
        if (leftToUntil != null) {
            later((leftToUntil - nowMs()).coerceAtLeast(0L) + LEASE_RECHECK_SLACK_MS) { background { buildThenDrain() } }
        }
    }

    private inline fun <T> guarded(what: String, block: () -> T): T? {
        return try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The state still says what is owed (a stale generation, a queued label), so the next
            // start does it again.
            println("MailThreadIndex -> $what failed (the next start retries): ${e.message}")
            null
        }
    }

    /**
     * Every thread whose digest names [labelId] as a folder or a label, with nothing to re-read;
     * and, [withEntries], the threads of every message an applied entry gives the label, with those
     * messages to re-read: their entries were not read while the label did not exist.
     */
    private fun threadsNaming(labelId: String, withEntries: Boolean): Map<String, Set<String>> {
        val threads = LinkedHashMap<String, MutableSet<String>>()
        database.getArrayData(digestsRef)?.forEach { row ->
            val digest = decodeDigest(row) ?: return@forEach
            if (digest.messages.any { it.folder == labelId || labelId in it.labels }) {
                threads.getOrPut(digest.threadId) { LinkedHashSet() }
            }
        }
        if (withEntries) {
            database.getArrayData(entriesRef, ENTRY_PROJECTION)?.forEach { row ->
                if (stringOf(row, MailLabelEntry.Field.LABEL_ID) != labelId) return@forEach
                if (booleanOf(row, MailLabelEntry.Field.APPLIED) != true) return@forEach
                val messageId = stringOf(row, MailLabelEntry.Field.MESSAGE_ID) ?: return@forEach
                val threadId = readMessage(messageId)?.threadId ?: return@forEach
                threads.getOrPut(threadId) { LinkedHashSet() } += messageId
            }
        }
        return threads
    }

    /** Each of [threads] rebuilt in a transaction of its own, re-reading the messages given. */
    private fun refreshThreads(threads: Map<String, Set<String>>) {
        threads.forEach { (threadId, reread) ->
            database.transaction {
                val state = readState()?.takeIf { it.building } ?: return@transaction
                Writes().also { refreshThread(threadId, reread, state, it) }.flush()
            }
        }
    }

    // ── deriving ─────────────────────────────────────────────────────────────

    /**
     * Builds the index from the stored mail when it has never been built or an older
     * [MailThreadIndex.GENERATION] built it (§5.3). ⚠ **The generation is the repair lever**: a
     * derived view keeps what past code wrote, so a fix here repairs the rows on disk only once the
     * generation moves.
     *
     * ⚠⚠ In slices, the generation stamped last: tens of thousands of messages in one transaction
     * would hold the store far past the iOS replica's 1 s `HOLD_MAX`. So:
     *
     * 1. The state is stamped [CLEARING], and the old rows are deleted in slices. While it says so,
     *    the events above change nothing: whatever they would have done, the scans in step 2 run
     *    after it and see.
     * 2. The labels are read and the state stamped [BUILDING] in one transaction; the messages are
     *    scanned (two fields each), and each slice of threads is rebuilt from the store in one
     *    transaction. Events are kept from here on: they and the slices both rebuild a thread from
     *    the store, so either order ends the same.
     * 3. The generation is stamped.
     *
     * A process killed part way leaves the state behind the generation, so the next start builds
     * again. Public through [rebuildMailThreadIndex] for tests.
     *
     * ⚠⚠ **Single-flight across processes.** The build claims the state with a run id and a lease
     * ([LEASE_MS]); every slice re-checks the claim and renews it, and the final stamp is written
     * only by the run that holds it. A process that finds another's live lease leaves the build to
     * it; one that finds an expired lease (its builder killed) takes it over, and the old builder,
     * if it was only suspended, stops at its next slice. [force] takes it over regardless.
     */
    fun deriveIfStale(force: Boolean = false): Long? {
        val run = Uuid.random().toString()
        // null: built here, or already built. Else the lease another run holds, which this one left it to.
        var leftToUntil: Long? = null
        val claimed = database.transaction {
            val state = readState()
            when {
                // ⚠ Rewritten unchanged, not left alone: a state saved before the mailbox read it
                // (MR-1) is in no relation, and the mailbox would wait on it for ever (§10.3).
                !force && state != null && state.generation == MailThreadIndex.GENERATION -> false.also { writeState(state) }
                !force && state != null && state.run.isNotEmpty() && state.leaseUntilMs > nowMs() -> false.also {
                    writeState(state)
                    leftToUntil = state.leaseUntilMs
                }
                else -> {
                    writeState(IndexState(CLEARING, emptySet(), emptySet(), run, nowMs() + LEASE_MS, emptySet()))
                    true
                }
            }
        }
        if (!claimed) return leftToUntil
        try {
            build(run)
        } catch (_: Superseded) {
            // Another process took the build over; it finishes it, and is checked on like any other.
            return readState()?.takeIf { it.generation != MailThreadIndex.GENERATION }?.leaseUntilMs
        }
        return null
    }

    /** Thrown inside a build's transaction when another run holds the claim: nothing of it is written. */
    private class Superseded : RuntimeException()

    /** The state, if [run] still holds the build, its lease renewed; else [Superseded]. ⚠ In a transaction. */
    private fun claimedBy(run: String): IndexState {
        val leaseUntilMs = nowMs() + LEASE_MS
        val state = readState()?.takeIf { it.run == run } ?: throw Superseded()
        return state.copy(leaseUntilMs = leaseUntilMs).also(::writeState)
    }

    private fun build(run: String) {
        clear(run, legacyListingsRef, MailListing.ID, MailListing.Field.KEY)
        // ⚠ The views stay: a page open on one keeps its row and its array (§11.1).
        database.getArrayData(viewsRef, VIEW_PROJECTION)?.mapNotNull { row ->
            val kind = stringOf(row, MailView.Field.VIEW_KIND) ?: return@mapNotNull null
            val viewId = stringOf(row, MailView.Field.VIEW_ID) ?: return@mapNotNull null
            kind to viewId
        }?.toList().orEmpty().forEach { (kind, viewId) -> clear(run, viewListings(kind, viewId), MailListing.ID, MailListing.Field.KEY) }
        clear(run, totalsRef, MailViewTotals.ID, MailViewTotals.Field.KEY)
        clear(run, digestsRef, MailThreadDigest.ID, MailThreadDigest.Field.THREAD_ID)

        // ⚠ The labels are read in the transaction that starts keeping events: a label saved before
        // it is in the scan, one saved after it reaches [labelExists]. The queue starts empty: the
        // scan covers every label that changed before it.
        database.transaction {
            val claim = claimedBy(run)
            val folders = LinkedHashSet<String>()
            val labels = LinkedHashSet<String>()
            database.getArrayData(labelsRef, LABEL_PROJECTION)?.forEach { row ->
                val labelId = stringOf(row, MailLabel.Field.LABEL_ID) ?: return@forEach
                when (stringOf(row, MailLabel.Field.KIND)) {
                    MailLabel.Kind.FOLDER -> folders += labelId
                    MailLabel.Kind.LABEL -> labels += labelId
                }
            }
            writeState(claim.copy(generation = BUILDING, userFolders = folders, labels = labels, pending = emptySet()))
            ensureViews(
                MailFolder.ALL.map { MailThreadIndex.ViewKind.FOLDER to it } +
                    folders.map { MailThreadIndex.ViewKind.FOLDER to it } +
                    (labels + MailLabel.SYSTEM).map { MailThreadIndex.ViewKind.LABEL to it },
            )
        }
        val threads = LinkedHashMap<String, MutableSet<String>>()
        database.getArrayData(messagesRef, MESSAGE_KEY_PROJECTION)?.forEach { row ->
            val messageId = stringOf(row, MailMessage.Field.MESSAGE_ID) ?: return@forEach
            val threadId = stringOf(row, MailMessage.Field.THREAD_ID) ?: return@forEach
            threads.getOrPut(threadId) { LinkedHashSet() } += messageId
        }
        threads.entries.chunked(THREADS_PER_SLICE).forEach { slice ->
            database.transaction {
                val state = claimedBy(run)
                val writes = Writes()
                slice.forEach { (threadId, ids) -> refreshThread(threadId, ids, state, writes) }
                writes.flush()
            }
        }
        database.transaction {
            writeState(claimedBy(run).copy(generation = MailThreadIndex.GENERATION, run = "", leaseUntilMs = 0L))
        }
    }

    /**
     * Deletes every row of [ref], [ROWS_PER_SLICE] to a transaction, each while [run] holds the
     * build. ⚠ The ids are read once, outside a transaction: while the state says [CLEARING] no
     * event and no other process writes the index, so nothing lands between the read and the deletes.
     */
    private fun clear(run: String, ref: ArrayDatabaseReference, type: String, keyField: String) {
        val ids = database.getArrayData(ref, Projection(keepFields = setOf(keyField), skipUnprojectedComposites = true))
            ?.mapNotNull { row -> stringOf(row, keyField)?.let { idOf(type, it) } }?.toList().orEmpty()
        ids.chunked(ROWS_PER_SLICE).forEach { slice ->
            database.transaction {
                claimedBy(run)
                database.removeAllFromArray(ref, slice)
                slice.forEach { database.deleteData(it) }
            }
        }
    }

    // ── one thread ───────────────────────────────────────────────────────────

    /**
     * Rebuilds [threadId]'s digest and listings, re-reading the messages in [reread] from the store
     * and keeping the digest's copy of every other one. ⚠ Inside the caller's transaction.
     */
    private fun refreshThread(threadId: String, reread: Set<String>, state: IndexState, writes: Writes) {
        val known = state.labels + MailLabel.SYSTEM
        val old = readDigest(threadId)
        val messages = LinkedHashMap<String, MailIndexMessage>()
        old?.messages?.forEach { messages[it.messageId] = it }
        reread.forEach { messageId ->
            val message = readMessage(messageId)
            if (message == null || message.threadId != threadId) {
                messages.remove(messageId)
            } else {
                messages[messageId] = message.copy(labels = known.filterTo(LinkedHashSet()) { isApplied(messageId, it) })
            }
        }
        // A label that no longer exists is dropped here, so the digest holds exactly what a rebuild would.
        val digest = messages.values
            .map { it.copy(labels = it.labels.filterTo(LinkedHashSet()) { label -> label in known }) }
            .sortedWith(compareBy<MailIndexMessage> { it.atEpochMs }.thenBy { it.messageId })

        val rows = listingsOf(digest, state)
        val refs = rows.map { (kind, viewId, row) -> MailListingRef(kind, viewId, row.key, row.unreadHere.toLong()) }
        val oldRefs = old?.listings.orEmpty()
        val oldKeys = oldRefs.mapTo(HashSet()) { it.key }
        val newKeys = refs.mapTo(HashSet()) { it.key }

        rows.forEach { (kind, viewId, row) ->
            val listing = MailListing.create(sessionContext.context, kind, viewId, row)
            if (MailListing.keyOf(kind, viewId, row.key) in oldKeys) {
                // ⚠ A row whose bytes did not change notifies nobody: a read flag elsewhere in the
                // mailbox must not reload a page this row is on.
                if (database.saveDataReportingChange(listing)) database.notifyArrayMemberUpdated(viewListings(kind, viewId), listing)
            } else {
                writes.listingAdds.getOrPut(kind to viewId) { ArrayList() } += listing
            }
        }
        oldRefs.filter { it.key !in newKeys }.forEach {
            writes.listingRemoves.getOrPut(it.viewKind to it.viewId) { ArrayList() } += idOf(MailListing.ID, it.key)
        }
        oldRefs.forEach { writes.totals(it.viewKind, it.viewId, -it.unreadHere, -1) }
        refs.forEach { writes.totals(it.viewKind, it.viewId, it.unreadHere, +1) }

        val digestId = idOf(MailThreadDigest.ID, threadId)
        when {
            digest.isEmpty() -> if (old != null) writes.digestRemoves += digestId
            old == null -> writes.digestAdds += MailThreadDigest.create(sessionContext.context, threadId, digest, refs)
            else -> database.saveData(MailThreadDigest.create(sessionContext.context, threadId, digest, refs))
        }
    }

    /** Every listing [digest] gives its thread, folder views first, as the rules build them. */
    private fun listingsOf(digest: List<MailIndexMessage>, state: IndexState): List<Triple<String, String, MailThreadRow<MailParty, MailIndexMessage>>> {
        val known = state.labels + MailLabel.SYSTEM
        val listed = digest.map { it.listedIn(state.userFolders, known) }
        val folderRows = listed.map { it.folder }.distinct().flatMap { folder ->
            MailThreadRules.folderRows<MailParty, MailIndexMessage>(listed, folder)
                .map { Triple(MailThreadIndex.ViewKind.FOLDER, folder, it) }
        }
        val labelRows = listed.filter { it.folder !in MailThreadRules.OUTSIDE_LABEL_VIEWS }
            .flatMap { it.labels }.distinct()
            .flatMap { label ->
                MailThreadRules.labelRows<MailParty, MailIndexMessage>(listed, label)
                    .map { Triple(MailThreadIndex.ViewKind.LABEL, label, it) }
            }
        return folderRows + labelRows
    }

    /**
     * [MailListing]s of one view live in that view's own array: `EntityFieldDataId(view, LISTINGS)`,
     * as a folder's files do (§11.1). ⚠ A page watches exactly this array, so writing a listing
     * anywhere else would reload no page and leave the open one stale.
     */
    private fun viewListings(kind: String, viewId: String) = ArrayDatabaseReference(
        arrayId = DataId.EntityFieldDataId.create(
            context = sessionContext.context,
            type = TList.ID,
            parentEntity = idOf(MailView.ID, MailViewTotals.keyOf(kind, viewId)),
            fieldRef = MailView.Field.LISTINGS,
        ),
        isEntity = false,
        elementSchemaId = MailListing.ID,
    )

    /**
     * Makes the [MailView] row of each view that has none. ⚠⚠ Never rewrites one that exists: a page
     * reaches its listings through `views`, and a write to it would reload every open page (§11.1).
     * ⚠ In a transaction.
     */
    private fun ensureViews(views: Collection<Pair<String, String>>) {
        val missing = views.distinct().filter { (kind, viewId) -> database.getData(idOf(MailView.ID, MailViewTotals.keyOf(kind, viewId))) == null }
        if (missing.isEmpty()) return
        database.addAllToArray(viewsRef, missing.map { (kind, viewId) -> MailView.create(sessionContext.context, kind, viewId) })
    }

    /**
     * What one transaction adds to and removes from the index's relations, applied once at its end:
     * one array rewrite per array however many threads a slice rebuilt, and the totals each read
     * and written once.
     */
    private inner class Writes {
        val listingAdds = LinkedHashMap<Pair<String, String>, MutableList<Data>>()
        val listingRemoves = LinkedHashMap<Pair<String, String>, MutableList<DataId>>()
        val digestAdds = ArrayList<Data>()
        val digestRemoves = ArrayList<DataId>()
        private val totals = LinkedHashMap<Pair<String, String>, LongArray>()

        fun totals(viewKind: String, viewId: String, unread: Long, rows: Long) {
            val delta = totals.getOrPut(viewKind to viewId) { LongArray(2) }
            delta[0] += unread
            delta[1] += rows
        }

        fun flush() {
            listingRemoves.forEach { (view, ids) -> remove(viewListings(view.first, view.second), ids) }
            ensureViews(listingAdds.keys)
            listingAdds.forEach { (view, rows) -> database.addAllToArray(viewListings(view.first, view.second), rows) }
            remove(digestsRef, digestRemoves)
            if (digestAdds.isNotEmpty()) database.addAllToArray(digestsRef, digestAdds)

            val totalsAdds = ArrayList<Data>()
            val totalsRemoves = ArrayList<DataId>()
            totals.forEach { (view, delta) ->
                if (delta[0] == 0L && delta[1] == 0L) return@forEach
                val (viewKind, viewId) = view
                val id = idOf(MailViewTotals.ID, MailViewTotals.keyOf(viewKind, viewId))
                val stored = database.getData(id) as? Composite
                val unread = (stored?.let { longOf(it, MailViewTotals.Field.UNREAD) } ?: 0L) + delta[0]
                val rows = (stored?.let { longOf(it, MailViewTotals.Field.ROWS) } ?: 0L) + delta[1]
                when {
                    // ⚠⚠ A view with no rows has no totals row: the sidebar would list it forever.
                    rows <= 0L -> if (stored != null) totalsRemoves += id
                    stored == null -> totalsAdds += MailViewTotals.create(sessionContext.context, viewKind, viewId, unread, rows)
                    else -> {
                        val row = MailViewTotals.create(sessionContext.context, viewKind, viewId, unread, rows)
                        if (database.saveDataReportingChange(row)) database.notifyArrayMemberUpdated(totalsRef, row)
                    }
                }
            }
            remove(totalsRef, totalsRemoves)
            if (totalsAdds.isNotEmpty()) database.addAllToArray(totalsRef, totalsAdds)
        }

        private fun remove(ref: ArrayDatabaseReference, ids: List<DataId>) {
            if (ids.isEmpty()) return
            database.removeAllFromArray(ref, ids)
            ids.forEach { database.deleteData(it) }
        }
    }

    // ── reads ────────────────────────────────────────────────────────────────

    /** The stored message's listing fields, its labels empty; `null` when there is none. */
    private fun readMessage(messageId: String): MailIndexMessage? {
        val row = database.getData(idOf(MailMessage.ID, messageId), projection = MESSAGE_PROJECTION) ?: return null
        val threadId = stringOf(row, MailMessage.Field.THREAD_ID) ?: return null
        val own = stringOf(row, MailMessage.Field.ORIGIN) == MailOrigin.OWN
        val sent = longOf(row, MailMessage.Field.SENT_AT_EPOCH_MS) ?: 0L
        val received = longOf(row, MailMessage.Field.RECEIVED_AT_EPOCH_MS) ?: 0L
        return MailIndexMessage(
            messageId = messageId,
            threadId = threadId,
            own = own,
            draft = own && sent <= 0L,
            parties = MailParty.decode(stringOf(row, MailMessage.Field.PARTIES).orEmpty()),
            subject = stringOf(row, MailMessage.Field.SUBJECT).orEmpty(),
            preview = stringOf(row, MailMessage.Field.PREVIEW).orEmpty(),
            // `MailLabelEntry.listingDateOf`, the date every listing sorts by.
            atEpochMs = when {
                !own -> received.takeIf { it > 0L } ?: sent
                sent > 0L -> sent
                else -> longOf(row, MailMessage.Field.EDITED_AT_EPOCH_MS) ?: 0L
            },
            folder = stringOf(row, MailMessage.Field.FOLDER).orEmpty(),
            read = booleanOf(row, MailMessage.Field.READ) ?: false,
            attachmentCount = (longOf(row, MailMessage.Field.ATTACHMENT_COUNT) ?: 0L).toInt(),
            labels = emptySet(),
        )
    }

    private fun isApplied(messageId: String, labelId: String): Boolean =
        database.getData(idOf(MailLabelEntry.ID, MailLabelEntry.keyOf(messageId, labelId)))
            ?.let { booleanOf(it, MailLabelEntry.Field.APPLIED) } == true

    private class Digest(val threadId: String, val messages: List<MailIndexMessage>, val listings: List<MailListingRef>)

    private fun readDigest(threadId: String): Digest? = database.getData(idOf(MailThreadDigest.ID, threadId))?.let(::decodeDigest)

    private fun decodeDigest(row: Data): Digest? {
        val threadId = stringOf(row, MailThreadDigest.Field.THREAD_ID) ?: return null
        return Digest(
            threadId = threadId,
            messages = MailIndexCodec.decode(stringOf(row, MailThreadDigest.Field.MESSAGES).orEmpty())
                .mapNotNull { MailIndexMessage.decode(threadId, it) },
            listings = MailIndexCodec.decode(stringOf(row, MailThreadDigest.Field.LISTINGS).orEmpty())
                .mapNotNull(MailListingRef::decode),
        )
    }

    private data class IndexState(
        val generation: Long,
        val userFolders: Set<String>,
        val labels: Set<String>,
        /** The build under way; empty when none is. */
        val run: String = "",
        val leaseUntilMs: Long = 0L,
        /** Queued label changes, one [pendingToken] each. */
        val pending: Set<String> = emptySet(),
    ) {
        /** Whether events are kept: not before the index exists, and not while it is being cleared. */
        val building: Boolean get() = generation != CLEARING
    }

    private fun readState(): IndexState? {
        val row = database.getData(idOf(MailThreadIndexState.ID, MailThreadIndexState.SINGLETON_KEY)) ?: return null
        return IndexState(
            generation = longOf(row, MailThreadIndexState.Field.GENERATION) ?: return null,
            userFolders = MailIndexCodec.decode(stringOf(row, MailThreadIndexState.Field.USER_FOLDERS).orEmpty()).toSet(),
            labels = MailIndexCodec.decode(stringOf(row, MailThreadIndexState.Field.LABELS).orEmpty()).toSet(),
            run = stringOf(row, MailThreadIndexState.Field.BUILD_RUN).orEmpty(),
            leaseUntilMs = longOf(row, MailThreadIndexState.Field.LEASE_UNTIL_EPOCH_MS) ?: 0L,
            pending = MailIndexCodec.decode(stringOf(row, MailThreadIndexState.Field.PENDING_LABELS).orEmpty()).toSet(),
        )
    }

    /**
     * Saves the state and keeps it the one member of `threadIndexState`, the relation the mailbox
     * reads to tell a build under way from an empty folder (§10.3).
     *
     * ⚠ Remove-then-add, as `writePreviewBackfillStatus` does: `addToArray` appends a member, so
     * adding a row already listed would list it twice. ⚠ A state an MR-1 maintainer saved is in no
     * relation; [deriveIfStale] rewrites it on start, so a store built then is listed too.
     */
    private fun writeState(state: IndexState) {
        val row = MailThreadIndexState.create(
            sessionContext.context, state.generation, state.userFolders, state.labels,
            buildRun = state.run, leaseUntilEpochMs = state.leaseUntilMs, pendingLabels = state.pending,
        )
        database.removeFromArray(stateRef, idOf(MailThreadIndexState.ID, MailThreadIndexState.SINGLETON_KEY))
        database.addToArray(stateRef, row)
    }

    /** `labelId|token`: a label id never holds `|` (`MailLabel.isValidId`). */
    private fun pendingToken(labelId: String): String = "$labelId|${Uuid.random()}"

    private fun labelOfToken(token: String): String = token.substringBeforeLast('|')

    private fun idOf(type: String, key: String): DataId.StringDataId =
        DataId.StringDataId.create(context = sessionContext.context, type = type, keyValue = key)

    private fun Data.isOf(typeId: String): Boolean {
        val id = (this as? Entity<*>)?.type?.get() ?: this.id
        val schema = sessionContext.schemaProvider.getSchema(id) as? CompositeSchema ?: return false
        return schema.isSubtypeOf(typeId)
    }

    private companion object {
        /** The state while the old rows are deleted: events change nothing. */
        const val CLEARING = -1L

        /** The state while the threads are rebuilt: events are kept. */
        const val BUILDING = 0L

        /** Threads rebuilt per transaction while deriving. A thread is a few point reads per message. */
        const val THREADS_PER_SLICE = 200

        /** `MailService.Relations.LISTINGS` before §11: what an older store may still hold. */
        const val LEGACY_LISTINGS_RELATION = "${MailService.ID}/listings"

        /** Rows deleted per transaction while clearing. */
        const val ROWS_PER_SLICE = 500

        /**
         * How long a build's claim lasts without a slice renewing it. Far beyond one slice, so a
         * live builder never loses it; short enough that a killed one's is taken over on a later
         * start the same day.
         */
        const val LEASE_MS = 60_000L

        /** How long after a lease runs out it is checked on: past the edge, so a renewal racing it is seen. */
        const val LEASE_RECHECK_SLACK_MS = 1_000L

        val MESSAGE_PROJECTION = Projection(
            keepFields = setOf(
                MailMessage.Field.MESSAGE_ID, MailMessage.Field.THREAD_ID, MailMessage.Field.ORIGIN, MailMessage.Field.PARTIES,
                MailMessage.Field.SUBJECT, MailMessage.Field.PREVIEW, MailMessage.Field.ATTACHMENT_COUNT,
                MailMessage.Field.EDITED_AT_EPOCH_MS, MailMessage.Field.SENT_AT_EPOCH_MS, MailMessage.Field.RECEIVED_AT_EPOCH_MS,
                MailMessage.Field.FOLDER, MailMessage.Field.READ,
            ),
            skipUnprojectedComposites = true,
        )
        val MESSAGE_KEY_PROJECTION = Projection(
            keepFields = setOf(MailMessage.Field.MESSAGE_ID, MailMessage.Field.THREAD_ID),
            skipUnprojectedComposites = true,
        )
        val VIEW_PROJECTION = Projection(
            keepFields = setOf(MailView.Field.VIEW_KIND, MailView.Field.VIEW_ID),
            skipUnprojectedComposites = true,
        )
        val LABEL_PROJECTION = Projection(
            keepFields = setOf(MailLabel.Field.LABEL_ID, MailLabel.Field.KIND),
            skipUnprojectedComposites = true,
        )
        val ENTRY_PROJECTION = Projection(
            keepFields = setOf(MailLabelEntry.Field.MESSAGE_ID, MailLabelEntry.Field.LABEL_ID, MailLabelEntry.Field.APPLIED),
            skipUnprojectedComposites = true,
        )

        fun stringOf(data: Data, field: String): String? = when (data) {
            is Entity<*> -> runCatching { data.optionalFieldValue<TString>(field)?.get() }.getOrNull()
            is Composite -> runCatching { data.getField<TString>(field).get() }.getOrNull()
            else -> null
        }

        fun longOf(data: Data, field: String): Long? = when (data) {
            is Entity<*> -> runCatching { data.optionalFieldValue<TInteger>(field)?.get() }.getOrNull()
            is Composite -> runCatching { data.getField<TInteger>(field).get() }.getOrNull()
            else -> null
        }

        fun booleanOf(data: Data, field: String): Boolean? = when (data) {
            is Entity<*> -> runCatching { data.optionalFieldValue<TBoolean>(field)?.get() }.getOrNull()
            is Composite -> runCatching { data.getField<TBoolean>(field).get() }.getOrNull()
            else -> null
        }
    }
}

/**
 * Rebuilds the thread index from the stored mail, whatever its generation: what a proxy start does
 * when it is missing or stale (`MailThreadIndexMaintainer.deriveIfStale`). Public for tests.
 */
fun SessionContext.rebuildMailThreadIndex() {
    MailThreadIndexMaintainer(proxy.caller).deriveIfStale(force = true)
}
