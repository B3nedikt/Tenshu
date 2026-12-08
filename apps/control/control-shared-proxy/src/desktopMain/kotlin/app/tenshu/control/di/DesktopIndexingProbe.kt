package app.tenshu.control.di

import app.tenshu.control.data.BoundedSample
import app.tenshu.control.data.LinuxMachineDBus
import app.tenshu.control.data.LinuxPowerFacts
import app.tenshu.control.data.idleSeconds
import app.tenshu.windows.WindowsPowerProbe
import org.tenshu.inference.proxy.DesktopIndexingConditions

/**
 * The machine facts [DesktopIndexingConditions] reads, per desktop OS. macOS is the conditions'
 * own default (`MacPowerProbe`), so Windows and Linux are supplied from here. Any other host keeps
 * that default, which answers unknown off macOS and so never schedules an index.
 */
internal fun desktopIndexingConditions(osName: String = System.getProperty("os.name").orEmpty()): DesktopIndexingConditions =
    desktopIndexingProbeFor(osName)?.let { DesktopIndexingConditions(probe = it) } ?: DesktopIndexingConditions()

/** The probe [desktopIndexingConditions] is built over on [osName]; `null` is the conditions' own default. */
internal fun desktopIndexingProbeFor(osName: String): DesktopIndexingConditions.Probe? =
    windowsIndexingProbeFor(osName) ?: linuxIndexingProbeFor(osName)

/** [WindowsIndexingProbe] on Windows, `null` (the conditions' default) everywhere else. */
internal fun windowsIndexingProbeFor(osName: String): DesktopIndexingConditions.Probe? =
    if (osName.startsWith("Windows", ignoreCase = true)) WindowsIndexingProbe else null

/** The process's one [LinuxIndexingProbe] on Linux, `null` everywhere else. */
internal fun linuxIndexingProbeFor(osName: String): DesktopIndexingConditions.Probe? =
    if (DesktopOsFamily.of(osName) == DesktopOsFamily.LINUX) linuxIndexingProbe else null

/** `GetSystemPowerStatus` + `GetLastInputInfo`, via `:windows-helpers`. Null still means unknown. */
internal object WindowsIndexingProbe : DesktopIndexingConditions.Probe {
    override fun onExternalPower() = WindowsPowerProbe.onExternalPower()
    override fun batteryLow() = WindowsPowerProbe.batteryLow()
    override fun secondsSinceLastInput() = WindowsPowerProbe.secondsSinceLastInput()
}

/**
 * UPower through [power] and GNOME's idle monitor through [idleMillis] (`desktop-linux-port.md` §11).
 * Null still means unknown: no answer in time, or a fact the desktop does not offer (idle time off
 * GNOME).
 *
 * ⚠ Two sources, so a slow UPower cannot blank the idle time, and the arrivals bar (battery only)
 * never opens the session bus.
 */
internal class LinuxIndexingProbe(
    private val power: () -> LinuxPowerFacts?,
    private val idleMillis: () -> Long?,
) : DesktopIndexingConditions.Probe {
    override fun onExternalPower() = power()?.onExternalPower
    override fun batteryLow() = power()?.batteryLow
    override fun secondsSinceLastInput() = idleSeconds(idleMillis())
}

/** Lazy, so no host but Linux constructs the samples. */
private val linuxIndexingProbe: LinuxIndexingProbe by lazy {
    LinuxIndexingProbe(
        power = BoundedSample("linux-power") { LinuxMachineDBus.readPower() }::get,
        idleMillis = BoundedSample("linux-idle") { LinuxMachineDBus.readIdleMillis() }::get,
    )
}
