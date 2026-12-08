package org.tenshu.core.collection.list

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * The aggregate chain steps' wire shapes (`core-chain-aggregates.md`): the ids and parameter ids
 * every request carries. ⚠ Changing one is a wire change (HR 9).
 */
class AggregateSchemaTest {

    @Test
    fun theTwoAggregatesHaveTheirOwnIds_inTheListOperationNamespace() {
        assertEquals("tenshu/core/collection/list/sumOf", SumOf.ID)
        assertEquals("tenshu/core/collection/list/extremumOf", ExtremumOf.ID)
        assertNotEquals(SumOf.ID, ExtremumOf.ID)
        assertEquals(SumOf.ID, SumOf.Schema.id.get())
        assertEquals(ExtremumOf.ID, ExtremumOf.Schema.id.get())
    }

    @Test
    fun theParametersAreTheKeyAndForExtremaTheDirection() {
        assertEquals("tenshu/core/collection/list/sumOf/selector", SumOf.Params.SELECTOR)
        assertEquals("tenshu/core/collection/list/extremumOf/selector", ExtremumOf.Params.SELECTOR)
        assertEquals("tenshu/core/collection/list/extremumOf/max", ExtremumOf.Params.MAX)
    }
}
