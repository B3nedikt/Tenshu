package org.tenshu.core.common

import org.tenshu.core.collection.list.toList
import org.tenshu.core.collection.list.toTList
import org.tenshu.core.common.parser.BinaryParser
import org.tenshu.core.common.parser.BinarySerializer
import org.tenshu.core.money.Amount
import org.tenshu.core.money.CurrencyCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull

/** `CurrencyCode` and `Amount` (`core-chain-aggregates.md` §5.2, A2). */
class MoneyTypesTest {

    private val registry = createCoreTestRegistry()
    private val context = createTestContext(schemaRegistry = registry)

    @Test
    fun aCurrencyCodeIsThreeUppercaseLetters_checkedWhereItIsMade() {
        assertEquals("EUR", CurrencyCode.create(context, "EUR").get())
        for (bad in listOf("eur", "EU", "EURO", "€", "", "E1R", "EUR ")) {
            assertFailsWith<IllegalArgumentException>(bad) { CurrencyCode.create(context, bad) }
        }
    }

    @Test
    fun anAmountRoundTripsTheWire_withAndWithoutItsCurrency() {
        val serializer = BinarySerializer()
        val parser = BinaryParser(registry, registry)
        val amounts = listOf(
            Amount.create(context, 1234L, CurrencyCode.create(context, "EUR")),
            Amount.create(context, 400L, currency = null),
        )

        val back = parser.parse<org.tenshu.core.collection.list.TList<*>>(
            serializer.serialize(amounts.toTList(context)),
        ).toList()

        val withCurrency = assertIs<Amount>(back[0])
        assertEquals(1234L, withCurrency.minor.get())
        // ⚠ The currency comes back as the value type, not a bare string: `equalTo` and a reader's
        // `is CurrencyCode` both depend on it.
        assertEquals("EUR", assertIs<CurrencyCode>(withCurrency.currency).get())

        val without = assertIs<Amount>(back[1])
        assertEquals(400L, without.minor.get())
        assertNull(without.currency)
    }
}
