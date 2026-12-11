package app.tenshu.mail.ui

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.zip.CRC32
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Codec
import org.jetbrains.skia.Data
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image

/**
 * `DesktopMailImages`: what one fetch of a sender's image may do. ⚠⚠ Never reach this device's
 * own network, never read past the size cap, and never decode an image too large to hold.
 */
class DesktopMailImagesTest {

    private fun address(text: String) = InetAddress.getByName(text)

    @Test
    fun onlyPublicAddressesAreReached() {
        for (private in listOf(
            "127.0.0.1", "10.1.2.3", "172.16.0.1", "192.168.1.1", "169.254.169.254", "100.64.0.1", "0.0.0.0",
            "198.18.0.1", "240.0.0.1", "224.0.0.1", "::1", "fc00::1", "fd12::1", "fe80::1", "::ffff:10.0.0.1", "::ffff:127.0.0.1",
            "64:ff9b::c0a8:101", "64:ff9b:1::1", "2002:c0a8:101::1",
        )) {
            assertFalse(DesktopMailImages.isPublic(address(private)), private)
        }
        for (public in listOf("93.184.216.34", "1.1.1.1", "2606:4700::1111", "::ffff:93.184.216.34")) {
            assertTrue(DesktopMailImages.isPublic(address(public)), public)
        }
    }

    @Test
    fun aSourceIsAllowedOnlyOverHttpsToAHostWhoseEveryAddressIsPublic() {
        val public = address("93.184.216.34")
        val private = address("192.168.1.1")
        val loader = DesktopMailImages(resolve = { host ->
            when (host) {
                "img.example" -> listOf(public)
                "mixed.example" -> listOf(public, private)
                "router.example" -> listOf(private)
                else -> error("no such host")
            }
        }, send = { _, _ -> error("nothing is sent") }, deadlineMs = 1_000)
        assertTrue(loader.allowed("https://img.example/a.png"))
        assertTrue(loader.allowed("https://img.example:8443/a.png"))
        for (source in listOf(
            "http://img.example/a.png", "https://mixed.example/a.png", "https://router.example/a.png", "https://unknown.example/a.png",
            "https://user@img.example/a.png", "ftp://img.example/a.png", "https://[::1]/a.png", "https:///a.png",
        )) {
            assertFalse(loader.allowed(source), source)
        }
    }

    private val publicHosts: (String) -> List<InetAddress> = { host ->
        when (host) {
            "router.example" -> listOf(address("192.168.1.1"))
            else -> listOf(address("93.184.216.34"))
        }
    }

    private fun answer(status: Int, location: String? = null, body: ByteArray? = null) =
        DesktopMailImages.Answer(status, location, body?.let(::ByteArrayInputStream))

    /** ⚠⚠ Every redirect is checked as the first request was, and there are at most three. */
    @Test
    fun redirectsAreCheckedAndBounded() {
        fun fetched(vararg answers: DesktopMailImages.Answer): Pair<ByteArray?, List<String>> {
            val sent = mutableListOf<String>()
            val queue = ArrayDeque(answers.toList())
            val loader = DesktopMailImages(publicHosts, { target, _ -> sent += target; queue.removeFirst() }, 1_000)
            return loader.fetch("https://img.example/a.png") to sent
        }
        val (toHttp, sentHttp) = fetched(answer(302, "http://img.example/a.png"))
        assertNull(toHttp)
        assertEquals(listOf("https://img.example/a.png"), sentHttp)

        val (toRouter, sentRouter) = fetched(answer(301, "https://router.example/admin?reboot=1"))
        assertNull(toRouter)
        assertEquals(1, sentRouter.size, "the private host is never asked")

        val (relative, sentRelative) = fetched(answer(307, "/b.png"), answer(200, body = byteArrayOf(1, 2)))
        assertEquals(listOf(1, 2), relative?.map { it.toInt() })
        assertEquals("https://img.example/b.png", sentRelative.last())

        val (fourth, sentFourth) = fetched(answer(302, "/1"), answer(302, "/2"), answer(302, "/3"), answer(302, "/4"), answer(200, body = byteArrayOf(1)))
        assertNull(fourth)
        assertEquals(DesktopMailImages.MAX_REDIRECTS + 1, sentFourth.size)
    }

    /** ⚠ A server that never finishes is given up on at the deadline, and its read is interrupted. */
    @Test
    fun aStalledFetchEndsAtTheDeadline() = runBlocking {
        var interrupted = false
        val stalled = object : InputStream() {
            override fun read(): Int = try {
                // wall-clock: a server that never sends; only an interrupt ends this read.
                Thread.sleep(60_000)
                -1
            } catch (e: InterruptedException) {
                interrupted = true
                throw InterruptedIOException()
            }
        }
        val loader = DesktopMailImages(publicHosts, { _, _ -> DesktopMailImages.Answer(200, null, stalled) }, 300)
        val started = System.nanoTime()
        assertNull(loader.load("https://img.example/slow.png"))
        // wall-clock: the deadline is the behaviour under test.
        assertTrue((System.nanoTime() - started) / 1_000_000 < 10_000, "the load waited past its deadline")
        assertTrue(interrupted)
    }

    @Test
    fun anImageIsKeptAtMostTheLongestEdge() {
        val wide = Image.makeFromBitmap(Bitmap().apply { allocN32Pixels(3_200, 1_000) }).encodeToData(EncodedImageFormat.PNG)!!.bytes
        val image = assertNotNull(DesktopMailImages.decode(wide))
        assertEquals(DesktopMailImages.MAX_EDGE, image.width)
        assertEquals(500, image.height)
    }

    /** A source on this device is refused before a connection is made. */
    @Test
    fun aLoopbackSourceIsNeverConnectedTo() {
        ServerSocket(0, 1, address("127.0.0.1")).use { server ->
            server.soTimeout = 300
            assertNull(DesktopMailImages().fetch("https://127.0.0.1:${server.localPort}/a.png"))
            assertFailsWith<SocketTimeoutException> { server.accept() }
        }
    }

    /**
     * ⚠⚠ A name that answers with a public address when checked and with this device's next is
     * refused at the lookup the connection uses: the check and the connection share one answer.
     */
    @Test
    fun aNameThatRebindsToThisDeviceIsNeverConnectedTo() {
        ServerSocket(0, 1, address("127.0.0.1")).use { server ->
            server.soTimeout = 300
            var lookups = 0
            val rebinding: (String) -> List<InetAddress> = {
                if (++lookups == 1) listOf(address("93.184.216.34")) else listOf(address("127.0.0.1"))
            }
            val loader = DesktopMailImages(rebinding, send = null, deadlineMs = 5_000)
            assertNull(runBlocking { loader.load("https://localhost:${server.localPort}/a.png") })
            assertTrue(lookups >= 2, "the connection did its own lookup, not ours")
            assertFailsWith<SocketTimeoutException> { server.accept() }
        }
    }

    /** ⚠ Closing the conversation lets go of a server that accepted and never answers. */
    @Test
    fun cancellingALoadLetsGoOfAServerThatNeverAnswers() = runBlocking {
        ServerSocket(0, 1, address("127.0.0.1")).use { server ->
            val accepted = CountDownLatch(1)
            val holder = thread(isDaemon = true) {
                // wall-clock: a server that accepts and never answers, until the test ends it.
                runCatching { server.accept().use { accepted.countDown(); Thread.sleep(60_000) } }
            }
            val loader = DesktopMailImages(
                resolve = { listOf(address("127.0.0.1")) },
                send = null,
                deadlineMs = 60_000,
                isAllowed = { true },
            )
            val load = async(Dispatchers.Default) { loader.load("https://slow.example:${server.localPort}/a.png") }
            // wall-clock: waits for the connection the load makes.
            assertTrue(accepted.await(10, TimeUnit.SECONDS), "the load never connected")
            // wall-clock: long enough for a load that was going to fail on its own to have done so.
            Thread.sleep(500)
            assertTrue(load.isActive, "the load ended before it was cancelled")
            val started = System.nanoTime()
            load.cancelAndJoin()
            // wall-clock: how soon a cancelled load ends is the behaviour under test.
            assertTrue((System.nanoTime() - started) / 1_000_000 < 5_000, "the cancelled load held its connection")
            holder.interrupt()
        }
    }

    /**
     * ⚠⚠ A host written to decode into this device's address is judged as that address. The client
     * connects to a literal address without a lookup, so the text as written must not be what is
     * checked, even where a resolver answers any made-up name with a public address.
     */
    @Test
    fun aHostDisguisingThisDevicesAddressIsRefused() {
        val anyNameIsPublic: (String) -> List<InetAddress> = { host ->
            if (host == "127.0.0.1") listOf(address("127.0.0.1")) else listOf(address("93.184.216.34"))
        }
        val loader = DesktopMailImages(anyNameIsPublic, send = { _, _ -> error("nothing is sent") }, deadlineMs = 1_000)
        for (source in listOf("https://%31%32%37.0.0.1/a.png", "https://１２７。０。０。１/a.png")) {
            assertFalse(loader.allowed(source), source)
        }
    }

    /** ⚠ A socket refuses an address the check refuses, whatever route led the client to it. */
    @Test
    fun aCheckedSocketNeverConnectsToThisDevice() {
        ServerSocket(0, 1, address("127.0.0.1")).use { server ->
            server.soTimeout = 300
            val sockets = DesktopMailImages.CheckedSockets(DesktopMailImages::isPublic)
            assertFailsWith<SocketException> { sockets.createSocket().connect(InetSocketAddress(address("127.0.0.1"), server.localPort)) }
            assertFailsWith<SocketException> { sockets.createSocket(address("127.0.0.1"), server.localPort) }
            assertFailsWith<SocketTimeoutException> { server.accept() }
        }
    }

    /**
     * The loader's sockets are checked ones: an address that passed the check and the lookup is
     * still refused at the socket when it no longer passes (here, from the third check on).
     */
    @Test
    fun theLoadersSocketsAreChecked() {
        ServerSocket(0, 1, address("127.0.0.1")).use { server ->
            server.soTimeout = 300
            var checks = 0
            val loader = DesktopMailImages(
                resolve = { listOf(address("127.0.0.1")) },
                send = null,
                deadlineMs = 5_000,
                isAllowed = { ++checks <= 2 },
            )
            assertNull(runBlocking { loader.load("https://img.example:${server.localPort}/a.png") })
            assertTrue(checks >= 3, "the socket was not checked")
            assertFailsWith<SocketTimeoutException> { server.accept() }
        }
    }

    @Test
    fun readingStopsPastTheCap() {
        assertEquals(10, DesktopMailImages.readAtMost(ByteArrayInputStream(ByteArray(10)), 10)?.size)
        assertNull(DesktopMailImages.readAtMost(ByteArrayInputStream(ByteArray(11)), 10))
    }

    /** ⚠ A small file that describes a huge image is refused from its header, before any pixel. */
    @Test
    fun anImageTooLargeToHoldIsNotDecoded() {
        val png = Image.makeFromBitmap(Bitmap().apply { allocN32Pixels(2, 2) }).encodeToData(EncodedImageFormat.PNG)!!.bytes
        assertNotNull(DesktopMailImages.decode(png))

        val huge = withSize(png, 5_000, 5_000)
        // The header is read as that size: the refusal is the size check, not a broken file.
        Codec.makeFromData(Data.makeFromBytes(huge)).use { assertEquals(5_000, it.width) }
        assertNull(DesktopMailImages.decode(huge))
        assertNull(DesktopMailImages.decode(ByteArray(64) { 7 }))
    }

    /** [png] with its IHDR width and height replaced, and the chunk's CRC made right again. */
    private fun withSize(png: ByteArray, width: Int, height: Int): ByteArray {
        val out = png.copyOf()
        // Signature (8), IHDR length (4), "IHDR" (4), then width and height.
        ByteBuffer.wrap(out, 16, 8).putInt(width).putInt(height)
        val crc = CRC32().apply { update(out, 12, 17) }
        ByteBuffer.wrap(out, 29, 4).putInt(crc.value.toInt())
        return out
    }
}
