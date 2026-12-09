package org.tenshu.core.money

import org.tenshu.core.TString
import org.tenshu.core.core.TContext
import org.tenshu.core.core.dataFactory
import org.tenshu.core.schema.ValueSchema
import org.tenshu.core.schema.value

/**
 * An ISO 4217 currency code — `"EUR"`, `"USD"`, `"AUD"` — as a value type over [TString], as
 * `FilePath` is (`core-chain-aggregates.md` §5.2).
 *
 * ⚠ **Not a `TConstant`.** Currencies are an external, open list that changes (the kuna was retired
 * in 2023). The schema baseline pins every constant, so a constant family would make each new
 * currency a version bump, and a code the family lacked could not be stored at all.
 *
 * ⚠⚠ **Three uppercase letters, checked in [create] — and only there.** A stored or synced value
 * is not re-checked when it is read, so a reader must tolerate any string it finds.
 */
interface CurrencyCode : TString {

    override val schema: ValueSchema
        get() = Schema

    companion object {
        const val ID = "tenshu/core/money/currencyCode"

        val Schema: ValueSchema = value(
            id = ID,
            parent = TString.Schema,
        )

        /** Whether [code] has the shape of an ISO 4217 code. Says nothing about whether it is assigned. */
        fun isWellFormed(code: String): Boolean = code.length == 3 && code.all { it in 'A'..'Z' }

        /** @throws IllegalArgumentException when [code] is not three uppercase letters. */
        fun create(context: TContext, code: String): CurrencyCode {
            require(isWellFormed(code)) { "Not an ISO 4217 currency code: '$code'" }
            return context.dataFactory().createValue(ID, code) as CurrencyCode
        }
    }
}
