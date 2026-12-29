package org.tenshu.inference.client.impl

import org.tenshu.core.Data
import org.tenshu.core.collection.list.TList
import org.tenshu.core.common.impl.OperationDto
import org.tenshu.core.common.impl.OperationRo
import org.tenshu.core.core.TContext
import org.tenshu.core.core.dataFactory
import org.tenshu.core.number.TInteger
import org.tenshu.core.number.toTInteger
import org.tenshu.core.request.RequestChain
import org.tenshu.core.request.RequestObject
import org.tenshu.core.request.roProvider
import org.tenshu.core.schema.listType
import org.tenshu.core.toTString
import org.tenshu.inference.GroupedFace
import org.tenshu.inference.PetGroupingCandidates
import org.tenshu.inference.RejectPetGrouping

/** Pets PT-5a: `petGroups`' RO shape (`photos-pets.md` §11.5). */
internal class PetGroupingCandidatesRo(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), PetGroupingCandidates {

    override fun petGroupingCandidates(limit: Int): RequestObject {
        val nextChain = requestChain.addArray(
            OperationDto(
                params = mapOf(PetGroupingCandidates.Params.LIMIT to limit.toLong().toTInteger(context)),
                schema = schema,
            )
        )
        return context.roProvider().createRequestObject<TList<GroupedFace>>(
            type = listType(GroupedFace.Schema),
            requestChain = nextChain,
            context = context,
        ) as RequestObject
    }
}

/** Pets PT-5a: `rejectPetSuggestion`'s RO shape without the name (`photos-pets.md` §11.4). */
internal class RejectPetGroupingRo(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), RejectPetGrouping {

    override fun rejectPetGrouping(filePaths: List<String>, boxesPerMille: List<Int>): RequestObject {
        val nextChain = requestChain.addArray(
            OperationDto(
                params = mapOf(
                    RejectPetGrouping.Params.FILE_PATHS to
                        context.dataFactory().createList<Data>(filePaths.map { it.toTString(context) }),
                    RejectPetGrouping.Params.BOXES_PER_MILLE to
                        context.dataFactory().createList<Data>(boxesPerMille.map { it.toLong().toTInteger(context) }),
                ),
                schema = schema,
            )
        )
        return context.roProvider().createRequestObject<TInteger>(
            type = schema.returnType,
            requestChain = nextChain,
            context = context,
        ) as RequestObject
    }
}
