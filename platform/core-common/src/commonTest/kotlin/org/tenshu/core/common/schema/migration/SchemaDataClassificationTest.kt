package org.tenshu.core.common.schema.migration

import org.tenshu.core.trait.TraitSchema
import org.tenshu.core.Data
import org.tenshu.core.common.createCoreTestRegistry
import org.tenshu.core.common.module.ModuleConfiguration
import org.tenshu.core.common.module.composite
import org.tenshu.core.common.module.constant
import org.tenshu.core.common.module.tModule
import org.tenshu.core.common.schema.migration.SchemaDataClassification.DataClass
import org.tenshu.core.common.schema.migration.SchemaDataClassification.Problem
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.Field
import org.tenshu.core.schema.GenericData
import org.tenshu.core.schema.composite
import org.tenshu.core.schema.field
import org.tenshu.core.schema.genericData
import org.tenshu.core.schema.list
import org.tenshu.core.schema.string
import org.tenshu.core.schema.stringDataId
import org.tenshu.core.schema.toType
import org.tenshu.core.schema.unionType
import org.tenshu.core.trait.Syncable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.tenshu.core.schema.constant as constantSchema
import org.tenshu.core.schema.trait as traitSchema
import org.tenshu.core.common.module.trait

/**
 * The data/API walk of `core-schema-fence-relaxation.md` §3.2: what a stored or synced row can
 * carry is data, and everything else is API-only.
 */
class SchemaDataClassificationTest {

    private val ns = "tenshu/test/classify"

    private val family = constantSchema("$ns/family")
    private val member = constantSchema("$ns/family/one", family)

    private val embedded = composite("$ns/embedded", fields = { string("$ns/embedded/a") })
    private val embeddedChild = composite("$ns/embeddedChild", parent = embedded)
    private val element = composite("$ns/element", fields = { string("$ns/element/a") })
    private val held = composite("$ns/held", fields = { string("$ns/held/a") })

    private val rowParent = composite("$ns/rowParent")
    private val parentsOtherChild = composite("$ns/parentsOtherChild", parent = rowParent)

    private val row: CompositeSchema = composite(
        id = "$ns/row",
        parent = rowParent,
        traits = listOf(Syncable(), stringDataId("$ns/row/dataIdProvider", "$ns/row/key")),
        fields = {
            string("$ns/row/key")
            composite("$ns/row/embedded", type = embedded)
            list("$ns/row/elements", of = element)
            genericData("$ns/row/slot", of = unionType(held, family))
        },
    )

    /** Reached by nothing stored: the shape of an operation's request or answer. */
    private val apiOnly = composite("$ns/apiOnly", fields = { string("$ns/apiOnly/a") })
    private val otherFamily = constantSchema("$ns/otherFamily")
    private val otherMember = constantSchema("$ns/otherFamily/one", otherFamily)

    private fun classify(extra: ModuleConfiguration.() -> Unit = {}): SchemaDataClassification =
        SchemaDataClassification.of(
            createCoreTestRegistry().apply {
                registerConfig(tModule {
                    listOf(embedded, embeddedChild, element, held, rowParent, parentsOtherChild, row, apiOnly)
                        .forEach { composite(it) }
                    listOf(family, member, otherFamily, otherMember).forEach { constant(it) }
                    extra()
                })
            }
        )

    private fun SchemaDataClassification.own(): List<Problem> =
        problems.filter { problem ->
            when (problem) {
                is Problem.UnboundedSlot -> problem.hostTypeId
                is Problem.UnresolvedHold -> problem.hostTypeId
                is Problem.OpenField -> problem.hostTypeId
                is Problem.NestedSlotHost -> problem.hostTypeId
            }.startsWith(ns)
        }

    @Test
    fun aStoredRowAndEverythingItCanCarryIsData() {
        val classes = classify()

        listOf(row, embedded, element, held, family, member).forEach {
            assertEquals(DataClass.DATA, classes.classOf(it.id.get()), it.id.get())
        }
        // A field typed as a parent can hold any child.
        assertEquals(DataClass.DATA, classes.classOf(embeddedChild.id.get()))
        // The key decides which row a peer's write lands on.
        assertEquals(DataClass.DATA, classes.classOf("$ns/row/dataIdProvider"))
        assertEquals(emptyList(), classes.own())
    }

    @Test
    fun aSlotThatHoldsAMarkerTraitReachesEveryTypeThatCarriesIt() {
        val marker: TraitSchema = traitSchema("$ns/marker")
        val carrier = composite("$ns/carrier", traits = listOf(marker), fields = { string("$ns/carrier/a") })
        val unmarked = composite("$ns/unmarked", fields = { string("$ns/unmarked/a") })
        val markerRow = composite(
            id = "$ns/markerRow",
            traits = listOf(Syncable()),
            fields = { genericData("$ns/markerRow/slot", of = marker) },
        )

        val classes = classify {
            trait(marker)
            listOf(carrier, unmarked, markerRow).forEach { composite(it) }
        }

        assertEquals(DataClass.DATA, classes.classOf(carrier.id.get()))
        assertEquals(DataClass.API, classes.classOf(unmarked.id.get()))
        assertEquals(emptyList(), classes.own())
    }

    /**
     * A trait schema's own fields describe the trait. Followed as row fields they reach the root
     * trait as a value, and with it every type that carries any trait.
     */
    @Test
    fun carryingATraitDoesNotMakeATypeData() {
        val marker: TraitSchema = traitSchema("$ns/unheldMarker")
        val carrier = composite("$ns/unheldCarrier", traits = listOf(marker), fields = { string("$ns/unheldCarrier/a") })

        val classes = classify { trait(marker); composite(carrier) }

        assertEquals(DataClass.API, classes.classOf(carrier.id.get()), classes.reachedVia[carrier.id.get()])
        assertEquals(DataClass.DATA, classes.classOf("$ns/row/dataIdProvider"), "the row's own traits stay data")
    }

    @Test
    fun whatNoStoredRowReachesIsApiOnly() {
        val classes = classify()

        listOf(apiOnly, otherFamily, otherMember).forEach {
            assertEquals(DataClass.API, classes.classOf(it.id.get()), it.id.get())
        }
    }

    @Test
    fun anAncestorIsDataAndItsOtherSubtypesAreNot() {
        val classes = classify()

        // The row inherits its parent's fields, so the parent is data. Its sibling is not:
        // nothing stored is typed as the parent, so nothing stored can hold the sibling.
        assertEquals(DataClass.DATA, classes.classOf(rowParent.id.get()))
        assertEquals(DataClass.API, classes.classOf(parentsOtherChild.id.get()))
    }

    @Test
    fun aSlotReachesExactlyWhatItHolds() {
        // The slot names `held` and the family. `apiOnly` is registered and not named, which
        // is the whole point of the bound: unbounded, the slot would reach every type.
        val classes = classify()

        assertEquals(DataClass.DATA, classes.classOf(held.id.get()))
        assertEquals(DataClass.API, classes.classOf(apiOnly.id.get()))
        assertTrue(classes.reachedVia.getValue(held.id.get()).startsWith("slot $ns/row/slot"))
    }

    @Test
    fun aDeclaredPeerPayloadIsDataThoughNothingStoresIt() {
        assertEquals(DataClass.API, classify().classOf(apiOnly.id.get()))

        val classes = classify { registerPeerPayload(apiOnly.id.get()) }

        assertEquals(DataClass.DATA, classes.classOf(apiOnly.id.get()))
    }

    @Test
    fun aSlotWithNoBoundIsReported() {
        val unbounded = composite(
            id = "$ns/unbounded",
            traits = listOf(Syncable()),
            // Field.create directly: the DSL refuses to declare a slot without a bound.
            fields = { add(Field.create(id = "$ns/unbounded/slot", type = GenericData.Schema.toType())) },
        )

        val classes = classify { composite(unbounded) }

        assertEquals(
            listOf<Problem>(Problem.UnboundedSlot("$ns/unbounded", "$ns/unbounded/slot")),
            classes.own(),
        )
        // And it is not silently read as "holds everything".
        assertEquals(DataClass.API, classes.classOf(apiOnly.id.get()))
    }

    @Test
    fun aHoldThatNamesNoRegisteredTypeIsReported() {
        val renamedAway = composite("$ns/renamedAway") // named by the slot, never registered
        val dead = composite(
            id = "$ns/dead",
            traits = listOf(Syncable()),
            fields = { genericData("$ns/dead/slot", of = unionType(renamedAway)) },
        )

        assertEquals(
            listOf<Problem>(Problem.UnresolvedHold("$ns/dead", "$ns/dead/slot", "$ns/renamedAway")),
            classify { composite(dead) }.own(),
        )
    }

    @Test
    fun aDataFieldTypedAsAUniversalBaseIsReportedAndNotFannedOut() {
        val open = composite(
            id = "$ns/open",
            traits = listOf(Syncable()),
            fields = { composite("$ns/open/anything", type = Data.Schema) },
        )

        val classes = classify { composite(open) }

        assertEquals(
            listOf<Problem>(Problem.OpenField("$ns/open", "$ns/open/anything", Data.ID)),
            classes.own(),
        )
        assertEquals(DataClass.API, classes.classOf(apiOnly.id.get()))
    }

    @Test
    fun aSlotHostEmbeddedInAnotherRowIsReported() {
        // The write check looks at the saved row's own slots, so a host nested in another row
        // would be written unchecked.
        val wrapper = composite(
            id = "$ns/wrapper",
            traits = listOf(Syncable()),
            fields = { composite("$ns/wrapper/inner", type = row) },
        )

        assertEquals(
            listOf<Problem>(Problem.NestedSlotHost("$ns/wrapper", "$ns/wrapper/inner", row.id.get())),
            classify { composite(wrapper) }.own(),
        )
    }

    @Test
    fun aSlotHostReachedThroughItsParentIsReportedToo() {
        // `rowParent` is the slot host's parent: a field typed as it can hold the host.
        val wrapper = composite(
            id = "$ns/parentWrapper",
            traits = listOf(Syncable()),
            fields = { composite("$ns/parentWrapper/inner", type = rowParent) },
        )

        assertEquals(
            listOf<Problem>(Problem.NestedSlotHost("$ns/parentWrapper", "$ns/parentWrapper/inner", rowParent.id.get())),
            classify { composite(wrapper) }.own(),
        )
    }

    @Test
    fun aFieldTypedAsAUnionReachesEachMember() {
        val unionRow = composite(
            id = "$ns/unionRow",
            traits = listOf(Syncable()),
            fields = { field("$ns/unionRow/either", unionType(apiOnly, otherFamily)) },
        )

        val classes = classify { composite(unionRow) }

        listOf(apiOnly, otherFamily, otherMember).forEach {
            assertEquals(DataClass.DATA, classes.classOf(it.id.get()), it.id.get())
        }
    }
}
