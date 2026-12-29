package org.tenshu.mail.proxy

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.tenshu.core.TResult
import org.tenshu.mail.MailParty
import org.tenshu.mail.MailService
import org.tenshu.mail.MailSyncResult
import org.tenshu.mail.saveMailDraft
import org.tenshu.mail.sendMailMessage
import org.tenshu.mail.syncMail
import org.tenshu.mail.test.MailTestWorld
import org.tenshu.mail.test.environmentFor
import org.tenshu.mail.test.outbox
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * One mail exchange at a time per runtime ([MailSyncGate]).
 *
 * ⚠⚠ A host installs its sync-cycle hooks once per **client session**, on a scheduler every session
 * shares. Each session's [MailSyncTick] here stands for one bound app.
 */
class MailSyncGateTest {

    private class Fixture(scope: TestScope, sessions: Int, val gate: MailSyncGate = MailSyncGate(), jitter: List<Long> = emptyList()) {
        var now = 1_000L
        var runs = 0
        var hold: CompletableDeferred<Unit>? = null
        val scopes = List(sessions) { CoroutineScope(scope.coroutineContext + Job()) }
        val ticks = scopes.map { sessionScope ->
            val draws = jitter.iterator()
            MailSyncTick(gate = gate, nowMs = { now }, scope = sessionScope, jitterMs = { if (draws.hasNext()) draws.next() else 0L }) {
                runs++
                hold?.await()
                null
            }
        }

        /** One sync cycle: the scheduler runs every session's hook, one after another. */
        fun cycle(scope: TestScope) {
            ticks.forEach { it.onSyncCycle() }
            scope.runCurrent()
        }
    }

    /** ⭐ The bug: three sessions used to mean three exchanges on one tick. */
    @Test
    fun threeSessionsOnOneSchedulerRunOneExchangePerInterval() = runTest {
        val f = Fixture(this, sessions = 3)

        f.cycle(this)
        assertEquals(1, f.runs, "each bound app started its own SyncMail")
        f.now += MailSyncTick.INTERVAL_MS - 1
        f.cycle(this)
        assertEquals(1, f.runs, "ran again before the interval was up")
        f.now += 1
        f.cycle(this)
        assertEquals(2, f.runs)
        f.scopes.forEach { it.cancel() }
    }

    /** D15: each run waits the interval plus the jitter drawn for it, so devices poll out of step. */
    @Test
    fun eachRunWaitsTheIntervalPlusItsOwnJitter() = runTest {
        val f = Fixture(this, sessions = 1, jitter = listOf(7_000L, 2_000L))

        f.cycle(this)
        f.now += MailSyncTick.INTERVAL_MS + 7_000L - 1
        f.cycle(this)
        assertEquals(1, f.runs, "ran before the jittered interval was up")
        f.now += 1
        f.cycle(this)
        assertEquals(2, f.runs)
        f.now += MailSyncTick.INTERVAL_MS + 2_000L
        f.cycle(this)
        assertEquals(3, f.runs, "the second gap is the second draw")
        f.scopes.forEach { it.cancel() }
    }

    @Test
    fun aRunStillInFlightIsNeverJoinedByASecond_howeverLongItTakes() = runTest {
        val f = Fixture(this, sessions = 2)
        f.hold = CompletableDeferred()

        f.cycle(this)
        f.now += 10 * MailSyncTick.INTERVAL_MS
        f.cycle(this)
        assertEquals(1, f.runs, "a second exchange started while the first was still running")

        f.hold!!.complete(Unit)
        runCurrent()
        f.now += MailSyncTick.INTERVAL_MS
        f.cycle(this)
        assertEquals(2, f.runs)
        f.scopes.forEach { it.cancel() }
    }

    /**
     * ⚠⚠ The scheduler never removes a hook, so a session that has gone still gets called, first.
     * It must not claim the interval: its launch does nothing, and the live session would then
     * never run.
     */
    @Test
    fun aSessionThatHasEndedDoesNotClaimTheRun() = runTest {
        val f = Fixture(this, sessions = 2)
        f.scopes[0].cancel()

        f.cycle(this)

        assertEquals(1, f.runs, "the ended session's hook took the interval and the live one never ran")
        f.scopes[1].cancel()
    }

    @Test
    fun aClockThatGoesBackwardsRunsOnceAndReArms() = runTest {
        val f = Fixture(this, sessions = 1)
        f.cycle(this)
        f.now -= 10 * MailSyncTick.INTERVAL_MS
        f.cycle(this)
        assertEquals(2, f.runs)
        f.cycle(this)
        assertEquals(2, f.runs)
        f.scopes.forEach { it.cancel() }
    }

    /**
     * ⚠⚠ The same rule inside `SyncMail`, for a run a mail screen starts while the background one is
     * going: it does nothing and says so, and what it would have sent is still owed.
     */
    @Test
    fun syncMailWhileAnotherIsRunningDoesNothing_andSaysBusy() = runTest {
        val world = MailTestWorld(backgroundScope)
        val gate = MailSyncGate()
        val alice = world.user("alice", syncGate = gate)
        val bob = world.user("bob")
        world.introduce(alice, bob)
        val service: MailService = environmentFor(alice.proxy).getService(MailService.ID)
        assertTrue(service.saveMailDraft("m1", listOf(MailParty.to(bob.fingerprint)), "s", "b") is TResult.Success<*>)
        assertTrue(service.sendMailMessage("m1") is TResult.Success<*>)

        gate.exchange.lock() // another exchange is running
        val busy = assertNotNull((service.syncMail() as TResult.Success<*>).value as? MailSyncResult)
        assertEquals(MailSyncResult.Outcome.BUSY, busy.sendOutcome.get())
        assertEquals(MailSyncResult.Outcome.BUSY, busy.collectOutcome.get())
        assertEquals(0, world.relay.queued(), "a second exchange posted while the first was running")
        assertEquals(1, alice.proxy.outbox().size)

        gate.exchange.unlock()
        val done = assertNotNull((service.syncMail() as TResult.Success<*>).value as? MailSyncResult)
        assertEquals(1L, done.delivered.get())
        // And the lock is released after a run, or the next one would be busy for ever.
        assertEquals(MailSyncResult.Outcome.COMPLETE, ((service.syncMail() as TResult.Success<*>).value as MailSyncResult).sendOutcome.get())
    }
}
