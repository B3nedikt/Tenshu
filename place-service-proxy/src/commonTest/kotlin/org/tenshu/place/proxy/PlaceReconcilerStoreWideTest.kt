package org.tenshu.place.proxy

import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.impl.UnixInstantDto
import org.tenshu.core.common.relation.relationReference
import org.tenshu.core.common.storeWideCopiesOf
import org.tenshu.core.place.Place
import org.tenshu.core.place.PlaceMerge
import org.tenshu.core.place.PlaceService
import org.tenshu.place.test.createPlaceTestRegistry
import org.tenshu.sync.common.SemanticMergerRegistry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/**
 * `core-session-proxy-context.md` SC2b: [PlaceReconciler] is one copy on the proxy, installed by
 * `initPlaceService` once whichever session runs it first, so a place saved through either app
 * session, the proxy caller or ingest arms it once. Its merges are the engine's to emit
 * (`PolicyWritesThroughTheProxyCallerTest` in `:sync-service-proxy`).
 */
class PlaceReconcilerStoreWideTest {

    @Test
    fun thePlaceReconcilerIsOneCopyOnTheProxy_builtOnTheProxyCaller() = runTest {
        val proxy = TestProxy(schemaRegistry = createPlaceTestRegistry(), coroutineScope = backgroundScope)
        val maps = proxy.clientRegistry.getExecutionContext("app.maps").apply { initPlaceService(SemanticMergerRegistry()) }
        val timeline = proxy.clientRegistry.getExecutionContext("app.timeline").apply { initPlaceService(SemanticMergerRegistry()) }
        val store = proxy.clientRegistry.proxy

        assertEquals(listOf("proxy"), storeWideCopiesOf(store, listOf(maps, timeline, store.caller)) { it is PlaceReconciler })
        val reconciler = store.observerRegistry.ofType<PlaceReconciler>().single()
        assertSame(store.caller, reconciler.executionContext, "built on the installing session, it writes and launches as that app")
    }

    /**
     * ⚠⚠ The session that installed the one copy ends, and merges go on: the coalesced pass launches
     * on the proxy scope. Built on the installing session, it launched on that session's cancelled
     * scope, and no place was ever reconciled again in the process.
     */
    @Test
    fun theInstallingSessionEnds_andAPlaceSavedLaterIsStillReconciled() = runTest {
        val proxy = TestProxy(schemaRegistry = createPlaceTestRegistry(), coroutineScope = backgroundScope)
        val maps = proxy.clientRegistry.getExecutionContext("app.maps").apply { initPlaceService(SemanticMergerRegistry()) }
        val store = proxy.clientRegistry.proxy
        maps.sessionScope.cancel()
        runCurrent()

        store.caller.saveData(place(proxy, "cap:490320000,209030000", lngE7 = 209_030_000))
        store.caller.saveData(place(proxy, "cap:490320000,209040000", lngE7 = 209_040_000))
        advanceTimeBy(5_000)
        runCurrent()

        assertEquals(mapOf("cap:490320000,209040000" to "cap:490320000,209030000"), merges(proxy))
    }

    private fun place(proxy: TestProxy, placeId: String, lngE7: Long) = Place.create(
        context = proxy.tContext,
        placeId = placeId,
        latE7 = 490_320_000,
        lngE7 = lngE7,
        capturedAt = UnixInstantDto(1_000L),
        label = "",
        accuracyM = 90,
    )

    private fun merges(proxy: TestProxy): Map<String, String> =
        proxy.database.getArrayData(proxy.clientRegistry.proxy.caller.relationReference(PlaceService.Relations.MERGES))
            ?.toList().orEmpty().filterIsInstance<PlaceMerge>()
            .associate { it.placeId.get() to it.mergedInto.get() }
}
