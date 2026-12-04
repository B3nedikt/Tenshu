package app.tenshu.linux

import java.io.FileDescriptor
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.StructLayout
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.lang.invoke.VarHandle
import java.lang.reflect.InaccessibleObjectException
import java.nio.channels.SocketChannel
import java.util.concurrent.atomic.AtomicBoolean

/** What the kernel recorded about the process on the far end of a connected AF_UNIX socket. */
data class LinuxPeerCredentials(val pid: Int, val uid: Int, val gid: Int)

/**
 * Keeps a peer's pid meaning one process while `/proc/<pid>` is read by number.
 *
 * `/proc` is addressed by pid, and a pid is reused once its process has been reaped. A pin is taken
 * before the reads and asked [stillHolds] **after** them: only a yes there says every read
 * described the process the pin was taken on.
 */
interface LinuxPeerPin : AutoCloseable {

    val kind: Kind

    /** Whether the pinned process is still alive, and so still the owner of its pid. */
    fun stillHolds(): Boolean

    override fun close()

    enum class Kind {
        /** `SO_PEERPIDFD`: a descriptor on the peer process itself (Linux 6.5 and later). */
        PIDFD,

        /** The pid plus its start time from `/proc/<pid>/stat`, compared before and after. */
        START_TIME,
    }
}

/** The kernel's answers about a socket's peer. The seam [LinuxPeerAttestation] is tested through. */
interface LinuxPeerLookup {

    sealed interface Credentials {
        data class Read(val credentials: LinuxPeerCredentials) : Credentials
        data class Unavailable(val reason: String) : Credentials
    }

    sealed interface Pin {
        class Held(val pin: LinuxPeerPin) : Pin

        /** This kernel has no `SO_PEERPIDFD`. The caller falls back to the start-time pin. */
        data object Unsupported : Pin

        data class Unavailable(val reason: String) : Pin
    }

    /** The effective uid of this process, or `null` when it cannot be read. */
    fun ownUid(): Int?

    fun credentials(channel: SocketChannel): Credentials

    fun pin(channel: SocketChannel): Pin
}

/**
 * `SO_PEERCRED` and `SO_PEERPIDFD` over FFM (`docs/proposals/desktop-linux-port.md` §3.1).
 *
 * Both describe the process that called `connect()` on a server's accepted socket, or `listen()` on
 * a client's connected one, as the kernel recorded it at that moment. Neither is anything the peer
 * says.
 *
 * ⚠⚠ They name the process that **made** the connection, not the one holding the descriptor now. A
 * descriptor is inherited across `fork` and `exec` and can be passed over another socket, and the
 * recorded pid follows the connecting process through an `exec`. [LinuxPeerDecision] says what
 * that leaves open.
 *
 * ⚠ Requires `--add-opens java.base/sun.nio.ch=ALL-UNNAMED` and `java.base/java.io`, like macOS'
 * `PeerAuditToken`: the JDK exposes no public route to a channel's descriptor. A missing flag gives
 * an `Unavailable` that says so, because it would otherwise read exactly like a hostile peer.
 *
 * ⚠⚠ Loads on a JVM without `java.lang.foreign` (the JDK-17 test JVMs): every FFM type is inside
 * [Natives], which is loaded within `runCatching`.
 */
object LinuxPeerSocket : LinuxPeerLookup {

    private val isLinux = System.getProperty("os.name").orEmpty().startsWith("Linux", ignoreCase = true)

    private val natives: Natives? by lazy { if (!isLinux) null else runCatching { Natives.loadOrNull() }.getOrNull() }

    /** Whether the calls resolve here: Linux, a 64-bit JVM with FFM, and an ABI whose constants are known. */
    fun isAvailable(): Boolean = natives != null

    override fun ownUid(): Int? = natives?.let { n -> runCatching { n.effectiveUid() }.getOrNull() }

    /**
     * Whether this process is dumpable, or `null` when that cannot be read.
     *
     * ⚠⚠ It must be. A non-dumpable process's `/proc/<pid>/exe` and `environ` are unreadable to a
     * peer running as the same user, so the gate on the other end of every socket would refuse it.
     * Never call `prctl(PR_SET_DUMPABLE, 0)` in a Tenshu desktop process.
     */
    fun isDumpable(): Boolean? = natives?.let { n -> runCatching { n.dumpable() }.getOrNull() }

    override fun credentials(channel: SocketChannel): LinuxPeerLookup.Credentials {
        val n = natives ?: return LinuxPeerLookup.Credentials.Unavailable(UNAVAILABLE)
        val fd = descriptorOf(channel) { return LinuxPeerLookup.Credentials.Unavailable(it) }
        return runCatching { n.credentials(fd) }.getOrElse {
            LinuxPeerLookup.Credentials.Unavailable("peer lookup failed: ${it::class.simpleName}: ${it.message}")
        }
    }

    override fun pin(channel: SocketChannel): LinuxPeerLookup.Pin {
        val n = natives ?: return LinuxPeerLookup.Pin.Unavailable(UNAVAILABLE)
        val fd = descriptorOf(channel) { return LinuxPeerLookup.Pin.Unavailable(it) }
        return runCatching { n.pin(fd) }.getOrElse {
            LinuxPeerLookup.Pin.Unavailable("peer pin failed: ${it::class.simpleName}: ${it.message}")
        }
    }

    private const val UNAVAILABLE = "Linux peer lookup unavailable on this JVM/OS"

    private inline fun descriptorOf(channel: SocketChannel, onFailure: (String) -> Nothing): Int = try {
        fileDescriptorOf(channel)
    } catch (e: InaccessibleObjectException) {
        onFailure(
            "cannot read the peer socket: this JVM is missing " +
                "--add-opens java.base/sun.nio.ch=ALL-UNNAMED and java.base/java.io=ALL-UNNAMED",
        )
    } catch (e: Throwable) {
        onFailure("cannot read the peer socket: ${e::class.simpleName}: ${e.message}")
    }

    /** The integer fd behind [channel], found by field type so a JDK that moves the field still resolves. */
    private fun fileDescriptorOf(channel: SocketChannel): Int {
        var type: Class<*>? = channel.javaClass
        while (type != null) {
            for (field in type.declaredFields) {
                if (field.type == FileDescriptor::class.java) {
                    field.isAccessible = true
                    val descriptor = field.get(channel) as FileDescriptor
                    val raw = FileDescriptor::class.java.getDeclaredField("fd")
                    raw.isAccessible = true
                    return raw.get(descriptor) as Int
                }
            }
            type = type.superclass
        }
        error("no FileDescriptor field on ${channel.javaClass.name}")
    }
}

/** Every `java.lang.foreign` reference of [LinuxPeerSocket]. */
private class Natives private constructor(
    private val getsockopt: MethodHandle,
    private val poll: MethodHandle,
    private val closeDescriptor: MethodHandle,
    private val geteuid: MethodHandle,
    private val prctl: MethodHandle,
    private val callState: StructLayout,
    private val errno: VarHandle,
) {

    fun effectiveUid(): Int = geteuid.invokeExact() as Int

    fun dumpable(): Boolean = (prctl.invokeExact(PR_GET_DUMPABLE, 0L, 0L, 0L, 0L) as Int) == 1

    fun credentials(fd: Int): LinuxPeerLookup.Credentials = Arena.ofConfined().use { arena ->
        val state = arena.allocate(callState)
        val ucred = arena.allocate(UCRED_BYTES.toLong(), 4L)
        val length = arena.allocate(ValueLayout.JAVA_INT).also { it.set(ValueLayout.JAVA_INT, 0L, UCRED_BYTES) }
        val rc = getsockopt.invokeExact(state, fd, SOL_SOCKET, SO_PEERCRED, ucred, length) as Int
        if (rc != 0) {
            return@use LinuxPeerLookup.Credentials.Unavailable(
                "getsockopt(SO_PEERCRED) failed (errno ${errnoOf(state)}): not a connected AF_UNIX socket?",
            )
        }
        if (length.get(ValueLayout.JAVA_INT, 0L) != UCRED_BYTES) {
            return@use LinuxPeerLookup.Credentials.Unavailable("SO_PEERCRED answered an unexpected size")
        }
        LinuxPeerLookup.Credentials.Read(
            LinuxPeerCredentials(
                pid = ucred.get(ValueLayout.JAVA_INT, 0L),
                uid = ucred.get(ValueLayout.JAVA_INT, 4L),
                gid = ucred.get(ValueLayout.JAVA_INT, 8L),
            ),
        )
    }

    fun pin(fd: Int): LinuxPeerLookup.Pin = Arena.ofConfined().use { arena ->
        val state = arena.allocate(callState)
        val pidfd = arena.allocate(ValueLayout.JAVA_INT)
        val length = arena.allocate(ValueLayout.JAVA_INT).also { it.set(ValueLayout.JAVA_INT, 0L, 4) }
        val rc = getsockopt.invokeExact(state, fd, SOL_SOCKET, SO_PEERPIDFD, pidfd, length) as Int
        if (rc == 0) return@use LinuxPeerLookup.Pin.Held(PidfdPin(pidfd.get(ValueLayout.JAVA_INT, 0L)))
        when (val code = errnoOf(state)) {
            // An option the kernel does not know: SO_PEERPIDFD arrived in Linux 6.5.
            ENOPROTOOPT -> LinuxPeerLookup.Pin.Unsupported
            ESRCH -> LinuxPeerLookup.Pin.Unavailable("the peer process has exited")
            else -> LinuxPeerLookup.Pin.Unavailable("getsockopt(SO_PEERPIDFD) failed (errno $code)")
        }
    }

    private fun errnoOf(state: MemorySegment): Int = errno.get(state, 0L) as Int

    /**
     * A pidfd on the peer. It refers to the process, not to the number, so it cannot come to mean
     * another process; `poll` reports it readable from the moment that process exits.
     *
     * ⚠ The kernel still hands out a pidfd for a peer that has already been reaped (measured on
     * 6.18), so holding one is not evidence of life. [stillHolds] is.
     */
    private inner class PidfdPin(private val fd: Int) : LinuxPeerPin {

        private val closed = AtomicBoolean(false)

        override val kind: LinuxPeerPin.Kind get() = LinuxPeerPin.Kind.PIDFD

        override fun stillHolds(): Boolean {
            if (closed.get()) return false
            return runCatching {
                Arena.ofConfined().use { arena ->
                    val state = arena.allocate(callState)
                    val pollfd = arena.allocate(POLLFD_BYTES, 4L)
                    pollfd.set(ValueLayout.JAVA_INT, 0L, fd)
                    pollfd.set(ValueLayout.JAVA_SHORT, 4L, POLLIN)
                    // Zero timeout: 0 = nothing to report, the process is running. Anything else
                    // (readable, hung up, or an error) is not a yes. A call a signal interrupted
                    // says nothing either way and is asked again, a bounded number of times.
                    var result = poll.invokeExact(state, pollfd, 1L, 0) as Int
                    var retries = 0
                    while (result == -1 && errnoOf(state) == EINTR && retries++ < MAX_EINTR_RETRIES) {
                        result = poll.invokeExact(state, pollfd, 1L, 0) as Int
                    }
                    result == 0
                }
            }.getOrDefault(false)
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) runCatching { closeDescriptor.invokeExact(fd) as Int }
        }
    }

    companion object {
        // asm-generic/socket.h, which x86-64 and arm64 both use. Other ABIs (alpha, mips, parisc,
        // sparc, powerpc) number these differently, so they are refused in [loadOrNull].
        private const val SOL_SOCKET = 1
        private const val SO_PEERCRED = 17
        private const val SO_PEERPIDFD = 77

        /** `struct ucred { pid_t pid; uid_t uid; gid_t gid; }`. */
        private const val UCRED_BYTES = 12

        /** `struct pollfd { int fd; short events; short revents; }`. */
        private const val POLLFD_BYTES = 8L
        private const val POLLIN: Short = 1

        private const val ESRCH = 3
        private const val EINTR = 4
        private const val MAX_EINTR_RETRIES = 8
        private const val ENOPROTOOPT = 92

        private const val PR_GET_DUMPABLE = 3

        private val KNOWN_ABIS = setOf("amd64", "x86_64", "aarch64", "arm64")

        fun loadOrNull(): Natives? {
            if (ValueLayout.ADDRESS.byteSize() != 8L) return null
            if (System.getProperty("os.arch").orEmpty().lowercase() !in KNOWN_ABIS) return null
            val linker = Linker.nativeLinker()
            val libc = linker.defaultLookup()
            val callState = Linker.Option.captureStateLayout()
            val captureErrno = Linker.Option.captureCallState("errno")
            fun handle(symbol: String, descriptor: FunctionDescriptor, vararg options: Linker.Option): MethodHandle? {
                val address = libc.find(symbol).orElse(null) ?: return null
                return linker.downcallHandle(address, descriptor, *options)
            }
            val i = ValueLayout.JAVA_INT
            val l = ValueLayout.JAVA_LONG
            val a = ValueLayout.ADDRESS
            return Natives(
                // int getsockopt(int fd, int level, int name, void *value, socklen_t *length)
                getsockopt = handle("getsockopt", FunctionDescriptor.of(i, i, i, i, a, a), captureErrno) ?: return null,
                // int poll(struct pollfd *fds, nfds_t count, int timeoutMillis)
                poll = handle("poll", FunctionDescriptor.of(i, a, l, i), captureErrno) ?: return null,
                closeDescriptor = handle("close", FunctionDescriptor.of(i, i)) ?: return null,
                geteuid = handle("geteuid", FunctionDescriptor.of(i)) ?: return null,
                // int prctl(int option, ...): variadic after the first argument.
                prctl = handle("prctl", FunctionDescriptor.of(i, i, l, l, l, l), Linker.Option.firstVariadicArg(1)) ?: return null,
                callState = callState,
                errno = callState.varHandle(MemoryLayout.PathElement.groupElement("errno")),
            )
        }
    }
}
