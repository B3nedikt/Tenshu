package app.tenshu.sdk.internal

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.inference.InferenceCapability
import org.tenshu.inference.proxy.DocumentIndexer
import org.tenshu.inference.proxy.DocumentPassResult
import org.tenshu.inference.proxy.DocumentPassReadiness
import org.tenshu.inference.proxy.DocumentWalk
import org.tenshu.inference.proxy.IndexableDocument
import org.tenshu.inference.proxy.SyncedText
import org.tenshu.inference.proxy.TextIndex
import org.tenshu.inference.proxy.hasInferenceConsent

/** What the browser's document index is doing, for the line under Drive's search (CS6-D4). */
internal data class WebDocumentLoadStatus(
    /** A load is running now. */
    val loading: Boolean = false,
    /** Documents the current (or last) load set out to read. */
    val total: Int = 0,
    /** Of [total], those the load has been through. */
    val done: Int = 0,
    /** Published text that could not be fetched now (offline); the next load asks again. */
    val awaiting: Int = 0,
    /** The last load reached the end of a complete walk. */
    val completed: Boolean = false,
    /** The last load failed part-way: the index holds less than it should (CS6-D4's line says so). */
    val failed: Boolean = false,
)

/**
 * The browser's document index, built in memory from the text other devices published
 * (`drive-content-search.md` §27, CS6-D1, CS6-D2).
 *
 * ⚠⚠ **The native pass, not a second one.** Every rule about synced text lives in [DocumentIndexer]
 * (CS3-D5's cases, the consent gate per document, the withdrawal, the two-proof reconcile, the
 * generation guard); the web hands it the walk Control would, with the browser's readers
 * ([WebDocumentReading]): a marked document is indexed from its published text, and since CS-6b a
 * plain-text or Office file whose bytes this browser holds, with no usable published text, is read
 * here and published, by the same code that publishes on every device.
 *
 * ⚠⚠ **What this adds is only how the requests are paid** (§27.2: requests are the cost, not
 * bytes). The indexer reads one document at a time; a browser on a cold cache would pay a round trip
 * or two per document in series. So each batch's slots are fetched first, [concurrency] at a time,
 * into the sealed cache ([SealedTextFileDatabase]); the indexer's own read then finds them local.
 * Each batch is indexed as soon as it lands, so a search answers from what is in so far (CS6-D4).
 *
 * ⚠ **On demand, never on a timer.** A tab runs no background work (`NoBackgroundWorkInATabTest`):
 * a load starts when Drive or Mia asks the index something ([ensureFresh]) and at most once per
 * [freshForMs]; nothing is installed at boot.
 */
internal class WebDocumentLoader(
    private val indexer: DocumentIndexer,
    private val index: TextIndex,
    private val syncedText: SyncedText,
    private val deviceId: () -> String,
    /**
     * Every live, untrashed document: those a reader here takes, and those carrying one of the given
     * (marked) contents, as a walk the indexer accepts ([WebDocumentReading.walk]).
     */
    private val walk: suspend (SessionContext, Set<String>) -> DocumentWalk,
    /** The file at a path as one document to read here, or `null` when no reader takes it (CS-6b). */
    private val one: suspend (SessionContext, String) -> IndexableDocument? = { _, _ -> null },
    /** Fetches [IndexableDocument]'s published text into the cache. ⚠ Never throws (cancellation aside). */
    private val prefetch: suspend (SessionContext, IndexableDocument, kinds: List<String>) -> Unit,
    private val scope: CoroutineScope,
    private val nowMs: () -> Long,
    /** Fetches in flight at once: the content plane's own chunk concurrency (`mapChunksBounded`, N=4). */
    private val concurrency: Int = CONCURRENCY,
    /** Documents indexed per pass while loading. ⚠ Each pass reads the mark relation once. */
    private val batch: Int = BATCH,
    private val freshForMs: Long = FRESH_FOR_MS,
) {
    private val _status = MutableStateFlow(WebDocumentLoadStatus())
    val status: StateFlow<WebDocumentLoadStatus> = _status

    private var job: Job? = null
    private var finishedAtMs: Long? = null

    /** Whether a load is running now. */
    val running: Boolean get() = job?.isActive == true

    /**
     * Starts a load unless one is running or the last one finished less than [freshForMs] ago.
     * ⚠ Returns at once: the caller answers from what is indexed so far.
     *
     * ⚠⚠ [force] (a switch moved) **cancels a running load** and starts another once it has stopped:
     * an off must clear the index and the cache now, never after a load that began under the yes
     * (`DocumentSearchWebTest`). The new load's first step is the indexer's readiness, which is what
     * clears. ⚠⚠ It cancels running upload reads too, and waits for them: a read past its consent
     * check must not publish after an off (`DocumentPublishWebTest`).
     */
    fun ensureFresh(sessionContext: SessionContext, force: Boolean = false) {
        val previous = job
        val stopping = if (force) uploads.toList().onEach { it.cancel() } else emptyList()
        if (!force) {
            if (previous?.isActive == true) return
            val finished = finishedAtMs
            if (finished != null && nowMs() - finished < freshForMs) return
        }
        lateinit var launched: Job
        launched = scope.launch {
            previous?.cancelAndJoin()
            stopping.forEach { it.join() }
            try {
                load(sessionContext)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Throwable) {
                // ⚠ Never out of the scope: the next ask starts another load. Said, not swallowed:
                // an index that failed to load must not read as "nothing matched".
                println("WebDocumentLoader -> the load failed: $failure")
                _status.value = _status.value.copy(loading = false, failed = true)
            } finally {
                // ⚠ Only the current load stamps: a cancelled one must not make the next wait.
                if (job === launched) finishedAtMs = nowMs()
            }
        }
        job = launched
    }

    /** Upload-time reads still running ([readUploaded]). */
    private val uploads = HashSet<Job>()

    /** Whether an upload-time read is running now. */
    val readingUploads: Boolean get() = uploads.isNotEmpty()

    /**
     * Reads the file just uploaded to [path], while its bytes are certainly here, and publishes its
     * text (`drive-content-search.md` §27.7, CS6-D14). ⚠ Returns at once; the upload never waits for it.
     *
     * ⚠⚠ The native pass over a one-document partial walk: consent per document, the mark first (a
     * content another device already published is indexed from that text, never read), blob then
     * mark, and no reconcile (a partial walk forgets nothing). ⚠ The indexer's lock orders it with a
     * running load, and the generation guard with a realm wipe; [reset] cancels it.
     */
    fun readUploaded(sessionContext: SessionContext, path: String) {
        lateinit var launched: Job
        launched = scope.launch {
            try {
                readOne(sessionContext, path)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Throwable) {
                // ⚠ Never out of the scope: a later search's load reads the file again.
                println("WebDocumentLoader -> the upload was not read: $failure")
            } finally {
                uploads -= launched
            }
        }
        if (launched.isActive) uploads += launched
    }

    /** [readUploaded]'s body, in the caller's coroutine: what a test awaits. */
    suspend fun readOne(sessionContext: SessionContext, path: String): DocumentPassResult? {
        // ⚠ The indexer's own gate first: no consent, nothing read (and an explicit off clears here).
        if (indexer.readiness(sessionContext) != DocumentPassReadiness.READY) return null
        val document = one(sessionContext, path) ?: return null
        val result = indexer.index(sessionContext, DocumentWalk.partial(listOf(document)))
        println("WebDocumentLoader -> upload read: ${result.summaryLine()}")
        return result
    }

    /** Stops any load and forgets when the last one ran: a realm wipe, or a test. */
    fun reset() {
        uploads.toList().forEach { it.cancel() }
        uploads.clear()
        job?.cancel()
        job = null
        finishedAtMs = null
        _status.value = WebDocumentLoadStatus()
    }

    /** One load, in the caller's coroutine: what [ensureFresh] runs, and what a test awaits. */
    suspend fun load(sessionContext: SessionContext) {
        // ⚠ The indexer's own gate, which also clears the index and the cache on an explicit off.
        val ready = indexer.readiness(sessionContext) == DocumentPassReadiness.READY
        if (!ready && !indexer.owesWithdrawal(sessionContext)) {
            _status.value = WebDocumentLoadStatus()
            return
        }
        val marked = syncedText.contentsToWalk(sessionContext, deviceId())
        val whole = walk(sessionContext, marked)
        if (!ready) {
            // A realm-wide off this browser can help withdraw (CS3-D6): one pass, nothing indexed.
            indexer.index(sessionContext, whole)
            _status.value = WebDocumentLoadStatus()
            return
        }
        val session = syncedText.session(sessionContext)
        val layer = session.markedContentIds(SyncedText.KIND_LAYER)
        val markedOcr = session.markedContentIds(SyncedText.KIND_OCR)
        val documents = whole.documents
        _status.value = WebDocumentLoadStatus(loading = true, total = documents.size)
        var done = 0
        var awaiting = 0
        for ((n, chunk) in documents.chunked(batch.coerceAtLeast(1)).withIndex()) {
            // ⚠⚠ Consent per batch, not per load: a switch can go off while one runs. The readiness
            // is the indexer's own, so an off found here also clears (and a scans off drops OCR).
            if (n > 0 && indexer.readiness(sessionContext) != DocumentPassReadiness.READY) {
                _status.value = _status.value.copy(loading = false)
                return
            }
            val ocr = if (sessionContext.hasInferenceConsent(InferenceCapability.TEXT_IN_IMAGES, deviceId())) markedOcr else emptySet()
            fetchAll(sessionContext, chunk, layer, ocr)
            val result = indexer.index(sessionContext, DocumentWalk.partial(chunk))
            done += chunk.size
            awaiting += result.awaitingText
            _status.value = _status.value.copy(done = done, awaiting = awaiting)
            // ⚠ Consent went, the pass paused, or a realm reset moved the generation: stop here.
            if (result.skippedNoConsent > 0 || result.paused || result.indexLost) {
                _status.value = _status.value.copy(loading = false)
                return
            }
        }
        // ⚠⚠ The whole walk once more: every document read above is current now, so this reads
        // nothing new, and it is the pass that may reconcile and mark the index complete (§17).
        val last = indexer.index(sessionContext, whole)
        _status.value = WebDocumentLoadStatus(
            loading = false,
            total = documents.size,
            done = documents.size,
            awaiting = last.awaitingText,
            completed = last.completed,
        )
    }

    /** The batch's slots not yet in this session's index, [concurrency] at a time. */
    private suspend fun fetchAll(sessionContext: SessionContext, chunk: List<IndexableDocument>, layer: Set<String>, ocr: Set<String>) {
        prefetchBounded(chunk, concurrency) { document ->
            val contentId = document.contentId?.takeIf { it.isNotEmpty() } ?: return@prefetchBounded null
            // ⚠ Already indexed this session (a later load): nothing to fetch.
            if (index.stampOf(contentId) != null) return@prefetchBounded null
            val kinds = buildList {
                if (contentId in ocr) add(SyncedText.KIND_OCR)
                if (contentId in layer) add(SyncedText.KIND_LAYER)
            }
            if (kinds.isEmpty()) null else suspend { prefetch(sessionContext, document, kinds) }
        }
    }

    companion object {
        const val CONCURRENCY = 4
        const val BATCH = 200
        const val FRESH_FOR_MS = 60_000L
    }
}

/**
 * Runs the fetch [plan] gives each of [documents] (`null` = nothing to fetch), at most [concurrency]
 * at once, and returns when all are done. ⚠ The bound is the point: `WebDocumentLoaderTest` pins it.
 */
internal suspend fun prefetchBounded(
    documents: List<IndexableDocument>,
    concurrency: Int,
    plan: suspend (IndexableDocument) -> (suspend () -> Unit)?,
) {
    val gate = Semaphore(concurrency.coerceAtLeast(1))
    coroutineScope {
        documents.mapNotNull { document ->
            val fetch = plan(document) ?: return@mapNotNull null
            async { gate.withPermit { fetch() } }
        }.awaitAll()
    }
}
