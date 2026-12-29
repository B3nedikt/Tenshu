package org.tenshu.timeline.common

import org.tenshu.core.common.module.composite
import org.tenshu.core.common.module.dynamicProperty
import org.tenshu.core.common.module.operation
import org.tenshu.core.common.module.schemaMigration
import org.tenshu.core.common.module.service
import org.tenshu.core.common.module.tModule
import org.tenshu.core.common.module.trait
import org.tenshu.core.entity.StringDataIdProviderSchema
import org.tenshu.core.timeline.EndsAt
import org.tenshu.core.timeline.Moment
import org.tenshu.core.timeline.MomentDataIdProvider
import org.tenshu.core.timeline.MomentSource
import org.tenshu.core.timeline.MomentSourceDataIdProvider
import org.tenshu.core.timeline.MovementTrace
import org.tenshu.core.timeline.MovementTraceDataIdProvider
import org.tenshu.core.timeline.SnappedRoute
import org.tenshu.core.timeline.SnappedRouteDataIdProvider
import org.tenshu.core.timeline.SubjectRef
import org.tenshu.core.timeline.ResolveTransitStops
import org.tenshu.core.timeline.TimelineService
import org.tenshu.core.timeline.TransitStops
import org.tenshu.core.timeline.Trip
import org.tenshu.core.timeline.TripDataIdProvider
import org.tenshu.core.timeline.TripMember
import org.tenshu.core.timeline.TripMemberDataIdProvider
import org.tenshu.timeline.common.impl.MomentDataIdProviderImpl
import org.tenshu.timeline.common.impl.MomentDto
import org.tenshu.timeline.common.impl.MomentSourceDataIdProviderImpl
import org.tenshu.timeline.common.impl.MomentSourceDto
import org.tenshu.timeline.common.impl.MovementTraceDataIdProviderImpl
import org.tenshu.timeline.common.impl.MovementTraceDto
import org.tenshu.timeline.common.impl.SnappedRouteDataIdProviderImpl
import org.tenshu.timeline.common.impl.SnappedRouteDto
import org.tenshu.timeline.common.impl.SubjectRefDto
import org.tenshu.timeline.common.impl.TransitStopsDto
import org.tenshu.timeline.common.impl.TripDataIdProviderImpl
import org.tenshu.timeline.common.impl.TripDto
import org.tenshu.timeline.common.impl.TripMemberDataIdProviderImpl
import org.tenshu.timeline.common.impl.TripMemberDto

val timelineServiceCommonModule = tModule {

    service(TimelineService.Schema)

    // v1 → v2 (`timeline-home-load-performance.md` §6): `resolveTransitStops`, its `TransitStops`
    // return and the deferred `MovementTrace.TransitStops`. Nothing stored reshaped, so the step is
    // empty; it is registered because the chain is what the readable floor is derived from (HR #9).
    schemaMigration(
        org.tenshu.core.common.schema.migration.schemaMigration(TimelineService.ID, fromVersion = 1) {},
    )
    // v2 → v3 (`timeline-home-load-performance.md` §8.3): `momentEndOf` and the derived
    // `Moment.EndsAt`, so Home's window is a store read. No stored row reshaped, so the step is
    // empty; it keeps a v2 store migrating instead of wiping. ⚠ Never delete it.
    schemaMigration(
        org.tenshu.core.common.schema.migration.schemaMigration(TimelineService.ID, fromVersion = 2) {},
    )
    // Derived on read, never stored (`MomentEndOf`): usable inside a window's predicates.
    dynamicProperty(fromId = Moment.ID, property = Moment.EndsAt)

    composite(
        interfaceClass = TransitStops::class,
        dataSchema = TransitStops.Schema,
        dtoFactory = ::TransitStopsDto
    )

    // ⚠⚠ The deferred property needs BOTH of these, and the client module's `roFactory` on top
    // (as `Person.Avatar` does): without them every select projecting it fails as `error/internal`.
    operation(ResolveTransitStops.Schema)
    dynamicProperty(fromId = MovementTrace.ID, property = MovementTrace.TransitStops)

    composite(
        interfaceClass = SubjectRef::class,
        dataSchema = SubjectRef.Schema,
        dtoFactory = ::SubjectRefDto
    )

    composite(
        interfaceClass = Moment::class,
        dataSchema = Moment.Schema,
        dtoFactory = ::MomentDto
    )

    trait(
        dataSchema = Moment.Schema,
        traitSchema = MomentDataIdProvider.Schema,
        traitFactory = { context, schema ->
            MomentDataIdProviderImpl(context, schema as StringDataIdProviderSchema)
        }
    )

    composite(
        interfaceClass = MomentSource::class,
        dataSchema = MomentSource.Schema,
        dtoFactory = ::MomentSourceDto
    )

    trait(
        dataSchema = MomentSource.Schema,
        traitSchema = MomentSourceDataIdProvider.Schema,
        traitFactory = { context, schema ->
            MomentSourceDataIdProviderImpl(context, schema as StringDataIdProviderSchema)
        }
    )

    composite(
        interfaceClass = TripMember::class,
        dataSchema = TripMember.Schema,
        dtoFactory = ::TripMemberDto
    )

    trait(
        dataSchema = TripMember.Schema,
        traitSchema = TripMemberDataIdProvider.Schema,
        traitFactory = { context, schema ->
            TripMemberDataIdProviderImpl(context, schema as StringDataIdProviderSchema)
        }
    )

    composite(
        interfaceClass = Trip::class,
        dataSchema = Trip.Schema,
        dtoFactory = ::TripDto
    )

    trait(
        dataSchema = Trip.Schema,
        traitSchema = TripDataIdProvider.Schema,
        traitFactory = { context, schema ->
            TripDataIdProviderImpl(context, schema as StringDataIdProviderSchema)
        }
    )

    composite(
        interfaceClass = MovementTrace::class,
        dataSchema = MovementTrace.Schema,
        dtoFactory = ::MovementTraceDto
    )

    trait(
        dataSchema = MovementTrace.Schema,
        traitSchema = MovementTraceDataIdProvider.Schema,
        traitFactory = { context, schema ->
            MovementTraceDataIdProviderImpl(context, schema as StringDataIdProviderSchema)
        }
    )

    composite(
        interfaceClass = SnappedRoute::class,
        dataSchema = SnappedRoute.Schema,
        dtoFactory = ::SnappedRouteDto
    )

    trait(
        dataSchema = SnappedRoute.Schema,
        traitSchema = SnappedRouteDataIdProvider.Schema,
        traitFactory = { context, schema ->
            SnappedRouteDataIdProviderImpl(context, schema as StringDataIdProviderSchema)
        }
    )
}
