package app.tenshu.control.inference

import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.file.ExtractedText
import org.tenshu.file.proxy.ExtractedTextSlot
import org.tenshu.inference.proxy.SyncedDocumentText
import org.tenshu.inference.proxy.SyncedTextRead
import org.tenshu.inference.proxy.SyncedTextStore

/** The document pass's [SyncedTextStore] over the file's extracted-text slots (`drive-content-search.md` §24). */
class ProxySyncedTextStore(private val slot: ExtractedTextSlot) : SyncedTextStore {

    override suspend fun read(sessionContext: SessionContext, filePath: String, contentId: String, kind: String): SyncedTextRead =
        when (val read = slot.read(sessionContext, filePath, contentId, kind)) {
            is ExtractedTextSlot.Read.Present ->
                SyncedTextRead.Present(SyncedDocumentText(read.text.text, read.text.extractor, read.text.truncated))
            ExtractedTextSlot.Read.Missing -> SyncedTextRead.Missing
            ExtractedTextSlot.Read.NotNow -> SyncedTextRead.NotNow
        }

    override fun canPublish(): Boolean = slot.canPublish()

    override suspend fun withdraw(sessionContext: SessionContext, filePath: String, contentId: String, kind: String): Boolean =
        slot.withdraw(sessionContext, filePath, contentId, kind)

    override fun dropLocalCopies() = slot.dropLocalCopies()

    override fun dropLocalCopies(kind: String, contentIds: Collection<String>) = slot.dropLocalCopies(kind, contentIds)

    override suspend fun publish(sessionContext: SessionContext, filePath: String, contentId: String, kind: String, text: SyncedDocumentText): Boolean =
        slot.publish(sessionContext, filePath, contentId, kind, ExtractedText(extractor = text.extractor, text = text.text, truncated = text.truncated))
}
