package app.tenshu.control.di

import app.tenshu.control.data.LinuxPowerFacts
import org.tenshu.inference.proxy.DesktopIndexingConditions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Which probe Control's desktop graph hands `DesktopIndexingConditions`. ⚠ A Windows or Linux host
 * with no probe reads every fact as unknown, and unknown is "no": scheduled indexing would never run
 * there and nothing would fail. So on a Windows host the real probe must also answer; the Linux
 * reads are pinned against a real desktop by `LinuxMachineDBusTest`.
 */
class DesktopIndexingProbeWiringTest {

    @Test
    fun windowsGetsTheWindowsProbe_everyOtherOsKeepsTheDefault() {
        assertSame(WindowsIndexingProbe, windowsIndexingProbeFor("Windows 11"))
        assertSame(WindowsIndexingProbe, windowsIndexingProbeFor("Windows Server 2022"))
        assertNull(windowsIndexingProbeFor("Mac OS X"))
        assertNull(windowsIndexingProbeFor("Linux"))
    }

    /** ⚠ Linux with no probe is the same silent "never": scheduled indexing would not run and nothing would fail. */
    @Test
    fun linuxGetsTheLinuxProbe_andNoOtherOsDoes() {
        val linux = assertNotNull(linuxIndexingProbeFor("Linux"))
        assertTrue(linux is LinuxIndexingProbe)
        assertSame(linux, linuxIndexingProbeFor("Linux"), "one probe, so one sampling thread, per process")
        assertNull(linuxIndexingProbeFor("Mac OS X"))
        assertNull(linuxIndexingProbeFor("Windows 11"))
    }

    /**
     * ⚠⚠ What the conditions are built over, not only what each selector answers: with the Linux arm
     * dropped from the choice, every selector test would still pass and Linux would never index.
     */
    @Test
    fun theConditionsAreBuiltOverEachOsOwnProbe() {
        assertSame(WindowsIndexingProbe, desktopIndexingProbeFor("Windows 11"))
        assertSame(linuxIndexingProbeFor("Linux"), assertNotNull(desktopIndexingProbeFor("Linux")))
        assertNull(desktopIndexingProbeFor("Mac OS X"), "macOS is the conditions' own default")
        assertNull(desktopIndexingProbeFor("FreeBSD"))
    }

    @Test
    fun theLinuxProbeAnswersFromItsTwoSources_andUnknownWhenTheyHaveNothing() {
        val probe = LinuxIndexingProbe(
            power = { LinuxPowerFacts(onBattery = false, batteryPresent = true, warningLevel = 1) },
            idleMillis = { 600_000 },
        )
        assertEquals(true, probe.onExternalPower())
        assertEquals(false, probe.batteryLow())
        assertEquals(600.0, probe.secondsSinceLastInput())
        assertTrue(DesktopIndexingConditions(probe = probe).allowIndexing())

        val unread = LinuxIndexingProbe(power = { null }, idleMillis = { null })
        assertNull(unread.onExternalPower())
        assertNull(unread.batteryLow())
        assertNull(unread.secondsSinceLastInput())
        assertFalse(DesktopIndexingConditions(probe = unread).allowIndexing())
        assertFalse(DesktopIndexingConditions(probe = unread).allowArrivalIndexing())
        assertTrue(DesktopIndexingConditions(probe = unread).allowManualIndexing(), "a press is still allowed")
    }

    /** ⚠ A desktop that is not GNOME has power but no idle time: it must not index under someone's hands. */
    @Test
    fun withoutIdleTimeNothingIsScheduled_butArrivalsAre() {
        val probe = LinuxIndexingProbe(
            power = { LinuxPowerFacts(onBattery = false, batteryPresent = false, warningLevel = 1) },
            idleMillis = { null },
        )
        assertFalse(DesktopIndexingConditions(probe = probe).allowIndexing())
        assertTrue(DesktopIndexingConditions(probe = probe).allowArrivalIndexing())
    }

    /** ⚠ A laptop on battery, or one UPower calls low, is refused whatever the idle time says. */
    @Test
    fun onBatteryOrLowNothingIsScheduled() {
        val onBattery = LinuxIndexingProbe({ LinuxPowerFacts(onBattery = true, batteryPresent = true, warningLevel = 1) }, { 600_000 })
        assertFalse(DesktopIndexingConditions(probe = onBattery).allowIndexing())
        assertTrue(DesktopIndexingConditions(probe = onBattery).allowArrivalIndexing(), "arrivals ask only about a low battery")

        val low = LinuxIndexingProbe({ LinuxPowerFacts(onBattery = false, batteryPresent = true, warningLevel = 3) }, { 600_000 })
        assertFalse(DesktopIndexingConditions(probe = low).allowIndexing())
        assertFalse(DesktopIndexingConditions(probe = low).allowArrivalIndexing())
        assertFalse(DesktopIndexingConditions(probe = low).allowManualIndexing())
    }

    /**
     * ⚠ This suite runs on the module's JDK-17 toolchain, which has no final FFM: there the probe must
     * *load* and answer unknown (the W2 class-init rule), and only an FFM JDK — the desktop apps'
     * bundled runtime — must answer for real. `WindowsPowerProbeTest` pins the real calls on JDK 25.
     */
    @Test
    fun onAWindowsHostTheProbeLoads_andAnswersWhereverFfmExists() {
        val os = System.getProperty("os.name").orEmpty()
        val probe = windowsIndexingProbeFor(os) ?: return
        if (Runtime.version().feature() >= FINAL_FFM_JDK) {
            assertNotNull(probe.onExternalPower(), "GetSystemPowerStatus did not answer on $os")
            assertNotNull(probe.batteryLow(), "battery state did not answer on $os")
            assertNotNull(probe.secondsSinceLastInput(), "GetLastInputInfo did not answer on $os")
        } else {
            assertNull(probe.onExternalPower())
            assertNull(probe.secondsSinceLastInput())
        }
        // The graph builds the conditions over the same probe without throwing.
        desktopIndexingConditions(os).allowManualIndexing()
    }

    private companion object {
        const val FINAL_FFM_JDK = 22
    }
}
