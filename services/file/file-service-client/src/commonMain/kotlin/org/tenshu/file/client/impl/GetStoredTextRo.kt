package org.tenshu.file.client.impl

import org.tenshu.core.TByteArray
import org.tenshu.core.common.impl.OperationDto
import org.tenshu.core.common.impl.OperationRo
import org.tenshu.core.core.TContext
import org.tenshu.core.file.File
import org.tenshu.core.file.GetStoredText
import org.tenshu.core.request.RequestChain
import org.tenshu.core.request.roProvider
import org.tenshu.core.schema.toType
import org.tenshu.core.toTString

/**
 * Request-object binding for [File.TextLayer]'s resolver. ⚠⚠ Not optional, for
 * [GetStoredThumbnailRo]'s reason: the dynamic property's template dispatches through it, and a select
 * projecting the slot without it dies as an opaque `error/internal`.
 */
internal class GetStoredTextRo(
    requestChain: RequestChain,
    context: TContext
) : OperationRo(requestChain, context), GetStoredText {

    override fun getStoredText(file: File, kind: String): TByteArray {
        val nextChain = requestChain.addArray(
            OperationDto(
                params = mapOf(
                    GetStoredText.Params.FILE to file,
                    GetStoredText.Params.KIND to kind.toTString(context),
                ),
                schema = schema
            )
        )
        return context.roProvider()
            .createRequestObject(TByteArray.Schema.toType(), nextChain, context)
    }
}
