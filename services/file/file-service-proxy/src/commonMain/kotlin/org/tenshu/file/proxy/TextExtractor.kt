package org.tenshu.file.proxy

import kotlinx.coroutines.CancellationException
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.proxy.SessionContext

/**
 * **Getting the text out of a document** (`drive-content-search.md` CS-D3) — one implementation
 * per format family.
 *
 * ⚠ **Extraction is not inference, and lives here rather than in the inference service.** What a
 * file's format is, and how to read it, is file-service knowledge: an extractor uses the same
 * libraries on the same platforms as the `GetPreview` implementations beside it. The index, the
 * pass and the search op are the inference service's; the two meet in Control's `ProxyModule`
 * (`controlDocumentSource`), exactly as the image walk and the image pass do.
 *
 * ⚠⚠ **An extractor parses untrusted files inside the proxy process.** The contract every
 * implementation is held to:
 * - it is handed at most [maxBytes] of the file, whatever the file's size ([readAndExtract]
 *   enforces it — an implementation never opens the file itself);
 * - it returns [TextExtraction.Failed] for bytes it cannot read rather than throwing — and a
 *   throw is still caught and counted by its caller, never trusted to be absent;
 * - it holds no state between calls, so one hostile file cannot poison the next.
 */
interface TextExtractor {

    /** Stable id. With [version] it is the half of an index stamp that says who looked. */
    val id: String

    /**
     * ⚠ Raise it whenever the same bytes would yield other text: every document indexed by an
     * older version is read again by the next pass, and that is the only thing that makes a
     * fixed extractor reach the files the broken one indexed.
     */
    val version: Int

    val kind: TextKind

    /**
     * The size cap: at most this many bytes of a file are read. What a longer file then comes to
     * is the extractor's answer to `cutShort` — a format readable from a prefix is indexed up to
     * here and marked truncated; one that is not (a PDF) is refused.
     */
    val maxBytes: Int

    /**
     * Whether a file cut at [maxBytes] still gives its whole text: a reader of metadata that sits at
     * the front of the file, such as a photo's caption. ⚠ `false` for every reader of a document's
     * body, where a cut file's text is its start and is marked truncated.
     */
    val prefixIsWhole: Boolean get() = false

    /** Whether this extractor reads files called [fileName]. The **name**'s answer, as for images. */
    fun handles(fileName: String): Boolean

    /**
     * @param cutShort [bytes] is the first [maxBytes] of a longer file, so it may end mid-character.
     */
    fun extract(bytes: ByteArray, cutShort: Boolean): TextExtraction
}

/** Where a document's text comes from. ⚠ Mapped to `FileTextMatch.Sources` where the services meet. */
enum class TextKind {
    /** The document's own text: a text file, the text layer of a PDF. */
    TEXT_LAYER,

    /** Read out of pixels by a model. */
    OCR,
}

sealed interface TextExtraction {
    /**
     * @property kind where this text came from, when the extractor can say per document: a PDF
     *   reader that OCRs its scanned pages answers [TextKind.OCR] for a document any page of which
     *   was read from pixels. `null` is the extractor's own [TextExtractor.kind].
     * @property mentionText the text amounts and dates are read from, when that is not all of
     *   [text]: a PDF with a text layer AND scanned pages gives its text layer alone, so every
     *   device finds the same amounts in it whether or not it reads scans (CS5-D10). `null` is [text].
     * @property mentionsNeedATotal its amounts count only when the rules find a total among them: an
     *   image's text is anything a camera saw, and only a receipt's amounts are money spent (CS5-D13).
     *   ⚠⚠ What withdrawing `TEXT_IN_IMAGES` deletes is found by this (`drive-content-search.md` CS5-D6).
     * @property layerGiven the extractor says itself what goes in the file's text-layer slot, as
     *   [layer], instead of the pass deriving it from [kind]: an image's caption
     *   (`photos-embedded-captions.md` CAP-D4). ⚠ [layer] `null` with this set means *no layer*, so
     *   nothing is published for a photo with no caption.
     */
    data class Text(
        val text: String,
        val truncated: Boolean = false,
        val kind: TextKind? = null,
        val mentionText: String? = null,
        val mentionsNeedATotal: Boolean = false,
        val layerGiven: Boolean = false,
        val layer: String? = null,
        /**
         * [mentionText] was read from pixels, though it is given: the OCR text of a photo whose
         * document text also holds its caption. ⚠⚠ Without it a given [mentionText] reads as a text
         * layer's, and the pixel mark a `TEXT_IN_IMAGES` off deletes by (CS5-D6) is lost.
         */
        val mentionTextFromPixels: Boolean = false,
    ) : TextExtraction

    /** The bytes are not something this extractor can read. [reason] is for a log line. */
    data class Failed(val reason: String) : TextExtraction

    /**
     * Nothing could be said about these bytes THIS time: memory ran out, or the time ran out before
     * anything was read.
     *
     * ⚠⚠ Not [Failed], and the difference is permanent. A [Failed] document is stamped and never
     * read again until the extractor's version moves; a moment's memory pressure must not be that
     * verdict. This one is left unstamped, and the next pass asks again.
     */
    data class NotNow(val reason: String) : TextExtraction
}

/**
 * The extractors a build has, asked in order. ⚠ The first that [TextExtractor.handles] a name
 * wins, so a more specific extractor goes before a more general one.
 */
class TextExtractors(private val extractors: List<TextExtractor>) {

    /** Every extractor, in the order [forName] asks them. */
    val all: List<TextExtractor> get() = extractors

    fun forName(fileName: String): TextExtractor? = extractors.firstOrNull { it.handles(fileName) }

    companion object {
        /** What every platform reads, in common code: plain text and Office documents. */
        val Default: TextExtractors =
            TextExtractors(listOf(PlainTextExtractor(), OfficeTextExtractor(), EmbeddedCaptionTextExtractor()))
    }
}

/** What reading one file and extracting its text came to — see [readAndExtract]. */
sealed interface IndexText {
    /** [TextExtraction.Text]'s fields; [mentionText] `null` is [text]. */
    data class Extracted(
        val text: String,
        val kind: TextKind,
        val truncated: Boolean,
        val mentionText: String? = null,
        val mentionsNeedATotal: Boolean = false,
        /** [TextExtraction.Text.layerGiven]. */
        val layerGiven: Boolean = false,
        val layer: String? = null,
        /** [TextExtraction.Text.mentionTextFromPixels]. */
        val mentionTextFromPixels: Boolean = false,
    ) : IndexText

    /** The file's bytes are not on this device. ⚠ Never fetched: see [readAndExtract]. */
    data object NotOnDevice : IndexText

    /** The bytes are here and the read failed. Says nothing about the content. */
    data class ReadFailed(val reason: String) : IndexText

    /** The extractor could not read the content, or threw. A verdict on these bytes. */
    data class Failed(val reason: String) : IndexText
}

/**
 * Reads at most [TextExtractor.maxBytes] of [filePath] from this device and extracts its text —
 * the document counterpart of [previewForIndex].
 *
 * ⚠⚠ **Local bytes only, and that is the limit of device-local indexing.** The image pass falls
 * back to a small preview rung when an original is not here; text has no such rung, and pulling
 * the original would download a library to index it. A file stored only on the relay is
 * [IndexText.NotOnDevice] — counted by the pass, never fetched (`drive-content-search.md` §2).
 *
 * ⚠⚠ **The cap is applied before the read**, with a ranged read: a 2 GB log file costs
 * [TextExtractor.maxBytes] of heap, not 2 GB.
 *
 * ⚠ A read that throws and an extractor that throws are different answers — only the second is a
 * fact about the content, so only the second may be remembered against it.
 */
fun TextExtractor.readAndExtract(files: FileDatabase, filePath: String): IndexText {
    val bytes: ByteArray
    val cutShort: Boolean
    try {
        // ⚠ Stat first: `readBytes` on a missing file logs a warning on Android, and a document
        // stored only on the relay is the common case on a phone.
        val size = files.fileSize(filePath) ?: return IndexText.NotOnDevice
        cutShort = size > maxBytes
        bytes = files.readBytesRange(filePath, 0L, maxBytes) ?: return IndexText.NotOnDevice
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (failure: Throwable) {
        return IndexText.ReadFailed(failure::class.simpleName ?: "read failed")
    }
    // ⚠ Whatever the store returned: never more than the cap reaches a parser.
    val capped = if (bytes.size > maxBytes) bytes.copyOf(maxBytes) else bytes
    return try {
        when (val extraction = extract(capped, cutShort)) {
            is TextExtraction.Text -> IndexText.Extracted(
                extraction.text,
                extraction.kind ?: kind,
                // ⚠ A reader of front-of-file metadata has its whole answer in the prefix: a photo
                // larger than its cap is not a truncated caption.
                extraction.truncated || (cutShort && !prefixIsWhole),
                extraction.mentionText,
                extraction.mentionsNeedATotal,
                extraction.layerGiven,
                extraction.layer,
                extraction.mentionTextFromPixels,
            )
            is TextExtraction.Failed -> IndexText.Failed(extraction.reason)
            // ⚠ `ReadFailed` is the pass's unstamped outcome: looked at again next time.
            is TextExtraction.NotNow -> IndexText.ReadFailed(extraction.reason)
        }
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (failure: Throwable) {
        // ⚠⚠ A parser that throws on a hostile file must cost one counted document, not a pass.
        IndexText.Failed("threw: ${failure::class.simpleName}")
    }
}

/**
 * [readAndExtract], held to the content a walk saw: the read every document pass makes, on every
 * platform that reads bytes (Control's `controlDocumentSource`, and a browser's since CS-6b,
 * `drive-content-search.md` §27.7). One function, so the guards below are the same code everywhere.
 *
 * ⚠⚠ **The bytes are read by PATH, the outcome is stored by the CONTENT ID the walk saw.** A file
 * overwritten between the two would have its new text, or its new failure to parse, filed under its
 * old content, and every other file sharing that content (a copy) would then be searchable by words
 * it does not contain, or never indexed at all, for good, because the stamp says it is current. So
 * the path is asked again after the read, and a document that moved on is
 * [IndexText.ReadFailed]: unstamped, and read again by the next pass. ⚠ A liveness read that cannot
 * answer is the same "wait", never a verdict on the document.
 *
 * ⚠⚠ **The row AND the bytes:** an upload writes the bytes before it saves the row, so the row alone
 * cannot see an overwrite in flight ([confirmsContent]). And the file as it stood when it was read
 * (size and modification time, asked before and after): an A-B-A, bytes that change and change back
 * between the read and the hash, would otherwise pass the hash with text from the bytes in between.
 *
 * @param confirm whether the bytes just read are still [contentId]'s. A seam for a test; production
 *   is [confirmsContent].
 */
suspend fun SessionContext.readConfirmedText(
    files: FileDatabase,
    filePath: String,
    contentId: String?,
    extractor: TextExtractor,
    confirm: suspend (SessionContext, FileDatabase, String, String) -> Boolean =
        { context, store, path, id -> context.confirmsContent(store, path, id) },
): IndexText {
    val before = files.fileSize(filePath) to files.lastModifiedMs(filePath)
    val read = extractor.readAndExtract(files, filePath)
    // ⚠ Only an outcome that would be stamped needs the proof; the others are read again anyway.
    val stamps = read is IndexText.Extracted || read is IndexText.Failed
    val moved = stamps && try {
        !confirm(this, files, filePath, contentId ?: "") ||
            (files.fileSize(filePath) to files.lastModifiedMs(filePath)) != before
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (_: Throwable) {
        // ⚠ Anything at all: thrown out of here it would reach the pass as an extractor failure and
        // be STAMPED under the walk's content, the wrong direction.
        true
    }
    return if (moved) IndexText.ReadFailed(MOVED_WHILE_READ) else read
}

/** [readConfirmedText]'s reason for a document that moved on while it was read. */
const val MOVED_WHILE_READ: String = "the file changed, or could not be confirmed, while it was being read"
