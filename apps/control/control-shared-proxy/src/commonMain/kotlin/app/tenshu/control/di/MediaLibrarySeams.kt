package app.tenshu.control.di

import org.tenshu.core.TByteArray
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.file.FileCategory
import org.tenshu.core.file.fileCategoryForName
import org.tenshu.core.file.isCameraRawName
import org.tenshu.file.proxy.CaptionedImageOcrExtractor
import org.tenshu.file.proxy.IndexText
import org.tenshu.file.proxy.MeteredNetworkSignal
import org.tenshu.file.proxy.TextExtractors
import org.tenshu.file.proxy.confirmsContent
import org.tenshu.file.proxy.TextKind
import org.tenshu.file.proxy.liveContentIdsAt
import org.tenshu.file.proxy.livePathsAmong
import org.tenshu.file.proxy.previewForIndex
import org.tenshu.file.proxy.largePreviewBackfillDone
import org.tenshu.file.proxy.readConfirmedText
import org.tenshu.file.proxy.walkDocumentLibrary
import org.tenshu.file.proxy.walkImageLibrary
import org.tenshu.inference.FileTextMatch
import org.tenshu.inference.proxy.DocumentSource
import org.tenshu.inference.proxy.DocumentText
import org.tenshu.inference.proxy.DocumentWalk
import org.tenshu.inference.proxy.ExtractorStamp
import org.tenshu.inference.proxy.IndexableDocument
import org.tenshu.inference.proxy.IndexableMedia
import org.tenshu.inference.proxy.LiveDocuments
import org.tenshu.inference.proxy.LivePaths
import org.tenshu.inference.proxy.MediaSource
import org.tenshu.inference.proxy.MediaWalk
import org.tenshu.inference.proxy.PreviewBytes

/**
 * The two places `:inference-service-proxy` meets the file tree, as named functions rather than
 * lambdas inside `ProxyModule` — so a test builds **the production seams**, not a copy of them
 * (P0f-b PR-1, `media-processing-pipeline-sweep.md` §6.4.1).
 *
 * ⚠⚠ Composition across services is CONTROL's job, not a service's: `:inference-service-proxy`
 * depends on no other service, the file-tree knowledge lives in `:file-service-proxy`, and the two
 * meet here.
 */

/**
 * Which stored paths still name a live, untrashed `File` — the read filter `faceGroups` and
 * `photosLike` apply, and the reconcile's second proof (P0f-a's mechanism, wired by P0f-b PR-1).
 *
 * ⚠⚠ **One predicate, one realm.** It answers against the op's own `SessionContext`, and every
 * session a proxy mints shares that proxy's one `Database` and base context (`ClientRegistry`), so
 * the People read from Photos, a Mia search and the scheduled pass's walk all see the same personal
 * `File` rows. A shared realm's files are `SharedFile` rows under `"$realmId::"` keys, never
 * `File` rows at a path, and the walk never reaches them either — so the stores hold only personal
 * paths, and this asks only about personal paths. `MediaLibrarySeamsTest` pins it across sessions.
 *
 * ⚠⚠ **A store that cannot answer throws, never "all dead"** ([org.tenshu.file.proxy.LivenessUnanswered]):
 * the reads then fail visibly and the reconcile drops nothing.
 */
val fileLivePaths: LivePaths = LivePaths { sessionContext, paths -> sessionContext.livePathsAmong(paths) }

/**
 * Control's library source for the index pass (IN-D6), and **the only list a pass may reconcile
 * against** (P0f-a's B1, wired by P0f-b PR-1).
 *
 * ⚠⚠ [MediaSource.walk] answers [MediaWalk.complete] only when [walkImageLibrary] says it read the
 * whole tree, and then always with [livePaths] as the second proof per absent path — a walk is not
 * a snapshot (a `MoveFile` unlinks before it saves). Anything less is [MediaWalk.partial], which
 * reconciles nothing. Before PR-1 this source overrode only `media()`, so `walk` took its partial
 * default and no pass in production ever erased a deleted photograph's template.
 *
 * ⚠ The byte read stays LAZY: `MediaIndexer` checks the staleness stamp before calling it, so a
 * re-run over an already-indexed library costs a stamp read per photo rather than a file read.
 *
 * @param metered contributed per platform; `null` means "cannot tell", which allows the pull — the
 *   documented default for this seam (desktop is unmetered by construction).
 */
fun controlMediaSource(
    files: FileDatabase,
    metered: MeteredNetworkSignal?,
    livePaths: LivePaths,
    /**
     * SS-D12 (`suite-sync-status.md` §14.5): whether the pass may pull a preview **yet** — `false`
     * until this device's `LARGE` preview backfill has accounted for every still once, so the cheap
     * pass makes the grid recognisable before indexing spends the network on `XLARGE` rungs.
     * ⚠ `null` allows: a platform that does not run the backfill (iOS today) must not stop indexing
     * for ever behind a pass that never comes.
     */
    previewPullGate: IndexPreviewPullGate? = null,
): MediaSource = object : MediaSource {

    override suspend fun media(sessionContext: SessionContext): List<IndexableMedia> =
        walk(sessionContext).media

    override suspend fun walk(sessionContext: SessionContext): MediaWalk {
        val library = sessionContext.walkImageLibrary()
        val media = library.paths.map { path -> sessionContext.indexable(files, metered, previewPullGate, path) }
        return if (library.complete) MediaWalk.complete(media, livePaths) else MediaWalk.partial(media)
    }

    /**
     * ⚠⚠ Point reads only (IN-D6a's batch): one row lookup per path through [livePaths], never the
     * tree. A path that is no image, trashed or not a live `File` row any more is not returned.
     */
    override suspend fun mediaAt(sessionContext: SessionContext, paths: Collection<String>): List<IndexableMedia> {
        val images = paths.filter { fileCategoryForName(it.substringAfterLast('/')) == FileCategory.Image }
        val live = livePaths.live(sessionContext, images)
        return images.filter { it in live }.map { path -> sessionContext.indexable(files, metered, previewPullGate, path) }
    }
}

/** What the upload itself decodes whole at most (its `DERIVED_FROM_WHOLE_FILE_MAX_BYTES`). */
private const val MAX_INDEXED_ORIGINAL_BYTES = 256L * 1024 * 1024

private fun SessionContext.indexable(
    files: FileDatabase,
    metered: MeteredNetworkSignal?,
    previewPullGate: IndexPreviewPullGate?,
    path: String,
): IndexableMedia = IndexableMedia(
    filePath = path,
    // ⚠ Stat first: `readBytes` on a missing file logs a warning on Android, and a photo stored
    // only on the relay is the COMMON case on a device that does not hold full copies — 1,290
    // warnings per pass on the maintainer's phone.
    // ⚠ Typed local: a bare `?.get()` here resolves against an unrelated operator.
    // ⚠⚠ A camera raw is indexed from its preview, never its original: `javax.imageio` reads a raw's IFD 0
    // thumbnail (160 × 120 in a NEF) as the photograph, and a phone would load a 25–60 MB file to decode it.
    // Its preview is the rung a desktop with a raw codec minted (`desktop-windows-port.md` §3.13); without
    // one the photo waits, unindexed, rather than being indexed from a stamp.
    // ⚠⚠ Nor a file over the decode budget: the read throws for one larger than an array, and that
    // throw ends the whole index pass, at the same file every time.
    bytes = {
        val size = files.fileSize(path)
        if (isCameraRawName(path) || size == null || size > MAX_INDEXED_ORIGINAL_BYTES) null
        else (files.readBytes(path) as TByteArray?)?.get()
    },
    // 2026-09-27: a photo whose original is not here is indexed from its preview.
    // ⚠ A pull is a network fetch, so never on a metered connection.
    preview = {
        previewForIndex(
            fileDatabase = files,
            filePath = path,
            // ⚠ SS-D12: and not before the LARGE pass is done — a stored XLARGE is still used.
            mayPull = metered?.isMetered() != true && previewPullGate?.mayPull(this) != false,
        )?.let { PreviewBytes(it.bytes) }
    },
)

/**
 * Whether the index pass may pull previews from the relay yet (SS-D12, `suite-sync-status.md`
 * §14.5): the `LARGE` preview backfill runs first. Contributed per platform where that backfill
 * runs; absent allows.
 */
fun interface IndexPreviewPullGate {
    fun mayPull(sessionContext: SessionContext): Boolean
}

/**
 * The gate as Android and desktop contribute it: open once this device's preview backfill marker is
 * written (`largePreviewBackfillDone`). ⚠ An unknown device id opens it — the pass cannot run
 * without one, and indexing must not wait on a pass that cannot run.
 */
fun largePreviewBackfillPullGate(deviceId: () -> String?): IndexPreviewPullGate =
    IndexPreviewPullGate { sessionContext ->
        val device = deviceId() ?: return@IndexPreviewPullGate true
        sessionContext.largePreviewBackfillDone(device)
    }

/**
 * Which paths still name a live, untrashed file **and what content each carries now** — the read
 * filter `filesContaining` applies to every result, and the document reconcile's second proof
 * (`drive-content-search.md` CS-1).
 *
 * ⚠⚠ [fileLivePaths] with a content id, and the id is the point: a text result quotes the
 * document, so a path that is still live but was overwritten since it was indexed must not be
 * answered with the old text. One predicate, one realm, for [fileLivePaths]'s reason.
 *
 * ⚠⚠ A store that cannot answer throws ([org.tenshu.file.proxy.LivenessUnanswered]), never "all dead".
 */
val fileLiveDocuments: LiveDocuments =
    LiveDocuments { sessionContext, paths -> sessionContext.liveContentIdsAt(paths) }

/**
 * Control's library source for the document pass (`drive-content-search.md` CS-D3): the file
 * tree's walk and the extractors, both `:file-service-proxy`'s, handed to `:inference-service-proxy`
 * as the documents it may index. The [controlMediaSource] of text.
 *
 * ⚠⚠ **Which files are documents is the extractors' answer**, asked per file name: the walk
 * returns exactly the files some extractor in [extractors] reads, so adding a format is adding an
 * extractor, and there is no second list of extensions to forget.
 *
 * ⚠⚠ **The read stays LAZY and LOCAL.** `DocumentIndexer` checks the content's stamp before it
 * calls [IndexableDocument.text], so a pass over an indexed library reads no bytes; and
 * [readAndExtract] reads only what is on this device — a document stored only on the relay is
 * counted, never fetched (there is no `metered` parameter here because there is no pull).
 *
 * ⚠ [DocumentWalk.complete] only when the walk read the whole tree, and then always with
 * [liveDocuments] as the second proof per absent path. Anything less reconciles nothing.
 *
 * ⚠⚠ **OCR is chosen per walk** (`drive-content-search.md` CS5-D5): [ocrExtractors] read the walk's
 * documents only while [ocrAllowed] answers yes, and their ids differ from [extractors]', so every
 * stamp says which set read it. ⚠ Asked again before each OCR read (CS5-D7): a switch-off mid-walk
 * leaves the document unread, never read from pixels without consent. ⚠ [ocrExtractors] itself is
 * asked per walk too: where the engine is a downloaded model, it is there from the first walk after
 * the download (CS5-D25).
 *
 * ⚠ [walks] narrows the walk to the names a graph's index is for (`photos-ios-text-search.md`
 * PTS-D2: Photos' iOS index holds photos only). It is asked before any extractor, and a name it
 * refuses is never listed, read or counted, marked or not.
 */
fun controlDocumentSource(
    files: FileDatabase,
    extractors: TextExtractors,
    liveDocuments: LiveDocuments,
    /** The extractors with OCR, or `null` while this device cannot read scans. Asked once per walk. */
    ocrExtractors: () -> TextExtractors? = { null },
    /** Whether `TEXT_IN_IMAGES` is on for this realm and this device, asked per walk and per read. */
    ocrAllowed: suspend (SessionContext) -> Boolean = { false },
    /**
     * The contents another device published text for (`drive-content-search.md` §24.9). ⚠⚠ A file
     * among them is walked even where no reader here takes its format, so a phone with no PDF reader
     * indexes, and can withdraw, a PDF a desktop read. Asked once per walk.
     */
    markedContents: suspend (SessionContext) -> Set<String> = { emptySet() },
    /** Which file names this graph indexes at all; every name by default. */
    walks: DocumentWalkScope = DocumentWalkScope.EVERYTHING,
    /** Whether the bytes just read are still the walk's content. A seam for a test; production is [confirmsContent]. */
    confirm: suspend (SessionContext, FileDatabase, String, String) -> Boolean =
        { context, store, path, contentId -> context.confirmsContent(store, path, contentId) },
): DocumentSource = DocumentSource { sessionContext ->
    val ocr = ocrExtractors()
    val readsPixels = ocr != null && ocrAllowed(sessionContext)
    // ⚠⚠ The OCR set goes first, so its image reader takes every photo from the plain set's caption
    // reader: it carries the caption itself (`photos-embedded-captions.md` CAP-D4). Wrapped here,
    // where every OCR set passes, so no platform's set can forget it.
    val set = if (readsPixels) TextExtractors(CaptionedImageOcrExtractor.wrapImageReaders(ocr!!.all)) else extractors
    val marked = markedContents(sessionContext)
    val library = sessionContext.walkDocumentLibrary { name, contentId ->
        walks.walks(name) && (set.forName(name) != null || (contentId != null && contentId in marked))
    }
    val documents = library.files.mapNotNull { file ->
        // ⚠ Asked again per file rather than carried out of the walk: the walk's predicate and
        // this lookup are the same function, so they cannot disagree.
        val extractor = set.forName(file.path.substringAfterLast('/'))
            ?: return@mapNotNull IndexableDocument(
                filePath = file.path,
                contentId = file.contentId,
                extractor = NO_READER,
                text = { DocumentText.NoReader },
            )
        IndexableDocument(
            filePath = file.path,
            contentId = file.contentId,
            extractor = ExtractorStamp(extractor.id, extractor.version),
            readsPixels = readsPixels && extractors.all.none { it.id == extractor.id },
            // ⚠ A photo OCR'd before the caption was read: its synced OCR text has no caption.
            rereadsSyncedOcr = if (extractor is CaptionedImageOcrExtractor) {
                { producer -> !CaptionedImageOcrExtractor.carriesCaption(producer) }
            } else {
                { false }
            },
            text = text@{
                // ⚠ Only a reader the plain set does not have: a text file reads the same either way.
                if (readsPixels && extractors.all.none { it.id == extractor.id } && !ocrAllowed(sessionContext)) {
                    return@text DocumentText.ReadFailed("text in images was switched off during the walk")
                }
                // ⚠⚠ The read every platform makes, held to the walk's content (`readConfirmedText`):
                // a file that moved on while it was read is ReadFailed, never stamped.
                val read = sessionContext.readConfirmedText(files, file.path, file.contentId, extractor, confirm)
                when {
                    read is IndexText.Extracted -> DocumentText.Extracted(
                        text = read.text,
                        source = read.kind.asSource(),
                        truncated = read.truncated,
                        mentionText = read.mentionText ?: read.text,
                        mentionsFromPixels = read.kind == TextKind.OCR && (read.mentionText == null || read.mentionTextFromPixels),
                                mentionsNeedATotal = read.mentionsNeedATotal,
                        layerGiven = read.layerGiven,
                        layer = read.layer,
                    )
                    read is IndexText.Failed -> DocumentText.Failed(read.reason)
                    read is IndexText.ReadFailed -> DocumentText.ReadFailed(read.reason)
                    else -> DocumentText.NotOnDevice
                }
            },
        )
    }
    if (library.complete) DocumentWalk.complete(documents, liveDocuments) else DocumentWalk.partial(documents)
}

/**
 * Which file names a graph's document pass walks (`photos-ios-text-search.md` PTS-D2). Every name,
 * unless the graph binds one: Photos' iOS graph walks the photos alone, so its copy of the index
 * never holds a document's words.
 */
fun interface DocumentWalkScope {
    fun walks(fileName: String): Boolean

    companion object {
        val EVERYTHING: DocumentWalkScope = DocumentWalkScope { true }
    }
}

/** ⚠ Exhaustive on purpose: a new [TextKind] with no wire token is a compile error here. */
private fun TextKind.asSource(): String = when (this) {
    TextKind.TEXT_LAYER -> FileTextMatch.Sources.TEXT_LAYER
    TextKind.OCR -> FileTextMatch.Sources.OCR
}

/** The stamp of a document walked for its published text alone: no reader here takes its format. */
private val NO_READER = org.tenshu.inference.proxy.ExtractorStamp("noReader", 1)

/** The Koin name a platform module binds its own [org.tenshu.file.proxy.TextExtractor]s under. */
const val PLATFORM_TEXT_EXTRACTORS: String = "platformTextExtractors"

/**
 * The Koin name a platform module binds its extractors that can also read scans under (CS5-D4):
 * each replaces the one of [PLATFORM_TEXT_EXTRACTORS] for the same format. ⚠ Asked per walk: where
 * the engine is a downloaded model (CS-5c) the list is empty until it lands (CS5-D25). Absent where
 * no engine can run at all.
 */
const val PLATFORM_OCR_TEXT_EXTRACTORS: String = "platformOcrTextExtractors"

/** The Koin name of the downloaded text-recognition engine (`drive-content-search.md` §26), where one runs. */
const val TEXT_RECOGNISER: String = "textRecogniser"
