package org.tenshu.sync.proxy

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class BackgroundGrantPollTest {

    private class Harness(test: TestScope) {
        var now = 1_000_000L
        var runsElsewhere = 0L
        var unlocked = true
        var contact = true
        var polls = 0
        var failing = false
        var holdPoll: CompletableDeferred<Unit>? = null
        val lock = Mutex()
        val poll = BackgroundGrantPoll(
            grantOps = lock,
            pollsRun = { runsElsewhere },
            nowMs = { now },
            isUnlocked = { unlocked },
            hasGrantableContact = { contact },
            poll = {
                polls++
                holdPoll?.await()
                runsElsewhere++
                if (failing) error("relay down")
            },
            scope = CoroutineScope(
                test.coroutineContext.minusKey(kotlinx.coroutines.Job) +
                    UnconfinedTestDispatcher(test.testScheduler) + SupervisorJob(test.backgroundScope.coroutineContext[kotlinx.coroutines.Job]),
            ),
        )
    }

    @Test
    fun pollsOnTheFirstCycle_thenOncePerInterval() = runTest {
        val h = Harness(this)
        h.poll.onSyncCycle()
        assertEquals(1, h.polls)

        h.now += BackgroundGrantPoll.INTERVAL_MS - 1
        h.poll.onSyncCycle()
        assertEquals(1, h.polls, "not again inside the interval")

        h.now += 1
        h.poll.onSyncCycle()
        assertEquals(2, h.polls, "due exactly at the interval, measured from the poll itself")
    }

    @Test
    fun theTickNeverWaitsForThePoll_andARunningPollIsNotDoubled() = runTest {
        val h = Harness(this)
        val gate = CompletableDeferred<Unit>()
        h.holdPoll = gate

        h.poll.onSyncCycle()
        assertEquals(1, h.polls, "the cycle returned with the poll still running")

        h.now += BackgroundGrantPoll.INTERVAL_MS * 3
        h.poll.onSyncCycle()
        assertEquals(1, h.polls, "a poll still running is not started again")

        gate.complete(Unit)
        runCurrent()
        h.holdPoll = null
        h.poll.onSyncCycle()
        assertEquals(2, h.polls)
    }

    @Test
    fun aPollSomeoneElseRan_counts() = runTest {
        val h = Harness(this)
        h.poll.onSyncCycle()
        h.now += BackgroundGrantPoll.INTERVAL_MS - 1
        h.runsElsewhere++
        h.poll.onSyncCycle()

        h.now += BackgroundGrantPoll.INTERVAL_MS - 1
        h.poll.onSyncCycle()
        assertEquals(1, h.polls, "Control's own poll restarted the interval")
    }

    @Test
    fun aLockedDeviceDoesNotPoll_andPollsOnceUnlocked() = runTest {
        val h = Harness(this).apply { unlocked = false }
        h.poll.onSyncCycle()
        assertEquals(0, h.polls)

        h.unlocked = true
        h.poll.onSyncCycle()
        assertEquals(1, h.polls, "unlocking does not wait out an interval")
    }

    @Test
    fun aDeviceWithNoGrantableContactDoesNotPoll() = runTest {
        val h = Harness(this).apply { contact = false }
        h.poll.onSyncCycle()
        assertEquals(0, h.polls)

        h.contact = true
        h.poll.onSyncCycle()
        assertEquals(1, h.polls, "the first contact does not wait out an interval")
    }

    @Test
    fun aRunningGrantOperationIsNotQueuedBehind() = runTest {
        val h = Harness(this)
        h.lock.lock()
        h.poll.onSyncCycle()
        assertEquals(0, h.polls, "the tick stands aside")

        h.lock.unlock()
        h.poll.onSyncCycle()
        assertEquals(1, h.polls)
    }

    @Test
    fun aFailingPollWaitsOutTheInterval() = runTest {
        val h = Harness(this).apply { failing = true }
        h.poll.onSyncCycle()
        runCurrent()
        h.poll.onSyncCycle()
        assertEquals(1, h.polls, "a relay outage is not retried on every tick")

        h.now += BackgroundGrantPoll.INTERVAL_MS
        h.poll.onSyncCycle()
        assertEquals(2, h.polls, "and a failed poll does not end the polling")
    }

    @Test
    fun aClockThatMovedBackDoesNotStopThePoll() = runTest {
        val h = Harness(this)
        h.poll.onSyncCycle()
        h.now -= 60_000L
        h.poll.onSyncCycle()
        assertEquals(2, h.polls)
    }
}
