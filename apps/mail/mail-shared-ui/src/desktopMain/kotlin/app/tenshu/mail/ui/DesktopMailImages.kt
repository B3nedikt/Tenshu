package app.tenshu.mail.ui

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import java.io.InputStream
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.net.URI
import java.net.UnknownHostException
import java.time.Duration
import javax.net.SocketFactory
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.skia.Codec
import org.jetbrains.skia.Data
import org.jetbrains.skia.Image
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode
import org.jetbrains.skia.Surface
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.tenshu.mail.MailHtml

/**
 * [MailImages] over OkHttp and Skia. What one fetch may do:
 * - `https` only, to a host whose every address is public ([isPublic]): a mail cannot make this
 *   device send requests into its own network (a router's admin page, a local service);
 * - ⚠⚠ connect only to an address that check passed: the client's one lookup is [checkedAddresses]
 *   itself, so a name that answers with a public address first and a private one next is refused
 *   at the lookup the connection uses, rather than checked once and resolved again; the host is
 *   checked as the client reads it, and every socket refuses such an address too ([CheckedSockets]);
 * - straight to that host, never through a proxy, which would connect somewhere the check did not;
 * - no cookies, no `Referer`, and a generic `User-Agent`;
 * - at most [MAX_REDIRECTS] redirects, each checked as the first request was;
 * - at most [MAX_BYTES] read, all of it within [deadlineMs], and no further once the conversation
 *   closes ([Calls]);
 * - an image of at most [MAX_PIXELS] pixels decoded, the size read from its header before any
 *   pixel is, and kept at no more than [MAX_EDGE] on its longer side ([decode]).
 */
class DesktopMailImages internal constructor(
    private val resolve: (String) -> List<InetAddress>,
    send: ((String, Calls) -> Answer)?,
    private val deadlineMs: Long,
    private val isAllowed: (InetAddress) -> Boolean = ::isPublic,
) : MailImages {

    constructor() : this(
        resolve = { host -> InetAddress.getAllByName(host).toList() },
        send = null,
        deadlineMs = DEADLINE_MS,
    )

    private val send: (String, Calls) -> Answer = send ?: ::httpsGet

    /** One response: its status, its `Location`, and its body, which the caller closes. */
    internal class Answer(val status: Int, val location: String?, val body: InputStream?)

    /** The requests one load has made, so that ending the load ends the one in flight. */
    internal class Calls {
        private val cancels = mutableListOf<() -> Unit>()
        private var cancelled = false

        @Synchronized
        fun register(cancel: () -> Unit) {
            if (cancelled) cancel() else cancels += cancel
        }

        @Synchronized
        fun cancel() {
            cancelled = true
            cancels.forEach { it() }
        }
    }

    override suspend fun load(source: String): ImageBitmap? = try {
        withTimeoutOrNull(deadlineMs) {
            val calls = Calls()
            coroutineScope {
                // ⚠ A blocked socket read does not end on an interrupt; cancelling its call does.
                // Undispatched, so it is waiting before the fetch starts.
                val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
                    try { awaitCancellation() } finally { calls.cancel() }
                }
                try {
                    runInterruptible(Dispatchers.IO) { fetch(source, calls)?.let(::decode) }
                } finally {
                    watcher.cancel()
                }
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    override suspend fun decode(bytes: ByteArray): ImageBitmap? = try {
        runInterruptible(Dispatchers.Default) { Companion.decode(bytes) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /** The bytes at [source], following checked redirects, or `null`. */
    internal fun fetch(source: String, calls: Calls = Calls()): ByteArray? {
        var target = source
        repeat(MAX_REDIRECTS + 1) {
            if (!allowed(target)) return null
            val answer = send(target, calls)
            answer.body.use { body ->
                when (answer.status) {
                    in 200..299 -> return body?.let { readAtMost(it, MAX_BYTES) }
                    301, 302, 303, 307, 308 -> target = URI(target).resolve(answer.location ?: return null).toString()
                    else -> return null
                }
            }
        }
        return null
    }

    /** [host]'s addresses when every one of them may be reached, else `null`. */
    internal fun checkedAddresses(host: String): List<InetAddress>? {
        val addresses = runCatching { resolve(host) }.getOrNull() ?: return null
        return addresses.takeIf { it.isNotEmpty() && it.all(isAllowed) }
    }

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns { host -> checkedAddresses(host) ?: throw UnknownHostException("$host is not a public host") }
            // Every socket refuses an address the check would: whatever route the client takes
            // (a literal host, a pooled connection, a fallback), it reaches only such addresses.
            .socketFactory(CheckedSockets(isAllowed))
            .proxy(Proxy.NO_PROXY)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(Duration.ofSeconds(10))
            .readTimeout(Duration.ofSeconds(20))
            .callTimeout(Duration.ofMillis(deadlineMs))
            .build()
    }

    private fun httpsGet(target: String, calls: Calls): Answer {
        val call = client.newCall(
            Request.Builder().url(target)
                .header("User-Agent", "Mozilla/5.0")
                .header("Accept", "image/*")
                .build(),
        )
        calls.register(call::cancel)
        val response = call.execute()
        // Closing the body's stream releases the response.
        return Answer(response.code, response.header("Location"), response.body.byteStream())
    }

    /** Whether [target] is an `https` image source whose host resolves only to public addresses. */
    internal fun allowed(target: String): Boolean {
        if (MailHtml.safeImageSource(target) != target) return false
        // ⚠⚠ The host as the client will connect to it: it decodes percent-escapes and maps
        // full-width digits and dots, and a host that comes out as a literal address is connected
        // to without a lookup, so the text as written is not what may be checked.
        val host = target.toHttpUrlOrNull()?.host?.removePrefix("[")?.removeSuffix("]") ?: return false
        if (host.isEmpty()) return false
        return checkedAddresses(host) != null
    }

    /** Sockets that refuse to connect to an address [isAllowed] refuses. */
    internal class CheckedSockets(private val isAllowed: (InetAddress) -> Boolean) : SocketFactory() {
        override fun createSocket(): Socket = object : Socket() {
            override fun connect(endpoint: SocketAddress, timeout: Int) {
                val address = (endpoint as? InetSocketAddress)?.address
                if (address == null || !isAllowed(address)) throw SocketException("$endpoint is not a public address")
                super.connect(endpoint, timeout)
            }
        }

        override fun createSocket(host: String, port: Int): Socket =
            createSocket().apply { connect(InetSocketAddress(host, port)) }

        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
            createSocket().apply { bind(InetSocketAddress(localHost, localPort)); connect(InetSocketAddress(host, port)) }

        override fun createSocket(host: InetAddress, port: Int): Socket =
            createSocket().apply { connect(InetSocketAddress(host, port)) }

        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
            createSocket().apply { bind(InetSocketAddress(localAddress, localPort)); connect(InetSocketAddress(address, port)) }
    }

    internal companion object {
        const val MAX_REDIRECTS = 3
        const val MAX_BYTES = 5 * 1024 * 1024
        const val MAX_PIXELS = MailImageBounds.MAX_PIXELS

        /** The longer side an image is kept at: twice the 800 dp it is drawn at, at most. */
        const val MAX_EDGE = MailImageBounds.MAX_EDGE

        /** How long one image may take, redirects and body included. */
        const val DEADLINE_MS = 30_000L

        /** An address on the internet: not this device, its network, or a reserved range. */
        fun isPublic(address: InetAddress): Boolean {
            if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
                address.isSiteLocalAddress || address.isMulticastAddress
            ) {
                return false
            }
            val bytes = address.address
            if (address is Inet6Address) {
                val first = ((bytes[0].toInt() and 0xFF) shl 8) or (bytes[1].toInt() and 0xFF)
                val second = ((bytes[2].toInt() and 0xFF) shl 8) or (bytes[3].toInt() and 0xFF)
                // Unique local fc00::/7; 6to4 2002::/16 and NAT64 64:ff9b::/96 and 64:ff9b:1::/48,
                // which carry an IPv4 address a gateway may turn into one of this network's.
                if ((bytes[0].toInt() and 0xFE) == 0xFC || first == 0x2002 || (first == 0x0064 && (second == 0xFF9B))) return false
                // An IPv4 address mapped or embedded in IPv6 is judged as that address.
                val mapped = bytes.copyOfRange(0, 10).all { it == 0.toByte() } &&
                    ((bytes[10] == 0xFF.toByte() && bytes[11] == 0xFF.toByte()) || (bytes[10] == 0.toByte() && bytes[11] == 0.toByte()))
                if (mapped) return isPublic(InetAddress.getByAddress(bytes.copyOfRange(12, 16)))
                return true
            }
            val a = bytes[0].toInt() and 0xFF
            val b = bytes[1].toInt() and 0xFF
            // 0/8, carrier-grade NAT 100.64/10, benchmarking 198.18/15, and 240/4 and above.
            return !(a == 0 || (a == 100 && b in 64..127) || (a == 198 && (b == 18 || b == 19)) || a >= 240)
        }

        /** At most [max] bytes of [input], or `null` if there are more. */
        fun readAtMost(input: InputStream, max: Int): ByteArray? {
            val bytes = input.readNBytes(max + 1)
            return if (bytes.size > max) null else bytes
        }

        /**
         * [bytes] as an image no longer than [MAX_EDGE] on either side, or `null`. ⚠ The size comes
         * from the header before any pixel is decoded: a small file can describe an image too large
         * to hold. ⚠ The decode is Skia's alone: no other decoder is handed a sender's bytes.
         */
        fun decode(bytes: ByteArray): ImageBitmap? {
            val codec = runCatching { Codec.makeFromData(Data.makeFromBytes(bytes)) }.getOrNull() ?: return null
            codec.use {
                if (it.width <= 0 || it.height <= 0 || it.width.toLong() * it.height > MAX_PIXELS) return null
            }
            return runCatching {
                Image.makeFromEncoded(bytes).use { image ->
                    val edge = maxOf(image.width, image.height)
                    if (edge <= MAX_EDGE) return@runCatching image.toComposeImageBitmap()
                    val scale = MAX_EDGE.toFloat() / edge
                    val width = (image.width * scale).roundToInt().coerceAtLeast(1)
                    val height = (image.height * scale).roundToInt().coerceAtLeast(1)
                    Surface.makeRasterN32Premul(width, height).use { surface ->
                        surface.canvas.drawImageRect(
                            image,
                            Rect.makeWH(image.width.toFloat(), image.height.toFloat()),
                            Rect.makeWH(width.toFloat(), height.toFloat()),
                            SamplingMode.LINEAR,
                            null,
                            true,
                        )
                        surface.makeImageSnapshot().use { it.toComposeImageBitmap() }
                    }
                }
            }.getOrNull()
        }
    }
}
