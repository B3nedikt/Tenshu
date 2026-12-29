package org.tenshu.timeline.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.collection.list.searchAll
import org.tenshu.core.common.TenshuEnvironment
import org.tenshu.core.common.impl.UnixInstantDto
import org.tenshu.core.common.proxy.LocalTaskExecutor
import org.tenshu.core.common.proxy.evaluateCallstack
import org.tenshu.core.common.request.LocalRequestChain
import org.tenshu.core.fold
import org.tenshu.core.inRange
import org.tenshu.core.request.RequestObject
import org.tenshu.core.timeline.Moment
import org.tenshu.core.timeline.SubjectKind
import org.tenshu.core.timeline.SubjectRef
import org.tenshu.core.timeline.TimelineService
import org.tenshu.timeline.test.createTimelineProxy
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * `moments.searchAll<Moment> { timestamp.inRange(…) }` over **stored** moments that carry
 * `sources`. The walk also yields each moment's `MomentSource`s, which have no `timestamp`; testing
 * them failed the whole read, which the client folded into an empty result.
 */
class MomentSearchAllWithSourcesTest {

    @Test
    fun searchAllByTimestampMatchesMomentsWithSources() = runTest {
        val proxy = createTimelineProxy(this)
        val context = proxy.tContext
        val subject = SubjectRef.create(context, kind = SubjectKind.PLACE, id = "place-1")
        listOf(1_000L to "early", 2_000L to "inside", 3_000L to "late").forEach { (at, id) ->
            proxy.sessionContext.saveData(
                Moment.create(
                    context = context,
                    momentId = id,
                    timestamp = UnixInstantDto(at),
                    kind = Moment.MomentKind.VISIT,
                    title = id,
                    subject = subject,
                    sources = listOf("gps", "wifi"),
                )
            )
        }

        val executor = LocalTaskExecutor(proxy.sessionContext)
        val service: TimelineService = TenshuEnvironment(
            taskExecutor = executor,
            schemaRegistry = proxy.schemaRegistry,
            requestChainFactory = { ctx -> LocalRequestChain(executor, ctx) },
            tContext = context,
        ).getService(TimelineService.ID)

        val results = service.moments.searchAll<Moment> { timestamp.inRange(1_500L, 2_500L) }
        val found = (results as RequestObject).requestChain.getResult().fold(
            // The local chain hands the search back deferred, on the array reference's execution
            // stack; evaluating with deferring off runs it, as a one-shot read does.
            onSuccess = {
                val evaluated = evaluateCallstack(
                    sessionContext = proxy.sessionContext,
                    contextData = it,
                    callstack = emptyList(),
                    allowDeferring = false,
                )
                checkNotNull(proxy.sessionContext.resolveList(evaluated)).toList()
            },
            onFailure = { error("searchAll failed on proxy: $it") },
        )

        assertEquals(listOf("inside"), found.map { (it as Moment).momentId.get() })
    }
}
