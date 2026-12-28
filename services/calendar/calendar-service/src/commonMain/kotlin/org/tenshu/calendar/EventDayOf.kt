package org.tenshu.calendar

import org.tenshu.core.Operation
import org.tenshu.core.TBoolean
import org.tenshu.core.core.findOperation
import org.tenshu.core.equalTo
import org.tenshu.core.number.TInteger
import org.tenshu.core.relation.Property
import org.tenshu.core.relation.dynamicProperty
import org.tenshu.core.request.RequestObject
import org.tenshu.core.request.roProvider
import org.tenshu.core.schema.OperationSchema
import org.tenshu.core.schema.boolean
import org.tenshu.core.schema.composite
import org.tenshu.core.schema.operation
import org.tenshu.core.schema.toType
import org.tenshu.core.toTBoolean
import org.tenshu.core.trait.TerminalOperation

/**
 * An event's start or end **local date as an epoch day**, the resolver behind [Event.StartDay] and
 * [Event.EndDay] (`timeline-home-load-performance.md` §12).
 *
 * **Why these exist.** A calendar window is "every one-off event whose days overlap these, plus
 * every series". [Event.startLocal] and [Event.endLocal] are ISO local strings, and `inRange`
 * compares numbers only (on a string it matches nothing, by design), so the window could not be a
 * store read. These derived properties make it one:
 *
 * ```
 * events.filter<Event> { oneOff equalTo true }
 *     .filter<Event> { startDay.inRange(Long.MIN_VALUE, toDay + 1) }
 *     .filter<Event> { endDay.inRange(fromDay - 1, Long.MAX_VALUE) }
 * ```
 *
 * **Why derived on read and not stored.** Positional encoding inlines `Event` into
 * [ApplyExternalEvents]' parameters, and a type embedded in another cannot gain a field yet (the
 * migration registry rejects a nested reshape, `core-schema-evolution.md` §8.4). A derived
 * property changes no stored byte, so nothing migrates and nothing needs a backfill: an event
 * written years ago answers as readily as one written now. `File.Category` is the precedent.
 *
 * **Why an operation.** Parsing a date is not something the chain DSL can express, so the template
 * calls this, and the parse runs as ordinary Kotlin in the proxy ([EventDays]).
 *
 * ⚠ Pure and synchronous: it runs once per row of a scan, so it may not touch the store.
 * ⚠ A date in the event's OWN local time, never converted to the reader's zone: that is the date
 * `OccurrenceResolver` windows on. ⚠ A reader's end bound reaches back one day before its window,
 * because the expander does (an override can move an event in from the day before); then the day
 * filters are a superset of what the resolver keeps, and the resolver still makes the exact cut.
 */
fun Event.dayOf(end: Boolean): TInteger =
    findOperation<EventDayOf>(EventDayOf.ID).dayOf(this, end.toTBoolean())

interface EventDayOf : Operation {

    override val schema: OperationSchema
        get() = Schema

    fun dayOf(event: Event, end: TBoolean): TInteger

    companion object {
        const val ID = "tenshu/calendar/service/eventDayOf"

        val Schema = operation(
            id = ID,
            receiver = Event.Schema.toType(),
            params = {
                composite(id = Params.EVENT, type = Event.Schema)
                boolean(Params.END)
            },
            traits = listOf(TerminalOperation.Schema),
        )
    }

    object Params {
        const val EVENT = "$ID/event"
        const val END = "$ID/end"
    }
}

private val eventStartDay: Property.Dynamic<TInteger> = dynamicProperty<Event, TInteger>(
    id = "${Event.ID}/startDay",
    receiver = Event.Schema,
) { dayOf(end = false) }

private val eventEndDay: Property.Dynamic<TInteger> = dynamicProperty<Event, TInteger>(
    id = "${Event.ID}/endDay",
    receiver = Event.Schema,
) { dayOf(end = true) }

// A pure chain template, no operation: the DSL has `equalTo` but no negation, so the series read
// asks `oneOff equalTo false` rather than "has a rule".
private val eventOneOff: Property.Dynamic<TBoolean> = dynamicProperty<Event, TBoolean>(
    id = "${Event.ID}/oneOff",
    receiver = Event.Schema,
) { recurrenceRule equalTo "" }

/** [Event.startLocal]'s local date as an epoch day, derived on read; see [EventDayOf]. */
val Event.Companion.StartDay: Property.Dynamic<TInteger> get() = eventStartDay

/** [Event.endLocal]'s local date as an epoch day, never before [StartDay]; see [EventDayOf]. */
val Event.Companion.EndDay: Property.Dynamic<TInteger> get() = eventEndDay

/** Whether the event has no recurrence rule, derived on read. */
val Event.Companion.OneOff: Property.Dynamic<TBoolean> get() = eventOneOff

/** Chain accessor for [Event.StartDay] inside a predicate. Only valid on a chain RO. */
val Event.startDay: TInteger get() = reference(eventStartDay.id, TInteger.Schema.toType())

/** Chain accessor for [Event.EndDay] inside a predicate. Only valid on a chain RO. */
val Event.endDay: TInteger get() = reference(eventEndDay.id, TInteger.Schema.toType())

/** Chain accessor for [Event.OneOff] inside a predicate. Only valid on a chain RO. */
val Event.oneOff: TBoolean get() = reference(eventOneOff.id, TBoolean.Schema.toType())

private fun <T> Event.reference(propertyId: String, type: org.tenshu.core.schema.Type): T {
    val ro = this as? RequestObject
        ?: error("An Event chain accessor requires a chain RO (RequestObject); was called on $this")
    @Suppress("UNCHECKED_CAST")
    return ro.context.roProvider().createRequestObject(
        type = type,
        requestChain = ro.requestChain.addReference(propertyId),
        context = ro.context,
    ) as T
}
