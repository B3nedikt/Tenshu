package app.tenshu.reachability

import app.tenshu.reachability.ControlReachability.Companion.PROBE_DEADLINE_MS
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A Control that is **busy, not frozen** (`core-client-resubscription.md` §4.10): under a big backup
 * its store reads queue behind each other, so a call goes overdue and the store-read probe queues
 * behind it too. Measured on an emulator at ~6,000 photos: probes took up to 11.4 s and flipped Drive
 * and Photos to *"Can't reach Tenshu Control"* six times. The overdue check therefore asks a
 * store-free ping ([ControlReachability]'s `liveness`), which a busy Control answers at once.
 *
 * ⚠⚠ Every hang here ignores cancellation, as a Binder transaction does (see [UnansweredControlTest]).
 */
class BusyControlTest {

    /** A suspend call that returns [answer] while [gate] is null, and otherwise blocks until it is completed. */
    private class Hangable<T>(private val answer: () -> T) {
        var gate: CompletableDeferred<Unit>? = null
        var calls = 0

        suspend fun invoke(): T {
            calls += 1
            gate?.let { g -> withContext(NonCancellable) { g.await() } }
            return answer()
        }
    }

    private class Rig(
        val reach: ControlReachability,
        val store: Hangable<Boolean>,
        val ping: Hangable<Boolean?>,
        val overdue: MutableSharedFlow<Unit>,
    )

    private fun TestScope.rig(
        storeAnswer: () -> Boolean = { true },
        pingAnswer: () -> Boolean? = { true },
        withPing: Boolean = true,
    ): Rig {
        val store = Hangable(storeAnswer)
        val ping = Hangable(pingAnswer)
        val overdue = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val reach = ControlReachability(
            probe = { store.invoke() },
            scope = backgroundScope,
            probeIntervalMs = 5_000,
            transportConnected = MutableStateFlow(true),
            overdue = overdue,
            liveness = if (withPing) ({ ping.invoke() }) else null,
            controlHasRealm = RealmProbe.None("test: no realm probe"),
        )
        advanceTimeBy(5_001); runCurrent()
        assertEquals(true, reach.state.value)
        return Rig(reach, store, ping, overdue)
    }

    /** The device finding as a unit: the store is slow, the process is fine. No banner. */
    @Test
    fun aBusyControlWhoseStoreReadsQueueStaysReachable() = runTest {
        val r = rig()
        r.store.gate = CompletableDeferred() // every store read now waits behind the backup
        val storeCallsBefore = r.store.calls

        r.overdue.emit(Unit)
        advanceTimeBy(PROBE_DEADLINE_MS + 1); runCurrent()

        assertEquals(true, r.reach.state.value, "the ping answered: Control is busy, not gone")
        assertEquals(1, r.ping.calls)
        assertEquals(storeCallsBefore, r.store.calls, "the overdue check never touched the store")
    }

    /** The case R11 exists for still holds: a frozen Control answers nothing, the ping included. */
    @Test
    fun aFrozenControlMissesThePingAndRecoversThroughTheStoreProbe() = runTest {
        val r = rig()
        val thaw = CompletableDeferred<Unit>()
        r.ping.gate = thaw
        r.store.gate = thaw

        r.overdue.emit(Unit)
        advanceTimeBy(PROBE_DEADLINE_MS + 1); runCurrent()
        assertEquals(false, r.reach.state.value, "the ping missed its deadline: frozen")

        thaw.complete(Unit)
        r.ping.gate = null; r.store.gate = null
        advanceTimeBy(5_001); runCurrent()
        assertEquals(true, r.reach.state.value)
        assertEquals(1, r.reach.readEpoch.value, "recovery re-subscribed the reads")
    }

    /**
     * ⚠⚠ A ping proves the process, never the session: a Control refusing reads on a schema mismatch
     * answers it perfectly well. So recovery is the store probe's, and a live-but-refusing Control
     * stays unreachable.
     */
    @Test
    fun recoveryNeedsTheStoreProbeNotThePing() = runTest {
        var storeServes = true
        val r = rig(storeAnswer = { storeServes })
        val thaw = CompletableDeferred<Unit>()
        r.ping.gate = thaw
        r.overdue.emit(Unit)
        advanceTimeBy(PROBE_DEADLINE_MS + 1); runCurrent()
        assertEquals(false, r.reach.state.value)

        // Alive again, but refusing every read.
        thaw.complete(Unit); r.ping.gate = null
        storeServes = false
        advanceTimeBy(3 * 5_001); runCurrent()
        assertEquals(false, r.reach.state.value, "a ping is no answer to whether Control will serve")
    }

    /** A transport with no ping (`null`) — an in-process runtime, an old wire — asks the store as before. */
    @Test
    fun noPingOnThisTransportFallsBackToTheStoreProbe() = runTest {
        val r = rig(pingAnswer = { null })
        r.store.gate = CompletableDeferred()

        r.overdue.emit(Unit)
        advanceTimeBy(PROBE_DEADLINE_MS + 1); runCurrent()
        assertEquals(1, r.ping.calls)
        assertEquals(false, r.reach.state.value, "no ping, so the store probe decided — and missed")
    }

    /** A ping that fails outright — the binder died between the overdue event and the ping — is gone. */
    @Test
    fun aPingThatSaysGoneIsAnOutage() = runTest {
        val r = rig(pingAnswer = { false })
        r.overdue.emit(Unit)
        runCurrent()
        assertEquals(false, r.reach.state.value)
    }
}
