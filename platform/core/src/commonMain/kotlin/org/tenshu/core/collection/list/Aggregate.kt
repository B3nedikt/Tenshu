package org.tenshu.core.collection.list

import org.tenshu.core.Data
import org.tenshu.core.Maybe
import org.tenshu.core.Operation
import org.tenshu.core.TValue
import org.tenshu.core.core.OperationReceiverHolder
import org.tenshu.core.core.TContext
import org.tenshu.core.core.findOperation
import org.tenshu.core.core.schemaProvider
import org.tenshu.core.number.TInteger
import org.tenshu.core.relation.Property
import org.tenshu.core.relation.StaticPropertyRelation
import org.tenshu.core.schema.DataSchema
import org.tenshu.core.schema.OperationSchema
import org.tenshu.core.schema.boolean
import org.tenshu.core.schema.list
import org.tenshu.core.schema.listType
import org.tenshu.core.schema.maybeType
import org.tenshu.core.schema.operation
import org.tenshu.core.schema.toType
import org.tenshu.core.schema.type
import kotlin.reflect.KClass

// ── sumOf ────────────────────────────────────────────────────────────────────
//
// `mentions.filter<AmountMention> { amount.currency equalTo "EUR" }.sumOf { amount.minor }` —
// Kotlin stdlib's `Iterable.sumOf { … }`, evaluated proxy-side so only the total crosses IPC.
// ⚠ No clash with the stdlib: `TList` is a `Composite`, not an `Iterable`.

/**
 * The sum of an **integer** key over the list's elements, computed where the list lives.
 *
 * Semantics, each a decision (core-chain-aggregates.md §3):
 * - **Integers only.** Money is summed in minor units (cents), never as a fraction: a binary
 *   floating sum of amounts is wrong in the last digit often enough to be visible.
 * - **An empty list sums to `0`.** That is arithmetic, not "nothing found": a caller that must
 *   tell "no amounts" from "amounts totalling 0" asks [count] as well.
 * - **An element whose key is absent is skipped, never counted as `0`.** For the property-handle
 *   form that is an unset value; for the selector form, an absent field on the way to the key
 *   (`amount.minor` where `amount` is unset). An amount that was not read is not an amount of
 *   nothing.
 * - **Overflow is a failure, never a wrap.** A total past `Long` range answers
 *   [org.tenshu.core.InvalidParameter] with reason `OUT_OF_RANGE`, naming [SumOf.Params.SELECTOR].
 * - ⚠ **It adds what it is given.** Two currencies summed together are nonsense the engine
 *   cannot see: the caller filters to one first (§3.4).
 */
inline fun <reified T : Data> TList<T>.sumOf(noinline selector: (T).() -> TInteger): TInteger =
    aggregateOperation<T, SumOf<T>>(SumOf.ID).sumOf(selector)

/**
 * [sumOf] by a static **value** property handle — `files.sumOf(File.Size)` — for the reason
 * `sortBy(property)` exists: a handle reads a stored value the selector lambda cannot name on the
 * bare element type. ⚠ `Property.Value` only: a dynamic property is computed per row and has no
 * stored value to add.
 */
inline fun <reified T : Data> TList<T>.sumOf(property: Property.Value<TInteger>): TInteger =
    aggregateOperation<T, SumOf<T>>(SumOf.ID).sumOfProperty(property.selector() as StaticPropertyRelation)

interface SumOf<T : Data> : Operation {

    override val schema: OperationSchema
        get() = Schema

    fun sumOf(selector: (T) -> TInteger): TInteger

    fun sumOfProperty(projection: StaticPropertyRelation): TInteger

    companion object {
        const val ID = "tenshu/core/collection/list/sumOf"

        val Schema = operation(
            id = ID,
            receiver = listType("E"),
            typeParams = { type("E") },
            params = {
                // The key's callstack, recorded as `sortBy` records its selector.
                list(id = Params.SELECTOR, of = listType(Data.Schema))
            },
            returnType = TInteger.Schema.toType(),
        )
    }

    object Params {
        const val SELECTOR = "$ID/selector"
    }
}

// ── minOf / maxOf ────────────────────────────────────────────────────────────

/**
 * The smallest value of a comparable key over the list, or empty for an empty list (or one
 * whose every element lacks the key). Comparability is the `sortBy` engine's: `TInteger`
 * (including instants), `TString`, `TBoolean`.
 *
 * The key's type is kept: `files.minOf(File.CreatedAt)` is a `Maybe` of the property's own type,
 * not a `TValue` to cast. ⚠ Returns the **value**, not the element: "the date of the oldest
 * file", not "the oldest file" — that is `sortBy(key).take(1)`, already a fused top-N
 * (`core-ordered-window-fusion.md`).
 */
inline fun <reified T : Data, K : TValue> TList<T>.minOf(noinline selector: (T).() -> K): Maybe<K> =
    aggregateOperation<T, ExtremumOf<T>>(ExtremumOf.ID).extremumOf(selector, max = false)

/** [minOf]'s other end. */
inline fun <reified T : Data, K : TValue> TList<T>.maxOf(noinline selector: (T).() -> K): Maybe<K> =
    aggregateOperation<T, ExtremumOf<T>>(ExtremumOf.ID).extremumOf(selector, max = true)

inline fun <reified T : Data, K : TValue> TList<T>.minOf(property: Property.Value<K>): Maybe<K> =
    aggregateOperation<T, ExtremumOf<T>>(ExtremumOf.ID)
        .extremumOfProperty(property.selector() as StaticPropertyRelation, property.schema, max = false)

inline fun <reified T : Data, K : TValue> TList<T>.maxOf(property: Property.Value<K>): Maybe<K> =
    aggregateOperation<T, ExtremumOf<T>>(ExtremumOf.ID)
        .extremumOfProperty(property.selector() as StaticPropertyRelation, property.schema, max = true)

/**
 * ⚠ One operation for both ends, as `sortBy` carries its direction as a flag: the engine code
 * and the validator's allowlist entry are the same, and two ids would be two of each.
 */
interface ExtremumOf<T : Data> : Operation {

    override val schema: OperationSchema
        get() = Schema

    fun <K : TValue> extremumOf(selector: (T) -> K, max: Boolean): Maybe<K>

    /**
     * [keySchema] is the property's value schema, so the result is declared as a `Maybe` of the
     * property's own type. ⚠ Kotlin-side only: the wire carries [Params.SELECTOR] and [Params.MAX].
     */
    fun <K : TValue> extremumOfProperty(projection: StaticPropertyRelation, keySchema: DataSchema, max: Boolean): Maybe<K>

    companion object {
        const val ID = "tenshu/core/collection/list/extremumOf"

        val Schema = operation(
            id = ID,
            receiver = listType("E"),
            typeParams = { type("E") },
            params = {
                list(id = Params.SELECTOR, of = listType(Data.Schema))
                boolean(id = Params.MAX)
            },
            returnType = maybeType(TValue.Schema),
        )
    }

    object Params {
        const val SELECTOR = "$ID/selector"
        const val MAX = "$ID/max"
    }
}

/**
 * The operation, with its element schema narrowed to [T] — what `sortBy`, `filter` and `traverse`
 * do for every lambda over a reified element type, so the selector's element is built as [T] even
 * when the receiver's runtime element type is broader.
 */
@Suppress("UNCHECKED_CAST")
@PublishedApi
internal inline fun <reified T : Data, reified O : Operation> Data.aggregateOperation(id: String): O {
    val context = this as TContext
    val narrowed = context.schemaProvider().getSchema(
        context.schemaProvider().getTypeId(T::class as KClass<Data>)
    )
    val operation = findOperation<O>(id)
    (operation as? OperationReceiverHolder)?.narrowedElementType = narrowed
    return operation
}
