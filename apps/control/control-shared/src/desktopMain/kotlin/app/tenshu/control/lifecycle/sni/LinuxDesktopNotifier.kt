package app.tenshu.control.lifecycle.sni

import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.exceptions.DBusExecutionException
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant

/**
 * Control's notifications on Linux, over `org.freedesktop.Notifications` on the session bus
 * (`photos-feature-onboarding.md` §25). Control is its own tray here, so it posts them itself: no
 * agent holds a permission it lacks.
 *
 * - **One per key:** a post with a [post] key seen before replaces that notification
 *   (`replaces_id`), as the macOS and Windows notices replace by id.
 * - **A click raises Control:** the default action's `ActionInvoked` signal, for a notification this
 *   process posted, calls [onOpen] once (GNOME repeats the signal for one click).
 * - ⚠ Never throws: a session with no bus or no notification server (a bare window manager) shows
 *   nothing, and the next post tries the bus again.
 *
 * ⚠ Like the tray item, the session bus is open to every process of this user: another one can send
 * an `ActionInvoked` for an id it guessed and so raise Control's window. That is all a click does.
 */
class LinuxDesktopNotifier internal constructor(
    private val onOpen: () -> Unit,
    private val connect: (onLost: () -> Unit) -> DBusConnection,
) : AutoCloseable {

    /** On the session bus of this login. */
    constructor(onOpen: () -> Unit) : this(onOpen, ::sessionBus)

    private val lock = Any()
    private var connection: DBusConnection? = null
    private val idsByKey = HashMap<String, UInt32>()
    private val ours = HashSet<Long>()
    private var closed = false

    /** Post (or replace) the notification for [key]; false when it could not be. Blocking: off the UI thread. */
    fun post(key: String, title: String, body: String): Boolean {
        var used: DBusConnection? = null
        return runCatching {
            val bus = bus() ?: return false
            used = bus
            val replaces = synchronized(lock) { idsByKey[key] } ?: UInt32(0)
            val server = bus.getRemoteObject(
                FreedesktopNotificationsInterface.BUS_NAME,
                FreedesktopNotificationsInterface.PATH,
                FreedesktopNotificationsInterface::class.java,
            )
            val id = server.Notify(
                APP_NAME,
                replaces,
                APP_ICON,
                title,
                body,
                listOf(DEFAULT_ACTION, OPEN_LABEL),
                mapOf<String, Variant<*>>("desktop-entry" to Variant(DESKTOP_ENTRY)),
                -1,
            )
            synchronized(lock) {
                idsByKey[key] = id
                ours += id.toLong()
            }
        }.onFailure {
            println("Linux notification not posted (${it::class.simpleName}: ${it.message})")
            // ⚠ A remote error (no notification server, a refused call) leaves the bus fine; anything else
            // may be a connection that died without its callback, which would fail every later post.
            if (it !is DBusExecutionException) used?.let(::lost)
        }.isSuccess
    }

    private fun bus(): DBusConnection? {
        synchronized(lock) {
            if (closed) return null
            connection?.let { return it }
        }
        // ⚠ The callback names its own connection: a late one from a connection already replaced or
        // closed must not drop the current one.
        var opened: DBusConnection? = null
        val bus = connect { opened?.let(::lost) }
        opened = bus
        // A handler that cannot be added would leave a connection nobody holds: close it, and post fails.
        runCatching { bus.addSigHandler(FreedesktopNotificationsInterface.ActionInvoked::class.java) { signal ->
            // ⚠ GNOME sends one click's `ActionInvoked` several times (four in the VM: twice from the shell,
            // twice more from a second bus client), so an id raises Control once; a later post re-arms it.
            if (signal.actionKey != DEFAULT_ACTION) return@addSigHandler
            val mine = synchronized(lock) { ours.remove(signal.id.toLong()) }
            if (mine) runCatching(onOpen)
        } }.onFailure { runCatching { bus.close() }; throw it }
        val keep = synchronized(lock) {
            if (closed || connection != null) false else true.also { connection = bus }
        }
        if (!keep) {
            runCatching { bus.close() }
            return synchronized(lock) { connection }
        }
        return bus
    }

    /**
     * A lost connection is closed and opened again at the next post; the ids it gave stay valid with
     * the server. Only the connection that is current is dropped.
     */
    private fun lost(bus: DBusConnection) {
        val wasCurrent = synchronized(lock) { (connection === bus).also { if (it) connection = null } }
        if (wasCurrent) runCatching { bus.close() }
    }

    override fun close() {
        val bus = synchronized(lock) {
            closed = true
            connection.also { connection = null }
        }
        runCatching { bus?.close() }
    }

    private companion object {
        const val APP_NAME = "Tenshu Control"
        const val APP_ICON = "app.tenshu.control"
        const val DESKTOP_ENTRY = "app.tenshu.control"
        const val DEFAULT_ACTION = "default"
        const val OPEN_LABEL = "Open Control"
    }
}
