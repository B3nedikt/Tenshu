package app.tenshu.control.inference

import kotlinx.coroutines.flow.Flow

/** What this device's text index holds, read from the index (`drive-content-search.md` §17). */
data class DocumentIndexStanding(
    /** Documents whose words can be searched here. */
    val searchable: Int,
    /** A pass has been through the whole library (the index's completed-pass marker). */
    val passCompleted: Boolean,
)

/**
 * What the last document pass that ended in this process could not reach.
 *
 * @param notOnDevice documents whose bytes are not stored here: the pass does not download them
 * @param unreadable documents no extractor on this device reads (a PDF on a phone), or that failed
 * @param awaitingText documents whose text another device published and this one could not fetch
 *   just now (`drive-content-search.md` §24): searchable once it can.
 */
data class LastDocumentPass(val notOnDevice: Int, val unreadable: Int, val awaitingText: Int = 0)

/**
 * The document pass as Control's Models screen reads it, in-process — the proxy's runner, its
 * progress holder and its index, in this module's terms (`drive-content-search.md` §17).
 *
 * ⚠ An interface for [IndexProgressSource]'s reason: those live in `:inference-service-proxy`,
 * which this module must not see. `:control-shared-proxy` adapts them and binds this type. Starting
 * a pass is NOT here — it is the `startDocumentIndexPass` operation, like the image pass's
 * *Index now*.
 */
interface DocumentIndexSource {
    /** Whether this platform has a text index at all. ⚠ `false`: the screen draws no document row. */
    val indexedHere: Boolean

    /**
     * Whether the document pass here can read the text of a scan (`drive-content-search.md` CS5-D4):
     * Control on macOS, Drive on an iPhone. ⚠ Not what offers the `TEXT_IN_IMAGES` switch, which
     * every index offers (CS5-D22): only whether this device reads the pixels itself.
     */
    val readsTextInImages: Boolean get() = false

    /**
     * The running document pass, or `null` when none is. ⚠ `total = 0` while it waits for the slot
     * the photo pass holds, or walks the library. Never completes.
     */
    val progress: Flow<IndexPassPosition?>

    /** `null` until a document pass has ended in this process. Never completes. */
    val lastPass: Flow<LastDocumentPass?>

    /** Read now; `null` where there is no index or it cannot be read just now. */
    suspend fun standing(): DocumentIndexStanding?
}
