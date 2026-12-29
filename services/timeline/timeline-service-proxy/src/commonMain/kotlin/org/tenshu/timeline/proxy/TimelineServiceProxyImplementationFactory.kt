package org.tenshu.timeline.proxy

import org.tenshu.core.common.proxy.executor.OperationImplementation
import org.tenshu.core.timeline.MomentEndOf
import org.tenshu.core.timeline.RecordMoment
import org.tenshu.core.timeline.RecordMovementTrace
import org.tenshu.core.timeline.RecordSnappedRoute
import org.tenshu.core.timeline.RecordTrip
import org.tenshu.core.timeline.ResolveTransitStops
import org.tenshu.timeline.proxy.executor.MomentEndOfImplementation
import org.tenshu.timeline.proxy.executor.RecordMomentImplementation
import org.tenshu.timeline.proxy.executor.RecordMovementTraceImplementation
import org.tenshu.timeline.proxy.executor.RecordSnappedRouteImplementation
import org.tenshu.timeline.proxy.executor.RecordTripImplementation
import org.tenshu.timeline.proxy.executor.ResolveTransitStopsImplementation
import org.tenshu.timeline.proxy.transit.TransitStopResolver

/**
 * [transitStops] must be **one instance per Control** in production: it holds the memo, the running
 * lookups and the saved names. Left out, each resolution gets a fresh one, which still names legs
 * but remembers nothing (fine for tests and the web SDK, which has no geocoder).
 */
fun timelineServiceProxyImplementationFactory(
    id: String,
    transitStops: TransitStopResolver? = null,
): OperationImplementation? {
    return when (id) {
        RecordMoment.ID -> RecordMomentImplementation()
        RecordTrip.ID -> RecordTripImplementation()
        RecordMovementTrace.ID -> RecordMovementTraceImplementation()
        RecordSnappedRoute.ID -> RecordSnappedRouteImplementation()
        MomentEndOf.ID -> MomentEndOfImplementation()
        ResolveTransitStops.ID -> ResolveTransitStopsImplementation(transitStops ?: TransitStopResolver())
        else -> null
    }
}
