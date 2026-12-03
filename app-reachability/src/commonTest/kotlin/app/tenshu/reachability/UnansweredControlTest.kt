package app.tenshu.reachability

import app.tenshu.reachability.ControlReachability.Companion.PROBE_DEADLINE_MS
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * A Control that is **alive, bound and not answering** (`core-client-resubscription.md` §4.10):
 * the process is frozen or wedged, so its binder stays connected — [ControlReachability]'s
 * transport signal never goes `false` — and every call simply never returns. Measured on an
 * emulator with `kill -STOP` on Control: Contacts' *You* tab spun for the whole freeze and no
 * banner appeared.
 *
 * ⚠⚠ Every hung probe here **ignores cancellation**, because that is what production does: a
 * Binder transaction blocks an IO thread inside `withContext(Dispatchers.IO)`, and no coroutine
 * cancellation reaches it. A deadline built on `withTimeout` around the probe would therefore wait
 * for the very call it is meant to give up on — a test with a cancellable hang
 * (`awaitCancellation()`) would pass against exactly that broken engine.
 */
class UnansweredControlTest {

    /** A probe that answers while [frozen] is null, and otherwise blocks until it is completed. */
    private class FreezableProbe {
        var frozen: CompletableDeferred<Unit>? = null
        var calls = 0

        suspend fun invoke(): Boolean {
            calls += 1
            frozen?.let { gate -> withContext(NonCancellable) { gate.await() } }
            return true
        }
    }

    /**
     * The device report, as a unit: reachable, then a call goes unanswered past its bound with the
     * transport still reporting connected. Today nothing re-checks a reachable engine except a
     * transport drop, so the state stays `true` and the screen spins with no banner.
     */
    @Test
    fun aCallLeftUnansweredWhileReachableIsReportedOnceTheProbeMissesItsDeadline() = runTest {
        val probe = FreezableProbe()
        val overdue = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val reach = ControlReachability(
            probe = { probe.invoke() },
            scope = backgroundScope,
            probeIntervalMs = 5_000,
            transportConnected = MutableStateFlow(true),
            overdue = overdue,
            controlHasRealm = RealmProbe.None("test: no realm probe"),
        )
        advanceTimeBy(5_001); runCurrent()
        assertEquals(true, reach.state.value)

        // kill -STOP: the binder stays up, and nothing that crosses it comes back.
        probe.frozen = CompletableDeferred()
        overdue.emit(Unit)
        runCurrent()
        assertEquals(true, reach.state.value, "an overdue call is a reason to ask, not an answer")

        advanceTimeBy(PROBE_DEADLINE_MS + 1); runCurrent()
        assertEquals(false, reach.state.value, "the probe missed its deadline: Control is not answering")
        assertEquals(UnreachableReason.Transport, reach.reason.value)

        // kill -CONT: the same probe finally answers, and that is a recovery — the reads that hung
        // through the freeze are re-subscribed.
        probe.frozen!!.complete(Unit)
        runCurrent()
        assertEquals(true, reach.state.value)
        assertEquals(1, reach.readEpoch.value, "recovery re-subscribed the reads")
    }

    /**
     * The same freeze from **launch**: the first probe never returns, so the engine never left
     * `null` — an endless *Checking* rather than a banner. Fails without the probe deadline.
     */
    @Test
    fun aProbeThatNeverReturnsIsAFailedProbe() = runTest {
        val probe = FreezableProbe().apply { frozen = CompletableDeferred() }
        val reach = ControlReachability(
            probe = { probe.invoke() },
            scope = backgroundScope,
            probeIntervalMs = 5_000,
            transportConnected = MutableStateFlow(true),
            controlHasRealm = RealmProbe.None("test: no realm probe"),
        )
        advanceTimeBy(5_001); runCurrent()
        assertNull(reach.state.value, "inside its deadline a slow probe is still just slow")

        advanceTimeBy(PROBE_DEADLINE_MS); runCurrent()
        assertEquals(false, reach.state.value)
        assertEquals(UnreachableReason.Transport, reach.reason.value)
    }

    /**
     * ⚠⚠ An abandoned probe is still holding a thread in production — a blocked Binder
     * transaction. Starting a fresh one every interval would pin one more IO thread per tick for as
     * long as Control stays frozen; the engine waits on the outstanding one instead.
     */
    @Test
    fun aProbeStillOutstandingIsAwaitedAgainNotStartedTwice() = runTest {
        val probe = FreezableProbe().apply { frozen = CompletableDeferred() }
        val reach = ControlReachability(
            probe = { probe.invoke() },
            scope = backgroundScope,
            probeIntervalMs = 1_000,
            transportConnected = MutableStateFlow(true),
            controlHasRealm = RealmProbe.None("test: no realm probe"),
        )
        advanceTimeBy(60_000); runCurrent()
        assertEquals(false, reach.state.value)
        assertEquals(1, probe.calls, "one blocked call, however many ticks went by")

        probe.frozen!!.complete(Unit)
        runCurrent()
        assertEquals(true, reach.state.value)
    }

    /** A slow call to a Control that is fine costs one probe, and says nothing to the user. */
    @Test
    fun anOverdueCallToAnAnsweringControlChangesNothing() = runTest {
        val probe = FreezableProbe()
        val overdue = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        var recovered = 0
        val reach = ControlReachability(
            probe = { probe.invoke() },
            scope = backgroundScope,
            probeIntervalMs = 5_000,
            onRecovered = { recovered += 1 },
            transportConnected = MutableStateFlow(true),
            overdue = overdue,
            controlHasRealm = RealmProbe.None("test: no realm probe"),
        )
        advanceTimeBy(5_001); runCurrent()
        assertEquals(true, reach.state.value)
        val before = probe.calls

        overdue.emit(Unit)
        runCurrent()
        assertEquals(before + 1, probe.calls, "the overdue call woke exactly one probe")
        advanceTimeBy(PROBE_DEADLINE_MS * 3); runCurrent()
        assertEquals(true, reach.state.value)
        assertEquals(0, reach.readEpoch.value)
        assertEquals(0, recovered)
        assertEquals(before + 1, probe.calls, "and the healthy engine is quiet again")
    }

    /**
     * ⚠⚠ ADR 0025 §8.6: an outage is never an answer to the realm question. A freeze detected this
     * way is an outage like any other, so a known realm becomes RECHECKING (writers held), never a
     * writable UNKNOWN — and only a realm read after the recovery releases it.
     */
    @Test
    fun aFreezeDetectedThisWayHoldsTheRealmWritersLikeAnyOutage() = runTest {
        val probe = FreezableProbe()
        val overdue = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val reach = ControlReachability(
            probe = { probe.invoke() },
            scope = backgroundScope,
            probeIntervalMs = 5_000,
            transportConnected = MutableStateFlow(true),
            overdue = overdue,
            controlHasRealm = RealmProbe.Wired { if (probe.frozen == null) true else null },
        )
        advanceTimeBy(5_001); runCurrent()
        assertEquals(RealmVerdict.PRESENT, reach.realmVerdict.value)

        probe.frozen = CompletableDeferred()
        overdue.emit(Unit)
        advanceTimeBy(PROBE_DEADLINE_MS + 1); runCurrent()
        assertEquals(false, reach.state.value)
        assertEquals(RealmVerdict.RECHECKING, reach.realmVerdict.value)

        val gate = probe.frozen!!
        probe.frozen = null
        gate.complete(Unit)
        advanceTimeBy(1); runCurrent()
        assertEquals(true, reach.state.value)
        assertEquals(RealmVerdict.PRESENT, reach.realmVerdict.value)
    }

    /**
     * A probe that ends in a `CancellationException` of its own — not the engine's — is a failed
     * probe. Rethrown through `await`, it ended the probe loop quietly: unreachable, nobody probing.
     */
    @Test
    fun aProbeThatThrowsItsOwnCancellationIsAFailedProbeNotTheEndOfTheLoop() = runTest {
        var calls = 0
        val reach = ControlReachability(
            probe = {
                if (++calls == 1) throw kotlinx.coroutines.CancellationException("not the engine's")
                true
            },
            scope = backgroundScope,
            probeIntervalMs = 100,
            controlHasRealm = RealmProbe.None("test: no realm probe"),
        )
        advanceTimeBy(1_000); runCurrent()
        assertEquals(true, reach.state.value, "the loop probed again after the cancelled probe")
        assertEquals(2, calls)
    }
}
