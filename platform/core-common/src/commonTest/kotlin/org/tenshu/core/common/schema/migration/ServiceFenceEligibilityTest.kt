package org.tenshu.core.common.schema.migration

import org.tenshu.core.common.createCoreTestRegistry
import org.tenshu.core.common.module.ModuleConfiguration
import org.tenshu.core.common.module.composite
import org.tenshu.core.common.module.constant
import org.tenshu.core.common.module.service
import org.tenshu.core.common.module.tModule
import org.tenshu.core.common.module.value
import org.tenshu.core.common.proxy.SchemaRegistry
import org.tenshu.core.TString
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.FenceScope
import org.tenshu.core.schema.Field
import org.tenshu.core.schema.composite
import org.tenshu.core.schema.field
import org.tenshu.core.schema.toType
import org.tenshu.core.schema.genericData
import org.tenshu.core.schema.list
import org.tenshu.core.schema.string
import org.tenshu.core.schema.stringDataId
import org.tenshu.core.trait.Syncable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.tenshu.core.schema.constant as constantSchema
import org.tenshu.core.schema.service as serviceSchema
import org.tenshu.core.schema.value as valueSchema

/**
 * `ServiceFenceEligibility` (`core-schema-fence-relaxation.md` §4.7): a service may be fenced alone
 * only if the rest of the realm's rows parse without it.
 */
class ServiceFenceEligibilityTest {

    private val leafId = "tenshu/test/hold/leaf"
    private val otherId = "tenshu/test/hold/other"

    private val leafFamily = constantSchema("$leafId/family")
    private val leafPart = composite("$leafId/part", fields = { string("$leafId/part/a") })
    private val leafRow: CompositeSchema = composite(
        id = "$leafId/row",
        traits = listOf(Syncable(), stringDataId("$leafId/row/dataIdProvider", "$leafId/row/key")),
        fields = {
            string("$leafId/row/key")
            composite("$leafId/row/part", type = leafPart)
        },
    )

    private fun otherRow(id: String = "$otherId/row", parent: CompositeSchema? = null, fields: MutableList<Field>.() -> Unit = {}) =
        if (parent == null) {
            composite(id = id, traits = listOf(Syncable()), fields = { string("$id/key"); fields() })
        } else {
            composite(id = id, parent = parent, traits = listOf(Syncable()), fields = { string("$id/key"); fields() })
        }

    private fun registry(
        fenceScope: FenceScope = FenceScope.SERVICE,
        leafExtra: ModuleConfiguration.() -> Unit = {},
        other: ModuleConfiguration.() -> Unit = { composite(otherRow()) },
    ): SchemaRegistry = createCoreTestRegistry().apply {
        registerConfig(tModule {
            service(serviceSchema(id = leafId, fenceScope = fenceScope))
            composite(leafPart)
            composite(leafRow)
            constant(leafFamily)
            leafExtra()
        })
        registerConfig(tModule {
            service(serviceSchema(id = otherId))
            other()
        })
    }

    private fun problems(live: SchemaRegistry) = ServiceFenceEligibility.check(live).map { it.description }

    @Test
    fun aServiceNoOtherServiceCanContainIsALeaf() {
        assertEquals(emptyList(), problems(registry()))
    }

    /** A stamp names every service of a type's module, so one of several cannot be held apart from the rest. */
    @Test
    fun aServiceThatSharesItsModuleIsRefused() {
        val shared = registry(leafExtra = { service(serviceSchema(id = "$leafId/sibling")) })

        assertEquals(
            listOf("shares its module with '$leafId/sibling', so no type of that module can be told to be its own"),
            problems(shared),
        )
    }

    @Test
    fun aServiceThatDoesNotDeclareItIsNotJudged() {
        val embedding = registry(fenceScope = FenceScope.REALM) {
            composite(otherRow { composite("$otherId/row/part", type = leafPart) })
        }

        assertEquals(emptyList(), ServiceFenceEligibility.check(embedding))
        assertTrue(ServiceFenceEligibility.problemsFor(embedding, leafId).isNotEmpty())
    }

    @Test
    fun aFieldOfAnotherServicesRowTypedAsItsTypeIsRefused() {
        val embedding = registry { composite(otherRow { composite("$otherId/row/part", type = leafPart) }) }

        assertTrue(problems(embedding).single().startsWith("its type '$leafId/part' is reached"), problems(embedding).toString())
    }

    @Test
    fun aListElementAndASlotBoundAreRefusedToo() {
        val listed = registry { composite(otherRow { list("$otherId/row/parts", of = leafPart) }) }
        val slotted = registry { composite(otherRow { genericData("$otherId/row/slot", of = leafPart) }) }

        assertTrue(problems(listed).any { "'$leafId/part'" in it }, problems(listed).toString())
        assertTrue(problems(slotted).any { "'$leafId/part'" in it }, problems(slotted).toString())
    }

    /** The other service's row would inherit fields this build cannot place. */
    @Test
    fun anotherServicesRowThatExtendsItsTypeIsRefused() {
        val extending = registry { composite(otherRow(parent = leafPart)) }

        assertTrue(problems(extending).any { "'$leafId/part'" in it && "parent of" in it }, problems(extending).toString())
    }

    /** A new member of another service's family, written into that service's rows. */
    @Test
    fun aConstantItAddsToAnotherServicesFamilyIsRefused() {
        val otherFamily = constantSchema("$otherId/family")
        val joined = registry(
            leafExtra = { constant(constantSchema("$leafId/member", otherFamily)) },
            other = {
                constant(otherFamily)
                composite(otherRow { field("$otherId/row/kind", otherFamily.toType()) })
            },
        )

        assertTrue(problems(joined).any { "'$leafId/member'" in it }, problems(joined).toString())
    }

    /**
     * Every string field reaches every named string as a subtype, which is no reason to refuse.
     * A row that names the type is: its field is read with that type's length, and a list writes
     * its id.
     */
    @Test
    fun aNamedPrimitiveIsRefusedOnlyWhereARowNamesIt() {
        val named = valueSchema("$leafId/label", TString.Schema)
        val unnamed = registry(leafExtra = { value(named) })
        val asField = registry(
            leafExtra = { value(named) },
            other = { composite(otherRow { field("$otherId/row/label", named.toType()) }) },
        )
        val asElement = registry(
            leafExtra = { value(named) },
            other = { composite(otherRow { list("$otherId/row/labels", of = named) }) },
        )

        assertEquals(emptyList(), problems(unnamed))
        assertTrue(problems(asField).single().startsWith("its type '$leafId/label' is reached"), problems(asField).toString())
        assertTrue(problems(asElement).single().startsWith("its type '$leafId/label' is reached"), problems(asElement).toString())
    }

    @Test
    fun aServiceThatOwnsAPeerPayloadIsRefused() {
        val wrapping = registry(leafExtra = { registerPeerPayload("$leafId/part") })

        // Once, as the payload's owner: its own payload is not also "reached from another service".
        assertEquals(listOf(true), problems(wrapping).map { it.startsWith("owns the peer payload") }, problems(wrapping).toString())
    }

    @Test
    fun aRealmOnlyServiceIsRefusedWhateverItsShape() {
        val refused = ServiceFenceEligibility.check(registry(), realmOnly = mapOf(leafId to "because"))

        assertEquals("is always fenced with the realm: because", refused.single().description)
        assertTrue("not leaves" in formatFenceEligibilityFailure(refused)!!)
        assertEquals(null, formatFenceEligibilityFailure(emptyList()))
    }
}
