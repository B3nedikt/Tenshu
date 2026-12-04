package app.tenshu.control.data

import org.junit.Assume.assumeTrue
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What [LinuxPowerFacts], [idleSeconds] and [linuxConnectionMetered] make of UPower's, Mutter's and
 * NetworkManager's raw answers. Runs on every host.
 */
class LinuxMachineFactsTest {

    @Test
    fun mainsIsExternalPower_batteryIsNot_unreadIsUnknown() {
        assertEquals(true, LinuxPowerFacts(onBattery = false).onExternalPower)
        assertEquals(false, LinuxPowerFacts(onBattery = true).onExternalPower)
        assertNull(LinuxPowerFacts().onExternalPower)
    }

    /** ⚠⚠ UPower's 0 is *unknown*: read as "not low" it would index a laptop UPower cannot see into. */
    @Test
    fun onlyAWarningUPowerNamesIsAnAnswer() {
        assertEquals(false, LinuxPowerFacts(warningLevel = 1).batteryLow, "none")
        assertEquals(false, LinuxPowerFacts(warningLevel = 2).batteryLow, "discharging is a UPS on battery, not a low one")
        assertEquals(true, LinuxPowerFacts(warningLevel = 3).batteryLow, "low")
        assertEquals(true, LinuxPowerFacts(warningLevel = 4).batteryLow, "critical")
        assertEquals(true, LinuxPowerFacts(warningLevel = 5).batteryLow, "action")
        assertNull(LinuxPowerFacts(warningLevel = 0).batteryLow, "unknown")
        assertNull(LinuxPowerFacts(batteryPresent = true, warningLevel = 0).batteryLow, "unknown, with a battery there")
        assertNull(LinuxPowerFacts(warningLevel = 6).batteryLow, "a level this build has no name for")
        assertNull(LinuxPowerFacts().batteryLow)
    }

    /** A desktop PC: there is no battery to be low, whatever level UPower reports beside that. */
    @Test
    fun aMachineWithNoBatteryIsNotLow_unlessUPowerNamesAWarning() {
        assertEquals(false, LinuxPowerFacts(batteryPresent = false, warningLevel = 0).batteryLow)
        assertEquals(false, LinuxPowerFacts(batteryPresent = false).batteryLow)
        assertEquals(true, LinuxPowerFacts(batteryPresent = false, warningLevel = 3).batteryLow, "a named warning wins")
    }

    /**
     * `NMMetered`, every value NetworkManager publishes. ⚠ A guess counts: 3 is NetworkManager taking
     * a connection nobody has marked for a metered one, the case the Wi-Fi-only switch is for.
     */
    @Test
    fun networkManagerSaysMeteredWhenItKnowsOrGuessesSo() {
        assertEquals(true, linuxConnectionMetered(NM_METERED_YES), "set by the user")
        assertEquals(true, linuxConnectionMetered(NM_METERED_GUESS_YES), "NetworkManager's guess")
        assertEquals(false, linuxConnectionMetered(NM_METERED_NO), "set by the user")
        assertEquals(false, linuxConnectionMetered(NM_METERED_GUESS_NO), "NetworkManager's guess")
        assertEquals(listOf(0, 1, 2, 3, 4), listOf(NM_METERED_UNKNOWN, NM_METERED_YES, NM_METERED_NO, NM_METERED_GUESS_YES, NM_METERED_GUESS_NO))
    }

    /** ⚠ Unknown is never "not metered" here: the provider decides what an unknown reading is worth. */
    @Test
    fun aMeteredValueNetworkManagerDoesNotNameIsUnknown() {
        assertNull(linuxConnectionMetered(NM_METERED_UNKNOWN), "unknown")
        assertNull(linuxConnectionMetered(5), "a value this build has no name for")
        assertNull(linuxConnectionMetered(-1), "an unsigned 32-bit value past Int reads negative")
        assertNull(linuxConnectionMetered(null), "no answer")
    }

    @Test
    fun idleIsSeconds_andANegativeReadingIsUnknown() {
        assertEquals(301.5, idleSeconds(301_500))
        assertEquals(0.0, idleSeconds(0))
        assertNull(idleSeconds(-1), "an unsigned 64-bit value past Long reads negative")
        assertNull(idleSeconds(null))
    }
}

/**
 * [BoundedSample] over a read that blocks on a latch, the stand-in for a bus that never answers,
 * and a clock the test moves by hand. Nothing here waits on real time except as a hang guard.
 */
class BoundedSampleTest {

    private val now = AtomicLong(0)

    private fun <T : Any> sample(timeoutMs: Long = HANG_GUARD_MS, read: () -> T?) =
        BoundedSample("test", timeoutMs = timeoutMs, maxAgeMs = 3_000, nowMs = now::get, read = read)

    /** ⚠ The indexer asks before every image: that must not be one bus connection per image. */
    @Test
    fun anAnswerIsReusedUntilItIsTooOld_thenReadAgain() {
        val sample = sample { "answer" }

        assertEquals("answer", sample.get())
        now.set(2_999)
        assertEquals("answer", sample.get())
        assertEquals(1, sample.reads, "a fresh answer was read again")

        now.set(3_000)
        assertEquals("answer", sample.get())
        assertEquals(2, sample.reads)
    }

    /**
     * ⚠⚠ The hang this exists for: the caller comes back with unknown, and the callers after it
     * neither wait on the stuck read nor start another behind it.
     */
    @Test
    fun aReadThatNeverReturnsAnswersUnknown_andLaterCallsNeitherWaitNorRead() {
        val release = CountDownLatch(1)
        val sample = sample(timeoutMs = 50) {
            release.await()
            1
        }
        try {
            assertNull(sample.get())
            assertEquals(1, sample.reads)
            assertEquals(1, sample.waits)

            repeat(50) { assertNull(sample.get()) }
            assertEquals(1, sample.reads, "a later call started a read behind the stuck one")
            assertEquals(1, sample.waits, "a later call waited on the stuck read")
        } finally {
            release.countDown()
        }
    }

    /** The late answer is kept from the moment it was read, and a read after it starts normally. */
    @Test
    fun onceTheStuckReadReturnsItsAnswerIsKept_andTheNextReadStartsWhenItHasAged() {
        val release = CountDownLatch(1)
        val sample = sample(timeoutMs = 50) {
            release.await()
            7
        }
        assertNull(sample.get())
        now.set(10_000)
        release.countDown()
        assertNotNull(sample.currentRead()).get(HANG_GUARD_MS, TimeUnit.MILLISECONDS)

        now.set(12_999)
        assertEquals(7, sample.get(), "the answer was read at 10 000 and is not yet too old")
        assertEquals(1, sample.reads)

        now.set(13_000)
        assertEquals(7, sample.get())
        assertEquals(2, sample.reads, "the sample did not recover from the stuck read")
    }

    /** ⚠ Slow is not stuck: a caller arriving during a read waits on it and does not start another. */
    @Test
    fun aCallerArrivingWhileAReadIsInFlightSharesItsAnswer() {
        val release = CountDownLatch(1)
        val bothWaiting = CountDownLatch(2)
        val sample = sample {
            release.await()
            9
        }
        sample.beforeWait = bothWaiting::countDown
        try {
            val first = CompletableFuture.supplyAsync { sample.get() }
            val second = CompletableFuture.supplyAsync { sample.get() }
            // Both callers have chosen what to wait on, and the read cannot have finished yet.
            assertTrue(bothWaiting.await(HANG_GUARD_MS, TimeUnit.MILLISECONDS))
            assertEquals(1, sample.reads, "the second caller started a read of its own")
            release.countDown()
            assertEquals(9, first.get(HANG_GUARD_MS, TimeUnit.MILLISECONDS))
            assertEquals(9, second.get(HANG_GUARD_MS, TimeUnit.MILLISECONDS))
        } finally {
            release.countDown()
        }
    }

    /** A bus that refuses is unknown for as long as an answer would be kept, not asked again per image. */
    @Test
    fun aReadThatThrowsOrAnswersNothingIsUnknown_andIsKeptLikeAnAnswer() {
        var calls = 0
        val sample = sample<Int> {
            when (++calls) {
                1 -> error("the bus refused")
                2 -> null
                else -> 4
            }
        }
        assertNull(sample.get())
        assertNull(sample.get())
        assertEquals(1, sample.reads, "a failed read was repeated at once")

        now.set(3_000)
        assertNull(sample.get())
        assertEquals(2, sample.reads)

        now.set(6_000)
        assertEquals(4, sample.get())
    }

    /** A caller interrupted while it waits answers unknown and keeps its interrupt. */
    @Test
    fun anInterruptedCallerAnswersUnknown_andStaysInterrupted() {
        val release = CountDownLatch(1)
        val sample = sample {
            release.await()
            1
        }
        try {
            Thread.currentThread().interrupt()
            assertNull(sample.get())
            assertTrue(Thread.interrupted(), "the interrupt was swallowed")
        } finally {
            Thread.interrupted()
            release.countDown()
        }
    }

    private companion object {
        /** Far longer than any step here takes: reached only by a hang. */
        const val HANG_GUARD_MS = 30_000L
    }
}

/**
 * [LinuxMachineDBus] against the **real** buses of a Linux desktop. Each test is skipped by name
 * where its service is not there (any other OS, a container with no system bus, a desktop that is
 * not GNOME, a host without NetworkManager); `LinuxMachineFactsTest` covers the mapping on every host.
 */
class LinuxMachineDBusTest {

    private fun assumeLinux() =
        assumeTrue("needs Linux", System.getProperty("os.name").orEmpty().startsWith("Linux", ignoreCase = true))

    private fun assumeUPower() {
        assumeLinux()
        assumeTrue("needs UPower on the system bus", busctl("--system", "status", "org.freedesktop.UPower"))
    }

    private fun assumeIdleMonitor() {
        assumeLinux()
        assumeTrue("needs GNOME's idle monitor on the session bus", busctl("--user", "status", "org.gnome.Mutter.IdleMonitor"))
    }

    private fun assumeNetworkManager() {
        assumeLinux()
        assumeTrue("needs NetworkManager on the system bus", busctl("--system", "status", "org.freedesktop.NetworkManager"))
    }

    /**
     * ⚠ 0 (*unknown*) passes: it is an answer, and a host with no connection up may give it. What
     * this pins is that the property is there, is a number, and is one of the five.
     */
    @Test
    fun networkManagerSaysWhetherTheConnectionIsMetered() {
        assumeNetworkManager()

        val metered = assertNotNull(LinuxMachineDBus.readMetered(), "NetworkManager's Metered did not answer")
        assertTrue(metered in NM_METERED_UNKNOWN..NM_METERED_GUESS_NO, "NetworkManager answered $metered, which NMMetered does not name")
    }

    /** The sync scheduler asks for as long as Control runs: one connection every few seconds, for days. */
    @Test
    fun manyMeteredReadsLeaveNoThreadAndNoDescriptorBehind() {
        assumeNetworkManager()

        assertNothingIsLeftBehind { assertNotNull(LinuxMachineDBus.readMetered()) }
    }

    /** ⚠ Every one of the three: a UPower that answers two of them still leaves the probe unknown. */
    @Test
    fun uPowerSaysWhetherTheMachineIsOnBattery_andWhetherItIsLow() {
        assumeUPower()

        val power = assertNotNull(LinuxMachineDBus.readPower(), "the system bus could not be reached")
        assertNotNull(power.onBattery, "UPower.OnBattery did not answer")
        assertNotNull(power.batteryPresent, "the display device's IsPresent did not answer")
        assertNotNull(power.warningLevel, "the display device's WarningLevel did not answer")
        assertNotNull(power.batteryLow, "UPower's answers do not say whether the battery is low: $power")
    }

    @Test
    fun gnomeSaysHowLongSinceTheLastInput() {
        assumeIdleMonitor()

        assertNotNull(idleSeconds(LinuxMachineDBus.readIdleMillis()), "Mutter's GetIdletime did not answer")
    }

    /**
     * ⚠⚠ A read opens two connections and an index asks every few seconds for hours. One thread or
     * one descriptor left behind per read would be thousands by morning.
     */
    @Test
    fun manyReadsLeaveNoThreadAndNoDescriptorBehind() {
        assumeUPower()
        assumeIdleMonitor()

        assertNothingIsLeftBehind(::readBoth)
    }

    private fun assertNothingIsLeftBehind(read: () -> Unit) {
        repeat(WARM_UP_READS) { read() }
        val threadsBefore = Thread.getAllStackTraces().size
        val descriptorsBefore = openDescriptors()

        repeat(SOAK_READS) { read() }

        val threads = Thread.getAllStackTraces().size - threadsBefore
        val descriptors = openDescriptors() - descriptorsBefore
        assertTrue(threads <= LEFT_BEHIND_SLACK, "$threads threads left behind by $SOAK_READS reads")
        assertTrue(descriptors <= LEFT_BEHIND_SLACK, "$descriptors descriptors left behind by $SOAK_READS reads")
    }

    private fun readBoth() {
        assertNotNull(LinuxMachineDBus.readPower())
        assertNotNull(LinuxMachineDBus.readIdleMillis())
    }

    private fun openDescriptors(): Int = File("/proc/self/fd").list()?.size ?: 0

    /** Whether `busctl` exits 0: the name has an owner on that bus. False where there is no busctl. */
    private fun busctl(vararg args: String): Boolean = runCatching {
        val process = ProcessBuilder("busctl", *args).redirectErrorStream(true).start()
        process.inputStream.readAllBytes()
        process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0
    }.getOrDefault(false)

    private companion object {
        const val WARM_UP_READS = 5
        const val SOAK_READS = 200

        /**
         * What may still be winding down from the last read or two when the count is taken. ⚠ Not a
         * share of the reads: one thread left per five reads would be thousands by morning.
         */
        const val LEFT_BEHIND_SLACK = 8
    }
}
