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
 * Forgets the caption the user wrote for one photo. ⚠ A delete with a tombstone, as
 * [ClearPhotoEdit]: a photo whose caption was cleared and one never captioned are the same state, and
 * the file's own caption shows again (CAP-D6).
 */
suspend fun PhotoService.clearPhotoCaption(contentId: String): TResult<Data?> =
    findOperation<ClearPhotoCaption>(ClearPhotoCaption.ID)
        .clearPhotoCaption(contentId)
        .asTaskInteractor<Data?>()
        .execute()

interface ClearPhotoCaption : Operation {

    override val schema: OperationSchema get() = Schema

    fun clearPhotoCaption(contentId: String): RequestObject

    companion object {
        const val ID = "tenshu/photo/service/clearPhotoCaption"

        val Schema = operation(
            id = ID,
            receiver = PhotoService.Schema.toType(),
            params = { string(id = Params.CONTENT_ID) },
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }

    object Params {
        const val CONTENT_ID = "$ID/contentId"
    }
}
