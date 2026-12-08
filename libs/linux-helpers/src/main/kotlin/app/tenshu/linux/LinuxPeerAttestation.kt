package app.tenshu.linux

import java.nio.channels.SocketChannel

/**
 * Which installed apps a socket admits, by the name of their directory under the install root
 * (`/opt/tenshu/<app>`). The Linux twin of macOS `PeerTeamPolicy` and Windows `PeerPublisherPolicy`.
 *
 * There is no publisher half: on Linux the anchor is not a key, it is the root-owned install root
 * compiled into [LinuxInstallLayout]. This only narrows *which* of our installed apps may connect.
 */
fun interface PeerInstallPolicy {
    fun admits(app: String): Boolean
}

/** The outcome of attesting one peer. */
sealed interface LinuxPeerIdentity {

    /**
     * The peer runs the root-installed launcher [launcher] of the app in `<installRoot>/`[app], in this
     * mount namespace, with no injection variable showing and no tracer attached.
     */
    data class Attested(val app: String, val launcher: String, val pin: LinuxPeerPin.Kind) : LinuxPeerIdentity

    /** [reason] is for the log, never for logic. */
    data class Unattested(val reason: String) : LinuxPeerIdentity
}

/**
 * Everything read about a peer, as plain data, so [LinuxPeerDecision] is testable on every host.
 * The nullable fields are `null` when the read failed.
 */
data class LinuxPeerFacts(
    val pid: Int,
    val uid: Int,
    /** The uid this process runs as. */
    val ownUid: Int,
    /** Where `/proc/<pid>/exe` pointed. */
    val exe: String?,
    /** What [LinuxInstallLayout] made of [exe]. */
    val install: LinuxInstallLayout.Result?,
    /** The peer's mount namespace, and this process's own. */
    val mountNamespace: String?,
    val ownMountNamespace: String?,
    /** The peer's root directory as seen from here. */
    val rootDirectory: String?,
    /** The process's environment region, as it read. */
    val environment: LinuxEnvironment?,
    val tracerPid: Int?,
    /** Whether the pin still held **after** every read above. */
    val pinHeld: Boolean,
    val pin: LinuxPeerPin.Kind,
)

/**
 * The Linux peer-gate decision (`docs/proposals/desktop-linux-port.md` §3.1).
 *
 * What an attested peer is: **a process that connected, and now runs our root-installed launcher in
 * this mount namespace and under this root, shows none of the variables that load foreign code in its
 * environment, and has no tracer attached at this instant.**
 *
 * ⚠⚠ That is weaker than macOS, where the hardened runtime keeps same-user code out of a signed
 * process, and it is not a defence against a determined process running as the same user:
 *  - Linux lets a process write into its own children (`ptrace`, `/proc/<pid>/mem`,
 *    `process_vm_writev`), so it can start our launcher and change it before the launcher connects.
 *    `TracerPid` shows an attached tracer only: `0` after a detach, and `0` throughout for the other two.
 *  - The JVM Attach API loads an agent into a running JVM of the same user without `ptrace`. Packaged
 *    builds must run with `-XX:+DisableAttachMechanism`.
 *  - ⚠⚠ The kernel's credentials name the process that *connected*, and they follow it through an
 *    `exec`. A process can connect, hand the socket to a child, and then `exec` our launcher: its
 *    `/proc` entry is from then on a genuine one, while the child holds the socket.
 *    `LinuxPeerSocketTest` reproduces this.
 *  - [INJECTION_VARIABLES] is a short deny-list, not a model of everything a desktop process loads.
 *    And code that did get in through a listed variable can wipe it from the environment region the
 *    kernel shows, so the list catches injection that does not hide, nothing more.
 *
 * The threat model (A14, T-C-11) states these as accepted residuals. The gate stops an impostor
 * *binary*; it does not stop the user's own malware from borrowing a genuine one.
 */
object LinuxPeerDecision {

    /**
     * Variables that make the JVM, the dynamic loader, the C library, GTK, GLib, gdk-pixbuf or the GL
     * stack (AWT loads GTK for its file dialog, Skiko renders through GL) run code named by whoever
     * started the process. A launcher started with any of them is not the app as shipped. A stock
     * Ubuntu session sets none of them but `GTK_MODULES`.
     *
     * ⚠⚠ The two GTK module lists are judged by value ([startsOnlyBuiltInGtkModules]), because a
     * stock Ubuntu session sets `GTK_MODULES=gail:atk-bridge` for every desktop process: refusing the
     * name would refuse every app started from the dock. ⚠⚠ That exemption is only sound together
     * with `GTK_PATH` and `GTK_EXE_PREFIX` on this list: GTK 3.24 opens a file called `libgail.so`
     * from either of those before it decides not to use it (measured, `desktop-linux-port.md` §12).
     * ⚠⚠ And only for GTK 3: in GTK 2 `gail` is a real module, looked for under the home directory
     * too. The runtime the apps bundle (JDK 25) can load GTK 3 only; a runtime that could fall back
     * to GTK 2 would need this exemption withdrawn.
     */
    val INJECTION_VARIABLES: Set<String> = setOf(
        "JAVA_TOOL_OPTIONS",
        "_JAVA_OPTIONS",
        "JDK_JAVA_OPTIONS",
        "LD_PRELOAD",
        "LD_LIBRARY_PATH",
        "LD_AUDIT",
        "GTK_MODULES",
        "GTK3_MODULES",
        "GTK2_MODULES",
        "GTK_PATH",
        "GTK_EXE_PREFIX",
        "GTK_IM_MODULE_FILE",
        "GIO_EXTRA_MODULES",
        "GIO_MODULE_DIR",
        "GDK_PIXBUF_MODULE_FILE",
        "GDK_PIXBUF_MODULEDIR",
        "GCONV_PATH",
        "LIBGL_DRIVERS_PATH",
        "__EGL_VENDOR_LIBRARY_FILENAMES",
        "__EGL_VENDOR_LIBRARY_DIRS",
    )

    /** The module names GTK 3 has built in, and so looks for nowhere a user can write. */
    val BUILT_IN_GTK_MODULES: Set<String> = setOf("gail", "atk-bridge")

    /**
     * Whether every occurrence of a GTK module list names built-in modules only. A path, another
     * name, or a value that could not be read is not that.
     */
    fun startsOnlyBuiltInGtkModules(values: List<String>?): Boolean =
        values != null && values.isNotEmpty() && values.all { value ->
            value.split(':').filter { it.isNotEmpty() }.all { it in BUILT_IN_GTK_MODULES }
        }

    /** The variables in [environment] that load foreign code, by name. */
    fun injectionVariablesIn(environment: LinuxEnvironment): List<String> =
        environment.names.filter { name ->
            name in INJECTION_VARIABLES &&
                !(name in LinuxEnvironment.VALUE_JUDGED && startsOnlyBuiltInGtkModules(environment.judgedValues[name]))
        }.sorted()

    fun decide(facts: LinuxPeerFacts, policy: PeerInstallPolicy): LinuxPeerIdentity {
        if (facts.uid != facts.ownUid) {
            return unattested("peer pid ${facts.pid} runs as uid ${facts.uid}, not as this user (uid ${facts.ownUid})", facts)
        }
        if (!facts.pinHeld) {
            return unattested(
                "peer pid ${facts.pid} exited while it was being verified, so what was read may describe another process",
                facts,
            )
        }
        val launcher = when (val install = facts.install) {
            null -> return unattested("peer pid ${facts.pid} has no readable executable (exited, or not inspectable)", facts)
            is LinuxInstallLayout.Result.Refused -> return unattested("peer is not an installed Tenshu app: ${install.reason}", facts)
            is LinuxInstallLayout.Result.Launcher -> install
        }
        // ⚠⚠ Everything `install` established was established in THIS mount namespace. The launcher
        // finds its loader, its libraries, its jars and its runtime by path in its own, and a process of
        // the same user can make itself one (a user namespace) where those paths lead elsewhere while the
        // launcher is still the installed file. Same for a changed root directory.
        val namespace = facts.mountNamespace
            ?: return unattested("peer pid ${facts.pid}'s mount namespace could not be read", facts)
        val ownNamespace = facts.ownMountNamespace
            ?: return unattested("this process's own mount namespace could not be read", facts)
        if (namespace != ownNamespace) {
            return unattested(
                "peer pid ${facts.pid} runs in another mount namespace ($namespace), where the files its launcher loads need not be the installed ones",
                facts,
            )
        }
        val root = facts.rootDirectory
            ?: return unattested("peer pid ${facts.pid}'s root directory could not be read", facts)
        if (root != "/") return unattested("peer pid ${facts.pid} runs under another root directory ($root)", facts)
        val environment = facts.environment
            ?: return unattested("peer pid ${facts.pid}'s environment could not be read", facts)
        val injected = injectionVariablesIn(environment)
        if (injected.isNotEmpty()) {
            return unattested("peer was started with ${injected.joinToString()} set, which loads foreign code into it", facts)
        }
        val tracer = facts.tracerPid
            ?: return unattested("peer pid ${facts.pid}'s tracer could not be read", facts)
        if (tracer != 0) return unattested("peer pid ${facts.pid} is being traced by pid $tracer", facts)
        if (!policy.admits(launcher.app)) {
            return unattested("installed app '${launcher.app}' is not admitted on this socket", facts)
        }
        return LinuxPeerIdentity.Attested(app = launcher.app, launcher = launcher.launcher.toString(), pin = facts.pin)
    }

    private fun unattested(reason: String, facts: LinuxPeerFacts) =
        LinuxPeerIdentity.Unattested("$reason (image ${facts.exe ?: "unknown"})")
}

/**
 * Attests the process on the far end of a connected AF_UNIX socket (`desktop-linux-port.md` §3.1).
 *
 * The order is the design:
 *  1. `SO_PEERCRED`: the peer's pid and uid, from the kernel.
 *  2. A pin on that process: `SO_PEERPIDFD`, or the start-time pin on a kernel older than 6.5.
 *  3. The reads, by pid number: `/proc/<pid>/exe` and the install path it must be, its mount namespace
 *     and root, `environ`, `status`.
 *  4. ⚠⚠ **Then** the pin is asked whether the process is still there. `/proc/<pid>` is looked up by
 *     number, and a number is reused once its process is reaped; only a pin that still holds after
 *     the last read says all of them described the process that was pinned.
 *
 * The same code runs in both directions. On a server's accepted socket the peer is the client that
 * called `connect()`; on a client's connected socket it is the process that called `listen()`.
 *
 * Never throws: it runs on the accept path, and every failure is an [LinuxPeerIdentity.Unattested].
 */
class LinuxPeerAttestation(
    private val lookup: LinuxPeerLookup = LinuxPeerSocket,
    private val proc: LinuxProcEntries = LinuxProc(),
    private val layout: LinuxInstallLayout = LinuxInstallLayout(),
) {

    fun attest(channel: SocketChannel, policy: PeerInstallPolicy): LinuxPeerIdentity = try {
        attestOrThrow(channel, policy)
    } catch (e: Throwable) {
        LinuxPeerIdentity.Unattested("attestation failed: ${e::class.simpleName}: ${e.message}")
    }

    private fun attestOrThrow(channel: SocketChannel, policy: PeerInstallPolicy): LinuxPeerIdentity {
        val ownUid = lookup.ownUid()
            ?: return LinuxPeerIdentity.Unattested("this process's own uid could not be read")
        val credentials = when (val read = lookup.credentials(channel)) {
            is LinuxPeerLookup.Credentials.Unavailable -> return LinuxPeerIdentity.Unattested(read.reason)
            is LinuxPeerLookup.Credentials.Read -> read.credentials
        }
        val pid = credentials.pid
        // The kernel reports 0 for a peer in a pid namespace this one cannot see into.
        if (pid <= 0) return LinuxPeerIdentity.Unattested("the peer's pid is not visible from here (another pid namespace)")
        if (credentials.uid != ownUid) {
            // Decided before anything of the peer's is opened: another user's entry is not ours to read.
            return LinuxPeerIdentity.Unattested("peer pid $pid runs as uid ${credentials.uid}, not as this user (uid $ownUid)")
        }

        val pin: LinuxPeerPin = when (val taken = lookup.pin(channel)) {
            is LinuxPeerLookup.Pin.Held -> taken.pin
            is LinuxPeerLookup.Pin.Unavailable -> return LinuxPeerIdentity.Unattested(taken.reason)
            LinuxPeerLookup.Pin.Unsupported -> StartTimePin.take(proc, pid)
                ?: return LinuxPeerIdentity.Unattested("peer pid $pid has exited (no running /proc entry to pin)")
        }
        return pin.use {
            val exe = proc.exe(pid)
            val install = exe?.let { layout.resolve(it, proc.runningImage(pid)) }
            val mountNamespace = proc.mountNamespace(pid)
            val rootDirectory = proc.rootDirectory(pid)
            val environment = proc.environment(pid)
            val tracerPid = proc.tracerPid(pid)
            // ⚠⚠ Last, after every read by pid number above. Asked earlier it proves nothing about them.
            val pinHeld = pin.stillHolds()
            LinuxPeerDecision.decide(
                LinuxPeerFacts(
                    pid = pid,
                    uid = credentials.uid,
                    ownUid = ownUid,
                    exe = exe?.toString(),
                    install = install,
                    mountNamespace = mountNamespace,
                    ownMountNamespace = proc.ownMountNamespace(),
                    rootDirectory = rootDirectory?.toString(),
                    environment = environment,
                    tracerPid = tracerPid,
                    pinHeld = pinHeld,
                    pin = pin.kind,
                ),
                policy,
            )
        }
    }
}
