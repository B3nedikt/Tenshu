package org.tenshu.core.timeline

import org.tenshu.core.Operation
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.filter
import org.tenshu.core.inRange
import org.tenshu.core.core.findOperation
import org.tenshu.core.number.TInteger
import org.tenshu.core.relation.Property
import org.tenshu.core.relation.dynamicProperty
import org.tenshu.core.request.RequestObject
import org.tenshu.core.request.roProvider
import org.tenshu.core.schema.OperationSchema
import org.tenshu.core.schema.composite
import org.tenshu.core.schema.operation
import org.tenshu.core.schema.toType
import org.tenshu.core.trait.TerminalOperation

/**
 * When a moment **ends**, in epoch milliseconds: [Moment.timestamp] + [Moment.durationSec], the
 * resolver behind [Moment.EndsAt] (`timeline-home-load-performance.md` §8.3).
 *
 * **Why it exists.** Home reads the moments that *reach* a window, not only those that start in
 * it: a stay that began days earlier is the neighbour of the window's first moment. A moment's end
 * is not a stored field, so the read used to fetch every start from a week before the window and
 * keep only the rare long one, which was most of the rows it shipped. With this property the cut
 * is a store read:
 *
 * ```
 * moments.filter<Moment> { timestamp.inRange(Long.MIN_VALUE, untilMs) }
 *     .filter<Moment> { endsAt.inRange(fromMs + 1, Long.MAX_VALUE) }
 * ```
 *
 * **Why derived on read and not stored.** `Moment` rides positionally inside `recordMoment`'s
 * parameters, so it cannot gain a field (`SchemaMigrationRegistry.verify` refuses a nested
 * reshape, `core-schema-evolution.md` §8.4). A derived property changes no stored byte: nothing
 * migrates, nothing is backfilled, and a moment written years ago answers like a new one.
 * `Event.EndDay` (calendar) is the precedent.
 *
 * **Why an operation.** The chain DSL has no arithmetic, so the template calls this and the sum
 * runs as ordinary Kotlin in the proxy.
 *
 * ⚠ Pure and synchronous: it runs once per row of a scan, so it may not touch the store.
 * ⚠ A negative duration counts as zero, so a moment never ends before it starts.
 */
fun Moment.endOf(): TInteger = findOperation<MomentEndOf>(MomentEndOf.ID).endOf(this)

interface MomentEndOf : Operation {

    override val schema: OperationSchema
        get() = Schema

    fun endOf(moment: Moment): TInteger

    companion object {
        const val ID = "tenshu/timeline/service/momentEndOf"

        val Schema = operation(
            id = ID,
            receiver = Moment.Schema.toType(),
            params = {
                composite(id = Params.MOMENT, type = Moment.Schema)
            },
            traits = listOf(TerminalOperation.Schema),
        )

        /** The rule, shared by the proxy's resolver and any in-memory reader. */
        fun endsAtMs(timestampMs: Long, durationSec: Long): Long =
            timestampMs + durationSec.coerceAtLeast(0L) * 1_000L
    }

    object Params {
        const val MOMENT = "$ID/moment"
    }
}

private val momentEndsAt: Property.Dynamic<TInteger> = dynamicProperty<Moment, TInteger>(
    id = "${Moment.ID}/endsAt",
    receiver = Moment.Schema,
) { endOf() }

/** When the moment ends, epoch ms, derived on read; see [MomentEndOf]. */
val Moment.Companion.EndsAt: Property.Dynamic<TInteger> get() = momentEndsAt

/** Chain accessor for [Moment.EndsAt] inside a predicate. Only valid on a chain RO. */
val Moment.endsAt: TInteger
    get() {
        val ro = this as? RequestObject
            ?: error("Moment.endsAt requires a chain RO (RequestObject); was called on $this")
        return ro.context.roProvider().createRequestObject(
            type = TInteger.Schema.toType(),
            requestChain = ro.requestChain.addReference(momentEndsAt.id),
            context = ro.context,
        ) as TInteger
    }

/**
 * The moments that **overlap** `[fromMs, untilMs)`, cut in the store: a moment starts before
 * [untilMs] and its derived end ([Moment.EndsAt]) falls after [fromMs]. However long ago a stay
 * began, it is read if it reaches the window, and nothing that ended before it crosses IPC
 * (`timeline-home-load-performance.md` §8.3).
 *
 * ⚠ One copy, for Home's window read and for `MomentEndsAtWindowTest`, which runs it through the
 * proxy: a test of a copy would pass while the read itself changed.
 * ⚠ "After", strictly: `inRange` is half-open, so the lower bound is `fromMs + 1`. A moment that
 * ends exactly at `fromMs` does not overlap the window, as the projection reads it.
 */
fun TList<Moment>.overlapping(fromMs: Long, untilMs: Long) =
    filter<Moment> { timestamp.inRange(Long.MIN_VALUE, untilMs) }
        .filter<Moment> { endsAt.inRange(fromMs + 1, Long.MAX_VALUE) }
