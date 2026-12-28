package app.tenshu.control.lifecycle.sni

import app.tenshu.control.data.SessionBusSecretService
import java.awt.image.BufferedImage
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.connections.IDisconnectCallback
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.exceptions.DBusExecutionException
import org.freedesktop.dbus.interfaces.DBus
import org.freedesktop.dbus.interfaces.Properties
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant

/**
 * Control's tray icon on Linux: a StatusNotifierItem with a `com.canonical.dbusmenu` menu, published
 * on the session bus by this process (`docs/proposals/desktop-linux-port.md` §3.4, §8.1).
 *
 * The in-process counterpart of the macOS Swift agent and the Windows tray, with the same three
 * actions under a state line and the newest events ([setStatus]). KDE shows a StatusNotifierItem natively and Ubuntu's GNOME through its AppIndicator
 * extension; vanilla GNOME has no host, and then [hosted] stays false.
 *
 * ⚠ The host decides what a click does. Ubuntu's extension opens the menu on a single left click and
 * calls `Activate` only on a double click, so *Open Control* is in the menu as well as on `Activate`.
 *
 * ⚠⚠ [hosted] can turn false while Control runs: the extension can be disabled, or the shell
 * restarted. A window hidden to the tray is then unreachable, so whoever hides it must watch
 * [hosted] and bring it back. Registration is repeated when a watcher reappears. [hosted] also
 * turns false if the bus connection itself is lost.
 * ⚠⚠ **It also turns false every time GNOME's screen shield comes up** (a blank screen, the lock
 * screen): the shell switches its extensions off there, the AppIndicator extension among them, and
 * the watcher leaves the bus until the shield is down again (measured, `desktop-linux-port.md`
 * §3.4). That is not a host that left, so the window must not be brought back for it:
 * [awaitTrayHostGoneForGood] with [screenShieldUp] tells the two apart.
 *
 * ⚠⚠ **A watcher is not a host.** The watcher keeps the list of items; a host draws them. On KDE
 * they are two processes, and a watcher with no host accepts a registration that nothing shows. So
 * [hosted] also needs the watcher's `IsStatusNotifierHostRegistered`, and follows its two signals.
 *
 * ⚠ Everything on the session bus can be called by any process of the same user, with no peer gate:
 * another program can open the window, flip the pause switch or quit Control through this item.
 * That is no more than the same user can already do with a signal or the settings file, and it is
 * why nothing here returns data or accepts a path.
 *
 * The callbacks run on a D-Bus worker thread.
 */
class LinuxStatusNotifierTray internal constructor(
    private val onOpen: () -> Unit,
    private val onTogglePause: () -> Unit,
    private val onQuit: () -> Unit,
    private val appIcon: (Int) -> BufferedImage?,
    /** Opens the bus connection. Its argument is to be called if that connection is lost. */
    private val connect: (onLost: () -> Unit) -> DBusConnection,
) : AutoCloseable {

    /** On the session bus of this login. [appIcon] returns the app's icon near a pixel size, or null. */
    constructor(
        onOpen: () -> Unit,
        onTogglePause: () -> Unit,
        onQuit: () -> Unit,
        appIcon: (Int) -> BufferedImage? = { null },
    ) : this(onOpen, onTogglePause, onQuit, appIcon, ::sessionBus)

    private val _hosted = MutableStateFlow(false)

    /** A tray host currently shows this item. */
    val hosted: StateFlow<Boolean> = _hosted.asStateFlow()

    /** Guards every field below. Never held across a call on the bus. */
    private val lock = Any()
    private var paused = false
    private var status = TrayStatus()
    private var revision = 1
    private var pixmaps: List<IconPixmap>? = null
    private var connection: DBusConnection? = null
    private var started = false
    private var closed = false

    /**
     * Moves whenever the watcher's owner changes or the connection goes. A registration reply that
     * raced such a change describes a host that is no longer there, and is dropped.
     */
    private var hostEpoch = 0

    /**
     * Connect, publish the item and register it with the watcher, if there is one. Never throws: a
     * session with no bus, or no tray host, leaves [hosted] false. One use only: after [close] a
     * tray does not start again.
     */
    fun start(paused: Boolean) {
        synchronized(lock) {
            if (started || closed) return
            started = true
            this.paused = paused
        }
        runCatching {
            val bus = connect(::hostGone)
            // ⚠ [close] may have run while this was connecting; it could not close what it never saw.
            val keep = synchronized(lock) { if (closed) false else true.also { connection = bus } }
            if (!keep) {
                bus.close()
                return
            }
            bus.exportObject(MENU_PATH, Menu())
            bus.exportObject(ITEM_PATH, Item())
            bus.addSigHandler(DBus.NameOwnerChanged::class.java) { signal ->
                if (signal.name == StatusNotifierHost.WATCHER) {
                    if (signal.newOwner.isNullOrEmpty()) hostGone() else register()
                }
            }
            // A host that comes after the watcher (KDE: the panel after its daemon), or leaves it.
            bus.addSigHandler(StatusNotifierWatcherInterface.StatusNotifierHostRegistered::class.java) { register() }
            bus.addSigHandler(StatusNotifierWatcherInterface.StatusNotifierHostUnregistered::class.java) { register() }
            val names = bus.getRemoteObject(DBUS_NAME, DBUS_PATH, DBus::class.java)
            if (names.NameHasOwner(StatusNotifierHost.WATCHER)) register()
        }.onFailure {
            println("Linux tray not started (${it::class.simpleName}: ${it.message})")
            close()
        }
    }

    /** Redraw the icon, the title and the pause row for the new state. No-op when unchanged. */
    fun setPaused(paused: Boolean) {
        val (bus, changed) = synchronized(lock) {
            if (this.paused == paused) return
            this.paused = paused
            pixmaps = null
            revision += 1
            connection to revision
        }
        bus ?: return
        runCatching {
            bus.sendMessage(StatusNotifierItemInterface.NewIcon(ITEM_PATH))
            bus.sendMessage(StatusNotifierItemInterface.NewTitle(ITEM_PATH))
            bus.sendMessage(StatusNotifierItemInterface.NewToolTip(ITEM_PATH))
            bus.sendMessage(DBusMenuInterface.LayoutUpdated(MENU_PATH, UInt32(changed.toLong()), ROOT))
        }.onFailure { println("Linux tray not updated (${it::class.simpleName}: ${it.message})") }
    }

    /** Rewrite the state line and the recent events above the actions. No-op when unchanged. */
    fun setStatus(status: TrayStatus) {
        val (bus, changed) = synchronized(lock) {
            if (this.status == status) return
            this.status = status
            revision += 1
            connection to revision
        }
        bus ?: return
        runCatching {
            bus.sendMessage(DBusMenuInterface.LayoutUpdated(MENU_PATH, UInt32(changed.toLong()), ROOT))
        }.onFailure { println("Linux tray not updated (${it::class.simpleName}: ${it.message})") }
    }

    /** Take the icon down. The host drops the item when its bus name disappears. */
    override fun close() {
        val bus = synchronized(lock) {
            closed = true
            hostEpoch += 1
            _hosted.value = false
            connection.also { connection = null }
        }
        runCatching { bus?.close() }
    }

    /** The watcher lost its owner, or the bus connection itself went. */
    private fun hostGone() {
        synchronized(lock) {
            hostEpoch += 1
            _hosted.value = false
        }
    }

    /** Runs on the starting thread and on a signal thread, so the call is made outside [lock]. */
    private fun register() {
        val (bus, epoch) = synchronized(lock) {
            hostEpoch += 1
            (connection ?: return) to hostEpoch
        }
        val shown = runCatching {
            bus.getRemoteObject(StatusNotifierHost.WATCHER, WATCHER_PATH, StatusNotifierWatcherInterface::class.java)
                .RegisterStatusNotifierItem(ITEM_PATH)
            // ⚠⚠ Registered with the watcher is not yet drawn by anything: see the class note.
            StatusNotifierHost.hostRegistered(bus)
        }.onFailure { println("Linux tray not registered (${it::class.simpleName}: ${it.message})") }.getOrDefault(false)
        synchronized(lock) { if (hostEpoch == epoch) _hosted.value = shown }
    }

    /**
     * Whether GNOME's screen shield is up: the blank screen or the lock screen, during which the
     * shell has its tray host switched off. False where no GNOME shell is on the bus (asked by name
     * first, so the call starts nothing), so a desktop without it is judged on the host alone, and
     * false with no connection. ⚠ `null` when the shell is there and did not answer: a shell busy
     * behind its lock screen is not a shield that is down. Blocks on the bus.
     */
    fun screenShieldUp(): Boolean? {
        val bus = synchronized(lock) { connection } ?: return false
        return runCatching {
            if (!bus.getRemoteObject(DBUS_NAME, DBUS_PATH, DBus::class.java).NameHasOwner(GNOME_SCREEN_SAVER)) return false
            bus.getRemoteObject(GNOME_SCREEN_SAVER, GNOME_SCREEN_SAVER_PATH, GnomeScreenSaverInterface::class.java).GetActive()
        }.getOrNull()
    }

    /**
     * Registers again when the item is not hosted and a watcher is on the bus. The watcher's return
     * is answered with one registration, and that one can fail (the name is owned a moment before
     * the object answers): without a second try the item would stay unhosted until the next time the
     * watcher changed hands. Quiet when there is no watcher. ⚠ Blocks on the bus.
     */
    fun registerIfUnhosted() {
        val bus = synchronized(lock) { if (_hosted.value) null else connection } ?: return
        val watcherThere = runCatching {
            bus.getRemoteObject(DBUS_NAME, DBUS_PATH, DBus::class.java).NameHasOwner(StatusNotifierHost.WATCHER)
        }.getOrDefault(false)
        if (watcherThere) register()
    }

    private fun activate(row: Int) {
        when {
            row == ControlTrayModel.OPEN || ControlTrayModel.isRecent(row) -> onOpen()
            row == ControlTrayModel.TOGGLE_PAUSE -> onTogglePause()
            row == ControlTrayModel.QUIT -> onQuit()
        }
    }

    /** The menu as it stands now. One read under the lock, so a row list never mixes two states. */
    private fun rows(): List<TrayMenuRow> = synchronized(lock) { ControlTrayModel.rows(paused, status) }

    /**
     * The rows together with the revision they belong to.
     *
     * ⚠⚠ One lock section, never two: a host re-reads the layout only when a `LayoutUpdated` names a
     * revision newer than the one it last fetched. Old rows stamped with the new revision would make
     * it skip that re-read and keep a stale menu until the next change.
     */
    private fun layoutSnapshot(): Pair<List<TrayMenuRow>, Int> =
        synchronized(lock) { ControlTrayModel.rows(paused, status) to revision }

    private fun isPaused(): Boolean = synchronized(lock) { paused }

    /** Rendered once per pause state: a host reads the properties many times. */
    private fun currentPixmaps(): List<IconPixmap> = synchronized(lock) {
        pixmaps ?: ControlTrayModel.ICON_SIZES
            .map { ControlTrayModel.pixmap(ControlTrayModel.icon(it, paused, appIcon)) }
            .also { pixmaps = it }
    }

    private inner class Item : StatusNotifierItemInterface, Properties {
        override fun getObjectPath(): String = ITEM_PATH

        override fun Activate(x: Int, y: Int) = onOpen()

        override fun SecondaryActivate(x: Int, y: Int) = Unit

        override fun ContextMenu(x: Int, y: Int) = Unit

        override fun Scroll(delta: Int, orientation: String?) = Unit

        @Suppress("UNCHECKED_CAST")
        override fun <A : Any?> Get(interfaceName: String?, propertyName: String?): A =
            (all()[propertyName] ?: throw DBusExecutionException("No property $propertyName")) as A

        override fun <A : Any?> Set(interfaceName: String?, propertyName: String?, value: A) =
            throw DBusExecutionException("Read-only")

        override fun GetAll(interfaceName: String?): MutableMap<String, Variant<*>> = all()

        private fun all(): MutableMap<String, Variant<*>> {
            val title = ControlTrayModel.title(isPaused())
            return linkedMapOf(
                "Category" to Variant("ApplicationStatus"),
                "Id" to Variant(ITEM_ID),
                "Title" to Variant(title),
                "Status" to Variant("Active"),
                "WindowId" to Variant(0),
                // Empty on purpose: the icon travels as pixels, so no theme file has to be installed.
                "IconName" to Variant(""),
                "IconPixmap" to Variant(currentPixmaps(), IconPixmap.LIST_SIGNATURE),
                "ToolTip" to Variant(IconPixmap.ToolTip("", emptyList(), title, ""), IconPixmap.ToolTip.SIGNATURE),
                "ItemIsMenu" to Variant(false),
                "Menu" to Variant(DBusPath(MENU_PATH)),
            )
        }
    }

    private inner class Menu : DBusMenuInterface, Properties {
        override fun getObjectPath(): String = MENU_PATH

        override fun GetLayout(
            parentId: Int,
            recursionDepth: Int,
            propertyNames: MutableList<String>?,
        ): DBusMenuInterface.Revisioned<UInt32, DBusMenuInterface.Layout> {
            val (rows, revisionOfRows) = layoutSnapshot()
            val layout = if (parentId == ROOT) {
                DBusMenuInterface.Layout(
                    ROOT,
                    mapOf("children-display" to Variant("submenu")),
                    rows.map { Variant(DBusMenuInterface.Layout(it.id, properties(it), emptyList()), DBusMenuInterface.LAYOUT_SIGNATURE) },
                )
            } else {
                DBusMenuInterface.Layout(parentId, rows.firstOrNull { it.id == parentId }?.let(::properties).orEmpty(), emptyList())
            }
            return DBusMenuInterface.Revisioned(UInt32(revisionOfRows.toLong()), layout)
        }

        override fun GetGroupProperties(
            ids: MutableList<Int>?,
            propertyNames: MutableList<String>?,
        ): MutableList<DBusMenuInterface.ItemProperties> {
            val wanted = ids.orEmpty()
            return rows()
                .filter { wanted.isEmpty() || it.id in wanted }
                .map { DBusMenuInterface.ItemProperties(it.id, properties(it)) }
                .toMutableList()
        }

        override fun GetProperty(id: Int, name: String?): Variant<*> =
            rows().firstOrNull { it.id == id }?.let(::properties)?.get(name)
                ?: throw DBusExecutionException("No property $name on item $id")

        override fun Event(id: Int, eventId: String?, data: Variant<*>?, timestamp: UInt32?) {
            if (eventId == CLICKED) activate(id)
        }

        override fun EventGroup(events: MutableList<DBusMenuInterface.ItemEvent>?): MutableList<Int> {
            events.orEmpty().filter { it.eventId == CLICKED }.forEach { activate(it.id) }
            return mutableListOf()
        }

        override fun AboutToShow(id: Int): Boolean = false

        override fun AboutToShowGroup(
            ids: MutableList<Int>?,
        ): DBusMenuInterface.Revisioned<MutableList<Int>, MutableList<Int>> =
            DBusMenuInterface.Revisioned(mutableListOf(), mutableListOf())

        @Suppress("UNCHECKED_CAST")
        override fun <A : Any?> Get(interfaceName: String?, propertyName: String?): A =
            (all()[propertyName] ?: throw DBusExecutionException("No property $propertyName")) as A

        override fun <A : Any?> Set(interfaceName: String?, propertyName: String?, value: A) =
            throw DBusExecutionException("Read-only")

        override fun GetAll(interfaceName: String?): MutableMap<String, Variant<*>> = all()

        private fun all(): MutableMap<String, Variant<*>> = linkedMapOf(
            "Version" to Variant(UInt32(3)),
            "TextDirection" to Variant("ltr"),
            "Status" to Variant("normal"),
            "IconThemePath" to Variant(ArrayList<String>(), "as"),
        )

        private fun properties(row: TrayMenuRow): Map<String, Variant<*>> = when {
            row.label == null -> mapOf("type" to Variant("separator"))
            // `enabled` defaults to true in dbusmenu, so only an information row says otherwise.
            !row.enabled -> mapOf("label" to Variant(row.label), "enabled" to Variant(false))
            else -> mapOf("label" to Variant(row.label))
        }
    }

    private companion object {
        const val ITEM_PATH = "/StatusNotifierItem"
        const val MENU_PATH = "/MenuBar"
        const val WATCHER_PATH = "/StatusNotifierWatcher"
        const val GNOME_SCREEN_SAVER = "org.gnome.ScreenSaver"
        const val GNOME_SCREEN_SAVER_PATH = "/org/gnome/ScreenSaver"
        const val DBUS_NAME = "org.freedesktop.DBus"
        const val DBUS_PATH = "/org/freedesktop/DBus"
        const val ITEM_ID = "tenshu-control"
        const val CLICKED = "clicked"
        const val ROOT = 0
    }
}

/** Whether this session has anything that draws StatusNotifierItems. */
object StatusNotifierHost {
    const val WATCHER = "org.kde.StatusNotifierWatcher"

    /**
     * A watcher owns its name on the session bus right now. False where there is no session bus at
     * all (a headless run, a test), without throwing.
     *
     * ⚠⚠ This decides only whether a tray is worth publishing, once, at startup. A watcher is not a
     * host: KDE's watcher is up before its panel registers as one, so asking for the host here would
     * leave a Control started at login with no tray for the whole run. Whether anything draws the
     * item is `LinuxStatusNotifierTray.hosted`, which follows the host as it comes and goes.
     *
     * ⚠ Ask the bus, not AWT: `SystemTray.isSupported()` answers true on Ubuntu for the legacy tray,
     * which draws a clipped icon on an opaque square (`desktop-linux-port.md` §8.1).
     */
    fun present(): Boolean = present { sessionBus {} }

    internal fun present(connect: () -> DBusConnection): Boolean =
        runCatching {
            connect().use { bus ->
                bus.getRemoteObject("org.freedesktop.DBus", "/org/freedesktop/DBus", DBus::class.java).NameHasOwner(WATCHER)
            }
        }.getOrElse {
            // Said once at startup, so "no tray" on a desktop that has one is not a mystery.
            println("No tray host looked for (${it::class.simpleName}: ${it.message})")
            false
        }

    /** The watcher's `IsStatusNotifierHostRegistered`. A watcher that does not answer has no host to speak of, and that is said. */
    internal fun hostRegistered(bus: DBusConnection): Boolean = runCatching {
        bus.getRemoteObject(WATCHER, WATCHER_OBJECT, Properties::class.java)
            .Get<Boolean>(WATCHER, StatusNotifierWatcherInterface.HOST_REGISTERED_PROPERTY)
    }.getOrElse {
        println("Linux tray: the watcher did not say whether a host is registered (${it::class.simpleName}: ${it.message})")
        false
    }

    private const val WATCHER_OBJECT = "/StatusNotifierWatcher"
}

/**
 * A connection of this caller's own: dbus-java otherwise hands every caller in the process the same
 * one, and whoever closed it first would take the tray down.
 *
 * ⚠ The address is found the way the key store finds it (`SessionBusSecretService.sessionBusAddress`):
 * the session's variable, else the user bus under `XDG_RUNTIME_DIR`. Two rules would give a session
 * a keyring and no tray, or the reverse. The transport is the JDK's unix-socket channel, which
 * reaches `unix:path=` addresses only.
 */
internal fun sessionBus(onLost: () -> Unit): DBusConnection =
    DBusConnectionBuilder.forAddress(
        SessionBusSecretService.sessionBusAddress(System::getenv) ?: throw IOException("no session bus address in this environment"),
    )
        .withShared(false)
        .withDisconnectCallback(object : IDisconnectCallback {
            override fun disconnectOnError(ex: IOException?) = onLost()

            override fun exceptionOnTerminate(ex: IOException?) = onLost()
        })
        .build()
