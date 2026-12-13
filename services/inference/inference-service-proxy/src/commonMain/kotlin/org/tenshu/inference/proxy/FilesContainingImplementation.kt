package org.tenshu.inference.proxy

import org.tenshu.core.Data
import org.tenshu.core.TString
import org.tenshu.core.TenshuException
import org.tenshu.core.collection.list.SimpleTList
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.get
import org.tenshu.core.number.TInteger
import org.tenshu.inference.ContentSearchUnavailable
import org.tenshu.inference.FileTextMatch
import org.tenshu.inference.FilesContaining
import org.tenshu.inference.InferenceCapability

/**
 * What `filesContaining` reads: the index, and the realm's own answer about each result
 * (`drive-content-search.md` CS-1) — [FaceGroupingComponents]'s shape, with one difference.
 *
 * ⚠⚠ **[liveDocuments] is required, not nullable.** The image stores accept a missing read filter
 * and then rank a deleted photograph's vector until the next pass. A text result quotes the
 * document, so without the filter a deleted or overwritten file's words would be shown for as long
 * as no pass ran. A graph that cannot supply the predicate has no content search.
 *
 * ⚠⚠ [index] MUST be the instance the [DocumentIndexer] writes, for the reason `embeddings` gives
 * on the factory: two would give a search that finds nothing beside a pass that reports success.
 */
class ContentSearchComponents(
    val index: TextIndex,
    val liveDocuments: LiveDocuments,
)

/**
 * [FilesContaining] — find the query's terms in this device's text index, rank, and return the
 * live files that carry the matching content with a capped snippet each.
 *
 * ⚠⚠ Every refusal throws [ContentSearchUnavailable]; none returns an empty list. An empty list is
 * returned for exactly two things: a query that asks for nothing, and a query nothing matched.
 */
internal class FilesContainingImplementation(
    /** `null` on a platform with no index: every call then answers `NO_INDEX`. */
    private val components: ContentSearchComponents?,
    private val deviceId: String,
    /** As `photosLike`'s: whether the stores may be read now. `null` asks nothing. */
    private val storeGate: (suspend () -> Boolean)? = null,
) : AsyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?
    ): T {
        val text = params?.get(FilesContaining.Params.TEXT)?.let { (it as TString).get() }.orEmpty()
        val asked = params?.get(FilesContaining.Params.LIMIT)?.let { (it as TInteger).get() } ?: 0L

        // ⚠ An empty query or a non-positive cap is a caller asking for nothing, not a device that
        // cannot search — it returns nothing without claiming unavailability.
        val terms = queryTerms(text, FilesContaining.MAX_QUERY_CHARS)
        if (asked <= 0L || terms.isEmpty()) return SimpleTList(emptyList<Data>()) as T
        val limit = asked.coerceAtMost(FilesContaining.MAX_RESULTS.toLong()).toInt()

        // ⚠ The platform is asked about FIRST, as `photosLike` asks about the backend first: the
        // consent sentence names a switch, and on a device that will never have an index it would
        // send the user to turn on something that changes nothing. Nothing consent governs has
        // happened yet — no index was opened and no text read.
        val components = components ?: unavailable(
            sessionContext,
            ContentSearchUnavailable.Reasons.NO_INDEX,
            "This device has no full-text index.",
        )
        val index = components.index

        if (!sessionContext.hasInferenceConsent(CAPABILITY, deviceId)) {
            // ⚠⚠ An explicit withdrawal deletes the index here too — the other place it would be
            // USED (`DocumentIndexer` is the first). Without this the words of every document
            // stay on disk until a pass runs, on a device whose owner switched the feature off.
            if (sessionContext.inferenceConsentWithdrawn(CAPABILITY, deviceId)) {
                // ⚠ A wipe that fails must not turn "switched off" into a generic failure: the
                // answer is still NO_CONSENT, and the next call or pass tries the wipe again.
                try {
                    index.clear()
                } catch (failure: TextIndexOutOfStep) {
                    println("filesContaining -> the withdrawn index could not be deleted: ${failure.message}")
                }
            }
            unavailable(
                sessionContext,
                ContentSearchUnavailable.Reasons.NO_CONSENT,
                "Searching inside documents is switched off for this realm or this device.",
            )
        }
        if (storeGate != null && !storeGate.invoke()) {
            unavailable(
                sessionContext,
                ContentSearchUnavailable.Reasons.INDEX_OUT_OF_STEP,
                "This device's text index cannot be used right now.",
            )
        }

        val matches = try {
            search(sessionContext, components, terms, limit)
        } catch (outOfStep: TextIndexOutOfStep) {
            // ⚠ Thrown by the index from any read. Never an empty success: the index could not say.
            unavailable(
                sessionContext,
                ContentSearchUnavailable.Reasons.INDEX_OUT_OF_STEP,
                "The text index could not be read: ${outOfStep.message}",
            )
        }
        return SimpleTList(matches) as T
    }

    private suspend fun search(
        sessionContext: SessionContext,
        components: ContentSearchComponents,
        terms: List<String>,
        limit: Int,
    ): List<FileTextMatch> {
        val index = components.index
        when (val state = index.state()) {
            is TextIndexState.OutOfStep -> unavailable(
                sessionContext,
                ContentSearchUnavailable.Reasons.INDEX_OUT_OF_STEP,
                "The text index was built in a form this build does not read (${state.why}); a pass rebuilds it.",
            )
            is TextIndexState.Unavailable -> unavailable(
                sessionContext,
                ContentSearchUnavailable.Reasons.INDEX_OUT_OF_STEP,
                "The text index could not be opened: ${state.why}",
            )
            TextIndexState.Ready -> Unit
        }
        // ⚠⚠ `notIndexed` means "no pass has been through this library yet", and only that
        // (`drive-content-search.md` §17). Once one has, an index holding no text — a library with
        // nothing this build can read — is an honest empty answer: the search below finds nothing.
        // Before, a phone whose documents were all PDFs said "nothing indexed yet" for ever.
        val looked = index.passCompleted()
        if (!looked && index.indexedCount() == 0) {
            unavailable(
                sessionContext,
                ContentSearchUnavailable.Reasons.NOT_INDEXED,
                "No documents have been indexed on this device yet.",
            )
        }
        // ⚠ The same answer for an index holding only the text of documents that are gone: its
        // count is not zero, but every hit would be dropped below, and an empty success would say
        // "nothing matched" about a library that was never looked at. ⚠ Not asked after a
        // completed pass: that pass's reconcile is what removes the text of documents that are gone.
        if (!looked && !anyLiveDocument(sessionContext, components)) {
            unavailable(
                sessionContext,
                ContentSearchUnavailable.Reasons.NOT_INDEXED,
                "None of the documents indexed on this device still exists.",
            )
        }

        // ⚠⚠ After every "cannot search" answer, so a device that cannot search is told so first.
        if (terms.all { it.codePointCount() < ContentSearchUnavailable.Reasons.MIN_TERM_CHARS }) {
            unavailable(
                sessionContext,
                ContentSearchUnavailable.Reasons.QUERY_TOO_SHORT,
                "Every word of the query is shorter than ${ContentSearchUnavailable.Reasons.MIN_TERM_CHARS} characters.",
            )
        }

        // ⚠⚠ Text read out of pixels is shown only while `TEXT_IN_IMAGES` is on (CS5-D6): a switch-off
        // hides it at once, before the pass that deletes it has run.
        val showOcr = sessionContext.hasInferenceConsent(InferenceCapability.TEXT_IN_IMAGES, deviceId)
        val out = ArrayList<FileTextMatch>(limit)
        var offset = 0
        // ⚠ Asked best-first a page at a time and stopped once the cap is full, so a hit whose
        // file is gone costs a slot to nobody: the next live one moves up.
        while (out.size < limit) {
            val page = index.search(terms, SEARCH_PAGE, offset, FileTextMatch.MAX_SNIPPET_CHARS)
            if (page.isEmpty()) break
            val candidates = page.flatMap { hit -> index.pathsOf(hit.contentId).map { path -> path to hit } }
            val live = components.liveDocuments.contentIdsAmong(sessionContext, candidates.map { it.first })
            for ((path, hit) in candidates) {
                // ⚠⚠ Live AND still this content. A path whose file was overwritten since the pass
                // carries another `contentId`; quoting the old text for it would show words the
                // file no longer holds — or, after a delete and a re-create, never held.
                if (live[path] != hit.contentId) continue
                if (hit.source == FileTextMatch.Sources.OCR && !showOcr) continue
                out += FileTextMatch.create(
                    context = sessionContext.context,
                    filePath = path,
                    snippet = hit.snippet,
                    scorePerMille = hit.score?.let { (it * 1_000).toInt() } ?: 0,
                    source = hit.source,
                    contentId = hit.contentId,
                )
                if (out.size == limit) break
            }
            if (page.size < SEARCH_PAGE) break
            offset += page.size
        }
        return out
    }

    /** Whether any link still names a live file carrying the content it was indexed with. */
    private suspend fun anyLiveDocument(sessionContext: SessionContext, components: ContentSearchComponents): Boolean {
        var offset = 0
        while (true) {
            val page = components.index.links(LIVE_PATHS_CHUNK, offset)
            if (page.isEmpty()) return false
            val live = components.liveDocuments.contentIdsAt(sessionContext, page.map { it.first })
            if (page.any { (path, contentId) -> live[path] == contentId }) return true
            if (page.size < LIVE_PATHS_CHUNK) return false
            offset += page.size
        }
    }

    private fun unavailable(
        sessionContext: SessionContext,
        reason: String,
        message: String,
    ): Nothing = throw TenshuException(
        ContentSearchUnavailable.create(
            context = sessionContext.context,
            reason = reason,
            message = message,
        ),
    )

    private companion object {
        val CAPABILITY = InferenceCapability.TEXT_IN_DOCUMENTS

        /** How many ranked contents are resolved to paths at a time. */
        const val SEARCH_PAGE = 32
    }
}

/**
 * `filesContaining` on its own, for a runtime that serves no other inference op: a browser tab
 * (`drive-content-search.md` §27), whose index is built from the text other devices published.
 * ⚠ The same implementation as [inferenceServiceProxyImplementationFactory]'s, so the refusal order
 * and the live-file check cannot drift between the two.
 */
fun filesContainingImplementation(
    components: ContentSearchComponents?,
    deviceId: String,
): AsyncOperationImplementation = FilesContainingImplementation(components, deviceId)

/** Characters as the index counts them: a surrogate pair is one. */
internal fun String.codePointCount(): Int {
    var count = 0
    var i = 0
    while (i < length) {
        if (this[i].isHighSurrogate() && i + 1 < length && this[i + 1].isLowSurrogate()) i++
        count++
        i++
    }
    return count
}
