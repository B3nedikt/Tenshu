package app.tenshu.reachability

import app.tenshu.reachability.ControlReachability.Companion.FIRST_CONNECT_GRACE_MS
import app.tenshu.reachability.ControlReachability.Companion.PENDING_BIND_CAP_MS
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * A Control **slow to start**, not down (`core-client-resubscription.md` §4.10, *launch grace*).
 * Measured on an emulator mid-backup: a cold-started Contacts waited ~8 s for its binder, so the
 * 2 s launch grace expired on a channel that was simply not there *yet* and the banner showed for 5 s.
 * A bind the platform accepted and has not yet settled is a Control starting.
 */
class SlowControlStartTest {

    private class Rig(
        val reach: ControlReachability,
        val transport: MutableStateFlow<Boolean>,
        val pending: MutableStateFlow<Boolean>,
    )

    private fun TestScope.rig(pending: Boolean): Rig {
        val transport = MutableStateFlow(false)
        val bind = MutableStateFlow(pending)
        val reach = ControlReachability(
            probe = { transport.value },
            scope = backgroundScope,
            probeIntervalMs = 5_000,
            transportConnected = transport,
            bindPending = { bind.value },
            controlHasRealm = RealmProbe.None("test: no realm probe"),
        )
        runCurrent()
        return Rig(reach, transport, bind)
    }

    /** The device finding as a unit: past the grace, a bind still in flight is not an outage. */
    @Test
    fun aBindStillInFlightHoldsTheLaunchVerdictPastTheGrace() = runTest {
        val r = rig(pending = true)
        advanceTimeBy(FIRST_CONNECT_GRACE_MS + 6_000); runCurrent()
        assertNull(r.reach.state.value, "Control is still starting: no verdict, so no banner")

        // The binder lands ~8 s in.
        r.pending.value = false
        r.transport.value = true
        advanceTimeBy(100); runCurrent()
        assertEquals(true, r.reach.state.value)
    }

    /** A Control stuck starting keeps its bind pending for good; the cap still reports it. */
    @Test
    fun aBindStillPendingAtTheCapIsReported() = runTest {
        val r = rig(pending = true)
        advanceTimeBy(PENDING_BIND_CAP_MS - 300); runCurrent()
        assertNull(r.reach.state.value)
        advanceTimeBy(600); runCurrent()
        assertEquals(false, r.reach.state.value, "past the cap: not coming up")
    }

    /** A bind the platform refused (Control absent, disabled) is not pending: reported after the plain grace. */
    @Test
    fun aRefusedBindIsReportedAfterThePlainGrace() = runTest {
        val r = rig(pending = false)
        advanceTimeBy(FIRST_CONNECT_GRACE_MS + 1); runCurrent()
        assertEquals(false, r.reach.state.value)
    }

    /** The bind settling without a connect (`onNullBinding`) ends the hold at the next read. */
    @Test
    fun aBindThatSettlesWithoutAConnectIsReportedAtOnce() = runTest {
        val r = rig(pending = true)
        advanceTimeBy(FIRST_CONNECT_GRACE_MS + 3_000); runCurrent()
        assertNull(r.reach.state.value)
        r.pending.value = false
        advanceTimeBy(300); runCurrent()
        assertEquals(false, r.reach.state.value)
    }

    /**
     * Fit, Timeline and Maps fold a launch read that gave up on the client's 5 s connect wait into
     * `markUnreachable()`. During the hold that is the same not-yet-connected Control, not news.
     */
    @Test
    fun aMarkUnreachableDuringTheHoldIsDeferredToIt() = runTest {
        val r = rig(pending = true)
        advanceTimeBy(5_000); runCurrent()
        r.reach.markUnreachable()
        assertNull(r.reach.state.value, "the hold, not a launch read, decides")

        advanceTimeBy(PENDING_BIND_CAP_MS); runCurrent()
        assertEquals(false, r.reach.state.value, "and the cap still reports a Control that never came")
    }

    /** A held launch that connects is a recovery: reads that gave up on the connect wait are re-run. */
    @Test
    fun aHeldLaunchThatConnectsReRunsTheReads() = runTest {
        val r = rig(pending = true)
        advanceTimeBy(FIRST_CONNECT_GRACE_MS + 6_000); runCurrent()
        r.pending.value = false
        r.transport.value = true
        advanceTimeBy(100); runCurrent()
        assertEquals(true, r.reach.state.value)
        assertEquals(1, r.reach.readEpoch.value, "re-subscribed once")
    }

    /**
     * A deferred `markUnreachable()` alone makes the launch a recovery: here the bind lands inside
     * the plain grace, so the hold itself never ran, but a read already reported failing.
     */
    @Test
    fun aDeferredMarkUnreachableMakesTheConnectARecovery() = runTest {
        val r = rig(pending = true)
        advanceTimeBy(1_000); runCurrent()
        r.reach.markUnreachable()
        assertNull(r.reach.state.value)

        r.pending.value = false
        r.transport.value = true
        advanceTimeBy(100); runCurrent()
        assertEquals(true, r.reach.state.value)
        assertEquals(1, r.reach.readEpoch.value, "the read that failed is re-run")
    }

    /** `onRecovered` runs on a held launch's connect too — Fit's drain hangs off it. */
    @Test
    fun aHeldLaunchRunsOnRecovered() = runTest {
        var recovered = 0
        val transport = MutableStateFlow(false)
        val pending = MutableStateFlow(true)
        val reach = ControlReachability(
            probe = { transport.value },
            scope = backgroundScope,
            probeIntervalMs = 5_000,
            onRecovered = { recovered++ },
            transportConnected = transport,
            bindPending = { pending.value },
            controlHasRealm = RealmProbe.None("test: no realm probe"),
        )
        advanceTimeBy(FIRST_CONNECT_GRACE_MS + 4_000); runCurrent()
        pending.value = false
        transport.value = true
        advanceTimeBy(100); runCurrent()
        assertEquals(true, reach.state.value)
        assertEquals(1, recovered)
    }

    /** ⚠ The guard on the one above: a prompt launch issues its reads once, not twice. */
    @Test
    fun aPromptLaunchIsNotARecovery() = runTest {
        val r = rig(pending = true)
        advanceTimeBy(300); runCurrent()
        r.pending.value = false
        r.transport.value = true
        advanceTimeBy(100); runCurrent()
        assertEquals(true, r.reach.state.value)
        assertEquals(0, r.reach.readEpoch.value)
    }

    /** ⚠ Launch only: a drop once Control has answered is reported at once, pending bind or not. */
    @Test
    fun aDropAfterTheFirstVerdictIgnoresAPendingBind() = runTest {
        val r = rig(pending = false)
        r.transport.value = true
        advanceTimeBy(100); runCurrent()
        assertEquals(true, r.reach.state.value)

        r.pending.value = true // a rebind after the drop is in flight
        r.transport.value = false
        runCurrent()
        assertEquals(false, r.reach.state.value)
    }
}
