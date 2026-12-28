package org.tenshu.timeline.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.TResult
import org.tenshu.core.collection.list.fields
import org.tenshu.core.collection.list.filter
import org.tenshu.core.collection.list.getAll
import org.tenshu.core.collection.list.select
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TenshuEnvironment
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.impl.UnixInstantDto
import org.tenshu.core.common.request.LocalRequestChain
import org.tenshu.core.entity.Entity
import org.tenshu.core.inRange
import org.tenshu.core.timeline.Moment
import org.tenshu.core.timeline.MomentEndOf
import org.tenshu.core.timeline.SubjectKind
import org.tenshu.core.timeline.SubjectRef
import org.tenshu.core.timeline.TimelineService
import org.tenshu.core.timeline.endsAt
import org.tenshu.core.timeline.momentId
import org.tenshu.core.timeline.overlapping
import org.tenshu.timeline.test.createTimelineProxy
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Home's window as a store read (`timeline-home-load-performance.md` §8.3): `Moment.EndsAt`
 * resolves per row inside the predicate, so the window ships only the moments that reach it,
 * however long before it they began.
 *
 * ⚠ Through the real chain and the proxy's resolver, not [MomentEndOf.endsAtMs] alone: the
 * property id, the client `roFactory` and the proxy implementation must all line up for the
 * predicate to resolve, and a miss shows up only here (as an unresolved reference, or zero rows).
 */
class MomentEndsAtWindowTest {

    private fun service(p: TestProxy): TimelineService {
        val executor = p.localTaskExecutor
        return TenshuEnvironment(
            taskExecutor = executor,
            schemaRegistry = p.schemaRegistry,
            requestChainFactory = { ctx -> LocalRequestChain(executor, ctx) },
            tContext = p.tContext,
        ).getService(TimelineService.ID)
    }

    private fun TestProxy.save(id: String, startMs: Long, durationSec: Long) {
        sessionContext.saveData(
            Moment.create(
                context = tContext,
                momentId = id,
                timestamp = UnixInstantDto(startMs),
                kind = Moment.MomentKind.VISIT,
                title = id,
                subject = SubjectRef.create(tContext, kind = SubjectKind.PLACE, id = "place-$id"),
                durationSec = durationSec,
                // ⚠ Provenance, as every real moment has (`MomentSearchAllWithSourcesTest`).
                sources = listOf("capture"),
            )
        )
    }

    /** The repository's own read ([overlapping]), through the proxy. */
    private suspend fun TimelineService.window(fromMs: Long, untilMs: Long): List<String> =
        moments.overlapping(fromMs, untilMs)
            .select { fields(Moment.Fields.MOMENT_ID) }
            .getAll()
            .let { (it as? TResult.Success)?.value?.toList() }.orEmpty()
            .map { @Suppress("UNCHECKED_CAST") (it as Entity<Moment>).momentId.get() }.sorted()

    private suspend fun TestProxy.seed() {
        // The window is [FROM, UNTIL).
        save("endedBefore", startMs = FROM - 3 * DAY, durationSec = DAY_S)               // ends 2 days before
        save("endsAtTheEdge", startMs = FROM - HOUR, durationSec = HOUR_S)               // ends exactly at FROM
        save("tenDaysAgoEndsInside", startMs = FROM - 10 * DAY, durationSec = 10 * DAY_S + HOUR_S)
        save("tenDaysAgoStillRunning", startMs = FROM - 10 * DAY, durationSec = 30 * DAY_S)
        save("inside", startMs = FROM + HOUR, durationSec = HOUR_S)
        save("startsAtTheEnd", startMs = UNTIL, durationSec = HOUR_S)                    // the end is open
    }

    @Test
    fun aWindowServesTheMomentsThatReachItAndDropsThoseThatEndedBefore() = runTest {
        val p = createTimelineProxy(coroutineScope = backgroundScope)
        p.seed()

        assertEquals(
            listOf("inside", "tenDaysAgoEndsInside", "tenDaysAgoStillRunning"),
            service(p).window(FROM, UNTIL),
        )
    }

    @Test
    fun aMomentEndingBeforeTheWindowIsDroppedInTheStore() = runTest {
        // The case the derived end exists for: a start-only read from far enough back would keep
        // "endedBefore", and only this predicate drops it.
        val p = createTimelineProxy(coroutineScope = backgroundScope)
        p.save("endedBefore", startMs = FROM - 3 * DAY, durationSec = DAY_S)
        p.save("inside", startMs = FROM + HOUR, durationSec = HOUR_S)

        assertEquals(listOf("inside"), service(p).window(FROM, UNTIL))
    }

    @Test
    fun theEndIsTheTimestampPlusTheDurationNeverBeforeTheStart() {
        assertEquals(FROM + HOUR, MomentEndOf.endsAtMs(FROM, HOUR_S))
        assertEquals(FROM, MomentEndOf.endsAtMs(FROM, 0))
        assertEquals(FROM, MomentEndOf.endsAtMs(FROM, -HOUR_S))
    }

    private companion object {
        const val HOUR = 3_600_000L
        const val HOUR_S = 3_600L
        const val DAY = 24 * HOUR
        const val DAY_S = 24 * HOUR_S
        const val FROM = 1_800_000_000_000L
        const val UNTIL = FROM + 7 * DAY
    }
}
