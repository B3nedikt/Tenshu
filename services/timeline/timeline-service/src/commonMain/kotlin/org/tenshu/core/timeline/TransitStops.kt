package org.tenshu.core.timeline

import org.tenshu.core.Composite
import org.tenshu.core.Operation
import org.tenshu.core.TBoolean
import org.tenshu.core.TString
import org.tenshu.core.core.TContext
import org.tenshu.core.core.create
import org.tenshu.core.core.findOperation
import org.tenshu.core.relation.Property
import org.tenshu.core.relation.dynamicProperty
import org.tenshu.core.relation.withParams
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.OperationSchema
import org.tenshu.core.schema.composite
import org.tenshu.core.schema.operation
import org.tenshu.core.schema.string
import org.tenshu.core.schema.toType
import org.tenshu.core.toTBoolean
import org.tenshu.core.trait.TerminalOperation

/**
 * The names a transit leg's two ends and its line resolve to on **this** device
 * (`timeline-home-load-performance.md` §6). Each part is `""` when it is unknown; never `null`,
 * because on the deferred [MovementTrace.TransitStops] property `null` already means "not resolved
 * yet".
 *
 * Derived, device-local and never stored on the trace: the answer depends on this device's opt-in,
 * its installed regions and the retry budget, so it is not a fact about the trip (§6.1).
 */
interface TransitStops : Composite {

    override val schema: CompositeSchema get() = Schema

    val originStop: TString get() = getField(Fields.ORIGIN_STOP)
    val destinationStop: TString get() = getField(Fields.DESTINATION_STOP)

    /** The line(s) serving both ends, already rendered by `TransitLineIndex.label`. */
    val line: TString get() = getField(Fields.LINE)

    companion object {
        const val ID = "tenshu/timeline/transitStops"

        val Schema: CompositeSchema = composite(
            id = ID,
            parent = Composite.Schema,
            fields = {
                string(Fields.ORIGIN_STOP)
                string(Fields.DESTINATION_STOP)
                string(Fields.LINE)
            }
        )

        fun create(context: TContext, originStop: String, destinationStop: String, line: String): TransitStops =
            context.create(type = ID, fields = listOf(originStop, destinationStop, line))

        fun none(context: TContext): TransitStops = create(context, "", "", "")
    }

    object Fields {
        const val ORIGIN_STOP = "$ID/originStop"
        const val DESTINATION_STOP = "$ID/destinationStop"
        const val LINE = "$ID/line"
    }
}

/**
 * Resolves a trace's [TransitStops] in Control: the transit gate, the opt-in, per-call timeouts and
 * the bounded retry budget all live in the one implementation (`timeline-home-load-performance.md`
 * §6). A chain operation with a [MovementTrace] receiver, so it can resolve the deferred
 * [MovementTrace.TransitStops] property.
 */
fun MovementTrace.resolveTransitStops(allowGeocoding: Boolean): TransitStops =
    findOperation<ResolveTransitStops>(ResolveTransitStops.ID)
        .resolveTransitStops(trace = this, allowGeocoding = allowGeocoding.toTBoolean())

interface ResolveTransitStops : Operation {

    override val schema: OperationSchema get() = Schema

    fun resolveTransitStops(trace: MovementTrace, allowGeocoding: TBoolean): TransitStops

    companion object {
        const val ID = "${TimelineService.ID}/resolveTransitStops"

        /**
         * The mode a transit leg carries. ⚠ Must equal the app's `MovementModes.TRANSIT`; anything
         * else is never named.
         */
        const val TRANSIT_MODE = "transit"

        val Schema = operation(
            id = ID,
            receiver = MovementTrace.Schema.toType(),
            params = {
                composite(id = Params.TRACE, type = MovementTrace.Schema)
                composite(id = Params.ALLOW_GEOCODING, type = TBoolean.Schema)
            },
            returnType = TransitStops.Schema.toType(),
            traits = listOf(TerminalOperation.Schema),
        )
    }

    object Params {
        const val TRACE = "$ID/trace"

        /**
         * ⚠⚠ The user's place-name opt-in, which lives in Timeline and which Control cannot read.
         * A missing value is **no**: with it off, neither stop is asked (the stop lookup falls back
         * to a third-party geocoder), only the line, which needs no third party.
         */
        const val ALLOW_GEOCODING = "$ID/allowGeocoding"
    }
}

private val transitStops: Property.Dynamic<TransitStops> = dynamicProperty<MovementTrace, TransitStops>(
    id = "${MovementTrace.ID}/transitStops",
    receiver = MovementTrace.Schema,
    params = listOf(TBoolean.Schema),
    // `deferred = true`: the resolver does network and tile IO, so no projection may wait for it
    // (`timeline-home-load-performance.md` §6). One-shot reads see `null`.
    deferred = true,
) { params ->
    val allowed = when (val p = params[0]) {
        is Boolean -> p
        is TBoolean -> p.get()
        else -> false
    }
    resolveTransitStops(allowGeocoding = allowed)
}

/** The deferred stop names of a trace. Bind the opt-in with [TransitStops]`(allowGeocoding)`. */
val MovementTrace.Companion.TransitStops: Property.Dynamic<TransitStops> get() = transitStops

/** [TransitStops] with the opt-in bound, for `relations(MovementTrace.TransitStops(allowed))`. */
@Suppress("FunctionName")
fun MovementTrace.Companion.TransitStops(allowGeocoding: Boolean): Property.Dynamic<TransitStops> =
    transitStops.withParams(allowGeocoding.toTBoolean())
