package org.tenshu.core.money

import org.tenshu.core.Composite
import org.tenshu.core.core.TContext
import org.tenshu.core.core.create
import org.tenshu.core.number.TInteger
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.composite
import org.tenshu.core.schema.field
import org.tenshu.core.schema.int
import org.tenshu.core.schema.toType

/**
 * A sum of money: integer **minor units** and the currency they are in
 * (`core-chain-aggregates.md` §5.2). A basic value, like a date: one meaning wherever money appears.
 *
 * - ⚠⚠ **Minor units, never a fraction** (§3.1). `12.34 EUR` is `minor = 1234`. A binary floating
 *   amount is wrong in the last digit often enough to be visible, and `sumOf` adds integers only.
 *   ⚠ Not every currency has two decimals (JPY has none, KWD three): the minor unit is the
 *   currency's own, and whoever makes an `Amount` converts with it.
 * - ⚠⚠ **[currency] is absent when the source did not say which.** "$" alone is a US, Australian,
 *   Canadian or other dollar; it is never guessed. A sum per currency leaves absent ones out.
 *
 * ⚠ Positional: a new field is a reshape of every row that embeds an `Amount` (HR 9).
 */
interface Amount : Composite {

    override val schema: CompositeSchema get() = Schema

    val minor: TInteger
        get() = getField(Fields.MINOR)

    /**
     * Absent when the source did not say which currency. ⚠ **In a chain predicate write
     * `amount.currency!! equalTo "EUR"`**: there the field is a request object, never null, and the
     * `!!` only satisfies the type — a row whose currency is absent simply does not match.
     */
    val currency: CurrencyCode?
        get() = getOptionalField(Fields.CURRENCY)

    companion object {
        const val ID = "tenshu/core/money/amount"

        val Schema: CompositeSchema = composite(
            id = ID,
            parent = Composite.Schema,
            fields = {
                int(Fields.MINOR)
                field(Fields.CURRENCY, CurrencyCode.Schema.toType(), isOptional = true)
            },
        )

        fun create(context: TContext, minor: Long, currency: CurrencyCode?): Amount = context.create(
            type = ID,
            fields = listOf(minor, currency),
        )
    }

    object Fields {
        const val MINOR = "$ID/minor"
        const val CURRENCY = "$ID/currency"
    }
}
