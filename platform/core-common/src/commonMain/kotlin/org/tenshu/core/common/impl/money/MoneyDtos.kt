package org.tenshu.core.common.impl.money

import org.tenshu.core.Data
import org.tenshu.core.common.impl.CompositeDto
import org.tenshu.core.common.impl.CompositeRo
import org.tenshu.core.common.impl.TStringDto
import org.tenshu.core.common.impl.TStringRo
import org.tenshu.core.core.TContext
import org.tenshu.core.money.Amount
import org.tenshu.core.money.CurrencyCode
import org.tenshu.core.request.RequestChain
import org.tenshu.core.schema.CompositeSchema

/** ⚠ Built from a stored or synced value too, so it does not re-check the code: [CurrencyCode.create] does. */
internal class CurrencyCodeDto(value: Any) : CurrencyCode, TStringDto(value)

/** Chain-recording placeholder, so `filter { amount.currency equalTo "EUR" }` can name the field. */
internal class CurrencyCodeRo(requestChain: RequestChain, context: TContext) : TStringRo(requestChain, context), CurrencyCode

internal class AmountDto(fieldValues: List<Data?>) : CompositeDto(fieldValues), Amount {
    override val schema: CompositeSchema get() = Amount.Schema
}

/**
 * ⚠ Its own RO rather than the generic `CompositeRo`: a selector reads `amount.minor` off an
 * element RO, and without one typed `Amount` the cast fails at chain-build time, far from the cause
 * (the `MediaLabel` lesson in `inferenceServiceClientModule`).
 */
internal class AmountRo(requestChain: RequestChain, context: TContext) :
    CompositeRo(requestChain, context, Amount.Schema), Amount {
    override val schema: CompositeSchema get() = Amount.Schema
}
