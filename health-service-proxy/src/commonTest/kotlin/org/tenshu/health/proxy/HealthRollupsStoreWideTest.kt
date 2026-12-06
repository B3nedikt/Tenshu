package org.tenshu.health.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.Composite
import org.tenshu.core.common.impl.UnixInstantDto
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.common.storeWideCopiesOf
import org.tenshu.core.entity.DataId
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.relation.relationReference
import org.tenshu.core.health.HealthImportRun
import org.tenshu.core.health.HealthService
import org.tenshu.core.health.HealthSource
import org.tenshu.core.health.Workout
import org.tenshu.core.health.WorkoutActivityRollup
import org.tenshu.core.number.TInteger
import org.tenshu.health.test.createHealthProxy
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * `core-session-proxy-context.md` SC1a: the two health rollups (`LatestSampleMaintainer`,
 * `WorkoutActivityRollupMaintainer`) are one store-wide copy each, on the proxy, so a sample or a
 * workout saved through any app's session, or with the ingest origin, is rolled up exactly once.
 *
 * Exactly once is the two halves together: the proxy registry dispatches each of its observers
 * once per save through any context (`ProxyObserverRegistryTest`), and each rollup is registered
 * there once and on no session's own registry (below).
 */
class HealthRollupsStoreWideTest {

    @Test
    fun eachRollupIsOneCopyOnTheProxy_andOnNoSession() = runTest {
        val proxy = createHealthProxy(this)
        val fit = proxy.clientRegistry.getExecutionContext("app.fit").apply { initHealthService() }
        val store = proxy.clientRegistry.proxy
        val sessions = listOf(proxy.executionContext, fit, store.caller)

        for (name in listOf("LatestSampleMaintainer", "WorkoutActivityRollupMaintainer")) {
            assertEquals(listOf("proxy"), storeWideCopiesOf(store, sessions) { it::class.simpleName == name }, name)
        }
    }

    /** SC1b: the import-run retention cap is one copy too. */
    @Test
    fun theImportRunRetentionIsOneCopyOnTheProxy_andOnNoSession() = runTest {
        val proxy = createHealthProxy(this)
        val fit = proxy.clientRegistry.getExecutionContext("app.fit").apply { initHealthService() }
        val store = proxy.clientRegistry.proxy
        assertEquals(
            listOf("proxy"),
            storeWideCopiesOf(store, listOf(proxy.executionContext, fit, store.caller)) {
                it::class.simpleName == "ImportRunRetentionObserver"
            },
        )
    }

    /** Runs saved through the proxy caller, which no session's copy saw, are capped too. */
    @Test
    fun runsSavedThroughTheProxyCaller_areCapped() = runTest {
        val proxy = createHealthProxy(this)
        proxy.clientRegistry.getExecutionContext("app.fit").apply { initHealthService() }
        val caller = proxy.clientRegistry.proxy.caller
        repeat(HealthImportRun.RETENTION_CAP + 3) { i ->
            caller.saveData(
                HealthImportRun.create(
                    context = caller.context,
                    deviceId = "device-A",
                    kind = HealthSource.KIND_HEALTH_CONNECT,
                    startedAt = 1_000L * (i + 1),
                    finishedAt = 1_000L * (i + 1) + 100L,
                    window = HealthImportRun.WINDOW_RECENT,
                    status = HealthImportRun.STATUS_SUCCEEDED,
                    itemCount = 1L,
                    workoutCount = 1L,
                ),
            )
        }
        val runs = caller.getArrayData(caller.relationReference(HealthService.Relations.IMPORT_RUNS))?.toList().orEmpty()
        assertEquals(HealthImportRun.RETENTION_CAP, runs.size)
    }

    @Test
    fun aWorkoutSavedThroughEitherSessionOrByIngest_isCounted() = runTest {
        val proxy = createHealthProxy(this)
        val fit = proxy.clientRegistry.getExecutionContext("app.fit").apply { initHealthService() }
        val store = proxy.clientRegistry.proxy

        proxy.executionContext.saveWorkout("w1")
        fit.saveWorkout("w2")
        // An ingest-origin write through a context with no observers of its own: the proxy caller.
        // Real ingest saves through the context that built the engine (a session like the two
        // above) until the design doc's SC3 moves it to the proxy caller; either way it reaches
        // the proxy's registry.
        store.caller.saveWorkout("w3", WriteOrigin.SYNC_INGEST)

        assertEquals(3L, fit.rollupCount("Running"))
    }

    private fun ExecutionContext.saveWorkout(id: String, origin: WriteOrigin = WriteOrigin.USER) {
        saveData(
            Workout.create(
                context = context,
                workoutId = id,
                activityType = "Running",
                source = "Gpx",
                start = UnixInstantDto(1_700_000_000_000L),
                end = UnixInstantDto(1_700_003_600_000L),
                durationSec = 3_600,
                title = "session",
                distanceM = 10_000,
                activeEnergyKj = 2_500,
                avgHr = 148,
            ),
            origin,
        )
    }

    private fun ExecutionContext.rollupCount(activityType: String): Long? {
        val id = DataId.StringDataId.create(context = context, type = WorkoutActivityRollup.ID, keyValue = activityType)
        val stored = database.getData(id, asEntity = false) ?: return null
        return (stored as Composite).getField<TInteger>(WorkoutActivityRollup.Fields.COUNT).get()
    }
}
