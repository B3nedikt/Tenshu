package org.tenshu.inference.proxy

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.tenshu.core.common.proxy.SessionContext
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
    suspend fun walk(sessionContext: SessionContext): DocumentWalk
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
    suspend fun contentIdsAt(sessionContext: SessionContext, paths: List<String>): Map<String, String>
}

/** [LiveDocuments.contentIdsAt] over any number of paths, asked in bounded chunks. */
internal suspend fun LiveDocuments.contentIdsAmong(
    sessionContext: SessionContext,
    paths: Collection<String>,
): Map<String, String> {
    val out = HashMap<String, String>()
    paths.distinct().chunked(LIVE_PATHS_CHUNK).forEach { chunk -> out += contentIdsAt(sessionContext, chunk) }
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
    /**
     * [extractor] reads pixels (an OCR reader, CS5-D5). ⚠⚠ Such a document is never indexed from
     * another device's text LAYER while its bytes are here (`drive-content-search.md` §24.10): a scan's
     * blank layer, published by a device that cannot read pixels, would replace the text this device
     * reads out of them. It is indexed from another device's OCR text, and publishes both kinds.
     */
    val readsPixels: Boolean = false,
    /**
     * Whether another device's synced OCR text, made by the reader named in [SyncedDocumentText.extractor],
     * misses something this device's reader adds, so the bytes are read here instead while they are here.
     * ⚠⚠ The case: a photo OCR'd before its caption was read (`photos-embedded-captions.md` §9). Its
     * OCR blob has no caption, and indexing from it would stamp the photo current with the caption
     * never read. Bytes not here: the blob is indexed as before.
     */
    val rereadsSyncedOcr: (producer: String) -> Boolean = { false },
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
        /**
         * The extractor says what goes in the text-layer slot, as [layer], instead of [layerText]
         * deriving it: an image's caption (`photos-embedded-captions.md` CAP-D4). ⚠ [layer] `null`
         * with this set publishes NO layer, which is what keeps a library of photos with no caption
         * from filling the realm with empty blobs.
         */
        val layerGiven: Boolean = false,
        val layer: String? = null,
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

    /**
     * No reader here takes this format: the document was walked only because another device
     * published its text (`drive-content-search.md` §24.9), and that text could not be used. ⚠⚠
     * **Counted, never stamped and never published**, so a later publish is still indexed.
     */
    data object NoReader : DocumentText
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
    /** Walked for published text alone, with no reader here, and that text not usable ([DocumentText.NoReader]). */
    val noReader: Int = 0,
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
    /** Of [indexed] and [empty], those indexed from text another device published (CS3-D5). */
    val fromSyncedText: Int = 0,
    /** Text slots this device read and published to the realm: up to two per document, its layer and its OCR text. */
    val textPublished: Int = 0,
    /** Published texts this device withdrew under a realm-wide off (CS3-D6). */
    val textWithdrawn: Int = 0,
    /**
     * Published text that could not be fetched now (offline). Unstamped and not extracted; the next
     * pass asks again.
     */
    val awaitingText: Int = 0,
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
    /** The pass looked at every document its walk found. ⚠ Unlike [completed], a partial walk counts. */
    val wentThrough: Boolean get() = !paused && !deferred && !noIndex && !indexLost && !indexUnavailable && !clearedOnWithdrawal

    /** A pass is invisible by construction; this line is what a log shows of it. */
    fun summaryLine(): String =
        "DocumentIndexPass -> walked=$documentsWalked indexed=$indexed truncated=$truncated " +
            "current=$alreadyCurrent empty=$empty notOnDevice=$notOnDevice noReader=$noReader readFailed=$readFailed " +
            "failed=$failed noContentId=$noContentId noConsent=$skippedNoConsent notAttempted=$notAttempted " +
            "pathsForgotten=$pathsForgotten contentsForgotten=$contentsForgotten paused=$paused " +
            "noIndex=$noIndex indexLost=$indexLost clearedOnWithdrawal=$clearedOnWithdrawal rebuilt=$rebuilt " +
            "fromSyncedText=$fromSyncedText textPublished=$textPublished textWithdrawn=$textWithdrawn awaitingText=$awaitingText " +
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
    /**
     * Text shared across devices through the file's extracted-text slot (`drive-content-search.md`
     * §24, CS3-D5). `null`: every document is extracted here and nothing is published.
     */
    private val syncedText: SyncedText? = null,
) {

    /**
     * The stamp a content is current under: the extractor's, plus the amount rules' version when
     * mentions are written. ⚠⚠ What makes a library indexed before mentions existed — or under older
     * rules — get them: its stamps no longer match, so each document is read once more.
     */
    private fun stampFor(document: IndexableDocument, ocrMarked: Boolean): ExtractorStamp {
        // ⚠ The synced half only where a publish can be handed over, so a device whose sync arrives
        // later reads each document once more and publishes it then.
        val synced = syncedText?.takeIf { it.store.canPublish() }
        // ⚠⚠ The OCR half where this device reads pixels, or another device's OCR text is there to
        // index (§24.10): a document indexed from its text layer is read again once an OCR mark
        // arrives, and one indexed from OCR text again once that mark goes.
        val ocr = synced?.takeIf { document.readsPixels || ocrMarked }?.ocrStampSuffix.orEmpty()
        val suffix = mentions?.stampSuffix.orEmpty() + synced?.stampSuffix.orEmpty() + ocr
        return if (suffix.isEmpty()) document.extractor else ExtractorStamp(document.extractor.id + suffix, document.extractor.version)
    }

    /** The document's own read. ⚠⚠ Never a throw that ends the pass: a parser that throws on a hostile file is the case. */
    private suspend fun readDocument(document: IndexableDocument): DocumentText = try {
        document.text()
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (failure: Throwable) {
        DocumentText.Failed("threw: ${failure::class.simpleName}")
    }

    /**
     * What a document that reads pixels is stamped when its bytes are elsewhere and it was indexed
     * from another device's text layer alone (§24.10): never current, so the next pass looks for an
     * OCR mark, and for the bytes, again. ⚠ Only those two: the same stamp over bytes still elsewhere
     * is not indexed again.
     */
    private fun layerOnlyStamp(stamp: ExtractorStamp): ExtractorStamp = ExtractorStamp(stamp.id + LAYER_ONLY, stamp.version)

    /** One pass at a time through this indexer: a second caller waits, then finds everything current. */
    private val single = Mutex()

    /**
     * The marked contents a withdrawal pass in this process already tried and could not finish: no
     * file in its walk carries them, or their withdrawn blob was not handed over. ⚠ In-process on
     * purpose: a restart tries them once more, which is how a file that syncs here later, or an
     * emitter that comes back, gets its withdrawal. Replaced whole, never mutated, so a reader outside
     * the pass's lock sees one set or the other, and volatile so it sees the latest. Emptied by a pass
     * under consent. ⚠ Never holds a mark tried while nothing could upload ([SyncedTextStore.canPublish]):
     * sync not started yet is no failure, and the next tick after it starts must try again.
     */
    @kotlin.concurrent.Volatile
    private var withdrawalTried: Set<String> = emptySet()

    /**
     * The kinds of published text an explicit **realm** off withdraws (CS3-D6): both under
     * `TEXT_IN_DOCUMENTS` (text read with OCR is a document's text too), the OCR slot alone under
     * `TEXT_IN_IMAGES` (§24.10). A device-level off withdraws nothing.
     */
    private fun withdrawnKinds(sessionContext: SessionContext): List<String> = when {
        sessionContext.inferenceRealmConsentWithdrawn(CAPABILITY) -> SyncedText.KINDS
        sessionContext.inferenceRealmConsentWithdrawn(OCR_CAPABILITY) -> listOf(SyncedText.KIND_OCR)
        else -> emptyList()
    }

    /**
     * Whether a pass has anything to walk the library for. ⚠ Asked BEFORE the library is walked,
     * so a scheduled pass on a device that has not switched this on costs two preference reads,
     * not a walk of every file.
     *
     * ⚠⚠ A withdrawal is honoured here too, without a walk: the index is deleted and there is then
     * nothing to do. Without this a device that switched the feature off would walk its whole
     * library on every scheduled run, forever, to delete an index that is already gone.
     */
    suspend fun hasWork(sessionContext: SessionContext): Boolean =
        readiness(sessionContext) == DocumentPassReadiness.READY || owesWithdrawal(sessionContext)

    /**
     * A realm-wide off holds and published text is still marked: a pass must walk the library to
     * withdraw it (CS3-D6), though nothing is indexed. ⚠⚠ Why a switched-off device still walks: a
     * mark names a content, never a path, and only a walk pairs the two. ⚠⚠ Only marks this process
     * has not tried yet ([withdrawalTried]): a mark it could not place or hand over stays for another
     * device, or this one's next start, and must not make every tick walk the library again.
     */
    suspend fun owesWithdrawal(sessionContext: SessionContext): Boolean {
        val synced = syncedText ?: return false
        val kinds = withdrawnKinds(sessionContext)
        if (kinds.isEmpty()) return false
        // ⚠ Nothing to hand a withdrawn blob to yet (sync not started): no walk until there is.
        if (!synced.store.canPublish()) return false
        return try {
            val session = synced.session(sessionContext)
            kinds.any { kind -> session.markedContentIds(kind).any { triedKey(it, kind) !in withdrawalTried } }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            println("DocumentIndexPass -> text marks not read: $failure")
            false
        }
    }

    /**
     * [hasWork], with the reason when there is none — what *Index now* turns into a sentence
     * (`drive-content-search.md` §17). ⚠ The same order and the same withdrawal as [hasWork]: no
     * index first (a switch would change nothing), then consent, then the user's pause — so a paused
     * device that switched this off is told it is off.
     */
    suspend fun readiness(sessionContext: SessionContext): DocumentPassReadiness {
        val index = index ?: return DocumentPassReadiness.NO_INDEX
        // ⚠ The index is touched only behind the store gate: where it is a realm custody (iOS,
        // `drive-content-search.md` §21) a closed gate means no realm, or a directory that would be
        // backed up, and opening the index there would create its file. Open everywhere else.
        val usable = storeGate.open(fromPass = false)
        // ⚠ Under the pass's own lock, and skipped while a pass holds it: that pass does the same first.
        if (usable && single.tryLock()) {
            try {
                logWithdrawn("scans", forgetWithdrawnOcrText(sessionContext, index))
            } finally {
                single.unlock()
            }
        }
        if (sessionContext.hasInferenceConsent(CAPABILITY, deviceId())) {
            // ⚠ A pause is the user's "stop": nothing to walk for until they lift it.
            return if (sessionContext.isIndexingPaused(deviceId())) DocumentPassReadiness.PAUSED else DocumentPassReadiness.READY
        }
        if (sessionContext.inferenceConsentWithdrawn(CAPABILITY, deviceId())) {
            if (usable) try {
                index.clear()
            } catch (failure: TextIndexOutOfStep) {
                println("DocumentIndexPass -> the withdrawn index could not be deleted: ${failure.message}")
            }
            logWithdrawn("documents", deleteMentionsOnRealmWithdrawal(sessionContext))
            dropLocalText()
        }
        // ⚠ After consent, so a paused device that switched this off is told it is off.
        return DocumentPassReadiness.NO_CONSENT
    }

    /**
     * ⚠ Readiness is usually first to act on a realm-wide off, so the pass after it finds nothing
     * to delete: the count is said here or nowhere. Deleted and kept count the date rows too, as the
     * pass's own line does.
     */
    private fun logWithdrawn(switch: String, outcome: AmountMentionWriter.Outcome) {
        if (outcome.deleted > 0 || outcome.kept > 0) {
            println("DocumentIndexPass -> readiness withdrew $switch: mentionsDeleted=${outcome.deleted} mentionsKept=${outcome.kept}")
        }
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
    suspend fun index(sessionContext: SessionContext, walk: DocumentWalk, manual: Boolean = false): DocumentPassResult =
        single.withLock {
            try {
                pass(sessionContext, walk, manual)
            } catch (unreadable: TextIndexOutOfStep) {
                // ⚠ Any read of the index can throw this mid-pass (a failed statement closes the
                // connection). The pass ends there and says so; it never escapes into a scheduler.
                println("DocumentIndexPass -> the index stopped answering: ${unreadable.message}")
                DocumentPassResult(documentsWalked = walk.documents.size, indexUnavailable = true)
            }
        }

    private suspend fun pass(sessionContext: SessionContext, walk: DocumentWalk, manual: Boolean): DocumentPassResult {
        val documents = walk.documents

        // ⚠⚠ **Withdrawal deletes the index**, before anything else and whatever else is true: a
        // user who switched this off asked for the copy of their documents' text to go, not to
        // stop growing. Only an explicit `false` deletes — a row that is merely absent is not a
        // user's act (`inferenceConsentWithdrawn`). ⚠ Before the no-index return: a realm-wide off
        // withdraws published text on a platform with no index too.
        if (sessionContext.inferenceConsentWithdrawn(CAPABILITY, deviceId())) {
            // ⚠ Behind the gate, as in [readiness]: a closed custody holds no index to delete.
            // ⚠ Guarded as in [readiness]: an index that cannot be deleted must not stop the withdrawal
            // of the realm's text, or every pass would end here and the marks would never go.
            if (index != null && storeGate.open(fromPass = true)) {
                try {
                    index.clear()
                } catch (failure: TextIndexOutOfStep) {
                    println("DocumentIndexPass -> the withdrawn index could not be deleted: ${failure.message}")
                }
            }
            dropLocalText()
            return DocumentPassResult(
                documentsWalked = documents.size,
                skippedNoConsent = documents.size,
                clearedOnWithdrawal = index != null,
                noIndex = index == null,
                mentions = deleteMentionsOnRealmWithdrawal(sessionContext),
                textWithdrawn = withdrawPublishedText(sessionContext, walk),
            )
        }
        // ⚠ These two returns withdraw too: a realm-wide `TEXT_IN_IMAGES` off on a device that never
        // switched documents on, or that has no index, still owes the OCR text it can place (§24.10).
        val index = index ?: return DocumentPassResult(
            documentsWalked = documents.size,
            noIndex = true,
            textWithdrawn = withdrawPublishedText(sessionContext, walk),
        )
        if (!sessionContext.hasInferenceConsent(CAPABILITY, deviceId())) {
            return DocumentPassResult(
                documentsWalked = documents.size,
                skippedNoConsent = documents.size,
                textWithdrawn = withdrawPublishedText(sessionContext, walk),
            )
        }
        withdrawalTried = emptySet()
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
        val mentionSession = mentions?.session(sessionContext)
        val textSession = syncedText?.session(sessionContext)
        // CS5-D6: text read out of pixels goes when its switch is explicitly off, before anything is read.
        result = result.copy(mentions = result.mentions + forgetWithdrawnOcrText(sessionContext, index, mentionSession))
        // §24.10: a realm-wide `TEXT_IN_IMAGES` off withdraws the OCR slots this walk can place.
        result = result.copy(textWithdrawn = withdrawPublishedText(sessionContext, walk))
        var reached = 0
        progress?.start(documents.size)
        // ⚠ A full disk fails every write. Without this each document would still be read and
        // extracted in full, only to be thrown away, on every pass.
        var writeFailuresInARow = 0
        for ((at, document) in documents.withIndex()) {
            // ⚠ Visited, not indexed: a pass over a current library must still move the bar.
            if (at > 0) progress?.advance(at)
            // ⚠ Per document, never cached: see the class note.
            if (!sessionContext.hasInferenceConsent(CAPABILITY, deviceId())) {
                result = result.copy(skippedNoConsent = result.skippedNoConsent + 1)
                reached++
                continue
            }
            if (sessionContext.isIndexingPaused(deviceId())) {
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
            // §24.10: another device's OCR text is indexed only with this device's `TEXT_IN_IMAGES`,
            // asked per document as the documents switch is above.
            val shares = textSession != null
            val ocrShares = shares && sessionContext.hasInferenceConsent(OCR_CAPABILITY, deviceId())
            val ocrMarked = ocrShares && textSession!!.isMarked(contentId, SyncedText.KIND_OCR)
            val layerMarked = shares && textSession!!.isMarked(contentId, SyncedText.KIND_LAYER)
            // ⚠⚠ The stamp BEFORE the bytes. This line is why a pass over an unchanged library
            // reads nothing, and why a file an extractor failed on is not retried.
            val stamp = stampFor(document, ocrMarked)
            val stored = index.stampOf(contentId)
            if (stored == stamp) {
                result = result.copy(alreadyCurrent = result.alreadyCurrent + 1)
                continue
            }
            // CS3-D5: a content another device published text for is indexed from that text, even
            // where the bytes are here, so every device searches identical text. ⚠ The OCR slot
            // first: it holds the whole document, its text-layer pages too (§24.10). ⚠ A document
            // this device reads pixels of is not indexed from a text layer while the bytes are here:
            // another device's layer may be a scan's empty one.
            var synced: SyncedTextRead? = null
            var syncedKind = SyncedText.KIND_OCR
            if (ocrMarked) synced = readSyncedText(sessionContext, document, contentId, SyncedText.KIND_OCR)
            // ⚠⚠ An OCR mark whose blob the relay does not hold yet (marked once journalled, a closed
            // Wi-Fi gate on the publisher): what is indexed instead is not OCR-current.
            val ocrMissing = ocrMarked && synced == SyncedTextRead.Missing
            if ((synced == null || synced == SyncedTextRead.Missing) && layerMarked && !document.readsPixels) {
                synced = readSyncedText(sessionContext, document, contentId, SyncedText.KIND_LAYER)
                syncedKind = SyncedText.KIND_LAYER
            }
            if (synced == SyncedTextRead.NotNow) {
                // ⚠⚠ Unstamped and not extracted: the text exists in the realm, and extracting here
                // instead would index this device's reading of it and leave that one stamped current.
                result = result.copy(awaitingText = result.awaitingText + 1)
                continue
            }
            // ⚠ Another device's OCR text from a reader that misses what this one adds: read here,
            // and only if the bytes are here, then published over it.
            val ownRead = if (synced is SyncedTextRead.Present && syncedKind == SyncedText.KIND_OCR &&
                document.rereadsSyncedOcr(synced.value.extractor)
            ) {
                readDocument(document).takeUnless { it == DocumentText.NotOnDevice }
            } else {
                null
            }
            var fromSync = synced is SyncedTextRead.Present && ownRead == null
            var outcome = if (ownRead != null) {
                ownRead
            } else if (synced is SyncedTextRead.Present) {
                synced.value.asOutcome(syncedKind)
            } else {
                readDocument(document)
            }
            // §24.10: the bytes of a document this device reads pixels of are elsewhere, and another
            // device published its text layer. Indexed from that, under a stamp that is never current.
            var layerOnly = false
            if (outcome == DocumentText.NotOnDevice && document.readsPixels && layerMarked) {
                if (stored == layerOnlyStamp(stamp)) {
                    // ⚠ Already indexed so, and still nothing new: no rewrite on every pass.
                    result = result.copy(alreadyCurrent = result.alreadyCurrent + 1)
                    continue
                }
                when (val layer = readSyncedText(sessionContext, document, contentId, SyncedText.KIND_LAYER)) {
                    SyncedTextRead.NotNow -> {
                        result = result.copy(awaitingText = result.awaitingText + 1)
                        continue
                    }
                    is SyncedTextRead.Present -> {
                        outcome = layer.value.asOutcome(SyncedText.KIND_LAYER)
                        fromSync = true
                        layerOnly = true
                    }
                    SyncedTextRead.Missing -> Unit
                }
            }
            // ⚠⚠ Text read out of pixels is kept only while `TEXT_IN_IMAGES` is on, asked NOW (CS5-D7):
            // the walk chose its OCR reader under consent, and a switch-off since must stop at this
            // document. Unstamped, and counted as a document consent kept out, so nothing is reconciled.
            if (outcome is DocumentText.Extracted && outcome.source == FileTextMatch.Sources.OCR &&
                !sessionContext.hasInferenceConsent(OCR_CAPABILITY, deviceId())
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
            // ⚠⚠ Never the OCR-current stamp over text that is not the OCR slot's: a pure scan's empty
            // layer would be stamped current for good, and its OCR text never read.
            var textStamp = when {
                layerOnly -> layerOnlyStamp(stamp)
                ocrMissing -> stampFor(document, ocrMarked = false)
                else -> stamp
            }
            // ⚠ Not for synced text: the device that published it wrote its mentions.
            if (mentionSession != null && !fromSync && outcome is DocumentText.Extracted && outcome.mentionText.isNotBlank()) {
                val written = writeMentions { mentionSession.replace(contentId, outcome.mentionText, outcome.mentionsFromPixels, outcome.mentionsNeedATotal) }
                if (written != null) result = result.copy(mentions = result.mentions + written)
                if (written == null || written.kept > 0) textStamp = document.extractor
            }
            // CS3-D5 cases 2 and 3: this device read the text out of the bytes, so it publishes it,
            // each kind to its own slot (§24.10). ⚠⚠ Never a failure, which another reader may do
            // better. Blank text is published ("nothing here" is a verdict others can use).
            // ⚠ A publish handed to nothing (the file moved on, sync went away) stores the bare
            // extractor stamp, so the next pass reads this content again and publishes once more.
            // One only journalled (a closed Wi-Fi gate, a full quota) has been handed over: the drain
            // uploads it, and re-reading the library every pass until then would be the waste.
            var published = 0
            // ⚠ The same condition as the stamp's synced half ([stampFor]), so a stamp says "published"
            // only where a publish was tried.
            if (shares && syncedText!!.store.canPublish() && !fromSync && outcome is DocumentText.Extracted) {
                val layerText = outcome.layerText()
                // ⚠ Not over another device's layer where this one read pixels: it did not read the
                // layer blob, and the first writer wins (CS3-D4).
                if (layerText != null && !(document.readsPixels && layerMarked)) {
                    if (publishText(sessionContext, textSession!!, document, contentId, SyncedText.KIND_LAYER, layerText, outcome.truncated)) {
                        published++
                    } else {
                        textStamp = document.extractor
                    }
                }
                // ⚠⚠ OCR text only with `TEXT_IN_IMAGES`, asked above for this document: its realm half
                // is what lets any device publish it. ⚠ Never blank, which is a photo with no text
                // in it: a mark and a blob for each would fill the realm (§24.10).
                if (outcome.source == FileTextMatch.Sources.OCR && ocrShares && outcome.text.isNotBlank()) {
                    if (publishText(sessionContext, textSession!!, document, contentId, SyncedText.KIND_OCR, outcome.text, outcome.truncated)) {
                        published++
                    } else {
                        textStamp = document.extractor
                    }
                }
            }
            // ⚠ Written first, counted second: a write the index refuses (it was cleared or rebuilt
            // under the pass — a realm reset) must not be reported as a document indexed. Every
            // later write would be refused the same way, so the pass stops there.
            val landed = try {
                when (outcome) {
                    is DocumentText.Extracted ->
                        if (outcome.text.isBlank()) {
                            index.markWithoutText(generation, contentId, textStamp)
                        } else {
                            index.put(generation, contentId, textStamp, outcome.text, outcome.source, outcome.truncated)
                        }
                    is DocumentText.Failed -> index.markWithoutText(generation, contentId, stamp)
                    // ⚠ Neither is stamped: the bytes may be here, or readable, next time.
                    DocumentText.NotOnDevice -> true
                    DocumentText.NoReader -> true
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
            if (fromSync) result = result.copy(fromSyncedText = result.fromSyncedText + 1)
            if (published > 0) result = result.copy(textPublished = result.textPublished + published)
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
            result = reconcile(sessionContext, index, documents, wholeLibrary, result, mentionSession, textSession)
            // ⚠⚠ The completed marker, under the same gate as the reconcile and for the same
            // reason: only a pass that reached the end of everything may say it has looked. A
            // partial walk, a pause, a deferral, a consent lost mid-pass or a write that did not
            // land leaves `notIndexed` standing (`drive-content-search.md` §17). Under the pass's
            // generation, so a realm reset during the pass is not marked over.
            // ⚠ Stricter than the reconcile: a read that FAILED (an I/O error, not a verdict on the
            // content) is no evidence of what the document holds, so a pass with one cannot say
            // "nothing matched" for it. `NotOnDevice` may: those bytes are elsewhere, by design.
            // ⚠ Nor with text that exists in the realm and could not be fetched (`awaitingText`): that is
            // a read that failed, not a document with nothing in it.
            val marked = result.readFailed == 0 && result.awaitingText == 0 && try {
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
        sessionContext: SessionContext,
        index: TextIndex,
        documents: List<IndexableDocument>,
        wholeLibrary: WholeDocumentLibrary,
        result: DocumentPassResult,
        mentionSession: AmountMentionWriter.Session?,
        textSession: SyncedText.Session?,
    ): DocumentPassResult {
        val walked = documents.mapTo(HashSet()) { it.filePath }
        val absent = HashMap<String, String>()
        var offset = 0
        while (true) {
            val page = index.links(RECONCILE_PAGE, offset)
            page.forEach { (path, contentId) -> if (path !in walked) absent[path] = contentId }
            if (page.size < RECONCILE_PAGE) break
            offset += page.size
        }
        var pathsForgotten = 0
        if (absent.isNotEmpty()) {
            // ⚠⚠ The point read must find the LINKED content there, not just a file: a document
            // walked only for its published text (no reader here) drops out of the walk once it is
            // overwritten with unmarked content, and a key-only check would keep the old text linked
            // for good. A file carrying other content is proof the link is stale.
            val live = try {
                wholeLibrary.stillLive.contentIdsAmong(sessionContext, absent.keys)
                    .filter { (path, contentId) -> absent[path] == contentId }.keys
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Throwable) {
                // ⚠ A store that cannot answer is not "all dead": drop nothing this pass.
                println("DocumentIndexPass -> reconcile skipped, liveness unanswered: $failure")
                return result
            }
            pathsForgotten = index.forgetPaths(absent.keys.filterNot { it in live })
        }
        // ⚠⚠ Orphaned mentions: the contents this index holds and no link points to any more — an
        // overwrite's old content, a deleted file's — gone by the two proofs above. Never "every
        // mention whose content is not linked here": a content this device never indexed may be a
        // file another device has and this one has not synced yet (A48). ⚠⚠ Their mentions go
        // FIRST, and when any could not be tombstoned the contents are kept this pass, so the next
        // complete pass finds them unlinked again and retries — the index is what remembers them.
        // ⚠⚠ The same two proofs forget the contents' text marks (CS3-D3), and a mark that could
        // not be tombstoned keeps its content the same way.
        var mentions = result.mentions
        if (mentionSession != null || textSession != null) {
            val unlinked = index.unlinkedContentIds()
            if (unlinked.isNotEmpty()) {
                var keep = false
                if (mentionSession != null) {
                    val forgotten = writeMentions { mentionSession.forget(unlinked) }
                    if (forgotten != null) mentions += forgotten
                    if (forgotten == null || forgotten.kept > 0) keep = true
                }
                if (textSession != null) {
                    val kept = try {
                        textSession.forget(unlinked)
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (failure: Throwable) {
                        println("DocumentIndexPass -> text marks not forgotten: $failure")
                        null
                    }
                    if (kept == null || kept.isNotEmpty()) keep = true
                }
                if (keep) return result.copy(pathsForgotten = pathsForgotten, mentions = mentions)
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
        sessionContext: SessionContext,
        index: TextIndex,
        session: AmountMentionWriter.Session? = null,
    ): AmountMentionWriter.Outcome {
        if (!sessionContext.inferenceConsentWithdrawn(OCR_CAPABILITY, deviceId())) return AmountMentionWriter.Outcome.NONE
        // §24.10: any OCR off, this device's own included, and it stops holding text read with OCR.
        // ⚠⚠ By the marks AND by this index's OCR contents, read before they are forgotten below:
        // under a realm-wide off another device may already have withdrawn and forgotten the marks,
        // and the copies this device fetched must still go.
        syncedText?.let { synced ->
            try {
                val indexed = try {
                    index.contentIdsFrom(FileTextMatch.Sources.OCR)
                } catch (_: TextIndexOutOfStep) {
                    emptyList()
                }
                synced.store.dropLocalCopies(
                    SyncedText.KIND_OCR,
                    synced.session(sessionContext).markedContentIds(SyncedText.KIND_OCR) + indexed,
                )
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Throwable) {
                println("DocumentIndexPass -> local OCR text not deleted: $failure")
            }
        }
        val writer = mentions
        val outcome = if (writer != null && sessionContext.inferenceRealmConsentWithdrawn(OCR_CAPABILITY)) {
            writeMentions { (session ?: writer.session(sessionContext)).deleteFromPixels() } ?: AmountMentionWriter.Outcome.NONE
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
    private fun deleteMentionsOnRealmWithdrawal(sessionContext: SessionContext): AmountMentionWriter.Outcome {
        val writer = mentions ?: return AmountMentionWriter.Outcome.NONE
        if (!sessionContext.inferenceRealmConsentWithdrawn(CAPABILITY)) return AmountMentionWriter.Outcome.NONE
        return writeMentions { writer.session(sessionContext).deleteAll() } ?: AmountMentionWriter.Outcome.NONE
    }

    /**
     * CS3-D6: under an explicit **realm** off, replaces each marked content's published text with a
     * withdrawn blob, then forgets its mark. Returns how many were withdrawn.
     *
     * ⚠⚠ The blob first, the mark second, and a mark whose blob could not be handed over is kept: the
     * mark is the only record of what to withdraw. ⚠ A device-level off withdraws nothing: the text
     * is the realm's, and another device may still hold the realm's consent.
     * ⚠⚠ A mark no file in the walk carries is **kept**, never forgotten: this device may not see the
     * file (trashed, not synced here yet), and the mark is the only record a device that does see it
     * will withdraw by. It is remembered as tried ([withdrawalTried]) instead, so it costs no more walks
     * in this process.
     */
    private suspend fun withdrawPublishedText(sessionContext: SessionContext, walk: DocumentWalk): Int {
        val synced = syncedText ?: return 0
        val kinds = withdrawnKinds(sessionContext)
        if (kinds.isEmpty()) return 0
        // ⚠⚠ Before anything is recorded as tried: with nothing to upload through, every mark would
        // be, and the withdrawal would wait for a restart rather than for sync to start.
        if (!synced.store.canPublish()) return 0
        return try {
            val session = synced.session(sessionContext)
            val pathOf = HashMap<String, String>()
            walk.documents.forEach { document ->
                document.contentId?.takeIf { it.isNotEmpty() }?.let { pathOf.getOrPut(it) { document.filePath } }
            }
            var count = 0
            val tried = HashSet<String>()
            for (kind in kinds) {
                val withdrawn = HashSet<String>()
                for (contentId in session.markedContentIds(kind)) {
                    val path = pathOf[contentId]
                    if (path == null) {
                        tried += triedKey(contentId, kind)
                        continue
                    }
                    val handedOver = try {
                        synced.store.withdraw(sessionContext, path, contentId, kind)
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (failure: Throwable) {
                        println("DocumentIndexPass -> published text not withdrawn: $failure")
                        false
                    }
                    if (handedOver) withdrawn += contentId else tried += triedKey(contentId, kind)
                }
                val kept = session.forget(withdrawn, listOf(kind))
                kept.mapTo(tried) { triedKey(it, kind) }
                count += (withdrawn - kept).size
            }
            withdrawalTried = withdrawalTried + tried
            count
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            println("DocumentIndexPass -> published text not withdrawn: $failure")
            0
        }
    }

    private fun triedKey(contentId: String, kind: String): String = "$contentId/$kind"

    /** Any off: this device stops holding synced text (A49). ⚠ Never the end of a pass. */
    private fun dropLocalText() {
        val synced = syncedText ?: return
        try {
            synced.store.dropLocalCopies()
        } catch (failure: Throwable) {
            println("DocumentIndexPass -> local synced text not deleted: $failure")
        }
    }

    /** ⚠ A read that throws is unanswered, never missing: nothing is published over it. */
    private suspend fun readSyncedText(
        sessionContext: SessionContext,
        document: IndexableDocument,
        contentId: String,
        kind: String,
    ): SyncedTextRead {
        val store = syncedText?.store ?: return SyncedTextRead.NotNow
        return try {
            store.read(sessionContext, document.filePath, contentId, kind)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            println("DocumentIndexPass -> synced text not read: $failure")
            SyncedTextRead.NotNow
        }
    }

    /**
     * The blob, then the mark (CS3-D4): a mark never names text that is not on its way to the relay.
     * ⚠⚠ **Every blob handed over is marked**, even if the switch went off meanwhile: the mark is how
     * the realm-wide withdrawal finds a blob (CS3-D6), so an unmarked one would outlive it.
     */
    private suspend fun publishText(
        sessionContext: SessionContext,
        textSession: SyncedText.Session,
        document: IndexableDocument,
        contentId: String,
        kind: String,
        text: String,
        truncated: Boolean,
    ): Boolean = try {
        val blob = SyncedDocumentText(text, document.extractor.token, truncated)
        syncedText!!.store.publish(sessionContext, document.filePath, contentId, kind, blob) &&
            run {
                textSession.mark(contentId, kind)
                true
            }
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (failure: Throwable) {
        println("DocumentIndexPass -> synced text not published: $failure")
        false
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
        DocumentText.NoReader -> copy(noReader = noReader + 1)
        is DocumentText.ReadFailed -> copy(readFailed = readFailed + 1)
    }

    private companion object {
        val CAPABILITY = InferenceCapability.TEXT_IN_DOCUMENTS

        /** Text read out of pixels: IN-D3's own capability for it (`drive-content-search.md` CS5-D4). */
        val OCR_CAPABILITY = InferenceCapability.TEXT_IN_IMAGES
        const val RECONCILE_PAGE = 500

        /** [layerOnlyStamp]'s mark. */
        const val LAYER_ONLY = "~layerOnly"

        /** Consecutive failed writes after which a pass stops: the disk will not recover mid-pass. */
        const val WRITE_FAILURES_THAT_END_A_PASS = 3
    }
}

/** Another device's text as the pass indexes it: OCR text is OCR's source (§24.10), so its switch governs it. */
private fun SyncedDocumentText.asOutcome(kind: String): DocumentText.Extracted = DocumentText.Extracted(
    text = text,
    source = if (kind == SyncedText.KIND_OCR) FileTextMatch.Sources.OCR else FileTextMatch.Sources.TEXT_LAYER,
    truncated = truncated,
)

/**
 * The text of this document's own text layer, for its layer slot (§24.10), or `null` where it has
 * none to speak of: an image. A scan's layer is empty, and is published so ("nothing here"); a mixed
 * PDF's is its text-layer pages alone (CS5-D10). ⚠ Blank OCR text is an image's: a PDF the engine
 * found nothing on reads as its text layer (CS5-D11).
 */
private fun DocumentText.Extracted.layerText(): String? = when {
    layerGiven -> layer
    source == FileTextMatch.Sources.TEXT_LAYER -> text
    mentionsNeedATotal || text.isBlank() -> null
    mentionsFromPixels -> ""
    else -> mentionText
}
