package org.tenshu.timeline.proxy

import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.tenshu.core.TString
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createCoreTestRegistry
import org.tenshu.core.common.impl.UnixInstantDto
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.common.relation.relationReference
import org.tenshu.core.common.storeWideCopiesOf
import org.tenshu.core.place.Place
import org.tenshu.core.timeline.Moment
import org.tenshu.core.timeline.SubjectKind
import org.tenshu.core.timeline.SubjectRef
import org.tenshu.core.timeline.TimelineService
import org.tenshu.place.common.placeServiceCommonModule
import org.tenshu.place.proxy.initPlaceService
import org.tenshu.sync.common.SemanticMergerRegistry
import org.tenshu.timeline.common.timelineServiceCommonModule
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * `core-session-proxy-context.md` SC1b: [MomentReconciliationPass] is one store-wide copy on the
 * proxy, so moments saved through any session, the proxy caller or ingest are reconciled by it.
 */
class MomentReconciliationStoreWideTest {

    private val place = "place-1"
    private val t0 = 1_700_000_000_000L

    @Test
    fun thePassIsOneCopyOnTheProxy() = runTest {
        val (proxy, sessions) = twoSessions(this)
        val store = proxy.clientRegistry.proxy
        assertEquals(
            listOf("proxy"),
            storeWideCopiesOf(store, sessions + store.caller) { it is MomentReconciliationPass },
        )
    }

    /** Two captures of one visit, ingested through the proxy caller, which no session's copy saw. */
    @Test
    fun momentsIngestedThroughTheProxyCaller_areReconciled() = runTest {
        val (proxy, _) = twoSessions(this)
        val caller = proxy.clientRegistry.proxy.caller
        caller.saveData(
            Place.create(context = caller.context, placeId = place, latE7 = 490_320_000, lngE7 = 209_030_000, capturedAt = UnixInstantDto(t0)),
            WriteOrigin.SYNC_INGEST,
        )
        caller.saveVisit("cap-visit:$place:$t0", t0)
        caller.saveVisit("cap-visit:$place:${t0 + 120_000}", t0 + 120_000)

        advanceTimeBy(MomentReconciliationPass.COALESCE_MS + 1)
        runCurrent()

        assertEquals(1, supersededBy(caller).count { it.isNotEmpty() })
    }

    private fun twoSessions(scope: kotlinx.coroutines.test.TestScope): Pair<TestProxy, List<ExecutionContext>> {
        val registry = createCoreTestRegistry().apply {
            registerConfig(timelineServiceCommonModule)
            registerConfig(placeServiceCommonModule)
        }
        val proxy = TestProxy(
            schemaRegistry = registry,
            coroutineScope = scope,
            implementationFactoryOverride = { id, _ -> timelineServiceProxyImplementationFactory(id) },
        )
        val sessions = listOf("app.timeline", "app.maps").map { clientId ->
            proxy.clientRegistry.getExecutionContext(clientId).also {
                it.initTimelineService(SemanticMergerRegistry(), inferPlaceRoles = false)
                it.initPlaceService(SemanticMergerRegistry())
            }
        }
        return proxy to sessions
    }

    private fun ExecutionContext.saveVisit(momentId: String, atMs: Long) = saveData(
        Moment.create(
            context = context,
            momentId = momentId,
            timestamp = UnixInstantDto(atMs),
            kind = Moment.MomentKind.VISIT,
            title = "Visit",
            subject = SubjectRef.create(context, SubjectKind.PLACE, place),
            durationSec = 1_800,
            sources = listOf("capture"),
        ),
        WriteOrigin.SYNC_INGEST,
    )

    private fun supersededBy(context: ExecutionContext): List<String> =
        context.database.getArrayData(context.relationReference(TimelineService.Relations.MOMENTS))
            ?.toList().orEmpty()
            .filterIsInstance<Moment>()
            .map { it.getField<TString>(Moment.Fields.SUPERSEDED_BY).get() }
}
