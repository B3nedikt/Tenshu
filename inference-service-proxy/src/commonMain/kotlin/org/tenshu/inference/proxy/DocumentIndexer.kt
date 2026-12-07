package org.tenshu.inference.proxy

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.inference.FileTextMatch
import org.tenshu.inference.InferenceCapability

/**
 * Where a document pass finds the user's documents (`drive-content-search.md` CS-D3) — the
 * [MediaSource] seam, one index later.
 *
 * ⚠⚠ **A seam for the same reason, and one more.** Enumerating the library is a file-service
 * concern, and so is *reading a format*: which files hold text and how to get it out belongs
 * beside the previewers in `:file-service-proxy`. `:inference-service-proxy` depends on no other
 * service, so a document arrives here already paired with the lazy read-and-extract that will
 * produce its text ([IndexableDocument.text]); Control's `ProxyModule` composes the two.
 */
fun interface DocumentSource {
    suspend fun walk(executionContext: ExecutionContext): DocumentWalk
}

/**
 * What a [DocumentSource] found, and — only when it is the whole library — the right to reconcile
 * the index against it.
 *
 * ⚠⚠ **Completeness is typed, never a flag**, exactly as [MediaWalk]: the only way to build a
 * complete walk is [complete], and it cannot be called without the point read a removal needs as
 * its second proof. A pass handed a [partial] walk forgets nothing.
 */
class DocumentWalk private constructor(
    val documents: List<IndexableDocument>,
    val wholeLibrary: WholeDocumentLibrary?,
) {
    companion object {
        /** A list that is not, or cannot be shown to be, every document. Reconciles nothing. */
        fun partial(documents: List<IndexableDocument>): DocumentWalk = DocumentWalk(documents, null)

        /** Every live, untrashed document, from a walk that read the whole tree. */
        fun complete(documents: List<IndexableDocument>, stillLive: LiveDocuments): DocumentWalk =
            DocumentWalk(documents, WholeDocumentLibrary(stillLive))
    }
}

/** The claim "this list is every document", and the read that makes acting on it safe. */
class WholeDocumentLibrary(val stillLive: LiveDocuments)

/**
 * Which of the paths it is asked about still name a live, untrashed file, **and what content each
 * carries now** — `liveContentIdsAt` in `:file-service-proxy`.
 *
 * ⚠⚠ The content id is the half [LivePaths] does not have, and the half a text result needs: a
 * snippet is a piece of a document, so "the file still exists" is not enough to show it. A path
 * whose file was overwritten since the pass carries another `contentId`, and the old text must not
 * be quoted for it.
 *
 * ⚠ A store that cannot answer throws, never "all dead" — as `livePathsAmong` does.
 */
fun interface LiveDocuments {
    /** `path → contentId` for each of [paths] that is a live, untrashed file with a content id. */
    suspend fun contentIdsAt(executionContext: ExecutionContext, paths: List<String>): Map<String, String>
}

/** [LiveDocuments.contentIdsAt] over any number of paths, asked in bounded chunks. */
internal suspend fun LiveDocuments.contentIdsAmong(
    executionContext: ExecutionContext,
    paths: Collection<String>,
): Map<String, String> {
    val out = HashMap<String, String>()
    paths.distinct().chunked(LIVE_PATHS_CHUNK).forEach { chunk -> out += contentIdsAt(executionContext, chunk) }
    return out
}

/**
 * One document a pass may index.
 *
 * @property contentId `File.contentId`, or `null` for a file that has none (never uploaded, or
 *   older than content addressing). Such a file is counted and skipped: with no content identity
 *   there is nothing to key its freshness on, and keying it on the path is the defect CS-D8 exists
 *   to not repeat.
 * @property extractor the extractor [text] would run. Half of the freshness stamp.
 * @property text reads the bytes and extracts. ⚠⚠ **Lazy, and called only after the stamp
 *   check**: a second pass over an unchanged library must read no bytes, and
 *   `DocumentIndexerTest` counts the calls rather than trusting that.
 */
class IndexableDocument(
    val filePath: String,
    val contentId: String?,
    val extractor: ExtractorStamp,
    val text: suspend () -> DocumentText,
)

/** What reading and extracting one document came to. */
sealed interface DocumentText {

    /**
     * @property source one of `FileTextMatch.Sources`.
     * @property truncated the document was longer than the extractor's cap; [text] is its start.
     * @property mentionText what amounts and dates are read from: a PDF with a text layer and
     *   scanned pages gives its text layer alone (CS5-D10).
     * @property mentionsFromPixels [mentionText] was read out of pixels: its rows are marked so, and
     *   a realm-wide `TEXT_IN_IMAGES` off finds them by that mark (CS5-D6).
     * @property mentionsNeedATotal an image's text: its amounts are written only when the rules find
     *   a total among them, a receipt (CS5-D13).
     */
    data class Extracted(
        val text: String,
        val source: String,
        val truncated: Boolean = false,
        val mentionText: String = text,
        val mentionsFromPixels: Boolean = source == FileTextMatch.Sources.OCR,
        val mentionsNeedATotal: Boolean = false,
    ) : DocumentText

    /**
     * The bytes are not on this device. ⚠⚠ **Counted, never downloaded, and never stamped**: on a
     * phone most documents live only on the relay, a pass that fetched them would pull the whole
     * library over the network, and the bytes may arrive later — so the next pass looks again.
     */
    data object NotOnDevice : DocumentText

    /**
     * The bytes are here and could not be read just now — an I/O error, not a verdict on the
     * content. Counted and **not** stamped, for [NotOnDevice]'s second reason.
     */
    data class ReadFailed(val reason: String) : DocumentText

    /**
     * The extractor looked at the bytes and produced no text: not text at all, malformed, over a
     * budget. ⚠⚠ **Stamped**, so the same content is not handed to the same extractor again.
     */
    data class Failed(val reason: String) : DocumentText
}

/** What one document pass did. Every document walked lands in exactly one counter. */
data class DocumentPassResult(
    val documentsWalked: Int = 0,
    val indexed: Int = 0,
    /** Of [indexed], those cut at the extractor's cap. */
    val truncated: Int = 0,
    /** Stamp already current — nothing read. */
    val alreadyCurrent: Int = 0,
    /** Extracted, and blank. Stamped, so not read again. */
    val empty: Int = 0,
    val notOnDevice: Int = 0,
    val readFailed: Int = 0,
    /** The extractor failed or threw. Stamped. */
    val failed: Int = 0,
    val noContentId: Int = 0,
    val skippedNoConsent: Int = 0,
    /** Not reached: the pass stopped before them ([paused], [indexLost]). */
    val notAttempted: Int = 0,
    /** Links dropped by the reconcile, and the contents no link was left for. */
    val pathsForgotten: Int = 0,
    val contentsForgotten: Int = 0,
    /** The user paused indexing on this device; the pass stopped where it was. */
    val paused: Boolean = false,
    /** This platform has no index, or its gate is closed. Nothing was read. */
    val noIndex: Boolean = false,
    /** The index was cleared or rebuilt under the pass (a realm reset); it stopped writing. */
    val indexLost: Boolean = false,
    /** An explicit withdrawal of consent was found, and the index cleared for it. */
    val clearedOnWithdrawal: Boolean = false,
    /** The index was out of step and this pass rebuilt it empty before indexing. */
    val rebuilt: Boolean = false,
    /** Documents whose write was tried and did not land (a full disk). Unstamped; the next pass retries them. */
    val writeFailed: Int = 0,
    /** The index would not open this time. Nothing was read, written or rebuilt. */
    val indexUnavailable: Boolean = false,
    /** The device stopped being idle and charging mid-pass; the rest waits for a retry. */
    val deferred: Boolean = false,
    /**
     * `AmountMention` rows written, deleted, and kept because they could not be tombstoned
     * (`core-chain-aggregates.md` A3). ⚠ Kept rows are retried by the next pass.
     */
    val mentions: AmountMentionWriter.Outcome = AmountMentionWriter.Outcome.NONE,
    /**
     * The pass reached the end of a complete walk under consent, and the index now says so
     * ([TextIndex.passCompleted], `drive-content-search.md` §17). ⚠ What lets an empty index answer
     * a search with an empty result rather than `notIndexed`.
     */
    val completed: Boolean = false,
) {
    /** A pass is invisible by construction; this line is what a log shows of it. */
    fun summaryLine(): String =
        "DocumentIndexPass -> walked=$documentsWalked indexed=$indexed truncated=$truncated " +
            "current=$alreadyCurrent empty=$empty notOnDevice=$notOnDevice readFailed=$readFailed " +
            "failed=$failed noContentId=$noContentId noConsent=$skippedNoConsent notAttempted=$notAttempted " +
            "pathsForgotten=$pathsForgotten contentsForgotten=$contentsForgotten paused=$paused " +
            "noIndex=$noIndex indexLost=$indexLost clearedOnWithdrawal=$clearedOnWithdrawal rebuilt=$rebuilt " +
            "writeFailed=$writeFailed indexUnavailable=$indexUnavailable deferred=$deferred completed=$completed " +
            "mentionsWritten=${mentions.written} mentionsDeleted=${mentions.deleted} mentionsKept=${mentions.kept}"
}

/** Whether a document pass may run here now, and the first reason it may not. */
enum class DocumentPassReadiness {
    READY,

    /** This platform has no text index (iOS). */
    NO_INDEX,

    /** The user paused indexing on this device — the pause the image pass reads too. */
    PAUSED,

    /** `TEXT_IN_DOCUMENTS` is not on for this realm and this device. */
    NO_CONSENT,
}

/** What a device's text index holds, read from the index itself. */
data class DocumentIndexStatus(
    /** Contents with searchable text. */
    val searchable: Int,
    /** A pass has been through the whole library ([TextIndex.passCompleted]). */
    val passCompleted: Boolean,
)

/**
 * The document pass (`drive-content-search.md` CS-1): walk, extract what is new, fold it into the
 * [TextIndex].
 *
 * ⚠⚠ **Consent is the pass's own gate**, read per document and never cached — whoever calls
 * [index] may be a timer that knows nothing of what the user switched on, and a revocation must
 * take effect at the next document, not the next process start (`ProxyInferenceConsent`).
 *
 * ⚠⚠ **An extractor parses untrusted files inside the proxy** (CS-D3). Whatever it does — returns
 * a failure, throws, produces nothing — is a counted outcome and the pass goes on to the next
 * document; a document that failed is stamped so the same bytes are not handed to the same
 * extractor on every pass.
 *
 * Run by [DocumentPassRunner] — for the scheduled `documentIndexPass` (`drive-content-search.md`
 * §14) and for the Models screen's *Index now* (§17) — inside the pass slot the image runner shares.
 * ⚠⚠ [conditions] is asked per document, as the image pass asks per photo: a scheduled document
 * pass holding the slot stops when the device stops being idle, so a user's *Index now* waits for
 * one document, never for a library. ⚠ A pass a person started is held to the manual bar instead,
 * and does NOT stop for that: a photo *Index now* pressed while it runs waits for it.
 * ⚠ Its own [single] flight as well, so two callers cannot run two.
 */
class DocumentIndexer(
    /** `null` on a platform with no index: every pass is then a counted no-op. */
    private val index: TextIndex?,
    /** ⚠ A provider, read per pass: the id changes on "Forget this device", and consent is keyed on it. */
    private val deviceId: () -> String,
    /**
     * Whether the index may be read or written right now, asked once at the start of a pass. The
     * same gate the image stores are behind ([InferenceStoreGate]); always open where the process
     * that holds the index clears it from its own realm-wipe hook.
     */
    private val storeGate: InferenceStoreGate = InferenceStoreGate.Unstamped,
    /**
     * The device's state, asked per document: [IndexingConditions.allowIndexing] for a scheduled
     * pass, [IndexingConditions.allowManualIndexing] for one a person started. `null`: never stops
     * for it (tests).
     */
    private val conditions: IndexingConditions? = null,
    /**
     * Where the pass's position is ticked — the document pass's OWN holder, never the image pass's
     * (`drive-content-search.md` §17). ⚠ [DocumentPassRunner] publishes and clears it; this only
     * sets the total once the walk is known and moves `done` per document.
     */
    private val progress: IndexProgressHolder? = null,
    /**
     * Where the money a document's text mentions goes (`core-chain-aggregates.md` A3). `null`: none
     * is written, and the freshness stamp is the extractor's alone.
     */
    private val mentions: AmountMentionWriter? = null,
) {

    /**
     * The stamp a content is current under: the extractor's, plus the amount rules' version when
     * mentions are written. ⚠⚠ What makes a library indexed before mentions existed — or under older
     * rules — get them: its stamps no longer match, so each document is read once more.
     */
    private fun stampFor(document: IndexableDocument): ExtractorStamp =
        mentions?.let { ExtractorStamp(document.extractor.id + it.stampSuffix, document.extractor.version) }
            ?: document.extractor

    /** One pass at a time through this indexer: a second caller waits, then finds everything current. */
    private val single = Mutex()

    /**
     * Whether a pass has anything to walk the library for. ⚠ Asked BEFORE the library is walked,
     * so a scheduled pass on a device that has not switched this on costs two preference reads,
     * not a walk of every file.
     *
     * ⚠⚠ A withdrawal is honoured here too, without a walk: the index is deleted and there is then
     * nothing to do. Without this a device that switched the feature off would walk its whole
     * library on every scheduled run, forever, to delete an index that is already gone.
     */
    suspend fun hasWork(executionContext: ExecutionContext): Boolean =
        readiness(executionContext) == DocumentPassReadiness.READY

    /**
     * [hasWork], with the reason when there is none — what *Index now* turns into a sentence
     * (`drive-content-search.md` §17). ⚠ The same order and the same withdrawal as [hasWork]: no
     * index first (a switch would change nothing), then consent, then the user's pause — so a paused
     * device that switched this off is told it is off.
     */
    suspend fun readiness(executionContext: ExecutionContext): DocumentPassReadiness {
        val index = index ?: return DocumentPassReadiness.NO_INDEX
        // ⚠ The index is touched only behind the store gate: where it is a realm custody (iOS,
        // `drive-content-search.md` §21) a closed gate means no realm, or a directory that would be
        // backed up, and opening the index there would create its file. Open everywhere else.
        val usable = storeGate.open(fromPass = false)
        // ⚠ Under the pass's own lock, and skipped while a pass holds it: that pass does the same first.
        if (usable && single.tryLock()) {
            try {
                forgetWithdrawnOcrText(executionContext, index)
            } finally {
                single.unlock()
            }
        }
        if (executionContext.hasInferenceConsent(CAPABILITY, deviceId())) {
            // ⚠ A pause is the user's "stop": nothing to walk for until they lift it.
            return if (executionContext.isIndexingPaused(deviceId())) DocumentPassReadiness.PAUSED else DocumentPassReadiness.READY
        }
        if (executionContext.inferenceConsentWithdrawn(CAPABILITY, deviceId())) {
            if (usable) try {
                index.clear()
            } catch (failure: TextIndexOutOfStep) {
                println("DocumentIndexPass -> the withdrawn index could not be deleted: ${failure.message}")
            }
            deleteMentionsOnRealmWithdrawal(executionContext)
        }
        // ⚠ After consent, so a paused device that switched this off is told it is off.
        return DocumentPassReadiness.NO_CONSENT
    }

    /**
     * What the index can say of itself without a pass: how many contents hold text and whether a
     * pass has been through the library. `null` where there is no index, or it cannot be read now.
     */
    suspend fun indexStatus(): DocumentIndexStatus? {
        val index = index ?: return null
        // ⚠⚠ The gate first, as every other step that touches the index: reading the state opens it,
        // and opening it makes its file. A custody of another realm answers no status here and
        // clears before the next read (`drive-content-search.md` §21, CS3-D4).
        if (!storeGate.open(fromPass = false)) return null
        return try {
            if (index.state() != TextIndexState.Ready) return null
            DocumentIndexStatus(searchable = index.indexedCount(), passCompleted = index.passCompleted())
        } catch (_: TextIndexOutOfStep) {
            null
        }
    }

    /**
     * @param manual a person asked for this pass: it is held to [IndexingConditions.allowManualIndexing]
     *   per document, not to the idle-and-charging bar.
     */
    suspend fun index(executionContext: ExecutionContext, walk: DocumentWalk, manual: Boolean = false): DocumentPassResult =
        single.withLock {
            try {
                pass(executionContext, walk, manual)
            } catch (unreadable: TextIndexOutOfStep) {
                // ⚠ Any read of the index can throw this mid-pass (a failed statement closes the
                // connection). The pass ends there and says so; it never escapes into a scheduler.
                println("DocumentIndexPass -> the index stopped answering: ${unreadable.message}")
                DocumentPassResult(documentsWalked = walk.documents.size, indexUnavailable = true)
            }
        }

    private suspend fun pass(executionContext: ExecutionContext, walk: DocumentWalk, manual: Boolean): DocumentPassResult {
        val documents = walk.documents
        val index = index ?: return DocumentPassResult(documentsWalked = documents.size, noIndex = true)

        // ⚠⚠ **Withdrawal deletes the index**, before anything else and whatever else is true: a
        // user who switched this off asked for the copy of their documents' text to go, not to
        // stop growing. Only an explicit `false` deletes — a row that is merely absent is not a
        // user's act (`inferenceConsentWithdrawn`).
        if (executionContext.inferenceConsentWithdrawn(CAPABILITY, deviceId())) {
            // ⚠ Behind the gate, as in [readiness]: a closed custody holds no index to delete.
            if (storeGate.open(fromPass = true)) index.clear()
            return DocumentPassResult(
                documentsWalked = documents.size,
                skippedNoConsent = documents.size,
                clearedOnWithdrawal = true,
                mentions = deleteMentionsOnRealmWithdrawal(executionContext),
            )
        }
        if (!executionContext.hasInferenceConsent(CAPABILITY, deviceId())) {
            return DocumentPassResult(documentsWalked = documents.size, skippedNoConsent = documents.size)
        }
        if (!storeGate.open(fromPass = true)) {
            return DocumentPassResult(documentsWalked = documents.size, noIndex = true)
        }

        var rebuilt = false
        when (index.state()) {
            // ⚠ Not a migration: text indexed under another tokenizer or format is re-derived.
            is TextIndexState.OutOfStep -> {
                index.rebuild()
                rebuilt = true
            }
            // ⚠⚠ Never a rebuild: the index did not open THIS time, which is no verdict on what it
            // holds. The pass is skipped whole and the next one asks again.
            is TextIndexState.Unavailable ->
                return DocumentPassResult(documentsWalked = documents.size, notAttempted = documents.size, indexUnavailable = true)
            TextIndexState.Ready -> Unit
        }
        // ⚠⚠ Read AFTER the rebuild and held for the whole pass: every write names it, so a realm
        // reset that lands while this pass is suspended in an extractor is not written over.
        val generation = index.generation()

        var result = DocumentPassResult(documentsWalked = documents.size, rebuilt = rebuilt)
        // ⚠ One per pass: it reads the mention rows once, on first use, and keeps them current.
        val mentionSession = mentions?.session(executionContext)
        // CS5-D6: text read out of pixels goes when its switch is explicitly off, before anything is read.
        result = result.copy(mentions = result.mentions + forgetWithdrawnOcrText(executionContext, index, mentionSession))
        var reached = 0
        progress?.start(documents.size)
        // ⚠ A full disk fails every write. Without this each document would still be read and
        // extracted in full, only to be thrown away, on every pass.
        var writeFailuresInARow = 0
        for ((at, document) in documents.withIndex()) {
            // ⚠ Visited, not indexed: a pass over a current library must still move the bar.
            if (at > 0) progress?.advance(at)
            // ⚠ Per document, never cached: see the class note.
            if (!executionContext.hasInferenceConsent(CAPABILITY, deviceId())) {
                result = result.copy(skippedNoConsent = result.skippedNoConsent + 1)
                reached++
                continue
            }
            if (executionContext.isIndexingPaused(deviceId())) {
                result = result.copy(paused = true)
                break
            }
            if (conditions != null && !(if (manual) conditions.allowManualIndexing() else conditions.allowIndexing())) {
                // ⚠ Not `paused`: the user did not ask for this, the device stopped being idle.
                // The scheduled op turns it into a retry; nothing is stamped for what was not read.
                result = result.copy(deferred = true)
                break
            }
            reached++
            val contentId = document.contentId?.takeIf { it.isNotEmpty() }
            if (contentId == null) {
                result = result.copy(noContentId = result.noContentId + 1)
                continue
            }
            // ⚠ Before the stamp check and whatever it says: a rename or a copy changes no content,
            // so this link is the whole of what such a file costs — no byte is read for it.
            val linked = try {
                index.link(generation, document.filePath, contentId)
            } catch (_: TextIndexWriteFailed) {
                // ⚠ One write that did not land, not a lost index: this document waits for the
                // next pass (nothing was stamped) and the pass goes on.
                result = result.copy(writeFailed = result.writeFailed + 1)
                if (++writeFailuresInARow >= WRITE_FAILURES_THAT_END_A_PASS) break
                continue
            }
            if (!linked) {
                result = result.copy(indexLost = true)
                reached--
                break
            }
            // ⚠⚠ The stamp BEFORE the bytes. This line is why a pass over an unchanged library
            // reads nothing, and why a file an extractor failed on is not retried.
            val stamp = stampFor(document)
            if (index.stampOf(contentId) == stamp) {
                result = result.copy(alreadyCurrent = result.alreadyCurrent + 1)
                continue
            }
            val outcome = try {
                document.text()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Throwable) {
                // ⚠⚠ Never a throw that ends the pass: the seam is supposed to return a failure,
                // and a parser that throws on a hostile file instead is the case this is for.
                DocumentText.Failed("threw: ${failure::class.simpleName}")
            }
            // ⚠⚠ Text read out of pixels is kept only while `TEXT_IN_IMAGES` is on, asked NOW (CS5-D7):
            // the walk chose its OCR reader under consent, and a switch-off since must stop at this
            // document. Unstamped, and counted as a document consent kept out, so nothing is reconciled.
            if (outcome is DocumentText.Extracted && outcome.source == FileTextMatch.Sources.OCR &&
                !executionContext.hasInferenceConsent(OCR_CAPABILITY, deviceId())
            ) {
                result = result.copy(skippedNoConsent = result.skippedNoConsent + 1)
                continue
            }
            // ⚠⚠ Mentions BEFORE the stamp. The stamp is what stops the next pass reading this content
            // again, so it may only say "mentions current" once they are: a write that threw, or a
            // replace whose old rows could not be tombstoned (a locked realm), stores the bare
            // extractor stamp instead, and the next pass reads the document and replaces once more.
            // ⚠ Only for real text: a document this device could not extract (`Failed`, or blank)
            // writes nothing — the same bytes may have been read on another device, whose rows
            // are right, and a delete here would tombstone them realm-wide.
            var textStamp = stamp
            if (mentionSession != null && outcome is DocumentText.Extracted && outcome.mentionText.isNotBlank()) {
                val written = writeMentions { mentionSession.replace(contentId, outcome.mentionText, outcome.mentionsFromPixels, outcome.mentionsNeedATotal) }
                if (written != null) result = result.copy(mentions = result.mentions + written)
                if (written == null || written.kept > 0) textStamp = document.extractor
            }
            // ⚠ Written first, counted second: a write the index refuses (it was cleared or rebuilt
            // under the pass — a realm reset) must not be reported as a document indexed. Every
            // later write would be refused the same way, so the pass stops there.
            val landed = try {
                when (outcome) {
                    is DocumentText.Extracted ->
                        if (outcome.text.isBlank()) {
                            index.markWithoutText(generation, contentId, stamp)
                        } else {
                            index.put(generation, contentId, textStamp, outcome.text, outcome.source, outcome.truncated)
                        }
                    is DocumentText.Failed -> index.markWithoutText(generation, contentId, stamp)
                    // ⚠ Neither is stamped: the bytes may be here, or readable, next time.
                    DocumentText.NotOnDevice -> true
                    is DocumentText.ReadFailed -> true
                }
            } catch (_: TextIndexWriteFailed) {
                // ⚠ Unstamped, so the next pass reads it again; and not the end of this one.
                result = result.copy(writeFailed = result.writeFailed + 1)
                if (++writeFailuresInARow >= WRITE_FAILURES_THAT_END_A_PASS) break
                continue
            }
            writeFailuresInARow = 0
            if (!landed) {
                result = result.copy(indexLost = true)
                reached--
                break
            }
            result = result.counting(outcome)
        }
        result = result.copy(notAttempted = documents.size - reached)
        progress?.advance(reached)

        // ⚠⚠ Deletion by absence, so only after a pass that walked EVERYTHING and reached the end
        // of it: a partial walk, a pause or a lost index is no evidence that a document is gone.
        val wholeLibrary = walk.wholeLibrary
        // ⚠ Nor after a write that did not land: a moved file whose new link failed would have its
        // old link forgotten here and its text dropped as unlinked — text that is still wanted.
        if (wholeLibrary != null && !result.paused && !result.deferred && !result.indexLost && result.skippedNoConsent == 0 &&
            result.writeFailed == 0
        ) {
            result = reconcile(executionContext, index, documents, wholeLibrary, result, mentionSession)
            // ⚠⚠ The completed marker, under the same gate as the reconcile and for the same
            // reason: only a pass that reached the end of everything may say it has looked. A
            // partial walk, a pause, a deferral, a consent lost mid-pass or a write that did not
            // land leaves `notIndexed` standing (`drive-content-search.md` §17). Under the pass's
            // generation, so a realm reset during the pass is not marked over.
            // ⚠ Stricter than the reconcile: a read that FAILED (an I/O error, not a verdict on the
            // content) is no evidence of what the document holds, so a pass with one cannot say
            // "nothing matched" for it. `NotOnDevice` may: those bytes are elsewhere, by design.
            val marked = result.readFailed == 0 && try {
                index.markPassCompleted(generation)
            } catch (_: TextIndexWriteFailed) {
                false
            }
            result = result.copy(completed = marked)
        }
        return result
    }

    /**
     * Forgets the links of documents that are gone, then the contents no link is left for.
     *
     * ⚠⚠ **Gone needs two proofs**, as in the image pass: the path is absent from a walk that read
     * the whole tree, **and** a point read finds no live file there. A walk is not a snapshot — a
     * move unlinks its source before it saves its destination — so absence alone would drop the
     * text of a document that still exists.
     */
    private suspend fun reconcile(
        executionContext: ExecutionContext,
        index: TextIndex,
        documents: List<IndexableDocument>,
        wholeLibrary: WholeDocumentLibrary,
        result: DocumentPassResult,
        mentionSession: AmountMentionWriter.Session?,
    ): DocumentPassResult {
        val walked = documents.mapTo(HashSet()) { it.filePath }
        val absent = ArrayList<String>()
        var offset = 0
        while (true) {
            val page = index.links(RECONCILE_PAGE, offset)
            page.mapNotNullTo(absent) { (path, _) -> path.takeIf { it !in walked } }
            if (page.size < RECONCILE_PAGE) break
            offset += page.size
        }
        var pathsForgotten = 0
        if (absent.isNotEmpty()) {
            val live = try {
                wholeLibrary.stillLive.contentIdsAmong(executionContext, absent).keys
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Throwable) {
                // ⚠ A store that cannot answer is not "all dead": drop nothing this pass.
                println("DocumentIndexPass -> reconcile skipped, liveness unanswered: $failure")
                return result
            }
            pathsForgotten = index.forgetPaths(absent.filterNot { it in live })
        }
        // ⚠⚠ Orphaned mentions: the contents this index holds and no link points to any more — an
        // overwrite's old content, a deleted file's — gone by the two proofs above. Never "every
        // mention whose content is not linked here": a content this device never indexed may be a
        // file another device has and this one has not synced yet (A48). ⚠⚠ Their mentions go
        // FIRST, and when any could not be tombstoned the contents are kept this pass, so the next
        // complete pass finds them unlinked again and retries — the index is what remembers them.
        var mentions = result.mentions
        if (mentionSession != null) {
            val unlinked = index.unlinkedContentIds()
            if (unlinked.isNotEmpty()) {
                val forgotten = writeMentions { mentionSession.forget(unlinked) }
                if (forgotten != null) mentions += forgotten
                if (forgotten == null || forgotten.kept > 0) {
                    return result.copy(pathsForgotten = pathsForgotten, mentions = mentions)
                }
            }
        }
        val contentsForgotten = index.forgetUnlinked()
        return result.copy(pathsForgotten = pathsForgotten, contentsForgotten = contentsForgotten, mentions = mentions)
    }

    /**
     * CS5-D6: an explicit off for `TEXT_IN_IMAGES` deletes every content whose text came from OCR,
     * keeping its links so the next pass reads it again from its text layer.
     *
     * ⚠⚠ A **realm** off deletes the mentions read from pixels too, found by the mark on their own
     * rows, never by this index: a device that switched off only for itself earlier, or one with no
     * index, has forgotten which contents were scans, and the rows are the realm's. Asked on every
     * pass and readiness check while the off holds, so rows a lagging device wrote after the
     * tombstones go too, and rows that could not be tombstoned are tried again.
     */
    private suspend fun forgetWithdrawnOcrText(
        executionContext: ExecutionContext,
        index: TextIndex,
        session: AmountMentionWriter.Session? = null,
    ): AmountMentionWriter.Outcome {
        if (!executionContext.inferenceConsentWithdrawn(OCR_CAPABILITY, deviceId())) return AmountMentionWriter.Outcome.NONE
        val writer = mentions
        val outcome = if (writer != null && executionContext.inferenceRealmConsentWithdrawn(OCR_CAPABILITY)) {
            writeMentions { (session ?: writer.session(executionContext)).deleteFromPixels() } ?: AmountMentionWriter.Outcome.NONE
        } else {
            AmountMentionWriter.Outcome.NONE
        }
        try {
            val ocr = index.contentIdsFrom(FileTextMatch.Sources.OCR)
            if (ocr.isNotEmpty()) index.forgetContents(ocr)
        } catch (failure: TextIndexWriteFailed) {
            println("DocumentIndexPass -> the withdrawn OCR text could not be deleted: ${failure.message}")
        } catch (failure: TextIndexOutOfStep) {
            println("DocumentIndexPass -> the withdrawn OCR text could not be deleted: ${failure.message}")
        }
        return outcome
    }

    /**
     * ⚠⚠ Only an explicit **realm** switch-off deletes mentions: they are realm rows every device
     * shares, and a device-level switch-off asks only this device to stop (A48). Asked on every pass
     * and every readiness check while it holds, so rows a lagging device wrote after the
     * tombstones are deleted again by the next device that sees the switch-off.
     */
    private fun deleteMentionsOnRealmWithdrawal(executionContext: ExecutionContext): AmountMentionWriter.Outcome {
        val writer = mentions ?: return AmountMentionWriter.Outcome.NONE
        if (!executionContext.inferenceRealmConsentWithdrawn(CAPABILITY)) return AmountMentionWriter.Outcome.NONE
        return writeMentions { writer.session(executionContext).deleteAll() } ?: AmountMentionWriter.Outcome.NONE
    }

    /**
     * ⚠ A mention write that throws is logged and answered `null` — never the end of a pass, and
     * never mistaken for a write that succeeded: the caller then leaves the content to be retried.
     */
    private inline fun writeMentions(block: () -> AmountMentionWriter.Outcome): AmountMentionWriter.Outcome? =
        try {
            block()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            println("DocumentIndexPass -> amount mentions not written: $failure")
            null
        }

    private fun DocumentPassResult.counting(outcome: DocumentText): DocumentPassResult = when (outcome) {
        is DocumentText.Extracted ->
            if (outcome.text.isBlank()) {
                copy(empty = empty + 1)
            } else {
                copy(indexed = indexed + 1, truncated = truncated + if (outcome.truncated) 1 else 0)
            }
        is DocumentText.Failed -> copy(failed = failed + 1)
        DocumentText.NotOnDevice -> copy(notOnDevice = notOnDevice + 1)
        is DocumentText.ReadFailed -> copy(readFailed = readFailed + 1)
    }

    private companion object {
        val CAPABILITY = InferenceCapability.TEXT_IN_DOCUMENTS

        /** Text read out of pixels: IN-D3's own capability for it (`drive-content-search.md` CS5-D4). */
        val OCR_CAPABILITY = InferenceCapability.TEXT_IN_IMAGES
        const val RECONCILE_PAGE = 500

        /** Consecutive failed writes after which a pass stops: the disk will not recover mid-pass. */
        const val WRITE_FAILURES_THAT_END_A_PASS = 3
    }
}
