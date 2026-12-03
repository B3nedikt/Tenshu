package org.tenshu.core.common.proxy

import org.tenshu.core.Data
import org.tenshu.core.InvalidParameter
import org.tenshu.core.Maybe
import org.tenshu.core.TBoolean
import org.tenshu.core.TenshuException
import org.tenshu.core.collection.list.ExtremumOf
import org.tenshu.core.collection.list.SumOf
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.impl.InvalidParameterDto
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.executor.SyncOperationImplementation
import org.tenshu.core.number.TInteger
import org.tenshu.core.number.toTInteger

/**
 * `sumOf` — the sum of an integer key over a list, where the list lives
 * (`docs/proposals/core-chain-aggregates.md` §3). The key is read exactly as `sortBy` reads one
 * ([extractListKey]): a property handle off the stored row, or a selector callstack walked per
 * element.
 *
 * - An empty list sums to `0`; an element whose key is absent is skipped, never counted as `0`.
 * - ⚠ A key that is present and not a `TInteger` is a programming error, not an absent key: it
 *   fails, as `sortBy` fails on an incomparable key, rather than being skipped into a wrong total.
 * - ⚠⚠ Overflow fails with [InvalidParameter] (`OUT_OF_RANGE`, naming the selector) instead of
 *   wrapping. ⚠ It is the **running** total that must fit: `[MAX, 1, -1]` fails although its sum
 *   fits, so the answer can depend on element order. Amounts are non-negative, so this never
 *   bites the money case. Checked by hand: `Math.addExact` is JVM-only and this is `commonMain`.
 */
internal class SumOfImplementation : SyncOperationImplementation {

    override fun <T : Data?> execute(
        executionContext: ExecutionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val selector = selectorOf(params, SumOf.Params.SELECTOR)
        val list = executionContext.resolveList(caller)
            ?: error("sumOf must be called on a list. Caller: $caller")

        var total = 0L
        for (element in list) {
            val key = extractListKey(executionContext, element, selector) ?: continue
            val value = (key as? TInteger)?.get()
                ?: error("sumOf selector must yield a TInteger; got ${key::class.simpleName}")
            total = addExactly(total, value)
        }

        @Suppress("UNCHECKED_CAST")
        return total.toTInteger(executionContext.context) as T
    }

    private fun addExactly(a: Long, b: Long): Long {
        val sum = a + b
        // Overflow iff both operands share a sign the result does not.
        if ((a xor sum) and (b xor sum) < 0) {
            throw TenshuException(
                InvalidParameterDto(name = SumOf.Params.SELECTOR, reason = InvalidParameter.Reasons.OUT_OF_RANGE)
            )
        }
        return sum
    }
}

/**
 * `minOf` / `maxOf` — the extreme **value** of a comparable key, as `Maybe`: empty for an empty
 * list or one where no element has the key. Order is `sortBy`'s ([compareSortKeys]), so the same
 * keys are comparable and the same keys fail. Ties keep the first element's key, which for a
 * value is indistinguishable from any other.
 */
internal class ExtremumOfImplementation : SyncOperationImplementation {

    override fun <T : Data?> execute(
        executionContext: ExecutionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val selector = selectorOf(params, ExtremumOf.Params.SELECTOR)
        // ⚠ No default: a missing flag that quietly meant "min" would answer the other question.
        val max = (params?.get(ExtremumOf.Params.MAX) as? TBoolean)?.get() ?: error("No max flag provided")
        val list = executionContext.resolveList(caller)
            ?: error("${if (max) "maxOf" else "minOf"} must be called on a list. Caller: $caller")

        var best: Data? = null
        for (element in list) {
            val key = extractListKey(executionContext, element, selector) ?: continue
            val current = best
            // ⚠ Compared even for the first key, so an incomparable key fails on a one-element
            // list exactly as on a longer one, rather than coming back as the answer.
            val order = compareSortKeys(key, current ?: key)
            if (current == null || (if (max) order > 0 else order < 0)) best = key
        }

        val context = executionContext.context
        @Suppress("UNCHECKED_CAST")
        return (best?.let { Maybe.Some.create(context, it) } ?: Maybe.Empty.create<Data>(context)) as T
    }
}

@Suppress("UNCHECKED_CAST")
private fun selectorOf(params: Map<String, Data>?, id: String): List<Data> =
    (params?.get(id) as? TList<Data>)?.toList() ?: error("No selector provided")
