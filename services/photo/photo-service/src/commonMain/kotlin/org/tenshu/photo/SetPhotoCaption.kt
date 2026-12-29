package org.tenshu.photo

import org.tenshu.core.Data
import org.tenshu.core.Operation
import org.tenshu.core.TResult
import org.tenshu.core.asTaskInteractor
import org.tenshu.core.core.findOperation
import org.tenshu.core.request.RequestObject
import org.tenshu.core.schema.OperationSchema
import org.tenshu.core.schema.operation
import org.tenshu.core.schema.string
import org.tenshu.core.schema.toType
import org.tenshu.core.trait.IoOperation
import org.tenshu.core.trait.TerminalOperation

/**
 * Records (or replaces) the caption the user wrote for one photo — see [PhotoCaption].
 *
 * ⚠ [text] is trimmed and capped at [PhotoCaption.MAX_CHARS] by the proxy, and a blank one is
 * refused: clearing is [ClearPhotoCaption], so "no caption" is always the absence of a row.
 */
suspend fun PhotoService.setPhotoCaption(contentId: String, text: String): TResult<Data?> =
    findOperation<SetPhotoCaption>(SetPhotoCaption.ID)
        .setPhotoCaption(contentId, text)
        .asTaskInteractor<Data?>()
        .execute()

interface SetPhotoCaption : Operation {

    override val schema: OperationSchema get() = Schema

    fun setPhotoCaption(contentId: String, text: String): RequestObject

    companion object {
        const val ID = "tenshu/photo/service/setPhotoCaption"

        val Schema = operation(
            id = ID,
            receiver = PhotoService.Schema.toType(),
            params = {
                string(id = Params.CONTENT_ID)
                string(id = Params.TEXT)
            },
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }

    object Params {
        const val CONTENT_ID = "$ID/contentId"
        const val TEXT = "$ID/text"
    }
}
