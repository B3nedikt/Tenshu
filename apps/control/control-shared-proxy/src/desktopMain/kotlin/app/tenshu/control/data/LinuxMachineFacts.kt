@file:Suppress("FunctionName") // D-Bus member names are part of the wire contract.

package app.tenshu.control.data

import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.interfaces.Properties
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.UInt64
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * What UPower says about a Linux machine's power, as it was read: each field is null when that one
 * read failed (`desktop-linux-port.md` §11).
 *
 * @param onBattery `OnBattery`: false on mains, and on a machine with no battery at all.
 * @param batteryPresent `IsPresent` of the display device, the one battery a desktop shows.
 * @param warningLevel `WarningLevel` of the display device.
 */
internal data class LinuxPowerFacts(
    val onBattery: Boolean? = null,
    val batteryPresent: Boolean? = null,
    val warningLevel: Int? = null,
) {
    val onExternalPower: Boolean? get() = onBattery?.not()

    /**
     * Whether UPower has raised its own low-battery warning.
     *
     * ⚠ UPower's level 0 is *unknown*, and so is any level this build has no name for: both answer
     * null, never "not low", unless UPower also says there is no battery to be low. Level 2
     * (*discharging*) is UPower's word for a UPS on battery and is not a low battery.
     */
    val batteryLow: Boolean? get() = when (warningLevel) {
        WARNING_LOW, WARNING_CRITICAL, WARNING_ACTION -> true
        WARNING_NONE, WARNING_DISCHARGING -> false
        else -> if (batteryPresent == false) false else null
    }

    companion object {
        const val WARNING_NONE = 1
        const val WARNING_DISCHARGING = 2
        const val WARNING_LOW = 3
        const val WARNING_CRITICAL = 4
        const val WARNING_ACTION = 5
    }
}

/**
 * Whether NetworkManager's `Metered` says the connection in use is metered; null is unknown.
 *
 * The value is an `NMMetered`, as NetworkManager's D-Bus API reference publishes it (`nm-dbus-types`,
 * since 1.2):
 *
 * | Value | `NMMetered` | Read as |
 * |---|---|---|
 * | 0 | `UNKNOWN` | unknown |
 * | 1 | `YES`, set on the connection by the user | metered |
 * | 2 | `NO`, set on the connection by the user | not metered |
 * | 3 | `GUESS_YES`, NetworkManager's own guess | metered |
 * | 4 | `GUESS_NO`, NetworkManager's own guess | not metered |
 *
 * ⚠ A guess counts. `GUESS_YES` is NetworkManager taking a connection nobody has marked for a metered
 * one (a phone's hotspot, say), which is the case the Wi-Fi-only switch exists for, and
 * NetworkManager's reference tells applications to treat it like `YES`. Any value this build has no
 * name for is unknown, never "not metered".
 */
internal fun linuxConnectionMetered(nmMetered: Int?): Boolean? = when (nmMetered) {
    NM_METERED_YES, NM_METERED_GUESS_YES -> true
    NM_METERED_NO, NM_METERED_GUESS_NO -> false
    else -> null
}

internal const val NM_METERED_UNKNOWN = 0
internal const val NM_METERED_YES = 1
internal const val NM_METERED_NO = 2
internal const val NM_METERED_GUESS_YES = 3
internal const val NM_METERED_GUESS_NO = 4

/** Mutter's idle time in seconds; a negative reading (a value past `Long`) is unknown. */
internal fun idleSeconds(idleMillis: Long?): Double? = idleMillis?.takeIf { it >= 0 }?.let { it / 1000.0 }

/**
 * Reads a Linux desktop's power, idle time and network cost over D-Bus: UPower and NetworkManager
 * on the system bus, Mutter's idle monitor on the session bus.
 *
 * ⚠ **Idle time is GNOME's only.** `org.gnome.Mutter.IdleMonitor` is GNOME Shell's interface, on
 * Wayland and on Xorg. A desktop without it (KDE, a session with no shell) answers null for idle,
 * and unknown is no: nothing is indexed on a schedule there. GNOME's `org.freedesktop.ScreenSaver`
 * refuses `GetSessionIdleTime`, so there is no one call that covers both desktops.
 *
 * ⚠ Each read opens a connection of its own and closes it: nothing is held between reads, so a
 * bus that restarts or a session that ends leaves no dead connection behind. Unshared, so that a
 * read stuck in one connection cannot hold up the key store or the tray. [BoundedSample] keeps the
 * cost down to one read every few seconds, and `LinuxMachineDBusTest` pins that a read leaves no
 * thread and no descriptor behind.
 */
internal object LinuxMachineDBus {

    /** UPower's answers, each null on its own; null altogether when the system bus cannot be reached. */
    fun readPower(): LinuxPowerFacts? = runCatching {
        DBusConnectionBuilder.forSystemBus().withShared(false).build().use { bus ->
            val display = bus.properties(UPOWER, UPOWER_DISPLAY_DEVICE_PATH)
            LinuxPowerFacts(
                onBattery = runCatching { bus.properties(UPOWER, UPOWER_PATH).Get<Boolean>(UPOWER, "OnBattery") }.getOrNull(),
                batteryPresent = runCatching { display.Get<Boolean>(UPOWER_DEVICE, "IsPresent") }.getOrNull(),
                warningLevel = runCatching { display.Get<UInt32>(UPOWER_DEVICE, "WarningLevel").toInt() }.getOrNull(),
            )
        }
    }.getOrNull()

    /**
     * NetworkManager's `Metered`, the `NMMetered` of the device behind the primary connection
     * ([linuxConnectionMetered] reads it). Null where there is no system bus or nothing owns
     * NetworkManager's name: a server, or a desktop run by another network manager.
     */
    fun readMetered(): Int? = runCatching {
        DBusConnectionBuilder.forSystemBus().withShared(false).build().use { bus ->
            bus.properties(NETWORK_MANAGER, NETWORK_MANAGER_PATH).Get<UInt32>(NETWORK_MANAGER, "Metered").toInt()
        }
    }.getOrNull()

    /** Milliseconds since the last input, or null where there is no session bus or no idle monitor. */
    fun readIdleMillis(environment: (String) -> String? = System::getenv): Long? = runCatching {
        val address = SessionBusSecretService.sessionBusAddress(environment) ?: return null
        DBusConnectionBuilder.forAddress(address).withShared(false).build().use { bus ->
            bus.getRemoteObject(MUTTER_IDLE_MONITOR, MUTTER_IDLE_MONITOR_PATH, MutterIdleMonitorApi::class.java)
                .GetIdletime().toLong()
        }
    }.getOrNull()

    private fun DBusConnection.properties(name: String, path: String): Properties =
        getRemoteObject(name, path, Properties::class.java)

    private const val UPOWER = "org.freedesktop.UPower"
    private const val UPOWER_PATH = "/org/freedesktop/UPower"
    private const val UPOWER_DEVICE = "org.freedesktop.UPower.Device"
    private const val UPOWER_DISPLAY_DEVICE_PATH = "/org/freedesktop/UPower/devices/DisplayDevice"
    private const val NETWORK_MANAGER = "org.freedesktop.NetworkManager"
    private const val NETWORK_MANAGER_PATH = "/org/freedesktop/NetworkManager"
    private const val MUTTER_IDLE_MONITOR = "org.gnome.Mutter.IdleMonitor"
    private const val MUTTER_IDLE_MONITOR_PATH = "/org/gnome/Mutter/IdleMonitor/Core"
}

@DBusInterfaceName("org.gnome.Mutter.IdleMonitor")
internal interface MutterIdleMonitorApi : DBusInterface {
    /** Milliseconds since the last input. */
    fun GetIdletime(): UInt64
}

/**
 * [read], made so that its caller always returns within [timeoutMs], and run at most once every
 * [maxAgeMs]. A null from [read], or a throw, is the answer "unknown" and is kept like any other.
 *
 * ⚠⚠ The indexer asks its conditions before every image, under a lock that a session teardown
 * joins. A read that blocks (a bus that accepted the connection and never answers) must not take
 * that caller with it, and one question per image must not be one bus connection per image. So:
 * - an answer read less than [maxAgeMs] ago is returned without reading;
 * - otherwise the read runs on this sample's own daemon thread and the caller waits at most
 *   [timeoutMs]; no answer in time is null (unknown);
 * - a caller arriving while a read is merely in flight waits on that same read;
 * - ⚠ once a read has timed out and is still stuck, every later call answers null at once rather
 *   than queueing behind it; when it does return, its answer is kept from the moment it was read.
 *
 * ⚠ The answer can be [maxAgeMs] old: someone back at the keyboard is noticed that much later.
 */
internal class BoundedSample<T : Any>(
    name: String,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    private val maxAgeMs: Long = DEFAULT_MAX_AGE_MS,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val read: () -> T?,
) {
    private class Stamped<T>(val value: T?, val atMs: Long)

    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "tenshu-sample-$name").apply { isDaemon = true }
    }

    private var inFlight: Future<Stamped<T>>? = null

    /** The in-flight read that has already outlived a caller's bound: stuck until it returns. */
    private var timedOut: Future<Stamped<T>>? = null

    /** The newest answer, stamped when it was read. Written by the read itself, never by a caller. */
    private var last: Stamped<T>? = null

    /** How many reads were started, and how many callers went on to wait for one. For tests. */
    internal var reads = 0
        private set
    internal var waits = 0
        private set

    /** Called by a caller that is about to wait on a read. For tests. */
    internal var beforeWait: () -> Unit = {}

    fun get(): T? {
        val future = synchronized(this) {
            last?.let { if (nowMs() - it.atMs < maxAgeMs) return it.value }
            val previous = inFlight
            when {
                previous == null || previous.isDone -> start()
                previous === timedOut -> return null
                else -> previous
            }.also { waits++ }
        }
        beforeWait()
        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS).value
        } catch (_: TimeoutException) {
            synchronized(this) { if (inFlight === future) timedOut = future }
            null
        } catch (_: ExecutionException) {
            null
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        }
    }

    /** The read in flight or last finished, so a test can wait for a stuck one to end. */
    internal fun currentRead(): Future<*>? = synchronized(this) { inFlight }

    private fun start(): Future<Stamped<T>> {
        reads++
        return executor.submit(
            Callable {
                val value = try {
                    read()
                } catch (_: Exception) {
                    null
                }
                Stamped(value, nowMs()).also { answer -> synchronized(this) { last = answer } }
            },
        ).also { inFlight = it }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 2_000L
        const val DEFAULT_MAX_AGE_MS = 3_000L
    }
}
