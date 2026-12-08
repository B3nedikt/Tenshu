package app.tenshu.reachability

import app.tenshu.reachability.ControlReachability.Companion.REALM_READ_TIMEOUT_MS
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A realm read that Control never answers (`core-client-resubscription.md` §4.10).
 *
 * ⚠⚠ Every hung read here **ignores cancellation**, as a Binder transaction does: it blocks an IO
 * thread inside `withContext(Dispatchers.IO)` that no coroutine cancellation reaches. The older
 * tests in [NotSetUpTest] hang with `awaitCancellation()`, which a cancel ends — and so they passed
 * against an engine whose timeout and recheck both waited for the hung call to return.
 */
class HungRealmReadTest {

    /** A realm read that answers [answer] while [frozen] is null, and otherwise blocks until it is completed. */
    private class FreezableRealmRead(var answer: Boolean = true) {
        var frozen: CompletableDeferred<Unit>? = null
        var reads = 0

        suspend fun invoke(): Boolean {
            reads += 1
            frozen?.let { gate -> withContext(NonCancellable) { gate.await() } }
            return answer
        }
    }

    /** "Try again" on a read Control is not answering starts a fresh read now, not when the hung one returns. */
    @Test
    fun aRecheckEndsTheWaitForAReadThatIgnoresCancellation() = runTest {
        val realm = FreezableRealmRead().apply { frozen = CompletableDeferred() }
        val reach = ControlReachability(
            probe = { true },
            scope = backgroundScope,
            probeIntervalMs = 100,
            controlHasRealm = RealmProbe.Wired { realm.invoke() },
        )
        advanceTimeBy(1_000); runCurrent()
        assertEquals(1, realm.reads)
        assertEquals(RealmVerdict.PENDING, reach.realmVerdict.value)

        realm.frozen = null // the fresh read answers
        reach.recheck()
        runCurrent()
        assertEquals(2, realm.reads, "a fresh read started at the tap")
        assertEquals(RealmVerdict.PRESENT, reach.realmVerdict.value)
    }

    /**
     * A read past its timeout is *cannot tell* — the verdict stays held — and the next attempt waits
     * on the same read rather than pinning another thread. When it finally answers, that answer lands.
     */
    @Test
    fun aTimedOutReadIsWaitedOnAgainAndItsLateAnswerLands() = runTest {
        val gate = CompletableDeferred<Unit>()
        val realm = FreezableRealmRead().apply { frozen = gate }
        val reach = ControlReachability(
            probe = { true },
            scope = backgroundScope,
            probeIntervalMs = 100,
            controlHasRealm = RealmProbe.Wired { realm.invoke() },
        )
        advanceTimeBy(3 * REALM_READ_TIMEOUT_MS); runCurrent()
        assertEquals(1, realm.reads, "one read, waited on through every retry")
        assertEquals(RealmVerdict.PENDING, reach.realmVerdict.value, "a timeout is no answer")

        gate.complete(Unit)
        advanceTimeBy(200); runCurrent()
        assertEquals(1, realm.reads)
        assertEquals(RealmVerdict.PRESENT, reach.realmVerdict.value, "the late answer landed")
    }

    /** A read hung through an outage must not stall the realm loop: recovery reads afresh. */
    @Test
    fun aReadHungThroughAnOutageDoesNotStallTheNextOne() = runTest {
        val realm = FreezableRealmRead().apply { frozen = CompletableDeferred() }
        val transport = MutableStateFlow(true)
        val reach = ControlReachability(
            probe = { true },
            scope = backgroundScope,
            probeIntervalMs = 100,
            transportConnected = transport,
            controlHasRealm = RealmProbe.Wired { realm.invoke() },
        )
        advanceTimeBy(1_000); runCurrent()
        assertEquals(1, realm.reads)

        transport.value = false
        advanceTimeBy(200); runCurrent()
        assertEquals(false, reach.state.value)
        assertEquals(RealmVerdict.PENDING, reach.realmVerdict.value, "an outage is no answer")

        realm.frozen = null
        transport.value = true
        advanceTimeBy(200); runCurrent()
        assertEquals(true, reach.state.value)
        assertEquals(2, realm.reads, "the read from before the outage was not reused")
        assertEquals(RealmVerdict.PRESENT, reach.realmVerdict.value)
    }
}
