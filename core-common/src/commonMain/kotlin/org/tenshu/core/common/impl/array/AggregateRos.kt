package org.tenshu.core.common.impl.array

import org.tenshu.core.Data
import org.tenshu.core.Maybe
import org.tenshu.core.TValue
import org.tenshu.core.collection.list.ExtremumOf
import org.tenshu.core.collection.list.SimpleTList
import org.tenshu.core.collection.list.SumOf
import org.tenshu.core.collection.list.TList
import org.tenshu.core.common.impl.OperationDto
import org.tenshu.core.common.impl.OperationRo
import org.tenshu.core.common.impl.receiverElementType
import org.tenshu.core.core.TContext
import org.tenshu.core.number.TInteger
import org.tenshu.core.relation.StaticPropertyRelation
import org.tenshu.core.request.RequestChain
import org.tenshu.core.request.RequestObject
import org.tenshu.core.request.roProvider
import org.tenshu.core.schema.DataSchema
import org.tenshu.core.schema.OperationSchema
import org.tenshu.core.schema.maybeType
import org.tenshu.core.schema.toType
import org.tenshu.core.toTBoolean

/**
 * The aggregate steps' selector, captured exactly as [SortByRo] captures a sort key: the lambda
 * runs against a synthetic element RO inside a nested array, and what it recorded is the key's
 * callstack. Returns that callstack and the RO the lambda returned (whose schema is the key's).
 */
private fun <T : Data> OperationRo.captureKey(selector: (T) -> Data): Pair<TList<Data>, Data> {
    val elementSchema = receiverElementType
    var key: Data? = null
    val chain = requestChain.addNestedArray { arrayChain ->
        val elementRo = context.roProvider().createRequestObject<T>(
            type = elementSchema.toType(),
            requestChain = arrayChain,
            context = context,
        )
        val resultRo = selector(elementRo)
        key = resultRo
        (resultRo as RequestObject).requestChain
    }
    @Suppress("UNCHECKED_CAST")
    return (chain.getCallstack().last() as TList<Data>) to checkNotNull(key)
}

/** `sumOf` — see `core-chain-aggregates.md` §2. One `TInteger` comes back, never the list. */
internal class SumOfRo<T : Data>(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), SumOf<T> {

    override val schema: OperationSchema
        get() = SumOf.Schema

    override fun sumOf(selector: (T) -> TInteger): TInteger = dispatch(captureKey(selector).first)

    override fun sumOfProperty(projection: StaticPropertyRelation): TInteger =
        dispatch(SimpleTList(listOf(projection)))

    private fun dispatch(selectorList: TList<Data>): TInteger {
        val nextChain = requestChain.addArray(
            OperationDto(params = mapOf(SumOf.Params.SELECTOR to selectorList), schema = schema)
        )
        return context.roProvider().createRequestObject(
            type = TInteger.Schema.toType(),
            requestChain = nextChain,
            context = context,
        )
    }
}

/**
 * `minOf` / `maxOf` — one operation, the end carried as [ExtremumOf.Params.MAX]. The result is
 * declared as a `Maybe` of the **key's** schema (the lambda's returned RO, or the property's value
 * schema), so `files.maxOf(File.LastModifiedAt)` is not a `Maybe<TValue>` to cast.
 */
internal class ExtremumOfRo<T : Data>(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), ExtremumOf<T> {

    override val schema: OperationSchema
        get() = ExtremumOf.Schema

    override fun <K : TValue> extremumOf(selector: (T) -> K, max: Boolean): Maybe<K> {
        val (selectorList, key) = captureKey(selector)
        return dispatch(selectorList, key.schema, max)
    }

    override fun <K : TValue> extremumOfProperty(
        projection: StaticPropertyRelation,
        keySchema: DataSchema,
        max: Boolean,
    ): Maybe<K> = dispatch(SimpleTList(listOf(projection)), keySchema, max)

    private fun <K : TValue> dispatch(selectorList: TList<Data>, keySchema: DataSchema, max: Boolean): Maybe<K> {
        val nextChain = requestChain.addArray(
            OperationDto(
                params = mapOf(
                    ExtremumOf.Params.SELECTOR to selectorList,
                    ExtremumOf.Params.MAX to max.toTBoolean(context),
                ),
                schema = schema,
            )
        )
        return context.roProvider().createRequestObject(
            type = maybeType(keySchema),
            requestChain = nextChain,
            context = context,
        )
    }
}
