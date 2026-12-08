package app.tenshu.control.lifecycle.sni

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.freedesktop.dbus.connections.IDisconnectCallback
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.exceptions.DBusExecutionException
import org.freedesktop.dbus.interfaces.Properties
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import org.junit.Assume.assumeTrue

/**
 * [LinuxStatusNotifierTray] against a real bus: a private `dbus-daemon` started for the test, with a
 * stand-in for the StatusNotifierWatcher that a desktop shell provides.
 *
 * ⚠ What this cannot show is how a shell *draws* the item; that is measured by hand
 * (`docs/proposals/desktop-linux-port.md` §8.1).
 */
class LinuxStatusNotifierTrayTest {

    private var daemon: Process? = null
    private var busDirectory: File? = null
    private val connections = mutableListOf<DBusConnection>()
    private val trays = mutableListOf<LinuxStatusNotifierTray>()

    @AfterTest
    fun tearDown() {
        trays.forEach { it.close() }
        connections.forEach { runCatching { it.close() } }
        daemon?.destroyForcibly()
        busDirectory?.deleteRecursively()
    }

    /** No session bus at all (a headless run, a container): no tray, and nothing thrown. */
    @Test
    fun withoutASessionBusTheTrayStaysUnhostedAndNothingThrows() {
        val tray = LinuxStatusNotifierTray({}, {}, {}, { null }) { _ -> error("no session bus") }

        tray.start(paused = false)
        tray.setPaused(true)
        tray.close()

        assertFalse(tray.hosted.value)
        assertFalse(StatusNotifierHost.present { error("no session bus") })
    }

    /** A bus with no watcher on it is vanilla GNOME: the item is published but nobody shows it. */
    @Test
    fun aBusWithoutAWatcherLeavesTheTrayUnhosted() {
        val address = privateBus()

        assertFalse(StatusNotifierHost.present { connect(address) })
        val tray = tray(address)
        tray.start(paused = false)

        assertFalse(tray.hosted.value)
    }

    @Test
    fun theItemRegistersWithTheWatcherAndServesItsPropertiesAndMenu() {
        val address = privateBus()
        val watcher = Watcher(connect(address))
        assertTrue(StatusNotifierHost.present { connect(address) })
        val tray = tray(address)

        tray.start(paused = false)

        assertTrue(tray.hosted.value)
        val item = watcher.registered.single()
        assertEquals("/StatusNotifierItem", item.path)
        assertTrue(item.sender != watcher.bus.uniqueName, "the item is a second peer on the bus, not the watcher itself")

        val properties = watcher.bus.getRemoteObject(item.sender, item.path, Properties::class.java)
            .GetAll("org.kde.StatusNotifierItem")
        assertEquals("Tenshu Control", properties.getValue("Title").value)
        assertEquals("", properties.getValue("IconName").value, "the icon travels as pixels")
        assertEquals("a(iiay)", properties.getValue("IconPixmap").sig)
        assertEquals("i", properties.getValue("WindowId").sig, "the specification types WindowId as INT32")
        assertEquals(ControlTrayModel.ICON_SIZES.size, (properties.getValue("IconPixmap").value as List<*>).size)

        val menu = watcher.bus.getRemoteObject(item.sender, "/MenuBar", DBusMenuInterface::class.java)
        val layout = menu.GetLayout(0, -1, emptyList()).second
        assertEquals(4, layout.children.size)
        val labels = menu.GetGroupProperties(emptyList(), emptyList()).map { it.properties["label"]?.value }
        assertEquals(listOf("Open Control", "Pause sync", null, "Quit Tenshu Control"), labels)
    }

    /** ⚠ On Ubuntu a single click only opens the menu, so each action must be reachable as a menu click. */
    @Test
    fun menuClicksAndActivateReachTheirActions() {
        val address = privateBus()
        val watcher = Watcher(connect(address))
        val opened = AtomicInteger()
        val toggled = AtomicInteger()
        val quit = AtomicInteger()
        val tray = LinuxStatusNotifierTray(
            { opened.incrementAndGet() }, { toggled.incrementAndGet() }, { quit.incrementAndGet() }, { null },
        ) { _ -> connect(address) }.also { trays += it }
        tray.start(paused = false)
        val sender = watcher.registered.single().sender
        val menu = watcher.bus.getRemoteObject(sender, "/MenuBar", DBusMenuInterface::class.java)
        val item = watcher.bus.getRemoteObject(sender, "/StatusNotifierItem", StatusNotifierItemInterface::class.java)

        menu.Event(ControlTrayModel.OPEN, "clicked", Variant(0), UInt32(0))
        menu.Event(ControlTrayModel.TOGGLE_PAUSE, "clicked", Variant(0), UInt32(0))
        menu.Event(ControlTrayModel.QUIT, "clicked", Variant(0), UInt32(0))
        // Opening or hovering the menu is not a click.
        menu.Event(ControlTrayModel.QUIT, "hovered", Variant(0), UInt32(0))
        menu.Event(0, "opened", Variant(0), UInt32(0))
        item.Activate(0, 0)

        assertEquals(2, opened.get(), "the Open row, and Activate")
        assertEquals(1, toggled.get())
        assertEquals(1, quit.get())
    }

    @Test
    fun pausingRewritesThePauseRowTheTitleAndTheRevision() {
        val address = privateBus()
        val watcher = Watcher(connect(address))
        val tray = tray(address)
        tray.start(paused = false)
        val sender = watcher.registered.single().sender
        val menu = watcher.bus.getRemoteObject(sender, "/MenuBar", DBusMenuInterface::class.java)
        val before = menu.GetLayout(0, -1, emptyList()).first.toLong()
        val updates = CopyOnWriteArrayList<Long>()
        watcher.bus.addSigHandler(DBusMenuInterface.LayoutUpdated::class.java) { updates += it.revision.toLong() }

        tray.setPaused(true)

        val after = menu.GetLayout(0, -1, emptyList())
        assertTrue(after.first.toLong() > before, "a host only re-reads a layout whose revision moved")
        assertEquals("Resume sync", menu.GetProperty(ControlTrayModel.TOGGLE_PAUSE, "label").value)
        val title = watcher.bus.getRemoteObject(sender, "/StatusNotifierItem", Properties::class.java)
            .Get<String>("org.kde.StatusNotifierItem", "Title")
        assertEquals("Tenshu Control (sync paused)", title)
        awaitTrue("the host is told the layout changed") { updates.isNotEmpty() }
    }

    /**
     * The state line and the recent events reach the host as menu rows: the information rows are
     * disabled, an event row opens Control, and the host is told to read the menu again.
     */
    @Test
    fun theStatusReachesTheMenuAndAnEventRowOpensControl() {
        val address = privateBus()
        val watcher = Watcher(connect(address))
        val opened = AtomicInteger()
        val tray = LinuxStatusNotifierTray({ opened.incrementAndGet() }, {}, {}, { null }) { _ -> connect(address) }.also { trays += it }
        tray.start(paused = false)
        val sender = watcher.registered.single().sender
        val menu = watcher.bus.getRemoteObject(sender, "/MenuBar", DBusMenuInterface::class.java)
        val before = menu.GetLayout(0, -1, emptyList()).first.toLong()
        val updates = CopyOnWriteArrayList<Long>()
        watcher.bus.addSigHandler(DBusMenuInterface.LayoutUpdated::class.java) { updates += it.revision.toLong() }

        tray.setStatus(TrayStatus(state = "SYNCING", recent = listOf("Added holiday.jpg")))

        val rows = menu.GetGroupProperties(emptyList(), emptyList())
        assertEquals("Syncing…", rows.first().properties.getValue("label").value)
        assertEquals(false, rows.first().properties.getValue("enabled").value, "the state line is not an action")
        val event = rows.single { it.properties["label"]?.value == "Added holiday.jpg" }
        assertEquals(null, event.properties["enabled"], "an event row is clickable")
        assertTrue(menu.GetLayout(0, -1, emptyList()).first.toLong() > before)
        awaitTrue("the host is told the layout changed") { updates.isNotEmpty() }

        menu.Event(event.id, "clicked", Variant(0), UInt32(0))
        menu.Event(ControlTrayModel.STATUS, "clicked", Variant(0), UInt32(0))

        assertEquals(1, opened.get(), "the event row opens Control; the state line does nothing")
    }

    /**
     * ⚠⚠ The host can leave while Control runs (the extension disabled, the shell restarted). The
     * tray must say so, or a window hidden to it is stranded, and it must come back when the host does.
     */
    @Test
    fun aWatcherThatLeavesUnhostsTheTrayAndOneThatReturnsIsRegisteredWithAgain() {
        val address = privateBus()
        val watcher = Watcher(connect(address))
        val tray = tray(address)
        tray.start(paused = false)
        assertTrue(tray.hosted.value)

        watcher.bus.releaseBusName(StatusNotifierHost.WATCHER)
        awaitTrue("the tray notices its host left") { !tray.hosted.value }

        watcher.bus.requestBusName(StatusNotifierHost.WATCHER)
        awaitTrue("the tray registers with the returned host") { tray.hosted.value && watcher.registered.size == 2 }
    }

    /**
     * ⚠⚠ A watcher is not a host. KDE's watcher is a daemon and its host is the panel: with the
     * panel's tray removed, or the daemon started by a KDE program under another desktop, the
     * registration succeeds and nothing draws the item. A window hidden to that has no way back.
     */
    @Test
    fun aWatcherWithNoHostTakesTheItemButDoesNotHostIt() {
        val address = privateBus()
        val watcher = Watcher(connect(address), hostRegistered = false)
        val tray = tray(address)

        tray.start(paused = false)

        assertEquals(1, watcher.registered.size, "the watcher took the registration")
        assertFalse(tray.hosted.value, "an item nothing draws was reported as hosted")
        // ⚠ Still worth publishing a tray for: the host may be a moment behind its watcher (KDE at login).
        assertTrue(StatusNotifierHost.present { connect(address) })
    }

    /**
     * ⚠⚠ The watcher's return is answered with one registration. When that one fails, the item must
     * not stay unhosted until the watcher next changes hands: it is asked again.
     */
    @Test
    fun anUnhostedItemRegistersAgainWhenAsked_andOnlyWhileAWatcherIsThere() {
        val address = privateBus()
        val watcher = Watcher(connect(address), hostRegistered = false)
        val tray = tray(address)
        tray.start(paused = false)
        assertFalse(tray.hosted.value)

        watcher.hostRegistered = true // no signal: the host is there, and nothing told the item
        tray.registerIfUnhosted()
        assertTrue(tray.hosted.value)
        val registrations = watcher.registered.size

        tray.registerIfUnhosted()
        assertEquals(registrations, watcher.registered.size, "a hosted item registered again")

        watcher.bus.releaseBusName(StatusNotifierHost.WATCHER)
        awaitTrue("the tray notices its host left") { !tray.hosted.value }
        tray.registerIfUnhosted()
        assertFalse(tray.hosted.value)
        assertEquals(registrations, watcher.registered.size, "a registration was sent with no watcher to take it")
    }

    /** No GNOME shell on the bus: there is no screen shield to wait out, and asking starts nothing. */
    @Test
    fun withoutAGnomeShellThereIsNoScreenShield() {
        val address = privateBus()
        Watcher(connect(address))
        val tray = tray(address)
        tray.start(paused = false)

        assertEquals(false, tray.screenShieldUp())
    }

    /** The shield as GNOME reports it, up and down. */
    @Test
    fun theScreenShieldIsReadFromTheShell() {
        val address = privateBus()
        Watcher(connect(address))
        val shell = ScreenSaver(connect(address))
        val tray = tray(address)
        tray.start(paused = false)

        shell.active = true
        assertEquals(true, tray.screenShieldUp())
        shell.active = false
        assertEquals(false, tray.screenShieldUp())
    }

    /** The host can come after the watcher, and go again while the watcher stays. */
    @Test
    fun aHostThatArrivesLaterHostsTheItem_andOneThatLeavesUnhostsIt() {
        val address = privateBus()
        val watcher = Watcher(connect(address), hostRegistered = false)
        val tray = tray(address)
        tray.start(paused = false)
        assertFalse(tray.hosted.value)

        watcher.host(registered = true)
        awaitTrue("the tray is hosted once a host has registered") { tray.hosted.value }

        watcher.host(registered = false)
        awaitTrue("the tray notices its host left the watcher") { !tray.hosted.value }
    }

    /**
     * ⚠⚠ The registration reply and the watcher's departure can cross. A reply that arrives after the
     * host has gone must not leave the tray saying it is hosted, or close-to-tray strands the window.
     */
    @Test
    fun aWatcherThatLeavesWhileRegisteringDoesNotLeaveTheTrayHosted() {
        val address = privateBus()
        val watcher = Watcher(connect(address), leaveWhileRegistering = true)
        val tray = tray(address)

        tray.start(paused = false)

        assertEquals(1, watcher.registered.size, "the registration call was answered")
        // `start` returns only after the reply was applied or dropped, so nothing can turn this true
        // later; the departure signal may still be on its way to turn it false.
        awaitTrue("the tray does not stay hosted by a watcher that left") { !tray.hosted.value }
    }

    /** The session bus itself going away is also a host that left. */
    @Test
    fun aBusThatDiesUnhostsTheTray() {
        val address = privateBus()
        Watcher(connect(address))
        val tray = tray(address)
        tray.start(paused = false)
        assertTrue(tray.hosted.value)

        daemon?.destroyForcibly()?.waitFor()

        awaitTrue("the tray notices its bus is gone") { !tray.hosted.value }
    }

    /** A quit during startup: a tray closed before it started must not open a connection it never closes. */
    @Test
    fun aTrayClosedBeforeItStartsNeverConnects() {
        var connects = 0
        val tray = LinuxStatusNotifierTray({}, {}, {}, { null }) { _ -> connects += 1; error("must not be reached") }

        tray.close()
        tray.start(paused = false)

        assertEquals(0, connects)
        assertFalse(tray.hosted.value)
    }

    private fun tray(address: String) =
        LinuxStatusNotifierTray({}, {}, {}, { null }) { onLost -> connect(address, onLost) }.also { trays += it }

    /** ⚠ Unshared: dbus-java otherwise returns one connection per address, and the tray would be its own watcher. */
    private fun connect(address: String, onLost: () -> Unit = {}): DBusConnection =
        DBusConnectionBuilder.forAddress(address)
            .withShared(false)
            .withDisconnectCallback(object : IDisconnectCallback {
                override fun disconnectOnError(ex: IOException?) = onLost()

                override fun exceptionOnTerminate(ex: IOException?) = onLost()
            })
            .build()
            .also { connections += it }

    /** A session bus of this test's own, so nothing reaches the developer's desktop. */
    private fun privateBus(): String {
        assumeTrue(
            "needs Linux with dbus-daemon: a private session bus",
            System.getProperty("os.name").orEmpty().startsWith("Linux", ignoreCase = true) && DBUS_DAEMON.canExecute(),
        )
        // ⚠ An explicit path: the transport cannot reach an abstract socket, which is what some
        // distributions' session configuration would otherwise hand out.
        val socket = File(Files.createTempDirectory("tenshu-bus").toFile().also { busDirectory = it }, "bus")
        val process = ProcessBuilder(DBUS_DAEMON.path, "--session", "--nofork", "--print-address", "--address=unix:path=${socket.path}")
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        daemon = process
        return process.inputStream.bufferedReader().readLine()
    }

    private fun awaitTrue(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000
        while (!condition()) {
            // wall-clock: the signal comes from a separate dbus-daemon process, which no virtual clock reaches
            assertTrue(System.nanoTime() < deadline, "timed out waiting: $what")
            // wall-clock: polling that same out-of-process delivery
            Thread.sleep(20)
        }
    }

    /**
     * What a shell's StatusNotifierWatcher does for an item: own the name, take registrations, and
     * say whether a host (the part that draws items) is registered with it.
     */
    private class Watcher(
        val bus: DBusConnection,
        private val leaveWhileRegistering: Boolean = false,
        @Volatile var hostRegistered: Boolean = true,
    ) : StatusNotifierWatcherInterface, Properties {
        data class Registered(val sender: String, val path: String)

        val registered = CopyOnWriteArrayList<Registered>()

        /** A host arrives or leaves, the way a shell's panel does after its watcher is up. */
        fun host(registered: Boolean) {
            hostRegistered = registered
            bus.sendMessage(
                if (registered) {
                    StatusNotifierWatcherInterface.StatusNotifierHostRegistered(objectPath)
                } else {
                    StatusNotifierWatcherInterface.StatusNotifierHostUnregistered(objectPath)
                },
            )
        }

        @Suppress("UNCHECKED_CAST")
        override fun <A : Any?> Get(interfaceName: String?, propertyName: String?): A =
            (GetAll(interfaceName)[propertyName] ?: throw DBusExecutionException("No property $propertyName")) as A

        override fun <A : Any?> Set(interfaceName: String?, propertyName: String?, value: A) =
            throw DBusExecutionException("Read-only")

        override fun GetAll(interfaceName: String?): MutableMap<String, Variant<*>> =
            mutableMapOf(StatusNotifierWatcherInterface.HOST_REGISTERED_PROPERTY to Variant(hostRegistered))

        init {
            bus.exportObject(objectPath, this)
            bus.requestBusName(StatusNotifierHost.WATCHER)
        }

        override fun getObjectPath(): String = "/StatusNotifierWatcher"

        override fun RegisterStatusNotifierItem(service: String) {
            registered += Registered(sender = DBusConnection.getCallInfo().source, path = service)
            if (leaveWhileRegistering) {
                bus.releaseBusName(StatusNotifierHost.WATCHER)
                // The reply and the departure signal travel on the item's one connection, and nothing
                // else orders how it handles them.
                // wall-clock: holds the reply back so the item handles the departure signal first
                Thread.sleep(200)
            }
        }
    }

    /** GNOME Shell's screen shield, as far as the tray asks about it. */
    private class ScreenSaver(bus: DBusConnection) : GnomeScreenSaverInterface {
        @Volatile var active = false

        init {
            bus.exportObject(objectPath, this)
            bus.requestBusName("org.gnome.ScreenSaver")
        }

        override fun getObjectPath(): String = "/org/gnome/ScreenSaver"

        override fun GetActive(): Boolean = active
    }

    private companion object {
        val DBUS_DAEMON = File("/usr/bin/dbus-daemon")
    }
}
