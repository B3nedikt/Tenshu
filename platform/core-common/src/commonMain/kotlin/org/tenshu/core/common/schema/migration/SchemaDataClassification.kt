package org.tenshu.core.common.schema.migration

import org.tenshu.core.schema.Field
import org.tenshu.core.TValue
import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.proxy.SchemaRegistry
import org.tenshu.core.common.util.isGenericDataField
import org.tenshu.core.entity.DataIdProvider
import org.tenshu.core.entity.Entity
import org.tenshu.core.reference.Reference
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.DataSchema
import org.tenshu.core.schema.GenericData
import org.tenshu.core.schema.OperationSchema
import org.tenshu.core.reference.ReferenceSchema
import org.tenshu.core.schema.RelationSchema
import org.tenshu.core.schema.Type
import org.tenshu.core.schema.UnionSchema
import org.tenshu.core.schema.UnionType
import org.tenshu.core.schema.baseSchema
import org.tenshu.core.schema.holds
import org.tenshu.core.schema.hasTrait
import org.tenshu.core.schema.isSubtypeOf
import org.tenshu.core.schema.params
import org.tenshu.core.trait.Syncable
import org.tenshu.core.trait.TraitSchema

/**
 * Which registered types are **data** (stored rows and anything synced) and which are **API-only**
 * (seen by the other binary on this device and by nothing else), computed by a walk over the
 * registered schemas (`core-schema-fence-relaxation.md` §3.2).
 *
 * The distinction is what a service's two version numbers will be bumped by: a data change can be
 * misread by another device and has to fence it, an API-only change cannot leave this device.
 * There is no mixed class. A type an operation returns and a stored row also holds is data, because
 * reachability from a stored root wins.
 *
 * ## The walk
 *
 * **Roots:** every composite that is `Syncable`, has a `DataIdProvider` or is an entity type, the
 * element type of every service-data relation, and every declared peer payload
 * (`ModuleConfiguration.registerPeerPayload`): a composite no row stores and another device reads,
 * which nothing in its schema marks.
 *
 * **Closure**, from each root:
 *  - every type a field names, through lists and other type parameters. A reference field is not
 *    followed: it serializes as an id, and its target is a root in its own right if it is stored;
 *  - a `genericData` slot contributes exactly its declared [Field.holds];
 *  - every registered subtype of a type reached **as a value**, since a field typed as a parent
 *    can hold any child, which is also how the members of a constant family are reached;
 *  - every ancestor, whose fields the row inherits, and every trait, since a `DataIdProvider`
 *    decides the row's key.
 *
 * ⚠ An ancestor is not expanded to its other subtypes. A row that extends `Composite` does not
 * make every composite data; a field *typed* `Composite` would.
 *
 * ## What the walk cannot bound
 *
 * Reported in [problems] instead of being guessed at:
 *  - a slot with no `of` ([Problem.UnboundedSlot]);
 *  - an `of` id no registered type answers to ([Problem.UnresolvedHold]);
 *  - a data field typed as one of the universal bases ([Problem.OpenField]). Such a field can hold
 *    any registered type, so an honest closure would be the whole registry. The walk does not
 *    expand it, which makes every `api` verdict conditional on the listed fields never being
 *    written with an API-only type;
 *  - a composite with a slot used as another composite's field type ([Problem.NestedSlotHost]):
 *    the write-side check looks at a saved row's own slots only.
 *
 * Stored **property** values are not typed by the schema graph at all (a property relation
 * declares no value type), so they enter only as roots of their own.
 */
class SchemaDataClassification(
    /** Every data type id, mapped to the edge that first reached it, for the failure message. */
    val reachedVia: Map<String, String>,
    val problems: List<Problem>,
    /**
     * The types a reached row **names**: as a field's type, a list element, a type parameter, a
     * union member or a `genericData` bound. A type reached only because it is a subtype of one
     * of these is not in the set: nothing declares that a row holds it.
     */
    val namedByRows: Set<String> = emptySet(),
) {

    enum class DataClass(val token: String) {
        DATA("data"),
        API("api");

        companion object {
            fun ofToken(token: String): DataClass? = entries.firstOrNull { it.token == token }
        }
    }

    sealed interface Problem {
        data class UnboundedSlot(val hostTypeId: String, val fieldId: String) : Problem
        data class UnresolvedHold(val hostTypeId: String, val fieldId: String, val heldTypeId: String) : Problem
        data class OpenField(val hostTypeId: String, val fieldId: String, val openTypeId: String) : Problem
        data class NestedSlotHost(val hostTypeId: String, val fieldId: String, val slotHostTypeId: String) : Problem
    }

    fun classOf(typeId: String): DataClass =
        if (typeId in reachedVia) DataClass.DATA else DataClass.API

    companion object {

        /**
         * Bases every type descends from. A field typed as one of them is an [Problem.OpenField].
         * (`TConstant.ID` and `TValue.ID` are one id.)
         */
        private val OPEN_BASES = setOf(Data.ID, Composite.ID, Entity.ID, TValue.ID)

        fun of(live: SchemaRegistry): SchemaDataClassification = Walk(live).run()

        /**
         * The same walk started only from the roots [isRoot] accepts, by type id (a relation's
         * own id for a relation's element type). What it reaches is what rows of those roots
         * can contain, which is how `ServiceFenceEligibility` asks whether the rest of the realm
         * can be parsed without one service.
         */
        fun reachableFrom(live: SchemaRegistry, isRoot: (String) -> Boolean): SchemaDataClassification =
            Walk(live, isRoot).run()

        /**
         * The type ids that are **device-local**: what the rows declared with
         * `ModuleConfiguration.registerDeviceLocal` can contain, less everything a row of any
         * other root can contain. The second half is what keeps the declaration honest: a type
         * a synced row embeds is not local because a local row embeds it too.
         *
         * A service relation that reads nothing but declared rows is a local root as well: it
         * is how an app reads them, and it stores and sends nothing of its own.
         */
        fun deviceLocal(live: SchemaRegistry): Set<String> {
            // A type that syncs is never device-local, whatever a module declares.
            val syncs = live.allSchemas()
                .filter { it is CompositeSchema && it.hasTrait(Syncable.ID) }
                .mapTo(HashSet()) { it.id.get() }
            val declared = live.deviceLocalTypeIds().toSet() - syncs
            if (declared.isEmpty()) return emptySet()
            val localRoots = declared + live.allSchemas()
                .filterIsInstance<RelationSchema.ServiceDataRelationSchema>()
                .filter { relation -> relation.type.elementTypeIds().let { it.isNotEmpty() && declared.containsAll(it) } }
                .map { it.id.get() }
            val local = reachableFrom(live) { it in localRoots }.reachedVia.keys
            val elsewhere = reachableFrom(live) { it !in localRoots }.reachedVia.keys
            return local - elsewhere
        }

        /** What a relation's type reads rows of: its own type, or a container's elements. */
        private fun Type.elementTypeIds(): Set<String> = when {
            this is UnionType -> types.toList().flatMapTo(HashSet()) { it.elementTypeIds() }
            params.toList().isNotEmpty() -> params.toList().flatMapTo(HashSet()) { it.type.elementTypeIds() }
            else -> setOfNotNull(baseSchema?.id?.get())
        }
    }

    private class Walk(private val live: SchemaRegistry, private val acceptRoot: (String) -> Boolean = { true }) {

        private val schemas: Map<String, DataSchema> =
            live.allSchemas().associateBy { it.id.get() }

        /** parent id → the ids registered directly under it. */
        private val children: Map<String, List<String>> =
            schemas.values
                .mapNotNull { schema -> schema.parent?.id?.get()?.let { it to schema.id.get() } }
                .groupBy({ it.first }, { it.second })

        /** trait id (and each trait it extends) → the ids of the types that declare it. */
        private val carriers: Map<String, List<String>> =
            schemas.values
                .filterIsInstance<CompositeSchema>()
                .flatMap { schema ->
                    schema.traits.toList().flatMap { trait ->
                        generateSequence<DataSchema>(trait) { it.parent }
                            .map { it.id.get() to schema.id.get() }
                            .toList()
                    }
                }
                .distinct()
                .groupBy({ it.first }, { it.second })

        private val reachedVia = LinkedHashMap<String, String>()
        private val namedByRows = mutableSetOf<String>()
        private val expandedAsValue = HashSet<String>()
        private val problems = LinkedHashSet<Problem>()

        /** (typeId, via, asValue). An explicit queue: the subtype fan-out is wide. */
        private val queue = ArrayDeque<Triple<String, String, Boolean>>()

        fun run(): SchemaDataClassification {
            for (schema in schemas.values.sortedBy { it.id.get() }) {
                if (schema.isRoot() && acceptRoot(schema.id.get())) queue += Triple(schema.id.get(), "root", true)
                if (schema is RelationSchema.ServiceDataRelationSchema && acceptRoot(schema.id.get())) {
                    enqueueType(schema.type, via = "relation ${schema.id.get()}", hostTypeId = null, fieldId = null)
                }
            }
            live.peerPayloadTypeIds().filter(acceptRoot).forEach { queue += Triple(it, "peer payload", true) }
            while (queue.isNotEmpty()) {
                val (typeId, via, asValue) = queue.removeFirst()
                visit(typeId, via, asValue)
            }
            reportNestedSlotHosts()
            return SchemaDataClassification(reachedVia, problems.toList(), namedByRows.toSet())
        }

        private fun DataSchema.isRoot(): Boolean {
            if (this !is CompositeSchema) return false
            // Schemas that describe the schema system, not a row.
            if (this is RelationSchema || this is OperationSchema || this is TraitSchema) return false
            val id = id.get()
            if (id in OPEN_BASES) return false
            return hasTrait(Syncable.ID) || hasTrait(DataIdProvider.ID) || isSubtypeOf(Entity.ID)
        }

        private fun visit(typeId: String, via: String, asValue: Boolean) {
            val first = typeId !in reachedVia
            if (first) reachedVia[typeId] = via
            val schema = schemas[typeId]

            if (first && schema != null) {
                schema.parent?.id?.get()?.let { queue += Triple(it, "parent of $typeId", false) }
                if (schema is CompositeSchema) {
                    schema.traits.toList().forEach { queue += Triple(it.id.get(), "trait of $typeId", false) }
                    // ⚠ A trait schema's own fields describe the trait (what it requires of its
                    // carrier). No row stores them, and following them reaches the root trait as
                    // a value, which stands for every type that carries any trait at all.
                    val rowFields = if (schema is TraitSchema) emptyList() else schema.values.toList()
                    rowFields.forEach { field ->
                        val fieldId = field.id.get()
                        val holds = field.holds
                        when {
                            holds != null -> holds.forEach { held ->
                                if (held !in schemas) problems += Problem.UnresolvedHold(typeId, fieldId, held)
                                namedByRows += held
                                queue += Triple(held, "slot $fieldId of $typeId", true)
                            }
                            field.isGenericDataField -> problems += Problem.UnboundedSlot(typeId, fieldId)
                            else -> enqueueType(field.type, "field $fieldId of $typeId", typeId, fieldId)
                        }
                    }
                }
            }

            if (asValue && expandedAsValue.add(typeId)) {
                children[typeId].orEmpty().forEach { queue += Triple(it, "subtype of $typeId", true) }
                // A trait named as a value (a slot that holds a marker) stands for every type
                // that carries it.
                if (schema is TraitSchema) {
                    carriers[typeId].orEmpty().forEach { queue += Triple(it, "carries $typeId", true) }
                }
            }
        }

        private fun enqueueType(type: Type, via: String, hostTypeId: String?, fieldId: String?) {
            if (type is UnionType) {
                type.types.toList().forEach { enqueueType(it, via, hostTypeId, fieldId) }
                return
            }
            val base = type.baseSchema ?: return
            val baseId = base.id.get()
            if (base is ReferenceSchema || baseId == Reference.ID) return
            namedByRows += baseId
            if (base is UnionSchema) {
                base.members.toList().forEach {
                    namedByRows += it.id.get()
                    queue += Triple(it.id.get(), via, true)
                }
            }
            if (baseId in OPEN_BASES || baseId == GenericData.ID) {
                if (hostTypeId != null && fieldId != null) {
                    problems += Problem.OpenField(hostTypeId, fieldId, baseId)
                }
                // Marked, never fanned out to its subtypes: that would be the whole registry.
                queue += Triple(baseId, via, false)
            } else {
                queue += Triple(baseId, via, true)
            }
            type.params.toList().forEach { enqueueType(it.type, via, hostTypeId, fieldId) }
        }

        private fun reportNestedSlotHosts() {
            // A slot host and each of its ancestors: a field typed as the parent can hold the host.
            val slotHosts = schemas.values
                .filterIsInstance<CompositeSchema>()
                .filter { schema -> schema.values.toList().any { it.isGenericDataField } }
                .flatMap { host -> generateSequence<DataSchema>(host) { it.parent }.map { it.id.get() }.toList() }
                .filter { it !in OPEN_BASES }
                .toSet()
            if (slotHosts.isEmpty()) return
            for (schema in schemas.values.filterIsInstance<CompositeSchema>()) {
                for (field in schema.values.toList()) {
                    field.type.mentionedTypeIds().filter { it in slotHosts }.forEach {
                        problems += Problem.NestedSlotHost(schema.id.get(), field.id.get(), it)
                    }
                }
            }
        }

        private fun Type.mentionedTypeIds(): List<String> {
            if (this is UnionType) return types.toList().flatMap { it.mentionedTypeIds() }
            val base = baseSchema ?: return emptyList()
            if (base is ReferenceSchema || base.id.get() == Reference.ID) return emptyList()
            return listOf(base.id.get()) + params.toList().flatMap { it.type.mentionedTypeIds() }
        }
    }
}

/** One line per problem, for a test failure or a report. */
fun SchemaDataClassification.Problem.describe(): String = when (this) {
    is SchemaDataClassification.Problem.UnboundedSlot ->
        "genericData field '$fieldId' of '$hostTypeId' declares no `of`"
    is SchemaDataClassification.Problem.UnresolvedHold ->
        "genericData field '$fieldId' of '$hostTypeId' holds '$heldTypeId', which no registered type answers to"
    is SchemaDataClassification.Problem.OpenField ->
        "field '$fieldId' of data type '$hostTypeId' is typed '$openTypeId' and can hold any registered type"
    is SchemaDataClassification.Problem.NestedSlotHost ->
        "field '$fieldId' of '$hostTypeId' embeds '$slotHostTypeId', whose genericData slot is only " +
            "checked when it is the saved row itself"
}
