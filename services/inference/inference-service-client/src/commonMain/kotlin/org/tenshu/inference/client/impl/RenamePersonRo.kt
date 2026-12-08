package org.tenshu.inference.client.impl

import org.tenshu.core.number.TInteger
import org.tenshu.core.common.impl.OperationDto
import org.tenshu.core.common.impl.OperationRo
import org.tenshu.core.core.TContext
import org.tenshu.core.request.RequestChain
import org.tenshu.core.request.RequestObject
import org.tenshu.core.request.roProvider
import org.tenshu.core.toTString
import org.tenshu.inference.RenamePerson

internal class RenamePersonRo(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), RenamePerson {

    override fun renamePerson(from: String, to: String): RequestObject {
        val nextChain = requestChain.addArray(
            OperationDto(
                params = mapOf(
                    RenamePerson.Params.FROM to from.toTString(context),
                    RenamePerson.Params.TO to to.toTString(context),
                ),
                schema = schema,
            )
        )

        return context.roProvider().createRequestObject<TInteger>(
            type = schema.returnType,
            requestChain = nextChain,
            context = context
        ) as RequestObject
    }
}
