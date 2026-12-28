package org.tenshu.photo.proxy.impl

import org.tenshu.core.Data
import org.tenshu.core.TString
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.executor.SyncOperationImplementation
import org.tenshu.core.common.proxy.executor.read
import org.tenshu.core.entity.DataId
import org.tenshu.photo.ClearPhotoCaption
import org.tenshu.photo.PhotoCaption
import org.tenshu.photo.SetPhotoCaption
import org.tenshu.sync.common.TombstoneEmitter

/**
 * Upserts the caption the user wrote for one photo — see [SetPhotoCaption].
 *
 * ⚠ Trims and caps the text here, where every caller passes, and refuses an empty `contentId` or a
 * blank caption rather than mint a row keyed on nothing or one that says nothing.
 */
internal class SetPhotoCaptionImplementation(
    private val nowEpochMs: () -> Long,
) : SyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val contentId: TString = params.read(SetPhotoCaption.Params.CONTENT_ID)
        val text: TString = params.read(SetPhotoCaption.Params.TEXT)
        require(contentId.get().isNotEmpty()) { "A photo caption needs the photo's contentId" }
        val caption = text.get().trim().capCaption().trim()
        require(caption.isNotEmpty()) { "A blank caption is a clear, not a caption" }

        sessionContext.saveData(
            PhotoCaption.create(
                context = sessionContext.context,
                contentId = contentId.get(),
                text = caption,
                writtenAtMs = nowEpochMs(),
            )
        )
        return null as T
    }
}

/**
 * At most [PhotoCaption.MAX_CHARS] UTF-16 units, never ending on half of a surrogate pair: a cut emoji
 * would sync as an unpaired surrogate, which renders as a replacement box on every device.
 */
internal fun String.capCaption(): String {
    if (length <= PhotoCaption.MAX_CHARS) return this
    val cut = take(PhotoCaption.MAX_CHARS)
    return if (cut.last().isHighSurrogate()) cut.dropLast(1) else cut
}

/**
 * Drops the caption the user wrote for one photo — see [ClearPhotoCaption].
 *
 * ⚠⚠ **The tombstone is the op's own duty**, as [ClearPhotoEditImplementation]'s: without it the clear
 * is device-local and every other device keeps showing the caption.
 */
internal class ClearPhotoCaptionImplementation(
    private val tombstoneEmitter: TombstoneEmitter? = null,
) : SyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val contentId: TString = params.read(ClearPhotoCaption.Params.CONTENT_ID)
        val dataId = DataId.StringDataId.create(
            context = sessionContext.context,
            type = PhotoCaption.ID,
            keyValue = contentId.get(),
        )
        sessionContext.deleteData(dataId)
        tombstoneEmitter?.emit(targetEntityId = dataId, targetEntityType = PhotoCaption.ID)
        return null as T
    }
}
