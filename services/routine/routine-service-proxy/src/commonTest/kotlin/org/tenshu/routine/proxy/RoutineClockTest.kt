package org.tenshu.routine.proxy

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.tenshu.core.Data
import org.tenshu.core.collection.list.TList
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createCoreTestRegistry
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.executor.SyncOperationImplementation
import org.tenshu.core.entity.DataId
import org.tenshu.home.device.common.homeDeviceServiceCommonModule
import org.tenshu.identity.Device
import org.tenshu.identity.common.identityServiceCommonModule
import org.tenshu.routine.Routine
import org.tenshu.routine.RoutineRun
import org.tenshu.routine.RoutineService
import org.tenshu.routine.common.engine.DefaultSafetyGate.Companion.GRACE_MS
import org.tenshu.routine.common.program.Action
import org.tenshu.routine.common.program.JsonRoutineProgramCodec
import org.tenshu.routine.common.program.RoutineProgram
import org.tenshu.routine.common.program.Trigger
import org.tenshu.routine.common.routineServiceCommonModule
import org.tenshu.sync.Schedule
import org.tenshu.sync.common.syncServiceCommonModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** That a timed routine fires at all, at its time, and once. */
@OptIn(ExperimentalCoroutinesApi::class)
class RoutineClockTest {

    private val codec = JsonRoutineProgramCodec()

    /** 05:00 in Berlin, an hour before the routines here. */
    private val start = 1_782_010_800_000L
    private val sixAm = start + HOUR

    /** How far the wall clock is ahead of the coroutines: a sleep adds to it. */
    private var slept = 0L
    private var unreadable = false
    private var me: String? = "me"
    private var synced: Long? = null

    /** The operations the clock asked for: one `Schedule` for each wake it hands to the OS. */
    private val requested = mutableListOf<String>()

    private fun TestScope.now() = start + currentTime + slept

    private fun TestScope.device(started: Boolean = true): TestProxy {
        lateinit var proxy: TestProxy
        proxy = TestProxy(
            schemaRegistry = createCoreTestRegistry(),
            coroutineScope = backgroundScope,
            implementationFactoryOverride = { id, _ ->
                routineServiceProxyImplementationFactory(
                    id, nowEpochMs = { now() }, authorDeviceId = { "me" }, execution = RoutineExecution.EXECUTES, tombstoneEmitter = null, lastSyncedAtEpochMs = { synced }, syncNow = {},
                )
            },
        ).also {
            it.schemaRegistry.registerConfig(routineServiceCommonModule)
            it.schemaRegistry.registerConfig(homeDeviceServiceCommonModule)
            it.schemaRegistry.registerConfig(identityServiceCommonModule)
            it.schemaRegistry.registerConfig(syncServiceCommonModule)
        }
        proxy.sessionContext.initRoutineService()
        if (started) start(proxy)
        return proxy
    }

    private var osRefuses = false

    private val schedule = object : SyncOperationImplementation {
        @Suppress("UNCHECKED_CAST")
        override fun <T : Data?> execute(
            sessionContext: SessionContext, operationContext: OperationContext?, implementationFactory: OperationImplementationFactory,
            caller: Any?, params: Map<String, Data>?,
        ): T = if (osRefuses) error("no alarm today") else null as T
    }

    private fun TestScope.start(proxy: TestProxy) = proxy.sessionContext.startRoutineClock(
        implementationFactory = OperationImplementationFactory { id -> requested += id; schedule },
        nowEpochMs = { now() },
        thisDeviceId = { me },
        lastSyncedAtEpochMs = { if (unreadable) error("the store is busy") else synced },
    )

    /** The realm's devices. ⚠ Whose id sorts first runs a routine, and the others stand in for it. */
    private fun SessionContext.devices(vararg ids: String) = ids.forEach {
        saveData(Device.create(context, deviceId = it, name = it, publicKey = byteArrayOf(1)))
    }

    private fun SessionContext.save(updatedAt: Long, enabled: Boolean = true, origin: WriteOrigin = WriteOrigin.USER, id: String = "r1", minute: Int = 360) {
        val encoded = codec.encode(
            RoutineProgram(trigger = Trigger.TimeOfDay(minuteOfDay = minute), actions = listOf(Action.SetPower("lamp", on = true))),
        )
        saveData(
            Routine.create(
                context = context, routineId = id, name = "Morning light", enabled = enabled, timeZoneId = "Europe/Berlin",
                createdAtEpochMs = updatedAt, updatedAtEpochMs = updatedAt,
                programJson = encoded.programJson, programVersion = encoded.programVersion,
            ),
            origin = origin,
        )
    }

    private fun TestProxy.runs(): List<RoutineRun> = database.getArrayData(
        ArrayDatabaseReference(
            arrayId = DataId.RelationDataId.create(context = tContext, type = TList.ID, relationId = RoutineService.Relations.ROUTINE_RUNS),
            isEntity = false, elementSchemaId = RoutineRun.ID,
        ),
    )?.toList().orEmpty().filterIsInstance<RoutineRun>()

    private fun TestProxy.states() = runs().map { it.state.get() }

    private fun TestScope.pass(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    @Test
    fun aRoutineSavedWhileTheAppRuns_firesAtItsTime_everyDay() = runTest {
        val here = device()
        pass(5 * 60_000)
        here.sessionContext.save(updatedAt = now())
        pass(sixAm - now() - 1)
        assertEquals(emptyList(), here.states())

        pass(1)
        assertEquals(listOf(RoutineRun.STATE_RAN), here.states())
        assertEquals(sixAm, here.runs().single().triggerInstantEpochMs.get())
        assertEquals(sixAm, here.runs().single().claimedAtEpochMs.get(), "and not a minute later")

        pass(24 * HOUR)
        assertEquals(listOf(RoutineRun.STATE_RAN, RoutineRun.STATE_RAN), here.states())
    }

    @Test
    fun aRoutineFromAnotherDevice_orThatWasThereAtTheStart_firesToo() = runTest {
        val here = device(started = false)
        here.sessionContext.save(updatedAt = start, id = "there at the start")
        start(here)
        pass(60_000)
        here.sessionContext.save(updatedAt = now(), id = "synced", origin = WriteOrigin.SYNC_INGEST)
        pass(HOUR)
        assertEquals(setOf("there at the start", "synced"), here.runs().map { it.routineId.get() }.toSet())
    }

    /** ⚠ "Every day at 4", saved or switched on at 5, is meant for tomorrow. */
    @Test
    fun aRoutineSavedAfterItsTime_waitsForTheNextDay() = runTest {
        val here = device()
        pass(60_000)
        here.sessionContext.save(updatedAt = now(), minute = 300)
        pass(HOUR)
        assertEquals(emptyList(), here.states())
    }

    /** ⚠⚠ The laptop may have done it, and its receipt is on the way. Or the user deleted the routine there hours ago. */
    @Test
    fun whatWasDueBeforeTheStart_waitsUntilThisDeviceHasHeardFromTheOthers() = runTest {
        slept = HOUR + 5 * 60_000
        synced = sixAm - HOUR
        val here = device(started = false)
        here.sessionContext.devices("me", "other")
        here.sessionContext.save(updatedAt = start)
        start(here)
        pass(5 * 60_000)
        assertEquals(emptyList(), here.states())

        synced = now()
        pass(30_000)
        assertEquals(listOf(RoutineRun.STATE_RAN), here.states(), "nobody did, so it does it late")
    }

    @Test
    fun aDeviceWithNoOthers_waitsForNobody() = runTest {
        slept = HOUR + 5 * 60_000
        val here = device(started = false)
        here.sessionContext.devices("me")
        here.sessionContext.save(updatedAt = start)
        start(here)
        pass(1)
        assertEquals(listOf(RoutineRun.STATE_RAN), here.states())
    }

    /** ⚠⚠ A hub in a house without internet waits a moment for word that the routine was deleted, and then runs it. */
    @Test
    fun theExecutor_isAMomentLateWithoutAnySync() = runTest {
        val here = device()
        here.sessionContext.devices("me", "other")
        here.sessionContext.save(updatedAt = now())
        pass(HOUR + 19_000)
        assertEquals(emptyList(), here.states())
        pass(1_000)
        assertEquals(listOf(RoutineRun.STATE_RAN), here.states())
    }

    @Test
    fun theExecutor_isOnTimeWhenItHasHeardLately() = runTest {
        val here = device()
        here.sessionContext.devices("me", "other")
        here.sessionContext.save(updatedAt = now())
        synced = sixAm - 5 * 60_000
        pass(HOUR)
        assertEquals(sixAm, here.runs().single().claimedAtEpochMs.get())
    }

    /** ⚠ Only this arming wakes a closed app, and nothing else would notice that it failed. */
    @Test
    fun aWakeTheOsDidNotTake_isAskedForAgain() = runTest {
        osRefuses = true
        val here = device()
        here.sessionContext.save(updatedAt = now())
        pass(1)
        osRefuses = false
        requested.clear()
        here.sessionContext.save(updatedAt = now(), id = "later", minute = 600)
        pass(1)
        assertEquals(listOf(Schedule.ID), requested)
        here.sessionContext.save(updatedAt = now(), id = "later", minute = 601)
        pass(1)
        assertEquals(listOf(Schedule.ID), requested, "the earliest one is still the same")
    }

    /** ⚠ A member of a shared realm could otherwise take the routines away from the user's own devices. */
    @Test
    fun aDeviceFromASharedRealm_hasNoPartInIt() = runTest {
        val here = device()
        here.sessionContext.devices("a-shared-realm::laptop", "me")
        here.sessionContext.save(updatedAt = now())
        pass(HOUR)
        assertEquals(listOf(false), here.runs().map { it.wasFallback.get() })
    }

    @Test
    fun aSubstitute_takesItsTurnOnlyOnceItHasHeard() = runTest {
        val here = device()
        here.sessionContext.devices("a-laptop", "me")
        here.sessionContext.save(updatedAt = now())
        pass(HOUR + 5 * 60_000)
        assertEquals(emptyList(), here.states())

        synced = now()
        pass(30_000)
        assertEquals(listOf(RoutineRun.STATE_RAN), here.states())
        assertTrue(here.runs().single().wasFallback.get())
    }

    /** ⚠⚠ The time asleep does not count for a coroutine: the firing would come hours late. */
    @Test
    fun afterASleepPastTheTime_itIsDoneLate() = runTest {
        val here = device()
        here.sessionContext.save(updatedAt = now())
        pass(10 * 60_000)
        slept = 55 * 60_000
        pass(60_000)
        assertEquals(listOf(RoutineRun.STATE_RAN), here.states())
    }

    /** ⚠ A computer that starts two hours ahead and is then corrected. */
    @Test
    fun aClockThatIsSetBack_doesNotHoldTheRoutineUp() = runTest {
        slept = 2 * HOUR
        val here = device()
        here.sessionContext.save(updatedAt = now())
        pass(30_000)
        slept = 0
        pass(HOUR - 30_000)
        assertTrue(here.runs().any { it.triggerInstantEpochMs.get() == sixAm && it.state.get() == RoutineRun.STATE_RAN })
    }

    @Test
    fun aDeviceThatDoesNotKnowItselfYet_runsNothing_andThenDoesNotWait() = runTest {
        me = null
        val here = device()
        here.sessionContext.save(updatedAt = now())
        pass(HOUR + GRACE_MS)
        assertEquals(emptyList(), here.states())
        me = "me"
        pass(5_000)
        assertEquals(listOf(RoutineRun.STATE_RAN), here.states())
    }

    @Test
    fun aRoutineSavedSecondsBeforeItsTime_firesAtItsTime() = runTest {
        val here = device()
        pass(HOUR - 30_000)
        here.sessionContext.save(updatedAt = now())
        pass(30_000)
        assertEquals(listOf(RoutineRun.STATE_RAN), here.states())
    }

    @Test
    fun aRoutineThatReachesThisDeviceJustAfterItsTime_isStillDone() = runTest {
        val here = device()
        pass(HOUR + 10_000)
        here.sessionContext.save(updatedAt = start, origin = WriteOrigin.SYNC_INGEST)
        pass(1)
        assertEquals(listOf(RoutineRun.STATE_RAN), here.states())
    }

    /** One wake for the OS, which is what fires a routine while the app is closed, and not one for each session. */
    @Test
    fun severalSessions_shareOneClock_andOneWake() = runTest {
        val here = device()
        start(here)
        here.sessionContext.save(updatedAt = now())
        pass(1)
        assertEquals(listOf(Schedule.ID), requested)
        pass(HOUR)
        assertEquals(1, here.runs().size)
    }

    /** ⚠ A store that is busy for a second must cost neither that day's routine nor all that follow. */
    @Test
    fun anEvaluationThatFails_isTriedAgain() = runTest {
        val here = device()
        here.sessionContext.devices("a-laptop", "me")
        here.sessionContext.save(updatedAt = now())
        unreadable = true
        pass(HOUR + GRACE_MS + 1)
        synced = now()
        assertEquals(emptyList(), here.states())
        unreadable = false
        pass(30_000)
        assertEquals(listOf(RoutineRun.STATE_RAN), here.states())
    }

    /** ⚠ For hours, when there is no network. */
    @Test
    fun waitingForASync_setsNoAlarmAnew() = runTest {
        val here = device()
        here.sessionContext.devices("a-laptop", "me")
        here.sessionContext.save(updatedAt = now())
        pass(HOUR + GRACE_MS + 1)
        requested.clear()
        pass(60 * 60_000)
        assertEquals(emptyList(), requested)
    }

    private companion object {
        const val HOUR = 60L * 60 * 1000
    }
}
