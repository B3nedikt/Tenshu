package app.tenshu.windows

import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * [MfVideoSession]'s pump against a scripted engine: what it copies, what it skips, and what ends a
 * session. No Media Foundation here, so this runs on every host; `MfVideoPlayerTest` is the real engine.
 */
class MfVideoSessionPumpTest {

    private val sessions = ArrayList<MfVideoSession>()

    @After
    fun tearDown() {
        sessions.forEach { it.close() }
        sessions.forEach { it.awaitClosed(5_000) }
    }

    /** Every member is read and written across threads: the test's and the session's. */
    private class FakeEngine : MfEngineOps {
        @Volatile var paused = true
        @Volatile var ended = false
        @Volatile var failTransfers = 0
        @Volatile var refuse: String? = null
        @Volatile var engineError: String? = null
        val ticks = AtomicInteger()
        val transfers = AtomicInteger()
        val plays = AtomicInteger()

        override fun play() {
            if (refuse == "play") throw MfException(MF_E_INVALIDREQUEST)
            plays.incrementAndGet()
            paused = false
            ended = false
        }

        override fun pause() {
            paused = true
        }

        override fun seek(seconds: Double) {
            if (refuse == "seek") throw MfException(MF_E_INVALIDREQUEST)
        }

        override fun position(): Double = 0.0
        override fun duration(): Double = 2.0
        override fun isEnded(): Boolean = ended
        override fun isPaused(): Boolean = paused
        override fun error(): String? = engineError

        /** How many more ticks answer "a new frame"; every one does by default. */
        val announce = AtomicInteger(Int.MAX_VALUE)

        override fun onVideoStreamTick(): Boolean {
            ticks.incrementAndGet()
            return announce.getAndUpdate { if (it > 0) it - 1 else 0 } > 0
        }

        override fun transferFrame(maxLongEdge: Int, buffer: (size: Int) -> ByteArray): MfEngineOps.CopiedFrame {
            transfers.incrementAndGet()
            if (failTransfers > 0) {
                failTransfers--
                throw MfException(E_FAIL)
            }
            return MfEngineOps.CopiedFrame(4, 2, buffer(4 * 2 * 4))
        }
    }

    private fun open(engine: FakeEngine): MfVideoSession =
        MfVideoSession("clip.mp4", maxLongEdge = 1920) { _, _, pump -> pump(engine) }.also(sessions::add)

    private fun <T : Any> waitFor(what: String, timeoutMs: Long = 5_000, probe: () -> T?): T {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < deadline) {
            probe()?.let { return it }
            // The session publishes from its own thread, so this polls; the deadline is a hang guard for work
            // that takes milliseconds.
            // wall-clock: a poll between probes, not a bound on the code (the alternative it rules out: a hang).
            Thread.sleep(2)
        }
        throw AssertionError("timed out waiting for $what")
    }

    @Test
    fun aFrameNobodyHasTakenIsNotCopiedAgain_butTheEngineIsStillTicked() {
        val engine = FakeEngine()
        val session = open(engine)
        session.play()
        waitFor("a first copy") { engine.transfers.get().takeIf { it >= 1 } }
        // Nothing takes the frame: the engine goes on being ticked, and nothing more is copied.
        val ticksBefore = engine.ticks.get()
        waitFor("more ticks") { engine.ticks.get().takeIf { it >= ticksBefore + 20 } }
        assertEquals(1, engine.transfers.get(), "no copy while the last frame waits")

        assertNotNull(session.nextFrame())
        waitFor("the next copy once it was taken") { engine.transfers.get().takeIf { it >= 2 } }
    }

    @Test
    fun aRecycledBufferIsReusedForTheNextFrame() {
        // One frame at a time, so no copy can start before the test has handed a buffer back.
        val engine = FakeEngine().apply { announce.set(1) }
        val session = open(engine)
        session.play()
        val first = waitFor("a frame") { session.nextFrame() }
        val bytes = first.bgra
        session.recycle(first)
        engine.announce.set(1)
        val second = waitFor("the next frame") { session.nextFrame() }
        assertSame(bytes, second.bgra, "the handed-back buffer was filled again")

        // Not handed back: a fresh one, never the frame the caller still holds.
        engine.announce.set(1)
        val third = waitFor("a third frame") { session.nextFrame() }
        assertNotSame(second.bgra, third.bgra)
    }

    @Test
    fun aFailedFrameCopyIsASkippedFrame_andTheNextOneShows() {
        val engine = FakeEngine().apply { failTransfers = 5 }
        val session = open(engine)
        session.play()
        assertNotNull(waitFor("a frame after the failures") { session.nextFrame() })
        assertNull(session.failure)
    }

    @Test
    fun copiesThatKeepFailingEndTheSession() {
        val engine = FakeEngine().apply { failTransfers = Int.MAX_VALUE }
        val session = open(engine)
        session.play()
        val failure = waitFor("the session to give up") { session.failure }
        assertTrue(failure.startsWith("TransferVideoFrame failed ${MfVideoSession.MAX_TRANSFER_FAILURES} times"), failure)
    }

    @Test
    fun aRefusedCommandIsDropped_andTheSessionGoesOn() {
        val engine = FakeEngine().apply { refuse = "seek" }
        val session = open(engine)
        session.seekTo(5.0)
        waitFor("the refusal") { session.refusedCommands.takeIf { it == 1 } }
        session.play()
        waitFor("the play after it") { engine.plays.get().takeIf { it == 1 } }
        assertNotNull(waitFor("a frame") { session.nextFrame() })
        assertNull(session.failure)
    }

    @Test
    fun theEnginesOwnErrorStillEndsTheSession() {
        val engine = FakeEngine()
        val session = open(engine)
        session.play()
        waitFor("a frame") { session.nextFrame() }
        engine.engineError = "MF_MEDIA_ENGINE_ERR_DECODE (HRESULT 0xC00D36B4)"
        assertEquals(engine.engineError, waitFor("the failure") { session.failure })
    }

    @Test
    fun anErrorEventEndsTheSession() {
        val engine = FakeEngine()
        val session = open(engine)
        session.play()
        waitFor("a frame") { session.nextFrame() }
        session.pendingError.set("MF_MEDIA_ENGINE_ERR_SRC_NOT_SUPPORTED (HRESULT 0xC00D36C4)")
        assertEquals("MF_MEDIA_ENGINE_ERR_SRC_NOT_SUPPORTED (HRESULT 0xC00D36C4)", waitFor("the failure") { session.failure })
    }

    @Test
    fun pausedOrEndedThePumpBacksOff() {
        assertEquals(MfVideoSession.PUMP_INTERVAL_MS, MfVideoSession.pumpIntervalMs(paused = false, ended = false))
        assertEquals(MfVideoSession.IDLE_PUMP_INTERVAL_MS, MfVideoSession.pumpIntervalMs(paused = true, ended = false))
        assertEquals(MfVideoSession.IDLE_PUMP_INTERVAL_MS, MfVideoSession.pumpIntervalMs(paused = false, ended = true))
        assertTrue(MfVideoSession.IDLE_PUMP_INTERVAL_MS in 50L..100L)
    }

    /** ⚠ The idle wait is on the command queue, so a play is not held back by the back-off. */
    @Test
    fun whilePausedThePumpWaitsLonger_andACommandStillRuns() {
        val engine = FakeEngine().apply { announce.set(0) }
        val session = open(engine)
        // Paused from the start: the pump's waits are the idle ones.
        waitFor("an idle wait") { session.lastPumpWaitMs.takeIf { it == MfVideoSession.IDLE_PUMP_INTERVAL_MS } }

        session.play()
        waitFor("the play") { engine.plays.get().takeIf { it == 1 } }
        waitFor("playing") { (!session.isPaused).takeIf { it } }
        waitFor("the playing wait") { session.lastPumpWaitMs.takeIf { it == MfVideoSession.PUMP_INTERVAL_MS } }

        session.pause()
        waitFor("the idle wait again") { session.lastPumpWaitMs.takeIf { it == MfVideoSession.IDLE_PUMP_INTERVAL_MS } }
    }

    private companion object {
        const val E_FAIL = 0x80004005.toInt()
        const val MF_E_INVALIDREQUEST = 0xC00D36B2.toInt()
    }
}
