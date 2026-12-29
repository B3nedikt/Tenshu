package org.tenshu.file.client.impl

import org.tenshu.core.number.toTInteger
import org.tenshu.core.common.impl.OperationDto
import org.tenshu.core.common.impl.OperationRo
import org.tenshu.core.request.roProvider
import org.tenshu.core.core.TContext
import org.tenshu.core.file.FilePath
import org.tenshu.core.file.system.ReplaceFile
import org.tenshu.core.request.RequestChain
import org.tenshu.core.request.RequestObject
import org.tenshu.core.schema.toType
import org.tenshu.core.toTByteArray

internal class ReplaceFileRo(
    requestChain: RequestChain,
    context: TContext
) : OperationRo(requestChain, context), ReplaceFile {

    override fun replaceFile(
        parentPath: String,
        fileName: String,
        data: ByteArray,
        sourceModifiedAt: Long?,
    ): RequestObject {
        val nextChain = requestChain.addArray(
            OperationDto(
                params = buildMap {
                    put(ReplaceFile.Params.PARENT_PATH, FilePath.create(context, parentPath))
                    put(ReplaceFile.Params.FILE_NAME, FilePath.create(context, fileName))
                    put(ReplaceFile.Params.DATA, data.toTByteArray(context))
                    sourceModifiedAt?.let { put(ReplaceFile.Params.SOURCE_MODIFIED_AT, it.toTInteger(context)) }
                },
                schema = schema
            )
        )

        return context.roProvider().createRequestObject<org.tenshu.core.Data>(
            type = org.tenshu.core.Data.Schema.toType(),
            requestChain = nextChain,
            context = context
        ) as RequestObject
    }
}
