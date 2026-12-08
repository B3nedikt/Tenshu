package app.tenshu.control.bridge

import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import org.junit.Assume.assumeFalse
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Nautilus extension's socket (`desktop-linux-file-manager.md` §5.6, F4). ⚠⚠ Its peer is unattested, so the
 * gate is what it will not do: answer another user at all, serve a byte or a name, or touch a path outside the mount.
 */
class LinuxDriveExtensionSocketTest {

    private val dir: Path = Files.createTempDirectory("ext")
    private val mount: Path = Path.of("/home/u/Tenshu Drive")
    private val asked: MutableList<String> = Collections.synchronizedList(ArrayList())

    private val handler = object : LinuxDriveExtensionSocket.Handler {
        override val mountPoint = mount
        override fun status(path: String) = "online".also { asked += "status $path" }
        override fun keep(paths: List<String>) = paths.map { "ok".also { _ -> asked += "keep $it" } }
        override fun free(paths: List<String>) = paths.map { "kept-by-folder".also { _ -> asked += "free $it" } }
        override fun driveRunning() = false.also { asked += "drive" }
        override fun open(path: String) = "not-running".also { asked += "open $path" }
        override fun unplace(path: String) = "ok".also { asked += "unplace $path" }
    }

    @BeforeTest
    fun needsPosixPaths() {
        assumeFalse(
            "The mount is a POSIX path: Windows reads `/home/u/…` as `\\home\\u\\…`, so every path lands outside it",
            System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true),
        )
    }

    @AfterTest
    fun cleanUp() {
        Files.walk(dir).use { it.sorted(Comparator.reverseOrder()).toList() }.forEach { Files.deleteIfExists(it) }
    }

    private fun socket(sameUser: Boolean = true) =
        LinuxDriveExtensionSocket(dir.resolve("s.sock"), handler, sameUser = { sameUser })

    private fun request(vararg fields: String) = LinuxDriveExtensionSocket.Wire.encode(fields.toList())

    private fun exchange(sock: LinuxDriveExtensionSocket, vararg requests: ByteArray): ByteArray {
        SocketChannel.open(StandardProtocolFamily.UNIX).use { ch ->
            ch.connect(UnixDomainSocketAddress.of(dir.resolve("s.sock")))
            for (r in requests) ch.write(ByteBuffer.wrap(r))
            ch.shutdownOutput()
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteBuffer.allocate(4096)
            while (ch.read(buf.clear()) >= 0) out.write(buf.array(), 0, buf.position())
            return out.toByteArray()
        }.also { sock.close() }
    }

    @Test
    fun answersOneWordPerPathAndNeverAName() {
        val sock = socket()
        val answer = sock.answer(listOf("status", "$mount/Docs/secret.txt", "$mount", "/etc/passwd", "$mount/../.ssh/id"))
        assertEquals(listOf("ok", "online", "online", "outside", "outside"), answer)
        assertEquals(listOf("status /Docs/secret.txt", "status /"), asked, "only paths under the mount reach Control")
        sock.close()
    }

    @Test
    fun onlyItsSevenVerbsAreServed() {
        val sock = socket()
        for (verb in listOf("read", "list", "get", "readdir", "STATUS", "delete", "place", "")) {
            assertEquals("error", sock.answer(listOf(verb, "$mount/a")).first(), verb)
        }
        assertEquals(listOf("error", "one-path"), sock.answer(listOf("open", "$mount/a", "$mount/b")))
        assertEquals(listOf("error", "one-path"), sock.answer(listOf("unplace", "$mount/a", "$mount/b")))
        assertEquals("error", sock.answer(listOf("status") + List(LinuxDriveExtensionSocket.MAX_PATHS + 1) { "$mount/$it" }).first())
        assertTrue(asked.isEmpty(), "nothing reached Control: $asked")
        assertEquals(listOf("ok", mount.toString()), sock.answer(listOf("hello")))
        sock.close()
    }

    @Test
    fun unplaceNamesOnePathUnderTheMountAndNothingElse() {
        val sock = socket()
        assertEquals(listOf("ok", "outside"), sock.answer(listOf("unplace", "$mount/../Documents")))
        assertTrue(asked.isEmpty(), "a path outside the mount reached Control: $asked")
        assertEquals(listOf("ok", "ok"), sock.answer(listOf("unplace", "$mount/Trip")))
        assertEquals(listOf("unplace /Trip"), asked)
        sock.close()
    }

    @Test
    fun aPeerOfAnotherUserGetsNoBytesAtAll() {
        val sock = socket(sameUser = false)
        // The socket hangs up on such a peer as soon as it accepts it, so the client's write can race that close
        // and fail with a broken pipe or a reset: that hang-up is the refusal, and the peer has received nothing.
        val reply = try {
            exchange(sock, request("hello"), request("status", "$mount/a"))
        } catch (hungUp: java.io.IOException) {
            sock.close()
            ByteArray(0)
        }
        assertEquals(0, reply.size)
        assertTrue(asked.isEmpty())
    }

    @Test
    fun requestsOnOneConnectionAreAnsweredInOrder() {
        val sock = socket()
        val reply = exchange(sock, request("status", "$mount/a", "$mount/b"), request("keep", "$mount/b"), request("free", "/tmp/x"))
        val first = LinuxDriveExtensionSocket.Wire.parse(reply)!!
        assertEquals(listOf("ok", "online", "online"), first.first)
        val rest = reply.copyOfRange(first.second, reply.size)
        val second = LinuxDriveExtensionSocket.Wire.parse(rest)!!
        assertEquals(listOf("ok", "ok"), second.first)
        assertEquals(listOf("ok", "outside"), LinuxDriveExtensionSocket.Wire.parse(rest.copyOfRange(second.second, rest.size))!!.first)
    }

    @Test
    fun aRequestNotAllThereYetIsNotAnswered() {
        val whole = request("status", "$mount/a")
        assertNull(LinuxDriveExtensionSocket.Wire.parse(whole.copyOf(whole.size - 1)))
        assertEquals(listOf("status", "$mount/a") to whole.size, LinuxDriveExtensionSocket.Wire.parse(whole))
    }

    @Test
    fun realmPathsAreNormalisedAndConfinedToTheMount() {
        fun of(p: String) = LinuxDriveExtensionSocket.realmPathOf(mount, p)
        assertEquals("/", of("$mount"))
        assertEquals("/", of("$mount/"))
        assertEquals("/A/b c.txt", of("$mount/A/./b c.txt"))
        assertNull(of("$mount/../x"))
        assertNull(of("/home/u/Tenshu Drive2/x"))
        assertNull(of("relative/x"))
    }
}
