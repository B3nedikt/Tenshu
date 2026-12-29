package org.tenshu.routine.proxy

import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import org.tenshu.core.Data
import org.tenshu.core.GenericError
import org.tenshu.core.TenshuException
import org.tenshu.core.collection.list.TList
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createCoreTestRegistry
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.executor.SyncOperationImplementation
import org.tenshu.core.entity.DataId
import org.tenshu.core.number.toTInteger
import org.tenshu.core.toTBoolean
import org.tenshu.core.toTString
import org.tenshu.home.device.DeviceCommand
import org.tenshu.home.device.HomeDeviceService
import org.tenshu.home.device.common.homeDeviceServiceCommonModule
import org.tenshu.identity.Device
import org.tenshu.identity.common.identityServiceCommonModule
import org.tenshu.routine.DeleteRoutine
import org.tenshu.routine.EvaluateDueRoutines
import org.tenshu.routine.Routine
import org.tenshu.routine.RoutineRun
import org.tenshu.routine.RoutineService
import org.tenshu.routine.RunRoutineNow
import org.tenshu.routine.SaveRoutine
import org.tenshu.routine.SetRoutineEnabled
import org.tenshu.routine.common.engine.DefaultSafetyGate.Companion.GRACE_MS
import org.tenshu.routine.common.program.Action
import org.tenshu.routine.common.program.JsonRoutineProgramCodec
import org.tenshu.routine.common.program.RoutineProgram
import org.tenshu.routine.common.program.Trigger
import org.tenshu.routine.common.routineServiceCommonModule
import org.tenshu.sync.Schedule
import org.tenshu.sync.ScheduledRunDeferred

/**
 * [RoutineExecution.NEVER] — the iOS wiring (`routines-engine.md` RE-D13): the rows stay
 * editable, and nothing evaluates, fires, journals or arms.
 *
 * ⚠ Every refusal here has an [RoutineExecution.EXECUTES] twin over the SAME fixture. Without
 * it "no run row was written" would also pass on a routine that could never have fired.
 */
class RoutineExecutionTest {

    private lateinit var proxy: TestProxy
    private var now = SIX_AM - 60_000 // Europe/Berlin: the fixture routine is saved just before it is due.
    private val codec = JsonRoutineProgramCodec()
    private val requestedOps = mutableListOf<String>()

    @BeforeTest
    fun setup() {
        proxy = TestProxy(schemaRegistry = createCoreTestRegistry()).also {
            it.schemaRegistry.registerConfig(routineServiceCommonModule)
            it.schemaRegistry.registerConfig(homeDeviceServiceCommonModule)
            it.schemaRegistry.registerConfig(identityServiceCommonModule)
        }
        proxy.sessionContext.initRoutineService()
    }

    private var synced: Long? = null
    private var syncs = 0
    private var onSync: () -> Unit = {}

    private fun factory(execution: RoutineExecution) = OperationImplementationFactory { id ->
        requestedOps += id
        routineServiceProxyImplementationFactory(
            id = id,
            nowEpochMs = { now },
            authorDeviceId = { "this-device" },
            execution = execution,
            tombstoneEmitter = null,
            lastSyncedAtEpochMs = { synced },
            syncNow = { syncs++; onSync() },
        )
    }

    private suspend fun call(execution: RoutineExecution, opId: String, params: Map<String, Data> = emptyMap()) {
        val factory = factory(execution)
        when (val implementation = factory(opId)) {
            is SyncOperationImplementation -> implementation.execute<Data?>(proxy.sessionContext, null, factory, null, params)
            is AsyncOperationImplementation -> implementation.execute<Data?>(proxy.sessionContext, null, factory, null, params)
            else -> error("$opId is not implemented")
        }
    }

    private suspend fun save(execution: RoutineExecution, routineId: String = "r1") {
        val encoded = codec.encode(
            RoutineProgram(
                trigger = Trigger.TimeOfDay(minuteOfDay = 6 * 60),
                actions = listOf(Action.SetPower("lamp", on = true)),
            )
        )
        val context = proxy.tContext
        call(
            execution, SaveRoutine.ID,
            mapOf(
                SaveRoutine.Params.ROUTINE_ID to routineId.toTString(context),
                SaveRoutine.Params.NAME to "Morning light".toTString(context),
                SaveRoutine.Params.TIME_ZONE_ID to "Europe/Berlin".toTString(context),
                SaveRoutine.Params.PROGRAM_JSON to encoded.programJson.toTString(context),
                SaveRoutine.Params.PROGRAM_VERSION to encoded.programVersion.toTInteger(context),
                SaveRoutine.Params.HOME_LAT_E5 to 5_252_000L.toTInteger(context),
                SaveRoutine.Params.HOME_LON_E5 to 1_340_500L.toTInteger(context),
            ),
        )
    }

    private suspend fun runNow(execution: RoutineExecution) = call(
        execution, RunRoutineNow.ID,
        mapOf(RunRoutineNow.Params.ROUTINE_ID to "r1".toTString(proxy.tContext)),
    )

    private fun routines(): List<Routine> =
        proxy.sessionContext.database.getArrayData(
            ArrayDatabaseReference(
                arrayId = DataId.RelationDataId.create(
                    context = proxy.tContext, type = TList.ID,
                    relationId = RoutineService.Relations.ROUTINES,
                ),
                isEntity = false, elementSchemaId = Routine.ID,
            )
        )?.toList().orEmpty().filterIsInstance<Routine>()

    private fun runs(): List<RoutineRun> =
        proxy.sessionContext.database.getArrayData(
            ArrayDatabaseReference(
                arrayId = DataId.RelationDataId.create(
                    context = proxy.tContext, type = TList.ID,
                    relationId = RoutineService.Relations.ROUTINE_RUNS,
                ),
                isEntity = false, elementSchemaId = RoutineRun.ID,
            )
        )?.toList().orEmpty().filterIsInstance<RoutineRun>()

    private fun commands(): List<DeviceCommand> =
        proxy.sessionContext.database.getArrayData(
            ArrayDatabaseReference(
                arrayId = DataId.RelationDataId.create(
                    context = proxy.tContext, type = TList.ID,
                    relationId = HomeDeviceService.Relations.DEVICE_COMMANDS,
                ),
                isEntity = false, elementSchemaId = DeviceCommand.ID,
            )
        )?.toList().orEmpty().filterIsInstance<DeviceCommand>()

    private suspend fun assertRefused(block: suspend () -> Unit) {
        val refusal = assertFailsWith<TenshuException> { block() }
        assertEquals(
            "Routines do not run on this device",
            assertIs<GenericError>(refusal.error).message.get(),
        )
    }

    // ------------------------------------------------------------------ tests

    @Test
    fun a_never_executing_proxy_still_saves_toggles_and_deletes_routines() = runTest {
        save(RoutineExecution.NEVER)
        assertEquals(listOf("r1"), routines().map { it.routineId.get() })
        assertEquals("this-device", routines().single().authorDeviceId.get())

        val context = proxy.tContext
        call(
            RoutineExecution.NEVER, SetRoutineEnabled.ID,
            mapOf(
                SetRoutineEnabled.Params.ROUTINE_ID to "r1".toTString(context),
                SetRoutineEnabled.Params.ENABLED to false.toTBoolean(context),
            ),
        )
        assertEquals(false, routines().single().enabled.get())

        call(
            RoutineExecution.NEVER, DeleteRoutine.ID,
            mapOf(DeleteRoutine.Params.ROUTINE_ID to "r1".toTString(context)),
        )
        assertTrue(routines().isEmpty())
    }

    @Test
    fun run_now_is_refused_with_a_typed_error_and_writes_nothing() = runTest {
        save(RoutineExecution.NEVER)

        assertRefused { runNow(RoutineExecution.NEVER) }

        assertTrue(runs().isEmpty(), "a refused run must leave no receipt")
        assertTrue(commands().isEmpty(), "a refused run must issue no command")
    }

    @Test
    fun run_now_fires_the_same_fixture_when_the_proxy_executes() = runTest {
        save(RoutineExecution.EXECUTES)

        runNow(RoutineExecution.EXECUTES)

        assertEquals(RoutineRun.STATE_RAN, runs().single().state.get())
        assertEquals("lamp", commands().single().targetDeviceId.get())
    }

    @Test
    fun the_scheduled_wake_is_refused_fires_nothing_and_arms_nothing() = runTest {
        save(RoutineExecution.NEVER)
        now = SIX_AM
        requestedOps.clear()

        assertRefused { call(RoutineExecution.NEVER, EvaluateDueRoutines.ID) }

        assertTrue(runs().isEmpty(), "a due routine must not fire on a never-executing proxy")
        assertTrue(commands().isEmpty())
        // ⚠ The armer reaches the scheduler through this factory, so an engine that was built
        // and re-armed would show up here even when it fired nothing.
        assertTrue(Schedule.ID !in requestedOps, "nothing may arm a next wake: $requestedOps")
    }

    @Test
    fun the_scheduled_wake_fires_and_arms_the_same_fixture_when_the_proxy_executes() = runTest {
        save(RoutineExecution.EXECUTES)
        now = SIX_AM
        requestedOps.clear()

        call(RoutineExecution.EXECUTES, EvaluateDueRoutines.ID)

        assertEquals(RoutineRun.STATE_RAN, runs().single().state.get())
        assertEquals("lamp", commands().single().targetDeviceId.get())
        assertTrue(Schedule.ID in requestedOps, "the engine must re-arm: $requestedOps")
    }

    /** ⚠⚠ The OS has started a closed app for a firing that may be long done elsewhere, and ends it again after this. */
    @Test
    fun the_wake_of_a_closed_app_syncs_first_and_is_asked_for_again_when_that_fails() = runTest {
        listOf("a-laptop", "this-device").forEach {
            proxy.sessionContext.saveData(Device.create(proxy.tContext, deviceId = it, name = it, publicKey = byteArrayOf(1)))
        }
        save(RoutineExecution.EXECUTES)
        now = SIX_AM + GRACE_MS

        assertFailsWith<ScheduledRunDeferred> { call(RoutineExecution.EXECUTES, EvaluateDueRoutines.ID) }
        onSync = { error("no network") }
        assertFailsWith<ScheduledRunDeferred> { call(RoutineExecution.EXECUTES, EvaluateDueRoutines.ID) }
        assertTrue(runs().isEmpty())

        onSync = { synced = now }
        call(RoutineExecution.EXECUTES, EvaluateDueRoutines.ID)
        assertEquals(RoutineRun.STATE_RAN, runs().single().state.get())
        assertEquals(3, syncs)

        call(RoutineExecution.EXECUTES, EvaluateDueRoutines.ID)
        assertEquals(3, syncs, "nothing is waiting any more")
    }

    private companion object {
        const val SIX_AM = 1_782_014_400_000
    }
}
