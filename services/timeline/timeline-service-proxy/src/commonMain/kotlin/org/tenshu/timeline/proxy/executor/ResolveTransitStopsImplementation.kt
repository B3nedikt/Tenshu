package org.tenshu.timeline.proxy.executor

import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.TBoolean
import org.tenshu.core.TString
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.executor.SyncOperationImplementation
import org.tenshu.core.entity.Entity
import org.tenshu.core.mapregion.LinesServing
import org.tenshu.core.mapregion.NearestTransitStop
import org.tenshu.core.number.TInteger
import org.tenshu.core.number.toTInteger
import org.tenshu.core.timeline.MovementTrace
import org.tenshu.core.timeline.ResolveTransitStops
import org.tenshu.core.timeline.TransitStops
import org.tenshu.timeline.proxy.transit.TransitLeg
import org.tenshu.timeline.proxy.transit.TransitStopLookups
import org.tenshu.timeline.proxy.transit.TransitStopResolver
import app.tenshu.vectortile.TransitLineIndex
import kotlin.coroutines.cancellation.CancellationException

/**
 * Resolves [MovementTrace.TransitStops] in Control (`timeline-home-load-performance.md` §6).
 *
 * ⚠⚠ **The transit gate lives here and nowhere else.** The property's chain is materialised once
 * against a synthetic receiver and cannot branch on the trace's mode, so this is the one place a
 * walk that ended beside a station is kept from being named after it: anything but a transit leg
 * answers [TransitStops.none] without asking anything.
 *
 * ⚠⚠ **A missing opt-in is no.** The stop lookup falls back to a third-party geocoder, so the stops
 * are asked only when the caller passed `allowGeocoding = true`; the line needs no third party.
 *
 * The lookups are map-region's own operations, dispatched by id, so the tile tier and the geocoder
 * fallback stay where they are.
 */
internal class ResolveTransitStopsImplementation(
    private val resolver: TransitStopResolver,
) : AsyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val context = sessionContext.context
        // ⚠ The receiver arrives as `caller` (an entity on a projection read, a bare composite when
        // called directly), as for `getPersonAvatar`; the declared param is the fallback.
        val trace: Any? = caller ?: params?.get(ResolveTransitStops.Params.TRACE)
        val allowed = (params?.get(ResolveTransitStops.Params.ALLOW_GEOCODING) as? TBoolean)?.get() == true

        val mode = trace.string(MovementTrace.Fields.MODE)
        val traceId = trace.string(MovementTrace.Fields.TRACE_ID)
        if (mode != ResolveTransitStops.TRANSIT_MODE || traceId.isEmpty()) {
            return TransitStops.none(context) as T
        }
        val leg = TransitLeg(
            traceId = traceId,
            startLatE7 = trace.long(MovementTrace.Fields.START_LAT_E7),
            startLngE7 = trace.long(MovementTrace.Fields.START_LNG_E7),
            endLatE7 = trace.long(MovementTrace.Fields.END_LAT_E7),
            endLngE7 = trace.long(MovementTrace.Fields.END_LNG_E7),
        )
        val names = resolver.resolve(leg, allowed, MapRegionLookups(sessionContext, implementationFactory))
        return TransitStops.create(
            context = context,
            originStop = if (allowed) names.originStop else "",
            destinationStop = if (allowed) names.destinationStop else "",
            line = names.line,
        ) as T
    }

    private fun Any?.field(id: String): Data? = when (this) {
        is Entity<*> -> getFieldValue<Data?>(id)
        is Composite -> getField<Data>(id)
        else -> null
    }

    private fun Any?.string(id: String): String = (field(id) as? TString)?.get().orEmpty()

    private fun Any?.long(id: String): Long = (field(id) as? TInteger)?.get() ?: 0L
}

/** [TransitStopLookups] over map-region's operations, in the session that asked. */
private class MapRegionLookups(
    private val sessionContext: SessionContext,
    private val implementationFactory: OperationImplementationFactory,
) : TransitStopLookups {

    override suspend fun stopNear(latE7: Long, lngE7: Long): String = call(
        NearestTransitStop.ID,
        mapOf(
            NearestTransitStop.Params.LAT_E7 to latE7.toTInteger(sessionContext.context),
            NearestTransitStop.Params.LNG_E7 to lngE7.toTInteger(sessionContext.context),
            NearestTransitStop.Params.WITHIN_M to STOP_RADIUS_M.toTInteger(sessionContext.context),
        ),
    )

    override suspend fun lineServing(fromLatE7: Long, fromLngE7: Long, toLatE7: Long, toLngE7: Long): String {
        val refs = call(
            LinesServing.ID,
            mapOf(
                LinesServing.Params.FROM_LAT_E7 to fromLatE7.toTInteger(sessionContext.context),
                LinesServing.Params.FROM_LNG_E7 to fromLngE7.toTInteger(sessionContext.context),
                LinesServing.Params.TO_LAT_E7 to toLatE7.toTInteger(sessionContext.context),
                LinesServing.Params.TO_LNG_E7 to toLngE7.toTInteger(sessionContext.context),
                // ⚠ The same radius as the stops: the same uncertainty about the same two endpoints.
                LinesServing.Params.WITHIN_M to STOP_RADIUS_M.toTInteger(sessionContext.context),
            ),
        )
        return TransitLineIndex.label(refs.split(',').filter { it.isNotBlank() }.toSet()).orEmpty()
    }

    /** `""` on every failure, an absent op included: a blank part reads as "not named". */
    private suspend fun call(operationId: String, params: Map<String, Data>): String = try {
        val result: Data? = when (val implementation = implementationFactory(operationId)) {
            is AsyncOperationImplementation ->
                implementation.execute(sessionContext, null, implementationFactory, null, params)
            is SyncOperationImplementation ->
                implementation.execute(sessionContext, null, implementationFactory, null, params)
            else -> null
        }
        (result as? TString)?.get().orEmpty()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        ""
    }

    private companion object {
        /**
         * How far a **transit** leg's endpoint may sit from a named stop and still be named by it
         * (`timeline-movement-capture.md` §32.14).
         *
         * **Measured, not guessed.** Against the production tiles at the reported journey's own
         * endpoints: one station answers at **79 m** and a metro station at **210 m** — the latter because
         * the rider surfaces some way from the platform, which is the normal shape of a metro exit.
         * 300 m covers both. ⚠ It is also where the first false positive appears (an office sits 252 m
         * from a metro station), which is survivable *only* because this is asked on transit legs
         * alone (the gate above): a walk that finishes near a station is never offered to it.
         *
         * ⚠ `StopTileReader` ranks **tier before distance**, so a `station` still beats a `tram_stop`
         * inside this radius: at the U5 exit that is Odeonsplatz (210 m) over a nearer
         * stop named after a street (165 m). Widening the radius does not mean taking the nearest thing.
         */
        const val STOP_RADIUS_M = 300L
    }
}
