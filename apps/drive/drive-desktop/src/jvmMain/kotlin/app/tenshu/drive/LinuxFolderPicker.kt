@file:Suppress("FunctionName") // D-Bus member names are the method names of the proxy interfaces below.

package app.tenshu.drive

import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.interfaces.DBus
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.interfaces.Properties
import org.freedesktop.dbus.messages.DBusSignal
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import java.io.File
import java.net.URI
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * The desktop's own folder dialog on Linux, through the XDG Desktop Portal (`FileChooser.OpenFile` with
 * `directory: true`): GNOME's or KDE's chooser, whichever the session runs.
 *
 * ⚠⚠ AWT's `FileDialog` cannot do this: its `apple.awt.fileDialogForDirectories` switch is macOS-only, so
 * on Linux it opens GTK's chooser in FILE mode, where Open on a folder only goes into it and a folder can
 * never be returned. That is why *Folder upload* could not upload anything on Linux.
 *
 * ⚠ The `directory` option arrived in FileChooser version 3; an older portal ignores it and hands back a
 * file, which is the same defect. Below version 3 this answers [Outcome.Unavailable], and the caller falls
 * back to Swing's directory chooser, as it does when there is no session bus or no portal at all.
 *
 * ⚠ [pickFolder] blocks until the dialog closes: never call it on the AWT event thread, and call it
 * interruptibly — an interrupt takes the dialog down. The dialog has no parent window, so it is not modal
 * to Drive's: the caller keeps a second one from opening.
 */
object LinuxFolderPicker {

    sealed interface Outcome {
        data class Picked(val path: String) : Outcome
        data object Cancelled : Outcome

        /** No session bus, no portal, or one too old to pick folders. Nothing was shown. */
        data object Unavailable : Outcome

        /** The portal's dialog was shown and then failed. Its dialog is down again. */
        data object Failed : Outcome
    }

    internal const val PORTAL_BUS_NAME = "org.freedesktop.portal.Desktop"
    internal const val PORTAL_OBJECT_PATH = "/org/freedesktop/portal/desktop"
    internal const val FILE_CHOOSER_INTERFACE = "org.freedesktop.portal.FileChooser"

    /** The first FileChooser version that honours `directory`. */
    internal const val MIN_DIRECTORY_VERSION = 3

    /** How long an open dialog is waited for before the pick counts as failed. */
    private const val ANSWER_TIMEOUT_MINUTES = 60L

    fun pickFolder(title: String, environment: (String) -> String? = System::getenv): Outcome {
        val address = sessionBusAddress(environment) ?: return Outcome.Unavailable
        val bus = runCatching { DBusConnectionBuilder.forAddress(address).withShared(false).build() }
            .getOrElse { return Outcome.Unavailable }
        return bus.use { connection ->
            // ⚠ Until OpenFile has returned, nothing is on screen: every failure up to there is Unavailable,
            // so the caller may show its own chooser without putting a second dialog over the first.
            val portalOwner = runCatching {
                val daemon = connection.getRemoteObject("org.freedesktop.DBus", "/org/freedesktop/DBus", DBus::class.java)
                if (!daemon.NameHasOwner(PORTAL_BUS_NAME) && PORTAL_BUS_NAME !in daemon.ListActivatableNames()) {
                    return@use Outcome.Unavailable
                }
                val properties = connection.getRemoteObject(PORTAL_BUS_NAME, PORTAL_OBJECT_PATH, Properties::class.java)
                // Reading the version also starts an activatable portal, so it has an owner below.
                val version = (properties.Get<Any>(FILE_CHOOSER_INTERFACE, "version") as Number).toInt()
                if (version < MIN_DIRECTORY_VERSION) return@use Outcome.Unavailable
                daemon.GetNameOwner(PORTAL_BUS_NAME)
            }.getOrElse { return@use Outcome.Unavailable }

            // ⚠ Subscribed BEFORE the call: the answer may arrive before OpenFile returns its handle. Only the
            // portal's own answers count; anyone on the bus can send a signal.
            val answers = ConcurrentHashMap<String, CompletableFuture<PortalRequest.Response>>()
            fun answerFor(path: String) = answers.computeIfAbsent(path) { CompletableFuture() }
            val subscription = runCatching {
                connection.addSigHandler(PortalRequest.Response::class.java) {
                    if (it.source == portalOwner) answerFor(it.path).complete(it)
                }
            }.getOrElse { return@use Outcome.Unavailable }
            subscription.use {
                val token = "tenshu_drive_" + UUID.randomUUID().toString().replace("-", "")
                val handle = runCatching {
                    connection.getRemoteObject(PORTAL_BUS_NAME, PORTAL_OBJECT_PATH, PortalFileChooser::class.java)
                        .OpenFile(
                            "",
                            title,
                            mapOf(
                                "handle_token" to Variant(token),
                                "directory" to Variant(true),
                                "modal" to Variant(true),
                                "multiple" to Variant(false),
                            ),
                        ).path
                }.getOrElse { return@use Outcome.Unavailable }

                // From here the dialog is up: a failure is Failed, never Unavailable.
                try {
                    val answer = answerFor(handle).get(ANSWER_TIMEOUT_MINUTES, TimeUnit.MINUTES)
                    outcomeOf(answer.response.toInt(), answer.results)
                } catch (_: InterruptedException) {
                    // The caller went away (its coroutine was cancelled): take the dialog down with it.
                    closeRequest(connection, handle)
                    Thread.currentThread().interrupt()
                    Outcome.Cancelled
                } catch (_: Exception) {
                    // A timeout, or the bus dropped: take the dialog down so no second one opens over it.
                    closeRequest(connection, handle)
                    Outcome.Failed
                }
            }
        }
    }

    private fun closeRequest(connection: org.freedesktop.dbus.connections.impl.DBusConnection, handle: String) {
        runCatching { connection.getRemoteObject(PORTAL_BUS_NAME, handle, PortalRequest::class.java).Close() }
    }

    /**
     * The portal's answer: 0 is a pick, 1 a cancel, anything else a failure. A pick names its folder as
     * a `file://` URI in `uris`; anything else is a failure, never a guess at a path.
     */
    internal fun outcomeOf(response: Int, results: Map<String, Variant<*>>): Outcome = when (response) {
        0 -> pathOf(results["uris"]?.value)?.let { Outcome.Picked(it) } ?: Outcome.Failed
        1 -> Outcome.Cancelled
        else -> Outcome.Failed
    }

    /** The one local path in a portal's `uris` value (a list or an array of strings). */
    internal fun pathOf(uris: Any?): String? {
        val first = when (uris) {
            is List<*> -> uris.singleOrNull()
            is Array<*> -> uris.singleOrNull()
            else -> null
        } as? String ?: return null
        val uri = runCatching { URI(first) }.getOrNull() ?: return null
        if (!uri.scheme.equals("file", ignoreCase = true)) return null
        return runCatching { File(uri).path }.getOrNull()
    }

    /** The first `unix:path=` session-bus address, else the systemd user bus; null when neither exists. */
    internal fun sessionBusAddress(environment: (String) -> String?): String? {
        environment("DBUS_SESSION_BUS_ADDRESS")?.takeIf { it.isNotBlank() }
            ?.split(';')?.firstOrNull { it.startsWith("unix:") && "path=" in it }
            ?.let { return it }
        val runtime = environment("XDG_RUNTIME_DIR")?.takeIf { it.isNotBlank() } ?: return null
        return File(runtime, "bus").takeIf { it.exists() }?.let { "unix:path=${it.path}" }
    }
}

@DBusInterfaceName("org.freedesktop.portal.FileChooser")
@JvmSuppressWildcards
internal interface PortalFileChooser : DBusInterface {
    fun OpenFile(parentWindow: String, title: String, options: Map<String, Variant<*>>): DBusPath
}

@DBusInterfaceName("org.freedesktop.portal.Request")
@JvmSuppressWildcards
internal interface PortalRequest : DBusInterface {
    /** Takes the request's dialog down. */
    fun Close()

    /** Emitted on the request's own object path when the dialog closes. */
    class Response(path: String, val response: UInt32, val results: Map<String, Variant<*>>) :
        DBusSignal(path, response, results)
}
