package app.tenshu.control.bridge

import app.tenshu.linux.LinuxPeerLookup
import app.tenshu.linux.LinuxPeerSocket
import java.io.ByteArrayOutputStream
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.Semaphore
import kotlin.concurrent.thread

/**
 * The Nautilus extension's line to Control (`desktop-linux-file-manager.md` §5.6, F4): what an emblem shows, *Keep on
 * this device*, *Free up space*, *Open in Tenshu Drive* and *Remove from Tenshu Drive* (a member's placement,
 * `drive-shared-placements.md` PL2), for paths under the mount, and nothing else.
 *
 * ⚠⚠ **Its peer is not attested, so what it serves is what any process of this user can already have.** Nautilus is
 * not a launcher under `/opt/tenshu`, so the §12 peer gate cannot admit it, and this socket does not try: it admits
 * any process of this user (checked by `SO_PEERCRED`, on a socket file only this user can open), and refuses everyone
 * else. So it serves no bytes, no names and no path outside the mount: one word per path it is asked about, of a path
 * the asker already named. Keeping and freeing only download or drop what reading the file through the mount would
 * (threat model T-C-21, Linux (d)).
 *
 * **Wire.** A request is its fields, each ended by a NUL byte, then one more NUL (no field is empty): the verb, then
 * its paths, absolute. The answer is framed the same way: `ok` and one word per path, or `error` and a reason.
 *
 * | Verb | Paths | Answer per path |
 * |---|---|---|
 * | `hello` | none | the mount point (the one name it answers, so the extension need not guess it) |
 * | `status` | up to [MAX_PATHS] | [LinuxDriveMount.statusWord]: a [LinuxDriveMount.Residency.word], then `,placement`, `,read-only` or `,shared` where one applies; `outside` |
 * | `keep` | up to [MAX_PATHS] | `ok`, `not-found`, `not-offered` (shared with this member), `outside` |
 * | `free` | up to [MAX_PATHS] | `ok`, `not-found`, `kept-by-folder`, `outside` |
 * | `drive` | none | `running`, `not-running`: whether Drive is connected to Control |
 * | `open` | one | `ok`, `not-a-file`, `not-running`, `outside` |
 * | `unplace` | one | `ok`, `not-a-placement`, `failed`, `outside`: removes a member's placement, as its `rmdir` would |
 */
internal class LinuxDriveExtensionSocket(
    private val socketPath: Path,
    private val handler: Handler,
    private val log: (String) -> Unit = {},
    /** Whether the connected process is this user's; ⚠ fails closed: a peer it cannot read is refused. */
    private val sameUser: (SocketChannel) -> Boolean = { isSameUser(it) },
) : AutoCloseable {

    /** What the socket asks of the mount and of Control; paths here are realm paths, `/`-rooted. */
    interface Handler {
        val mountPoint: Path
        fun status(path: String): String
        /** One word per path, for all of them at once: a request is one walk of the tree, not one per path. */
        fun keep(paths: List<String>): List<String>
        fun free(paths: List<String>): List<String>
        fun driveRunning(): Boolean
        fun open(path: String): String
        /** Removes the member's placement at [path] from the mount, and from the account's other devices (P-D5). */
        fun unplace(path: String): String
    }

    private val server: ServerSocketChannel
    private val connections = Semaphore(MAX_CONNECTIONS)
    /** The peers being served, closed with the socket so none answers for a mount that has stopped. */
    private val peers = java.util.concurrent.ConcurrentHashMap.newKeySet<SocketChannel>()
    @Volatile private var closed = false

    init {
        Files.createDirectories(socketPath.parent)
        // A file left by a Control that died: nothing listens on it (the instance guard keeps one Control per user).
        Files.deleteIfExists(socketPath)
        server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
        server.bind(UnixDomainSocketAddress.of(socketPath))
        runCatching { Files.setPosixFilePermissions(socketPath, PosixFilePermissions.fromString("rw-------")) }
        thread(name = "drive-extension-socket", isDaemon = true) { accept() }
    }

    override fun close() {
        closed = true
        runCatching { server.close() }
        peers.forEach { runCatching { it.close() } }
        runCatching { Files.deleteIfExists(socketPath) }
    }

    private fun accept() {
        while (!closed) {
            val channel = runCatching { server.accept() }.getOrElse { if (!closed) log("drive-extension: accept failed: $it"); return }
            if (!sameUser(channel)) {
                log("drive-extension: refused a peer that is not this user's")
                runCatching { channel.close() }
                continue
            }
            if (!connections.tryAcquire()) {
                runCatching { channel.close() }
                continue
            }
            peers += channel
            // Closed between the add and here: close() may have missed it.
            if (closed) runCatching { channel.close() }
            thread(name = "drive-extension-peer", isDaemon = true) {
                try {
                    channel.use { serve(it) }
                } catch (t: Throwable) {
                    if (!closed) log("drive-extension: connection ended: $t")
                } finally {
                    peers -= channel
                    connections.release()
                }
            }
        }
    }

    private fun serve(channel: SocketChannel) {
        val buffer = ByteArrayOutputStream()
        val read = ByteBuffer.allocate(16 shl 10)
        while (!closed) {
            read.clear()
            if (channel.read(read) < 0) return
            buffer.write(read.array(), 0, read.position())
            while (true) {
                val bytes = buffer.toByteArray()
                val (fields, used) = Wire.parse(bytes) ?: break
                if (closed) return
                val answer = answer(fields)
                val out = ByteBuffer.wrap(Wire.encode(answer))
                while (out.hasRemaining()) channel.write(out)
                buffer.reset()
                buffer.write(bytes, used, bytes.size - used)
            }
            // A request that never ends is not one.
            if (buffer.size() > MAX_REQUEST_BYTES) return
        }
    }

    /** One request's answer. Internal so a test can drive it without a socket. */
    internal fun answer(fields: List<String>): List<String> {
        val verb = fields.firstOrNull() ?: return error("empty")
        val paths = fields.drop(1)
        if (paths.size > MAX_PATHS) return error("too-many")
        return when (verb) {
            "hello" -> listOf("ok", handler.mountPoint.toString())
            "status" -> perPath(paths) { handler.status(it) }
            "keep" -> allPaths(paths) { handler.keep(it) }
            "free" -> allPaths(paths) { handler.free(it) }
            "drive" -> listOf("ok", if (handler.driveRunning()) "running" else "not-running")
            "open" -> if (paths.size != 1) error("one-path") else perPath(paths) { handler.open(it) }
            "unplace" -> if (paths.size != 1) error("one-path") else perPath(paths) { handler.unplace(it) }
            else -> error("unknown-verb")
        }
    }

    private fun perPath(paths: List<String>, each: (String) -> String): List<String> =
        listOf("ok") + paths.map { absolute -> realmPathOf(handler.mountPoint, absolute)?.let(each) ?: "outside" }

    /** As [perPath], with the paths under the mount handed over together. */
    private fun allPaths(paths: List<String>, all: (List<String>) -> List<String>): List<String> {
        val realm = paths.map { realmPathOf(handler.mountPoint, it) }
        val inside = realm.filterNotNull()
        val answers = (if (inside.isEmpty()) emptyList() else all(inside)).iterator()
        return listOf("ok") + realm.map { if (it == null) "outside" else answers.next() }
    }

    private fun error(reason: String) = listOf("error", reason)

    /** NUL-framed fields; see the class comment. */
    internal object Wire {
        /** The first whole request in [bytes] and how many bytes it took, or null when it is not all here yet. */
        fun parse(bytes: ByteArray): Pair<List<String>, Int>? {
            val fields = ArrayList<String>()
            var start = 0
            var i = 0
            while (i < bytes.size) {
                if (bytes[i] == 0.toByte()) {
                    if (i == start) return fields to i + 1
                    fields += String(bytes, start, i - start, Charsets.UTF_8)
                    start = i + 1
                }
                i++
            }
            return null
        }

        fun encode(fields: List<String>): ByteArray {
            val out = ByteArrayOutputStream()
            for (field in fields) {
                out.write(field.replace("\u0000", "").ifEmpty { "-" }.encodeToByteArray())
                out.write(0)
            }
            out.write(0)
            return out.toByteArray()
        }
    }

    companion object {
        const val SOCKET_NAME = "drive-mount.sock"
        const val MAX_PATHS = 1_000
        const val MAX_REQUEST_BYTES = 1 shl 20
        private const val MAX_CONNECTIONS = 8

        /**
         * [absolute] as a realm path, `/`-rooted, or null when it is not at or under [mountPoint]. Normalised first,
         * so `..` cannot step out of the mount.
         */
        fun realmPathOf(mountPoint: Path, absolute: String): String? {
            if (!absolute.startsWith("/")) return null
            val path = runCatching { Path.of(absolute).normalize() }.getOrNull() ?: return null
            if (path == mountPoint) return "/"
            if (!path.startsWith(mountPoint)) return null
            return "/" + mountPoint.relativize(path).joinToString("/")
        }

        private fun isSameUser(channel: SocketChannel, peers: LinuxPeerLookup = LinuxPeerSocket): Boolean {
            val own = peers.ownUid() ?: return false
            val read = peers.credentials(channel) as? LinuxPeerLookup.Credentials.Read ?: return false
            return read.credentials.uid == own
        }
    }
}
