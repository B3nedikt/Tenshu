package org.tenshu.timeline.proxy

import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.tenshu.core.TString
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createCoreTestRegistry
import org.tenshu.core.common.impl.UnixInstantDto
import org.tenshu.core.common.relation.relationReference
import org.tenshu.core.common.storeWideCopiesOf
import org.tenshu.core.place.Place
import org.tenshu.core.place.PlaceRole
import org.tenshu.core.place.PlaceService
import org.tenshu.core.timeline.Moment
import org.tenshu.core.timeline.SubjectKind
import org.tenshu.core.timeline.SubjectRef
import org.tenshu.place.common.placeServiceCommonModule
import org.tenshu.sync.common.SemanticMergerRegistry
import org.tenshu.timeline.common.timelineServiceCommonModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.time.Clock

/**
 * `core-session-proxy-context.md` SC2b: [PlaceRoleInferencePass] is one copy on the proxy, installed
 * by `initTimelineService` once whichever session runs it first, so a visit saved through either app
 * session, the proxy caller or ingest counts once. Its roles are the engine's to emit
 * (`PolicyWritesThroughTheProxyCallerTest` in `:sync-service-proxy`).
 */
class PlaceRoleInferenceStoreWideTest {

    private fun TestScope.proxy() = TestProxy(
        schemaRegistry = createCoreTestRegistry().apply {
            registerConfig(timelineServiceCommonModule)
            registerConfig(placeServiceCommonModule)
        },
        coroutineScope = backgroundScope,
        implementationFactoryOverride = { id, _ -> timelineServiceProxyImplementationFactory(id) },
    )

    @Test
    fun thePlaceRoleInferencePassIsOneCopyOnTheProxy_builtOnTheProxyCaller() = runTest {
        val proxy = proxy()
        val timeline = proxy.clientRegistry.getExecutionContext("app.timeline").apply { initTimelineService(SemanticMergerRegistry()) }
        val maps = proxy.clientRegistry.getExecutionContext("app.maps").apply { initTimelineService(SemanticMergerRegistry()) }
        val store = proxy.clientRegistry.proxy

        assertEquals(listOf("proxy"), storeWideCopiesOf(store, listOf(timeline, maps, store.caller)) { it is PlaceRoleInferencePass })
        val pass = store.observerRegistry.ofType<PlaceRoleInferencePass>().single()
        assertSame(store.caller, pass.executionContext, "built on the installing session, it writes and launches as that app")
    }

    /**
     * ⚠⚠ The session that installed the one copy ends, and roles are still inferred: the coalesced
     * run launches on the proxy scope. Built on the installing session, it launched on that
     * session's cancelled scope, and no role was inferred again in the process.
     */
    @Test
    fun theInstallingSessionEnds_andVisitsSavedLaterStillInferAHome() = runTest {
        val proxy = proxy()
        val timeline = proxy.clientRegistry.getExecutionContext("app.timeline").apply { initTimelineService(SemanticMergerRegistry()) }
        val caller = proxy.clientRegistry.proxy.caller
        timeline.sessionScope.cancel()
        runCurrent()

        val now = Clock.System.now().toEpochMilliseconds()
        // Ten days back and at 23:00 for six hours: a night, recent enough to count.
        val firstNight = (now / 86_400_000L) * 86_400_000L - 10L * 86_400_000L + 23L * 3_600_000L
        caller.saveData(Place.create(context = proxy.tContext, placeId = "flat", latE7 = 481_450_000, lngE7 = 115_760_000, capturedAt = UnixInstantDto(now)))
        for (night in 0L until 6L) {
            val at = firstNight + night * 86_400_000L
            caller.saveData(
                Moment.create(
                    context = proxy.tContext,
                    momentId = "cap-visit:flat:$at",
                    timestamp = UnixInstantDto(at),
                    kind = Moment.MomentKind.VISIT,
                    title = "Visit",
                    subject = SubjectRef.create(proxy.tContext, SubjectKind.PLACE, "flat"),
                    durationSec = 6 * 3_600,
                    sources = listOf("capture"),
                ),
            )
        }
        advanceTimeBy(60_000)
        runCurrent()

        val roles = proxy.database.getArrayData(caller.relationReference(PlaceService.Relations.ROLES))
            ?.toList().orEmpty().filterIsInstance<PlaceRole>()
            .associate { it.getField<TString>(PlaceRole.Fields.PLACE_ID).get() to it.getField<TString>(PlaceRole.Fields.ROLE).get() }
        assertEquals("home", roles["flat"], "no role was inferred: $roles")
    }
}
