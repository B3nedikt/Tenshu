package org.tenshu.inference.proxy

import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.TString
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.inference.ExtractedTextMark
import org.tenshu.inference.InferenceCapability
import org.tenshu.inference.InferenceService
import org.tenshu.sync.common.TombstoneEmitter

/**
 * A document's text as one device read it, carried on the content plane in the file's
 * extracted-text slot (`drive-content-search.md` §24, CS3-D1).
 */
data class SyncedDocumentText(val text: String, val extractor: String, val truncated: Boolean)

/** What reading a content's synced text came to. */
sealed interface SyncedTextRead {
    data class Present(val value: SyncedDocumentText) : SyncedTextRead

    /**
     * The relay says the blob is not there, or it was withdrawn, or it does not decode. ⚠ Only a
     * verdict: a device with the bytes extracts and publishes again (CS3-D5 case 2).
     */
    data object Missing : SyncedTextRead

    /** Unanswered: offline, a relay that did not say. ⚠⚠ Never "missing": nothing is published over it. */
    data object NotNow : SyncedTextRead
}

/**
 * The file side of synced text: reading a content's extracted-text slot and publishing one.
 *
 * ⚠⚠ **A seam for [DocumentSource]'s reason.** The slot is a `File` property, the codec and the
 * content plane are file-service concerns, and `:inference-service-proxy` depends on no other
 * service, so `:control-shared-proxy` composes the two (`ProxySyncedTextStore`).
 */
interface SyncedTextStore {

    /** Whether a [publish] can be handed to the sync plane here. ⚠ Asked per document, for the stamp. */
    fun canPublish(): Boolean

    /** Fetches the [kind] slot ([SyncedText.KIND_LAYER], [SyncedText.KIND_OCR]) if it is not here yet; never extracts. */
    suspend fun read(sessionContext: SessionContext, filePath: String, contentId: String, kind: String): SyncedTextRead

    /**
     * Writes [text] into the slot of the file at [filePath] and emits it to the relay, replacing
     * whatever the relay holds for it (a withdrawn blob included).
     *
     * @return whether the blob was handed to the sync plane: uploaded, or journalled for its drain.
     *   ⚠ `false` is no error: the caller marks nothing, and a later pass publishes again.
     */
    suspend fun publish(sessionContext: SessionContext, filePath: String, contentId: String, kind: String, text: SyncedDocumentText): Boolean

    /**
     * Replaces the published text of the file at [filePath] with a withdrawn blob, here and on the
     * relay: a realm-wide off (CS3-D6).
     *
     * @return as [publish]: whether the withdrawn blob was handed over. ⚠ `false` keeps the mark, so a
     *   later pass tries again.
     */
    suspend fun withdraw(sessionContext: SessionContext, filePath: String, contentId: String, kind: String): Boolean

    /**
     * Deletes every copy of synced text this device holds locally: any off, this device's own
     * included, asks this device to stop holding the text (A49). ⚠ Never the relay's copies, which are
     * the realm's.
     */
    fun dropLocalCopies()

    /**
     * Deletes this device's local copies of [kind] for [contentIds]: an off of `TEXT_IN_IMAGES` alone,
     * which keeps the text layer. ⚠ By content: the store cannot list what it holds.
     */
    fun dropLocalCopies(kind: String, contentIds: Collection<String>)
}

/**
 * What the document pass needs to share text across devices: the [store], and the [ExtractedTextMark]
 * rows that say which contents have text to fetch (CS3-D3).
 */
class SyncedText(
    val store: SyncedTextStore,
    /** `null` where nothing syncs (a test): deletes are local. */
    private val tombstoneEmitter: () -> TombstoneEmitter? = { null },
) {
    /**
     * Folded into the pass's freshness stamp, so a library indexed before synced text existed is
     * read once more and published (CS3-D5 case 3).
     */
    val stampSuffix: String get() = "+$STAMP_ID$VERSION"

    /**
     * Folded in as well where a document's text includes, or may include, text read out of pixels
     * (`drive-content-search.md` §24.10): a library read with OCR before the OCR slot existed is read
     * once more and published, and a document indexed from its text layer is read again once an OCR
     * mark arrives for it.
     */
    val ocrStampSuffix: String get() = "+$OCR_STAMP_ID$OCR_VERSION"

    fun session(sessionContext: SessionContext): Session = Session(sessionContext)

    /**
     * The marked contents a document walk includes even where no reader here takes their format
     * (§24.9): every text-layer mark, and the OCR marks where this device may index OCR text
     * (`TEXT_IN_IMAGES`) or a realm-wide off of it owes their withdrawal (§24.10). ⚠ Otherwise an
     * image this device cannot read would be walked only to be counted unreadable.
     */
    fun contentsToWalk(sessionContext: SessionContext, deviceId: String): Set<String> {
        val session = session(sessionContext)
        val ocr = InferenceCapability.TEXT_IN_IMAGES
        val ocrWanted = sessionContext.hasInferenceConsent(ocr, deviceId) || sessionContext.inferenceRealmConsentWithdrawn(ocr)
        return session.markedContentIds(KIND_LAYER) + if (ocrWanted) session.markedContentIds(KIND_OCR) else emptySet()
    }

    /** One pass's view of the mark rows, read once on first use and kept current as it writes. */
    inner class Session internal constructor(private val sessionContext: SessionContext) {

        /** Content ids by kind. */
        private val marked: Map<String, MutableSet<String>> by lazy { readMarked() }

        private fun of(kind: String): MutableSet<String> = marked[kind] ?: error("no text kind $kind")

        fun isMarked(contentId: String, kind: String = KIND_LAYER): Boolean = contentId in of(kind)

        fun hasMarks(): Boolean = marked.values.any { it.isNotEmpty() }

        fun markedContentIds(kind: String = KIND_LAYER): Set<String> = of(kind).toSet()

        fun mark(contentId: String, kind: String = KIND_LAYER) {
            val context = sessionContext.context
            sessionContext.saveData(
                Entity.create<ExtractedTextMark>(context = context, composite = ExtractedTextMark.create(context, contentId, kind)),
            )
            of(kind) += contentId
        }

        /**
         * The marks of [contentIds] of each of [kinds]: by default every kind, for contents this
         * device's index linked and then dropped under its two-proof reconcile (CS3-D3), or the one
         * kind a withdrawal replaced. ⚠⚠ Never "every mark no live file carries": a mark can arrive
         * before its file.
         *
         * @return the contents whose mark could not be tombstoned, kept for a later pass.
         */
        fun forget(contentIds: Collection<String>, kinds: Collection<String> = KINDS): Set<String> {
            val doomed = kinds.flatMap { kind -> contentIds.filter { it in of(kind) }.map { it to kind } }
            if (doomed.isEmpty()) return emptySet()
            val ids = doomed.associateWith { (contentId, kind) ->
                DataId.StringDataId.create(
                    context = sessionContext.context,
                    type = ExtractedTextMark.ID,
                    keyValue = ExtractedTextMark.keyOf(contentId, kind),
                )
            }
            val emitter = tombstoneEmitter()
            if (emitter != null && emitter.emitAll(ids.values.map { TombstoneEmitter.Target(it, ExtractedTextMark.ID) }) == null) {
                println("ExtractedTextMarks -> ${doomed.size} marks could not be tombstoned; kept for the next pass")
                return doomed.mapTo(HashSet()) { it.first }
            }
            ids.values.forEach { sessionContext.deleteData(it) }
            doomed.forEach { (contentId, kind) -> of(kind) -= contentId }
            return emptySet()
        }

        private fun readMarked(): Map<String, MutableSet<String>> {
            val byKind = KINDS.associateWith { HashSet<String>() }
            sessionContext.getArrayData(
                ArrayDatabaseReference(
                    arrayId = DataId.RelationDataId.create(
                        context = sessionContext.context,
                        type = TList.ID,
                        relationId = InferenceService.Relations.EXTRACTED_TEXT_MARKS,
                    ),
                    isEntity = true,
                    elementSchemaId = ExtractedTextMark.ID,
                ),
            )?.toList().orEmpty().forEach { row ->
                // ⚠ A kind this build does not know is skipped, never misread as one it does.
                val contentId = row.text(ExtractedTextMark.Fields.CONTENT_ID) ?: return@forEach
                byKind[row.text(ExtractedTextMark.Fields.KIND)]?.add(contentId)
            }
            return byKind
        }
    }

    companion object {
        /** `GetStoredText.KIND_LAYER`: the text layer's slot. Spelled here because this module cannot see file-service. */
        const val KIND_LAYER = "layer"

        /** `GetStoredText.KIND_OCR`: the slot of text read with OCR (§24.10). */
        const val KIND_OCR = "ocr"

        val KINDS: List<String> = listOf(KIND_LAYER, KIND_OCR)

        private const val STAMP_ID = "syncedText"

        /** Moves when what a pass publishes changes, so every content is read and published once more. */
        const val VERSION = 1

        private const val OCR_STAMP_ID = "ocrText"

        /** [VERSION]'s counterpart for [ocrStampSuffix]. */
        const val OCR_VERSION = 1
    }
}

private fun Data.text(fieldId: String): String? = runCatching {
    when (this) {
        is Entity<*> -> getFieldValue<TString>(fieldId).get()
        is Composite -> getField<TString>(fieldId).get()
        else -> null
    }
}.getOrNull()
