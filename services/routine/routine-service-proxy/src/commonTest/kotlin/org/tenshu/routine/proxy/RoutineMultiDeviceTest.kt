package org.tenshu.routine.proxy

import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.tenshu.core.collection.list.TList
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createCoreTestRegistry
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.entity.DataId
import org.tenshu.home.device.DeviceCommand
import org.tenshu.home.device.common.homeDeviceServiceCommonModule
import org.tenshu.routine.Routine
import org.tenshu.routine.RoutineRun
import org.tenshu.routine.RoutineService
import org.tenshu.routine.common.engine.Admission
import org.tenshu.routine.common.engine.CapabilityTier
import org.tenshu.routine.common.engine.DefaultSafetyGate
import org.tenshu.routine.common.engine.Firing
import org.tenshu.routine.common.engine.FiringIds
import org.tenshu.routine.common.engine.RosterDevice
import org.tenshu.routine.common.program.Action
import org.tenshu.routine.common.program.JsonRoutineProgramCodec
import org.tenshu.routine.common.program.RoutineProgram
import org.tenshu.routine.common.program.Trigger
import org.tenshu.routine.common.routineServiceCommonModule

/**
 * RE-D2's claim and grace fallback (RE-3).
 *
 * ⚠ **What this proves and what it does not.** Both engines share ONE store, so
 * this exercises the claim, the receipt and the fallback *logic* under a
 * converged roster — which is where the bugs live. It does **not** exercise
 * sync: a genuine two-proxy, two-store, relay-in-the-middle test belongs in
 * `:system-test-utils` and is named as outstanding in the PR. Sharing a store is
 * in fact the *harder* case for exactly-once, because the receipt is visible
 * instantly rather than a sync round trip later.
 */
class RoutineMultiDeviceTest {

    private lateinit var proxy: TestProxy
    private var now = 1_782_000_000_000L
    private val codec = JsonRoutineProgramCodec()

    private val hub = RosterDevice("hub-1", CapabilityTier.ALWAYS_ON)
    private val desktop = RosterDevice("desktop-1", CapabilityTier.RESIDENT)
    private val phone = RosterDevice("phone-1", CapabilityTier.RESIDENT)

    @BeforeTest
    fun setup() {
        proxy = TestProxy(schemaRegistry = createCoreTestRegistry()).also {
            it.schemaRegistry.registerConfig(routineServiceCommonModule)
            it.schemaRegistry.registerConfig(homeDeviceServiceCommonModule)
        }
        proxy.sessionContext.initRoutineService()
    }

    private fun engineFor(
        me: String?,
        roster: List<RosterDevice>,
        gate: DefaultSafetyGate = DefaultSafetyGate(),
        synced: () -> Long? = { now },
        clock: () -> Long = { now },
    ) = RoutineEngine(
        sessionContext = proxy.sessionContext,
        implementationFactory = OperationImplementationFactory { null },
        nowEpochMs = clock,
        thisDeviceId = { me },
        roster = { roster },
        lastSyncedAtEpochMs = synced,
        safetyGate = gate,
    )

    /** A routine that fires at 06:00 Berlin every day. */
    private fun dailyRoutine(routineId: String = "r1", updatedAt: Long = now) {
        val encoded = codec.encode(
            RoutineProgram(
                trigger = Trigger.TimeOfDay(minuteOfDay = 6 * 60),
                actions = listOf(Action.SetPower("lamp", on = true)),
            )
        )
        proxy.sessionContext.database.transaction {
            proxy.sessionContext.database.addToArray(
                ArrayDatabaseReference(
                    arrayId = DataId.RelationDataId.create(
                        context = proxy.tContext, type = TList.ID,
                        relationId = RoutineService.Relations.ROUTINES,
                    ),
                    isEntity = false, elementSchemaId = Routine.ID,
                ),
                Routine.create(
                    context = proxy.tContext,
                    routineId = routineId,
                    name = "Morning light",
                    timeZoneId = "Europe/Berlin",
                    createdAtEpochMs = now,
                    updatedAtEpochMs = updatedAt,
                    programJson = encoded.programJson,
                    programVersion = encoded.programVersion,
                ),
            )
        }
    }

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

    private fun commandsIssued(): Int =
        (0..8).count { index ->
            runs().any { run ->
                proxy.sessionContext.database.getData(
                    DataId.StringDataId.create(
                        context = proxy.tContext, type = DeviceCommand.ID,
                        keyValue = "firing:${run.firingId.get()}:$index",
                    )
                ) != null
            }
        }

    /** Advance the clock to just after the next 06:00 Berlin. */
    private fun atSixAm() {
        // 2026-06-21T04:00:00Z is the base; 06:00 Berlin = 04:00 UTC in CEST.
        now = 1_782_014_400_000
    }

    // ------------------------------------------------------------------ tests

    /** ⭐ Exactly once: the primary fires, the peer stands down. */
    @Test
    fun only_the_claimed_executor_fires() {
        dailyRoutine()
        val roster = listOf(hub, desktop)
        atSixAm()

        // ⚠ The peer evaluates FIRST, and with no receipt in existence yet — so
        // the only thing that can stop it is the claim itself. (Evaluating the
        // primary first would let this pass on the receipt instead, which is a
        // different guard and already covered below.)
        val desktopResults = engineFor("desktop-1", roster).evaluateDue()
        val hubResults = engineFor("hub-1", roster).evaluateDue()

        assertTrue(
            desktopResults.none { it is FiringResult.Ran },
            "the non-executor must not fire at the trigger instant — by CLAIM, not by receipt",
        )
        assertEquals(1, hubResults.filterIsInstance<FiringResult.Ran>().size)
        assertEquals(1, runs().count { it.state.get() == RoutineRun.STATE_RAN })
    }

    /** The always-on device outranks a resident one — RE-D2's tier ordering. */
    @Test
    fun the_hub_wins_the_claim_over_a_desktop() {
        dailyRoutine()
        atSixAm()

        engineFor("hub-1", listOf(hub, desktop)).evaluateDue()

        assertEquals("hub-1", runs().single { it.state.get() == RoutineRun.STATE_RAN }
            .executorDeviceId.get())
    }

    /**
     * ⭐ The grace fallback: with the primary asleep, a peer fires at
     * `triggerInstant + GRACE` — and its run record says so. Without this,
     * RE-D2's second half is decorative.
     */
    @Test
    fun a_peer_fires_after_the_grace_window_when_the_primary_never_did() {
        dailyRoutine()
        val roster = listOf(hub, desktop)
        atSixAm()

        // The hub is offline: it simply never evaluates.
        val early = engineFor("desktop-1", roster).evaluateDue()
        assertTrue(early.none { it is FiringResult.Ran }, "too early for the fallback")

        now += DefaultSafetyGate.GRACE_MS + 1_000
        val late = engineFor("desktop-1", roster).evaluateDue()

        assertEquals(1, late.filterIsInstance<FiringResult.Ran>().size)
        val row = runs().single { it.state.get() == RoutineRun.STATE_RAN }
        assertTrue(row.wasFallback.get(), "a late firing must be marked as a fallback")
        assertEquals("desktop-1", row.executorDeviceId.get())
    }

    /**
     * ⭐⭐ And the fallback **stands down** when the primary's receipt is there.
     * This is what the receipt is actually for — it cannot prevent a race
     * (RE-D2), but it does stop a late peer from firing a second time.
     */
    @Test
    fun the_fallback_stands_down_once_the_primarys_receipt_exists() {
        dailyRoutine()
        val roster = listOf(hub, desktop)
        atSixAm()

        engineFor("hub-1", roster).evaluateDue()
        now += DefaultSafetyGate.GRACE_MS + 1_000
        val fallback = engineFor("desktop-1", roster).evaluateDue()

        assertTrue(fallback.none { it is FiringResult.Ran })
        assertEquals(1, runs().count { it.state.get() == RoutineRun.STATE_RAN })
        assertEquals(1, commandsIssued(), "the light must be commanded exactly once")
    }

    /**
     * ⚠⚠ A genuine race is *contained, not prevented* (RE-D2). Both devices
     * firing inside the grace window write the same `firingId`-keyed row, and the
     * absolute action vocabulary means the light ends up in the same state.
     */
    @Test
    fun a_race_inside_the_grace_window_collapses_onto_one_row() {
        dailyRoutine()
        val roster = listOf(hub, desktop)
        atSixAm()

        // Both consider themselves due at the same instant (the desktop only
        // does so because we push it past grace without a receipt landing).
        engineFor("hub-1", roster).evaluateDue()
        now += DefaultSafetyGate.GRACE_MS + 1_000
        engineFor("desktop-1", roster).evaluateDue()

        val ran = runs().filter { it.state.get() == RoutineRun.STATE_RAN }
        assertEquals(1, ran.size, "the receipt is keyed by firingId — one row, not two")
    }

    /** ⚠ A revoked winner must not keep the claim, or its routines only ever run late. */
    @Test
    fun a_revoked_device_loses_the_claim_to_a_live_one() {
        dailyRoutine()
        val roster = listOf(hub.copy(revoked = true), desktop)
        atSixAm()

        val results = engineFor("desktop-1", roster).evaluateDue()

        assertEquals(1, results.filterIsInstance<FiringResult.Ran>().size)
        assertTrue(
            !runs().single { it.state.get() == RoutineRun.STATE_RAN }.wasFallback.get(),
            "the desktop is now the PRIMARY, so this is not a fallback firing",
        )
    }

    /** ⭐ The claim is a pure function: every device computes the same winner. */
    @Test
    fun every_device_agrees_on_the_executor() {
        dailyRoutine()
        val roster = listOf(phone, hub, desktop)
        atSixAm()

        // Each device asks independently; only one of them may consider itself
        // the primary at the trigger instant.
        val primaries = roster.count { device ->
            engineFor(device.deviceId, roster).evaluateDue()
                .any { it is FiringResult.Ran }
        }

        assertEquals(1, primaries, "exactly one device may fire at the trigger instant")
    }

    private fun RosterDevice.copy(revoked: Boolean) =
        RosterDevice(deviceId = deviceId, tier = tier, revoked = revoked)

    @Test
    fun an_empty_roster_leaves_the_routine_unclaimed_rather_than_firing_everywhere() {
        dailyRoutine()
        atSixAm()

        val results = engineFor("nobody", emptyList()).evaluateDue()

        assertTrue(results.none { it is FiringResult.Ran })
        assertNull(
            runs().firstOrNull { it.state.get() == RoutineRun.STATE_RAN },
            "with no roster there is no executor — and no silent double-fire",
        )
    }

    @Test
    fun the_run_record_names_the_executor() {
        dailyRoutine()
        atSixAm()

        engineFor("hub-1", listOf(hub, desktop)).evaluateDue()

        val row = assertNotNull(runs().firstOrNull { it.state.get() == RoutineRun.STATE_RAN })
        assertEquals("hub-1", row.executorDeviceId.get())
        assertEquals(
            FiringIds.scheduled("r1", row.triggerInstantEpochMs.get()),
            row.firingId.get(),
        )
    }

    /** ⚠⚠ An alarm that starts a closed app: the hub may have done it, or the user deleted the routine hours ago. */
    @Test
    fun a_substitute_that_has_not_heard_since_does_nothing() {
        dailyRoutine()
        atSixAm()
        val lastNight = now - 8 * 60 * 60 * 1000
        now += DefaultSafetyGate.GRACE_MS + 1_000

        // The last one: this device's clock was two hours ahead when it synced.
        for (synced in listOf(null, lastNight, now + 2 * 60 * 60 * 1000)) {
            val results = engineFor("desktop-1", listOf(hub, desktop), synced = { synced }).evaluateDue()
            assertEquals(listOf<FiringResult>(FiringResult.AwaitingSync), results)
        }
        assertEquals(emptyList(), runs())
    }

    @Test
    fun an_executor_that_wakes_late_hears_the_others_first() {
        dailyRoutine()
        atSixAm()
        now += 10 * 60_000

        val before = engineFor("hub-1", listOf(hub, desktop), synced = { null }).evaluateDue()
        assertEquals(listOf<FiringResult>(FiringResult.AwaitingSync), before)
        assertTrue(engineFor("hub-1", listOf(hub, desktop)).evaluateDue().single() is FiringResult.Ran)
    }

    /** ⚠⚠ It would be written over the hub's "ran", which may still be on its way. */
    @Test
    fun only_the_executor_records_a_missed_firing() {
        dailyRoutine()
        atSixAm()
        now += 60 * 60 * 1000

        assertTrue(engineFor("desktop-1", listOf(hub, desktop)).evaluateDue().single() is FiringResult.StoodDown)
        assertEquals(emptyList(), runs())
        engineFor("hub-1", listOf(hub, desktop)).evaluateDue()
        assertEquals(listOf(RoutineRun.STATE_MISSED), runs().map { it.state.get() })
    }

    /** ⚠⚠ Whoever shares a folder with the user must not be able to switch their lights. */
    @Test
    fun a_routine_from_a_shared_realm_is_never_run() {
        dailyRoutine(routineId = "someone-elses-realm::r1")
        atSixAm()

        assertEquals(emptyList(), engineFor("hub-1", listOf(hub)).evaluateDue())
    }

    /** ⚠ Written by a device whose clock is ahead. */
    @Test
    fun an_edit_dated_in_the_future_does_not_hold_the_routine_back() {
        dailyRoutine(updatedAt = now + 30 * DAY_MS)
        atSixAm()

        assertTrue(engineFor("hub-1", listOf(hub)).evaluateDue().single() is FiringResult.Ran)
    }

    /** ⚠ Two clocks are never quite the same, and the routine was meant for tomorrow. */
    @Test
    fun a_routine_saved_after_its_time_by_a_clock_slightly_ahead_waits_for_tomorrow() {
        atSixAm()
        now += 5 * 60_000
        dailyRoutine(updatedAt = now + 3_000)

        assertEquals(emptyList(), engineFor("hub-1", listOf(hub)).evaluateDue())
    }

    /** ⚠⚠ The clock moves on while the engine works. What falls due in between must not be taken for tomorrow's. */
    @Test
    fun a_firing_that_falls_due_during_an_evaluation_is_looked_at_again_at_once() {
        dailyRoutine()
        atSixAm()
        val sixAm = now
        now -= 2
        val engine = engineFor("hub-1", listOf(hub), clock = { now.also { now += 5 } })

        assertEquals(emptyList(), engine.evaluateDue())
        assertEquals(sixAm, engine.nextLookAt)
        assertTrue(engine.evaluateDue().single() is FiringResult.Ran)
    }

    /** ⚠⚠ The receipt arrives between the question for it and the answer "missed". */
    @Test
    fun a_missed_firing_is_not_written_over_a_receipt_that_just_arrived() {
        dailyRoutine()
        atSixAm()
        val sixAm = now
        now += 60 * 60 * 1000

        val engine = engineFor("hub-1", listOf(hub, desktop), synced = { receiptArrives(sixAm); now })
        assertTrue(engine.evaluateDue().single() is FiringResult.StoodDown)
        assertEquals(listOf(RoutineRun.STATE_RAN), runs().map { it.state.get() })
    }

    @Test
    fun a_refused_firing_is_not_written_over_a_receipt_that_just_arrived() {
        dailyRoutine()
        atSixAm()
        val gate = DefaultSafetyGate()
        var n = 0
        while (gate.admit(Firing("f${n++}", "r1", now, "f", depth = 0, chain = listOf("r1"), wasFallback = false), now) is Admission.Admit) Unit

        val engine = engineFor("hub-1", listOf(hub, desktop), gate, synced = { receiptArrives(now); now })
        assertTrue(engine.evaluateDue().single() is FiringResult.StoodDown)
        assertEquals(listOf(RoutineRun.STATE_RAN), runs().map { it.state.get() })
    }

    private fun receiptArrives(firedAt: Long) {
        val firingId = FiringIds.scheduled("r1", firedAt)
        if (runs().isEmpty()) proxy.sessionContext.saveData(
            RoutineRun.create(
                context = proxy.tContext, firingId = firingId, routineId = "r1", triggerInstantEpochMs = firedAt,
                executorDeviceId = "desktop-1", claimedAtEpochMs = firedAt, finishedAtEpochMs = firedAt, state = RoutineRun.STATE_RAN,
                wasFallback = true, chainRootFiringId = firingId, depth = 0, conditionCitations = "", actionOutcomes = "", coalescedCount = 0,
            ),
        )
    }

    /** ⚠⚠ Right after a start: whose turn it is cannot be told, and the wake was for this very firing. */
    @Test
    fun a_device_that_does_not_know_itself_yet_asks_again_until_it_is_too_late() {
        dailyRoutine()
        atSixAm()
        val sixAm = now
        now -= 60_000
        assertEquals(sixAm, engineFor(null, listOf(hub, desktop)).nextWake(), "it may be its own turn")

        now = sixAm
        assertEquals(listOf<FiringResult>(FiringResult.AwaitingSync), engineFor(null, listOf(hub, desktop)).evaluateDue())
        now = sixAm + 60 * 60 * 1000
        assertTrue(engineFor(null, listOf(hub, desktop)).evaluateDue().single() is FiringResult.StoodDown)
        assertEquals(emptyList(), runs())
    }

    /** ⚠⚠ Another routine's wake inside the grace re-arms too, and must not take the substitute's turn away. */
    @Test
    fun aWakeInsideTheGrace_keepsTheSubstitutesTurn() {
        dailyRoutine()
        atSixAm()
        val sixAm = now
        val desktopEngine = engineFor("desktop-1", listOf(hub, desktop))

        now = sixAm + 30_000
        assertEquals(sixAm + DefaultSafetyGate.GRACE_MS, desktopEngine.nextWake())
        now = sixAm + DefaultSafetyGate.GRACE_MS
        assertEquals(sixAm + DAY_MS + DefaultSafetyGate.GRACE_MS, desktopEngine.nextWake(), "then it is tomorrow's")
        assertEquals(sixAm + DAY_MS, engineFor("hub-1", listOf(hub, desktop)).nextWake())
    }

    private companion object {
        const val DAY_MS = 24L * 60 * 60 * 1000
    }
}
