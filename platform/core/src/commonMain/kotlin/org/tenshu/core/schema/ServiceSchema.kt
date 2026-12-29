package org.tenshu.core.schema

import org.tenshu.core.collection.list.TList

interface ServiceSchema : DataSchema {
    val relationSchemas: TList<RelationSchema>
        get() = getField(Fields.RELATIONS)

    /**
     * This service's **data** version (`core-schema-evolution.md` §4,
     * `core-schema-fence-relaxation.md` §3.1): stored rows and anything synced. It is what the
     * store stamp, the migration chain, the block stamp and the realm epoch record, so it fences
     * other devices. Bumped in the same file as the change, so the Δ and the bump land on the
     * same screenful.
     *
     * Code-side schema metadata, **never serialized** (the `@defer`
     * `deferredByDefault` precedent: positional composites make added fields
     * peer-breaking, so schema metadata stays off the wire). It reaches the wire
     * only through the frozen `VersionVector` envelope — the announce op (E1) and
     * the block stamp. A `ServiceSchema` materialized from bytes reports the
     * default; only the DSL-declared instance carries the real value.
     */
    val version: Int
        get() = 1

    /**
     * This service's **API** version (`core-schema-fence-relaxation.md` §3.1): everything the
     * other binary on this device can see, so operations, their parameters and returns, errors,
     * and every data shape too. It moves on every change of either kind, which makes it a
     * superset of [version] and never below it, and it gates only the app↔Control announce.
     * It is never stored and never leaves the device.
     *
     * Code-side and never serialized, like [version].
     */
    val apiVersion: Int
        get() = version

    /**
     * The oldest client [apiVersion] this build still serves. It stays put across additions and
     * is raised to the new [apiVersion] by a reshape in place or a removal, which cuts older
     * apps off with a named refusal where they would otherwise misread.
     */
    val apiFloor: Int
        get() = 1

    /**
     * How far the fence reaches when another device has written this service's rows at a data
     * version this build cannot read (`core-schema-fence-relaxation.md` §4.1).
     *
     * ⚠⚠ [FenceScope.SERVICE] is a statement about the service's invariants, which no schema
     * walk can prove. It is true only if nothing deletes, rewrites or reports an error because a
     * row of this service is missing or stale while rows of other services are present, and
     * nothing writes its rows unasked from that stale state. The declaring service's KDoc records
     * that review, and `ServiceFenceEligibility` holds the part a walk can check: the service is
     * a leaf.
     *
     * Code-side and never serialized, like [version].
     */
    val fenceScope: FenceScope
        get() = FenceScope.REALM

    companion object {
        const val ID = "tenshu/core/data/schema/service"

        val Schema: CompositeSchema = composite(
            id = ID,
            parent = DataSchema.Schema,
            fields = {
                list(Fields.RELATIONS, of = RelationSchema.Schema)
            }
        )
    }

    object Fields {
        const val RELATIONS = "${ID}/relations"
    }
}

/** What stops syncing when a peer is ahead of this build on one service's data version. */
enum class FenceScope {
    /** The whole realm stops until this build is updated. The default, and always safe. */
    REALM,

    /** Only this service's blocks are set aside; the rest of the realm keeps syncing. */
    SERVICE,
}
