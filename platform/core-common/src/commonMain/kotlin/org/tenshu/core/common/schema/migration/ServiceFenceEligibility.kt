package org.tenshu.core.common.schema.migration

import org.tenshu.core.common.proxy.SchemaRegistry
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.ConstantSchema
import org.tenshu.core.schema.FenceScope

/**
 * The part of `FenceScope.SERVICE` a schema walk can check: the service is a **leaf**
 * (`core-schema-fence-relaxation.md` §4.7).
 *
 * A held service's blocks are set aside unparsed while every other block in the realm is applied.
 * That only works if no other service's rows can *contain* the held service's types: a composite
 * is positional with no length prefix, so a reader cannot skip an embedded value it does not
 * know and carry on behind it. So for each service that declares `FenceScope.SERVICE`:
 *
 *  - nothing stored or synced that another service owns reaches one of its types as a value: by
 *    a typed field, a type parameter, a `genericData` bound, a relation's element type, a parent
 *    whose fields it would inherit, or a subtype of a type it does hold;
 *  - it has its module to itself. A module is one release unit and nothing says which of its
 *    services a type belongs to, so a stamp names them all and none can be told from the rest;
 *  - it owns no peer payload, the wrapper every block is read through;
 *  - a named subtype of a primitive counts only where another service's row names it. A field
 *    typed as the named type is read with that type's length, and a list, union or slot writes
 *    its id. Being a subtype of a primitive some row holds is not enough;
 *  - it is not one of [check]'s `realmOnly` services, which are excluded for what they *do*
 *    with rows as they arrive and not for their shape.
 *
 * ⚠ A **reference** is not followed: it serializes as an id, so a row that points at a held row
 * parses, and merely dangles until the held blocks are replayed. Whether everything that reads
 * such a reference tolerates that is the half no walk can check. It is the review each declaring
 * service records in its KDoc.
 *
 * ⚠ **Development-time only**, like the shape baseline, and bounded by the same graph: a service
 * the checked registry does not register is not judged.
 */
object ServiceFenceEligibility {

    /** Why [serviceId] may not declare `FenceScope.SERVICE`. */
    data class Problem(val serviceId: String, val description: String)

    /** Every problem of every service in [live] that declares `FenceScope.SERVICE`. */
    fun check(live: SchemaRegistry, realmOnly: Map<String, String> = emptyMap()): List<Problem> =
        live.serviceSchemas()
            .filter { it.fenceScope == FenceScope.SERVICE }
            .map { it.id.get() }
            .distinct()
            .sorted()
            .flatMap { problemsFor(live, it, realmOnly) }

    /** What stops [serviceId] from being fenced alone, whether or not it declares it. */
    fun problemsFor(
        live: SchemaRegistry,
        serviceId: String,
        /** Service id to the reason it is excluded whatever its shape. */
        realmOnly: Map<String, String> = emptyMap(),
    ): List<Problem> {
        val problems = mutableListOf<Problem>()
        realmOnly[serviceId]?.let { problems += Problem(serviceId, "is always fenced with the realm: $it") }
        live.moduleSiblingsOf(serviceId).takeIf { it.isNotEmpty() }?.let { siblings ->
            problems += Problem(
                serviceId,
                "shares its module with ${siblings.joinToString { "'$it'" }}, so no type of that module can be told to be its own",
            )
        }
        live.peerPayloadTypeIds().filter { live.owningServiceOf(it) == serviceId }.forEach {
            problems += Problem(serviceId, "owns the peer payload '$it', which every block is read through")
        }
        // Everything the rest of the realm's rows can contain.
        val rest = SchemaDataClassification.reachableFrom(live) { rootId -> live.owningServiceOf(rootId) != serviceId }
        rest.reachedVia
            .filterKeys { live.owningServiceOf(it) == serviceId }
            // A named subtype of a primitive is reached from every field of that primitive,
            // which says nothing. It counts only where a row names it.
            .filterKeys {
                val schema = live.getSchema(it)
                schema is CompositeSchema || schema is ConstantSchema || it in rest.namedByRows
            }
            .forEach { (typeId, via) ->
                problems += Problem(
                    serviceId,
                    "its type '$typeId' is reached from another service's rows as $via, so those rows cannot be parsed without it",
                )
            }
        return problems
    }
}

/** Renders [problems] as the failure a developer sees, or `null` when there is nothing to report. */
fun formatFenceEligibilityFailure(problems: List<ServiceFenceEligibility.Problem>): String? {
    if (problems.isEmpty()) return null
    return buildString {
        appendLine(
            "${problems.map { it.serviceId }.distinct().size} service(s) declare `FenceScope.SERVICE` and are " +
                "not leaves. A held service's blocks are set aside unparsed, so nothing another " +
                "service stores may contain its types (core-schema-fence-relaxation.md §4.7). " +
                "Declare `FenceScope.REALM`, or change the other service to hold a reference:"
        )
        problems.forEach { appendLine("  - ${it.serviceId}: ${it.description}") }
    }
}
