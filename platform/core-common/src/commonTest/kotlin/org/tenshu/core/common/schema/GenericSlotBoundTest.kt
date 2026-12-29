package org.tenshu.core.common.schema

import org.tenshu.core.TBoolean
import org.tenshu.core.schema.Field
import org.tenshu.core.trait.TraitSchema
import org.tenshu.core.Data
import org.tenshu.core.common.SyntheticConstant
import org.tenshu.core.common.SyntheticGenericHolder
import org.tenshu.core.common.SyntheticTestData
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.number.toTInteger
import org.tenshu.core.toTBoolean
import org.tenshu.core.toTString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFalse
import org.tenshu.core.schema.composite
import org.tenshu.core.schema.genericData
import org.tenshu.core.schema.list
import org.tenshu.core.common.util.isParameterized
import org.tenshu.core.schema.trait

/**
 * A `genericData` slot holds what it declares and nothing else, for a row written on this device
 * (`core-schema-fence-relaxation.md` §3.2). The fixture slot holds integers, strings,
 * [SyntheticTestData] and the [SyntheticConstant] family; a boolean is outside it.
 */
class GenericSlotBoundTest {

    private val proxy = TestProxy(schemaRegistry = createSyntheticTestRegistry())

    private fun holder(name: String, value: Data) =
        SyntheticGenericHolder.Factory.create(proxy.tContext, name = name, value = value)

    private fun stored(row: SyntheticGenericHolder): Data? =
        proxy.sessionContext.getDataId(row)?.let { proxy.database.getData(it) }

    @Test
    fun aValueOutsideTheBoundIsRefusedBeforeAnythingIsStored() {
        val row = holder("outside", true.toTBoolean(proxy.tContext))

        val refusal = assertFailsWith<GenericSlotViolation> { proxy.sessionContext.saveData(row) }

        assertEquals(SyntheticGenericHolder.ID, refusal.rowTypeId)
        assertEquals(SyntheticGenericHolder.Companion.Field.VALUE, refusal.fieldId)
        assertEquals(TBoolean.ID, refusal.valueTypeId)
        assertNull(stored(row), "a refused row must not reach the store")
    }

    @Test
    fun everyDeclaredTypeIsAdmitted() {
        val context = proxy.tContext
        listOf(
            holder("integer", 1L.toTInteger(context)),
            holder("string", "s".toTString(context)),
            holder("composite", SyntheticTestData.Factory.create(context, "inner", 5L)),
            // Admitted through its family: the slot names SyntheticConstant, not Beta.
            holder("constant", SyntheticConstant.Beta),
        ).forEach { row ->
            proxy.sessionContext.saveData(row)
            assertNotNull(stored(row), "${row.name.get()} is within the bound and must be stored")
        }
    }

    @Test
    fun aPeersRowIsAppliedAsWritten() {
        // A newer build may have widened its slot. Receiving that is routine, and the realm
        // fence is what answers it, so ingest must not refuse the row.
        val row = holder("from-a-peer", true.toTBoolean(proxy.tContext))

        proxy.sessionContext.saveData(row, origin = WriteOrigin.SYNC_INGEST)

        assertNotNull(stored(row))
    }

    @Test
    fun aRowWithNoSlotIsSavedAsBefore() {
        proxy.sessionContext.saveData(SyntheticTestData.Factory.create(proxy.tContext, "plain", 1L))
    }

    @Test
    fun aSlotThatHoldsAMarkerTraitAdmitsATypeThatCarriesItAndNoOther() {
        val marker: TraitSchema = trait("test/slotBound/marker")
        val carrier = composite("test/slotBound/carrier", traits = listOf(marker))
        val carriersChild = composite("test/slotBound/carriersChild", parent = carrier)
        val unmarked = composite("test/slotBound/unmarked")
        val slot = buildList<Field> { genericData("test/slotBound/slot", of = marker) }.single()

        assertTrue(slot.admits(carrier))
        assertTrue(slot.admits(carriersChild), "a subtype carries its parent's traits")
        assertFalse(slot.admits(unmarked))
    }

    @Test
    fun aSlotIsNotAParameterisedFieldAlthoughItsTypeCarriesItsBound() {
        // The chain evaluator reads a parameterised entity field as a list.
        val fields = buildList<Field> {
            genericData("test/slotBound/one", of = TBoolean.Schema)
            list("test/slotBound/many", of = TBoolean.Schema)
        }

        assertFalse(fields[0].isParameterized)
        assertTrue(fields[1].isParameterized)
    }
}
