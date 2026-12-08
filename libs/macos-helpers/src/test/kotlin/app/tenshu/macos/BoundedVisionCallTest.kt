package app.tenshu.macos

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * [BoundedVisionCall] with requests that block on a latch, the stand-in for a Vision request that
 * never returns: the one shape the real engine cannot be made to produce on demand.
 */
class BoundedVisionCallTest {

    @Test
    fun anAnswerInTimeIsReturned() {
        assertEquals(listOf("text"), BoundedVisionCall("answers")<List<String>> { listOf("text") })
    }

    /** ⚠⚠ A failure stays a failure, unwrapped: the callers turn it into "not now", never "no text". */
    @Test
    fun theRequestsOwnFailureIsRethrownAsItIs() {
        val failure = IllegalStateException("Vision failed: no NSError reported")
        val thrown = assertFailsWith<IllegalStateException> { BoundedVisionCall("fails")<Int> { throw failure } }
        assertSame(failure, thrown)
    }

    /** ⚠⚠ The hang this exists for: the caller comes back with a throw, never a result. */
    @Test
    fun aRequestThatNeverReturnsThrowsWithinTheBound() {
        val release = CountDownLatch(1)
        val call = BoundedVisionCall("wedged", timeoutMs = 100)
        try {
            val started = System.nanoTime()
            assertFailsWith<IllegalStateException> { call<Int> { release.await(); 1 } }
            val tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            // wall-clock: the bound on the caller's wait is the behaviour under test; 50x headroom.
            assertTrue(tookMs < 5_000, "the caller waited ${tookMs}ms on a 100ms bound")
        } finally {
            release.countDown()
        }
    }

    /** ⚠ No pile-up behind a stuck request: every later page fails at once and starts nothing. */
    @Test
    fun whileARequestIsStuckLaterCallsThrowAtOnceAndNeverRun() {
        val release = CountDownLatch(1)
        val started = CountDownLatch(1)
        val runs = AtomicInteger(0)
        val call = BoundedVisionCall("stuck", timeoutMs = 100)
        try {
            assertFailsWith<IllegalStateException> { call<Int> { runs.incrementAndGet(); started.countDown(); release.await(); 1 } }
            assertTrue(started.await(5, TimeUnit.SECONDS), "the wedged request never started")
            val began = System.nanoTime()
            repeat(50) { assertFailsWith<IllegalStateException> { call<Int> { runs.incrementAndGet(); 2 } } }
            val tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)
            // wall-clock: "at once" is the behaviour under test; a call that queued would take seconds.
            assertTrue(tookMs < 1_000, "50 calls behind a stuck one took ${tookMs}ms")
            assertEquals(1, runs.get(), "a later call started a request behind the stuck one")
        } finally {
            release.countDown()
        }
    }

    @Test
    fun onceTheStuckRequestReturnsTheNextCallAsksAgain() {
        val release = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val call = BoundedVisionCall("recovers", timeoutMs = 100)
        assertFailsWith<IllegalStateException> {
            call<Int> {
                try {
                    release.await()
                    1
                } finally {
                    returned.countDown()
                }
            }
        }
        release.countDown()
        assertTrue(returned.await(5, TimeUnit.SECONDS))
        // The worker settles the stuck count just after the request returns.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        var answer: Int? = null
        while (answer == null && System.nanoTime() < deadline) {
            answer = runCatching { call<Int> { 7 } }.getOrNull()
        }
        assertEquals(7, answer)
    }

    /** ⚠ Slow is not stuck, and one slow page does not hold another: requests run side by side. */
    @Test
    fun concurrentRequestsRunSideBySide() {
        val bothIn = CountDownLatch(2)
        val call = BoundedVisionCall("parallel", timeoutMs = 5_000)
        val request = {
            bothIn.countDown()
            check(bothIn.await(4, TimeUnit.SECONDS)) { "the other request never started" }
            3
        }
        val first = CompletableFuture.supplyAsync { call(request) }
        assertEquals(3, call(request))
        assertEquals(3, first.get(5, TimeUnit.SECONDS))
    }

    /** ⚠ An interrupt gives up on a request that is slow, not stuck: it holds nobody else up. */
    @Test
    fun anInterruptedCallerThrowsKeepsItsInterruptAndBlocksNoOne() {
        val release = CountDownLatch(1)
        val call = BoundedVisionCall("interrupted", timeoutMs = 5_000)
        try {
            Thread.currentThread().interrupt()
            assertFailsWith<IllegalStateException> { call<Int> { release.await(); 1 } }
            assertTrue(Thread.interrupted(), "the interrupt was swallowed")
            assertEquals(4, call<Int> { 4 })
        } finally {
            release.countDown()
        }
    }
}
