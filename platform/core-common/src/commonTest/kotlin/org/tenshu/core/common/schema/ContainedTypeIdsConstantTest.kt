package org.tenshu.core.common.schema

import org.tenshu.core.TString
import org.tenshu.core.common.SyntheticConstant
import org.tenshu.core.common.SyntheticConstantHolder
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.id
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A constant's id is written wherever the constant appears, and a value's in a slot, list or union, so a block stamp must answer for it
 * (`core-schema-fence-relaxation.md` §4.2). The realm epoch walks composite types only.
 */
class ContainedTypeIdsConstantTest {

    private val proxy = TestProxy(schemaRegistry = createSyntheticTestRegistry())
    private val holder = SyntheticConstantHolder.Factory.create(proxy.tContext, name = "h", kind = SyntheticConstant.Beta)

    @Test
    fun aScalarIsCollectedOnlyWhenAccepted() {
        val constantId = SyntheticConstant.Beta.id

        assertFalse(constantId in containedTypeIds(holder))
        assertFalse(TString.ID in containedTypeIds(holder))

        val all = containedTypeIds(holder, includeScalar = { true })
        assertTrue(constantId in all)
        assertTrue(TString.ID in all, "the holder's name is a value")
        assertTrue(holder.schema.id.get() in all)

        val constantsOnly = containedTypeIds(holder, includeScalar = { it == constantId })
        assertTrue(constantId in constantsOnly)
        assertFalse(TString.ID in constantsOnly)
    }

    /** The bound is not silent: a caller that must not miss an id is told the answer may lack some. */
    @Test
    fun aWalkTheBoundStopsSaysSo() {
        var cutShort = 0

        val whole = containedTypeIds(holder, includeScalar = { true }, onCutShort = { cutShort++ })
        assertEquals(0, cutShort, "the holder fits the default depth")

        // Its fields are scalars, which have nothing below them: one level reads all of it.
        assertEquals(whole, containedTypeIds(holder, maxDepth = 1, includeScalar = { true }, onCutShort = { cutShort++ }))
        assertEquals(0, cutShort)

        val none = containedTypeIds(holder, maxDepth = 0, includeScalar = { true }, onCutShort = { cutShort++ })
        assertEquals(1, cutShort, "the holder itself was not read")
        assertTrue(none.size < whole.size)
    }
}
