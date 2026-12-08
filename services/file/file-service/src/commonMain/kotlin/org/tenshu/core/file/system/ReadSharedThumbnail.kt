package org.tenshu.core.file.system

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
 * The stored thumbnail of class [thumbnailClass] (one of `SharedFileThumbnails.CLASSES`) of shared file [fileId] in
 * realm [realmId] (`drive-shared-placements.md` §11.4): fetched on demand from the realm's content store, like
 * [readSharedFile] fetches the file. Resolves to the encoded image bytes, or `null` when the row lists no such
 * thumbnail or it has not arrived yet.
 *
 * ⚠ Never the file's own bytes, and never a render: a file with no stored thumbnail of that class answers `null`, and
 * the caller tries the next class or draws the icon.
 */
suspend fun FileSystem.readSharedThumbnail(
    realmId: String,
    fileId: String,
    thumbnailClass: String,
): TResult<Data?> =
    findOperation<ReadSharedThumbnail>(ReadSharedThumbnail.ID)
        .readSharedThumbnail(realmId, fileId, thumbnailClass)
        .asTaskInteractor<Data?>()
        .execute()

interface ReadSharedThumbnail : Operation {

    override val schema: OperationSchema
        get() = Schema

    fun readSharedThumbnail(realmId: String, fileId: String, thumbnailClass: String): RequestObject

    companion object {
        const val ID = "tenshu/file/system/readSharedThumbnail"

        val Schema = operation(
            id = ID,
            receiver = FileSystem.Schema.toType(),
            params = {
                string(id = Params.REALM_ID)
                string(id = Params.FILE_ID)
                string(id = Params.THUMBNAIL_CLASS)
            },
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema)
        )
    }

    object Params {
        const val REALM_ID = "$ID/realmId"
        const val FILE_ID = "$ID/fileId"
        const val THUMBNAIL_CLASS = "$ID/thumbnailClass"
    }
}
