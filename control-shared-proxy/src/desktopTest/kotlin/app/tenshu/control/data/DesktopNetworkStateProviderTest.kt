package app.tenshu.control.data

import app.tenshu.windows.WindowsNetworkCost
import org.junit.Assume.assumeFalse
import java.util.concurrent.CountDownLatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Desktop's network status: Windows' cost or NetworkManager's word when the host has one, the
 * unmetered default otherwise. The Windows binding and its cost mapping are pinned by
 * `:windows-helpers`' `WindowsNetworkCostTest`; NetworkManager's values by `LinuxMachineFactsTest`,
 * and the read itself, on a host that has one, by `LinuxMachineDBusTest`.
 */
class DesktopNetworkStateProviderTest {

    private fun provider(
        windows: WindowsNetworkCost.Cost = WindowsNetworkCost.Cost.UNKNOWN,
        linuxMetered: Boolean? = null,
    ) = DesktopNetworkStateProvider(windowsCost = { windows }, linuxMetered = { linuxMetered })

    @Test
    fun meteredIsMetered_unmeteredAndUnknownKeepTheDefault() {
        assertEquals(NetworkStatus.METERED, provider(windows = WindowsNetworkCost.Cost.METERED).current())
        assertEquals(NetworkStatus.UNMETERED, provider(windows = WindowsNetworkCost.Cost.UNMETERED).current())
        assertEquals(NetworkStatus.UNMETERED, provider(windows = WindowsNetworkCost.Cost.UNKNOWN).current())
    }

    /** ⚠ Unknown is the answer of a server, a desktop without NetworkManager and a bus that hangs. */
    @Test
    fun onLinuxMeteredIsMetered_notMeteredAndUnknownKeepTheDefault() {
        assertEquals(NetworkStatus.METERED, provider(linuxMetered = true).current())
        assertEquals(NetworkStatus.UNMETERED, provider(linuxMetered = false).current())
        assertEquals(NetworkStatus.UNMETERED, provider(linuxMetered = null).current())
    }

    /** ⚠ A false NONE would stall sync under every constraint, Wi-Fi-only or not. */
    @Test
    fun noReadingAnswersNone() {
        for (windows in WindowsNetworkCost.Cost.entries) {
            for (linuxMetered in listOf(true, false, null)) {
                assertNotEquals(NetworkStatus.NONE, desktopNetworkStatus(windows, linuxMetered), "$windows, $linuxMetered")
            }
        }
    }

    @Test
    fun theProviderReadsOnEveryCall() {
        var cost = WindowsNetworkCost.Cost.UNMETERED
        var linuxMetered: Boolean? = false
        val provider = DesktopNetworkStateProvider(windowsCost = { cost }, linuxMetered = { linuxMetered })
        assertEquals(NetworkStatus.UNMETERED, provider.current())
        cost = WindowsNetworkCost.Cost.METERED
        assertEquals(NetworkStatus.METERED, provider.current(), "a hotspot joined mid-session must show")
        cost = WindowsNetworkCost.Cost.UNMETERED
        linuxMetered = true
        assertEquals(NetworkStatus.METERED, provider.current(), "a hotspot joined mid-session must show on Linux")
    }

    /** ⚠⚠ The read is chosen by OS: asked on a Mac it would load D-Bus and start a thread for nothing. */
    @Test
    fun networkManagerIsAskedOnLinux_andOnNoOtherOs() {
        assertSame(linuxMeteredRead, linuxMeteredReadFor("Linux"))
        assertNotSame(noLinuxMeteredRead, linuxMeteredRead)
        for (os in listOf("Mac OS X", "Windows 11", "Windows Server 2022", "FreeBSD", "")) {
            assertSame(noLinuxMeteredRead, linuxMeteredReadFor(os), os)
        }
        assertNull(noLinuxMeteredRead())
    }

    /** A bus that refuses, and a host with no bus at all, is a read that answers nothing. */
    @Test
    fun aReadThatFailsOrAnswersNothingIsUnmetered() {
        val refused = BoundedSample<Int>("test-refused") { error("the bus refused") }
        val absent = BoundedSample<Int>("test-absent") { null }
        for (sample in listOf(refused, absent)) {
            val provider = DesktopNetworkStateProvider(
                windowsCost = { WindowsNetworkCost.Cost.UNKNOWN },
                linuxMetered = { linuxConnectionMetered(sample.get()) },
            )
            assertEquals(NetworkStatus.UNMETERED, provider.current())
        }
    }

    /**
     * ⚠⚠ The sync scheduler asks on its own coroutine: a bus that accepted the connection and never
     * answers must cost it one bounded wait, and nothing after that.
     */
    @Test
    fun aReadThatNeverReturnsIsUnmetered_andLaterQuestionsDoNotWaitOnIt() {
        val release = CountDownLatch(1)
        val sample = BoundedSample("test-stuck", timeoutMs = 50) {
            release.await()
            NM_METERED_YES
        }
        val provider = DesktopNetworkStateProvider(
            windowsCost = { WindowsNetworkCost.Cost.UNKNOWN },
            linuxMetered = { linuxConnectionMetered(sample.get()) },
        )
        try {
            assertEquals(NetworkStatus.UNMETERED, provider.current())
            repeat(50) { assertEquals(NetworkStatus.UNMETERED, provider.current()) }
            assertEquals(1, sample.reads, "a later question started a read behind the stuck one")
            assertEquals(1, sample.waits, "a later question waited on the stuck read")
        } finally {
            release.countDown()
        }
    }

    @Test
    fun theProductionProviderNeverReportsNone() {
        // A real `GetNetworkConnectivityHint` on a Windows host, a real NetworkManager read on a
        // Linux host that has one; elsewhere, the default.
        assertNotEquals(NetworkStatus.NONE, DesktopNetworkStateProvider().current())
    }

    /** ⚠ macOS and Windows must not pay for Linux's read: no sampling thread, so no bus either. */
    @Test
    fun offLinuxTheProductionProviderStartsNoSamplingThread() {
        assumeFalse("only off Linux", System.getProperty("os.name").orEmpty().startsWith("Linux", ignoreCase = true))

        DesktopNetworkStateProvider().current()

        val sampling = Thread.getAllStackTraces().keys.map { it.name }.filter { it == "tenshu-sample-linux-metered" }
        assertTrue(sampling.isEmpty(), "the Linux read ran on a host that is not Linux")
    }
}
