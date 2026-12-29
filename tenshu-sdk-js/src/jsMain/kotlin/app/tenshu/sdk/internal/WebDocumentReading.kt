package app.tenshu.sdk.internal

import kotlinx.coroutines.yield
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.file.proxy.IndexText
import org.tenshu.file.proxy.TextExtractor
import org.tenshu.file.proxy.TextExtractors
import org.tenshu.file.proxy.TextKind
import org.tenshu.file.proxy.confirmsContent
import org.tenshu.file.proxy.readConfirmedText
import org.tenshu.file.proxy.walkDocumentLibrary
import org.tenshu.inference.FileTextMatch
import org.tenshu.inference.proxy.DocumentText
import org.tenshu.inference.proxy.DocumentWalk
import org.tenshu.inference.proxy.ExtractorStamp
import org.tenshu.inference.proxy.IndexableDocument
import org.tenshu.inference.proxy.LiveDocuments

/**
 * What a browser reads itself (`drive-content-search.md` §27.7, CS-6b): the files whose bytes this
 * browser's file store holds (an upload, or a file opened here), in the formats a common-code reader
 * takes, and nothing else.
 *
 * ⚠⚠ **The readers are [TextExtractors.Default], the list every native device starts from** (CS6-D12):
 * plain text and Office (CS-4), the same ids, versions and caps. So the text a browser publishes for a
 * content is the text any native device would publish for it, and two publishers racing on one content
 * write the same words (CS6-D11). ⚠ Never a reader only the web has: that would make the race a
 * disagreement. A PDF has no reader here (CS6-D12), so the browser never publishes over the text
 * layer a native PDF reader writes.
 *
 * ⚠⚠ **The pass is the native one.** A document built here goes to the same `DocumentIndexer` as
 * CS-6a's, which decides per document whether to read published text, read the bytes or wait, and
 * publishes (blob, then mark) only where no mark stands or its blob is missing (CS3-D4, CS3-D5).
 */
internal object WebDocumentReading {

    /** The readers a browser runs: every platform's common ones, never a list of its own. */
    val extractors: TextExtractors = TextExtractors.Default

    /**
     * ⚠⚠ The most a browser hands one reader (CS6-D13). Extraction is synchronous and runs on the
     * page's only thread: a 32 MiB workbook (the Office reader's own cap, CS4-D4) would hold the tab
     * for as long as it inflates and scans. A file past this is left to a native device: counted as no
     * reader here, never stamped and never published. ⚠ Compared with what the reader would read, so a
     * long text file (read as its first MiB, as everywhere) is still read and gives the same text.
     */
    const val MAX_READ_BYTES: Long = 8L shl 20

    /**
     * Every live file a reader here takes by name, and every one carrying a content another device
     * published text for: the shape of Control's walk (`controlDocumentSource`), with the browser's
     * readers. ⚠ A file whose bytes are not here is walked too, as natively: it is linked (so a rename
     * keeps its text), counted `notOnDevice`, and never fetched.
     */
    fun walk(
        sessionContext: SessionContext,
        files: FileDatabase,
        marked: Set<String>,
        liveDocuments: LiveDocuments,
    ): DocumentWalk {
        val library = sessionContext.walkDocumentLibrary { name, contentId ->
            extractors.forName(name) != null || (contentId != null && contentId in marked)
        }
        val documents = library.files.map { file -> document(sessionContext, files, file.path, file.contentId) }
        return if (library.complete) DocumentWalk.complete(documents, liveDocuments) else DocumentWalk.partial(documents)
    }

    /**
     * The file at [path] as one document: read here when a reader takes its name, published text
     * alone otherwise. `null` when no reader takes it (an upload the browser has nothing to say about).
     */
    fun uploaded(sessionContext: SessionContext, files: FileDatabase, path: String, contentId: String): IndexableDocument? {
        if (extractors.forName(path.substringAfterLast('/')) == null) return null
        return document(sessionContext, files, path, contentId)
    }

    private fun document(sessionContext: SessionContext, files: FileDatabase, path: String, contentId: String?): IndexableDocument {
        val extractor = extractors.forName(path.substringAfterLast('/'))
            ?: return IndexableDocument(filePath = path, contentId = contentId, extractor = NO_READER, text = { DocumentText.NoReader })
        return IndexableDocument(
            filePath = path,
            contentId = contentId,
            extractor = ExtractorStamp(extractor.id, extractor.version),
            text = { read(sessionContext, files, path, contentId, extractor) },
        )
    }

    /** Runs as a read begins, past the pass's consent check: a test holds it there. Never set in production. */
    internal var beforeReadForTest: (suspend (path: String) -> Unit)? = null

    /**
     * The bytes here, read by the common reader under the common guards (`readConfirmedText`).
     *
     * @param confirm whether the bytes read are still [contentId]'s. A seam for a test.
     */
    suspend fun read(
        sessionContext: SessionContext,
        files: FileDatabase,
        path: String,
        contentId: String?,
        extractor: TextExtractor,
        maxReadBytes: Long = MAX_READ_BYTES,
        confirm: suspend (SessionContext, FileDatabase, String, String) -> Boolean =
            { context, store, at, id -> context.confirmsContent(store, at, id) },
    ): DocumentText {
        // ⚠ Between documents, not inside one: other work in the tab runs before the next read.
        yield()
        beforeReadForTest?.invoke(path)
        val size = files.fileSize(path) ?: return DocumentText.NotOnDevice
        // ⚠⚠ The cap BEFORE the read (CS6-D13): a large workbook costs a stat, not a tab.
        if (minOf(size, extractor.maxBytes.toLong()) > maxReadBytes) return DocumentText.NoReader
        return when (val read = sessionContext.readConfirmedText(files, path, contentId, extractor, confirm)) {
            is IndexText.Extracted -> DocumentText.Extracted(
                text = read.text,
                source = read.kind.asSource(),
                truncated = read.truncated,
                mentionText = read.mentionText ?: read.text,
                mentionsFromPixels = read.kind == TextKind.OCR && (read.mentionText == null || read.mentionTextFromPixels),
                mentionsNeedATotal = read.mentionsNeedATotal,
                layerGiven = read.layerGiven,
                layer = read.layer,
            )
            is IndexText.Failed -> DocumentText.Failed(read.reason)
            is IndexText.ReadFailed -> DocumentText.ReadFailed(read.reason)
            IndexText.NotOnDevice -> DocumentText.NotOnDevice
        }
    }

    /** ⚠ Exhaustive, as Control's: a new [TextKind] with no wire token is a compile error here too. */
    private fun TextKind.asSource(): String = when (this) {
        TextKind.TEXT_LAYER -> FileTextMatch.Sources.TEXT_LAYER
        TextKind.OCR -> FileTextMatch.Sources.OCR
    }

    /** The stamp of a document indexed from published text alone: no reader here takes its format. */
    val NO_READER = ExtractorStamp("noReader", 1)
}
