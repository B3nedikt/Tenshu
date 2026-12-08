package app.tenshu.control.data

import app.tenshu.control.di.DesktopOsFamily
import app.tenshu.windows.WindowsNetworkCost

/**
 * Desktop network cost for the Path A sync gate and mint-on-view's metered refusal.
 *
 * - **Windows** exposes metering (Settings → *Metered connection*, cellular, a data limit, roaming),
 *   read on every call through `WindowsNetworkCost` — the answer changes when the user joins a
 *   hotspot, and the call is a cheap local query.
 * - **Linux** asks NetworkManager whether the connection in use is metered
 *   ([LinuxMachineDBus.readMetered], `desktop-linux-port.md` §10.2). A Linux with no system bus or
 *   no NetworkManager (a server, a desktop run by another network manager) has no reading.
 * - **macOS**, and a Windows or Linux that cannot answer: assumed wired / unmetered
 *   (`bgproc-scheduling-roles.md` §2), so `WifiOnly` never blocks there.
 *
 * ⚠ Never [NetworkStatus.NONE]: offline is `RelayReachability`'s question, and a false NONE here
 * would stall sync under every constraint.
 *
 * ⚠ The provider holds nothing, so making one per question is free: the Linux reading lives in one
 * sample for the whole process ([linuxMeteredRead]).
 *
 * [windowsCost] and [linuxMetered] are seams for tests; production reads the OS.
 */
class DesktopNetworkStateProvider(
    private val windowsCost: () -> WindowsNetworkCost.Cost = WindowsNetworkCost::current,
    private val linuxMetered: () -> Boolean? = linuxMeteredReadFor(System.getProperty("os.name").orEmpty()),
) : NetworkStateProvider {
    override fun current(): NetworkStatus = desktopNetworkStatus(windowsCost(), linuxMetered())
}

/**
 * Metered only when the host's own reading says so.
 *
 * ⚠ Unknown — [WindowsNetworkCost.Cost.UNKNOWN] on every non-Windows host, a Windows older than
 * 10 2004 or a failed call; a null [linuxMetered] off Linux, without NetworkManager, or when the bus
 * did not answer in time — keeps the unmetered answer desktop has always given: the interface has no
 * "unknown", and refusing sync on every Mac for want of a reading would be the worse default.
 */
internal fun desktopNetworkStatus(windows: WindowsNetworkCost.Cost, linuxMetered: Boolean?): NetworkStatus =
    if (windows == WindowsNetworkCost.Cost.METERED || linuxMetered == true) NetworkStatus.METERED else NetworkStatus.UNMETERED

/** [linuxMeteredRead] on Linux, [noLinuxMeteredRead] on every other host. */
internal fun linuxMeteredReadFor(osName: String): () -> Boolean? =
    if (DesktopOsFamily.of(osName) == DesktopOsFamily.LINUX) linuxMeteredRead else noLinuxMeteredRead

/** The reading off Linux: nothing is asked, so no D-Bus class is loaded and no thread is started. */
internal val noLinuxMeteredRead: () -> Boolean? = { null }

/**
 * Whether NetworkManager calls the connection in use metered; null is unknown.
 *
 * ⚠⚠ The sync scheduler asks on its own coroutine, several times a tick and every 1.5 s while a
 * stream is open, and mint-on-view asks inside an operation. So the bus is read through one
 * [BoundedSample] for the process: an answer is kept for 3 s, a caller waits at most 2 s, and
 * while a read is stuck every later question answers unknown at once. ⚠ A hotspot joined is
 * therefore noticed up to 3 s late.
 */
internal val linuxMeteredRead: () -> Boolean? = { linuxConnectionMetered(linuxMeteredSample.get()) }

/** Lazy, so no host but Linux constructs the sample, and Linux not before the first question. */
private val linuxMeteredSample: BoundedSample<Int> by lazy {
    BoundedSample("linux-metered") { LinuxMachineDBus.readMetered() }
}
