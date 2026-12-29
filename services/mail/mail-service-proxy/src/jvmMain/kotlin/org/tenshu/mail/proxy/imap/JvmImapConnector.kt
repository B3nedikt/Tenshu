package org.tenshu.mail.proxy.imap

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * [ImapConnector] over the JVM's sockets.
 *
 * ⚠⚠ TLS checks the server's certificate **and that it names [host]**
 * (`endpointIdentificationAlgorithm = "HTTPS"`): without the name check, any certificate a public
 * CA signed would do, and anyone on the path could read the password.
 * ⚠ [ImapSecurity.NONE] connects only when [host] resolves to a loopback address.
 */
class JvmImapConnector(
    private val socketFactory: SSLSocketFactory = SSLContext.getDefault().socketFactory,
    private val connectTimeoutMs: Int = 30_000,
    private val readTimeoutMs: Int = 120_000,
) : ImapConnector {
    override suspend fun connect(host: String, port: Int, security: ImapSecurity): ImapTransport =
        withContext(Dispatchers.IO) {
            val address = InetSocketAddress(host, port)
            if (address.isUnresolved) throw ImapException(ImapException.Reason.UNREACHABLE, "$host did not resolve")
            if (security == ImapSecurity.NONE && !address.address.isLoopbackAddress) {
                throw ImapException(ImapException.Reason.INSECURE, "A connection without TLS is only allowed to this machine")
            }
            val socket = Socket()
            try {
                socket.connect(address, connectTimeoutMs)
                socket.soTimeout = readTimeoutMs
                val connected = if (security == ImapSecurity.TLS) wrap(socket, host, port) else socket
                SocketTransport(connected, host, port)
            } catch (e: Throwable) {
                socket.close()
                throw translate(e)
            }
        }

    private fun wrap(socket: Socket, host: String, port: Int): SSLSocket {
        val tls = socketFactory.createSocket(socket, host, port, true) as SSLSocket
        tls.sslParameters = tls.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
        tls.startHandshake()
        return tls
    }

    private inner class SocketTransport(
        private var socket: Socket,
        private val host: String,
        private val port: Int,
    ) : ImapTransport {
        private var input: InputStream = socket.getInputStream()
        private var output: OutputStream = socket.getOutputStream()

        override suspend fun read(into: ByteArray, offset: Int, length: Int): Int = io { input.read(into, offset, length) }

        override suspend fun write(bytes: ByteArray) = io {
            output.write(bytes)
            output.flush()
        }

        override suspend fun startTls() = io {
            val tls = wrap(socket, host, port)
            socket = tls
            input = tls.inputStream
            output = tls.outputStream
        }

        override fun close() {
            try {
                socket.close()
            } catch (_: IOException) {
                // Already closed.
            }
        }

        private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) {
            try {
                block()
            } catch (e: Exception) {
                throw translate(e)
            }
        }
    }

    private fun translate(e: Throwable): Throwable = when (e) {
        is ImapException -> e
        is SocketTimeoutException -> ImapException(ImapException.Reason.TIMEOUT, "The server did not answer in time")
        is UnknownHostException -> ImapException(ImapException.Reason.UNREACHABLE, e.message ?: "Unknown host")
        is SSLException -> ImapException(ImapException.Reason.TLS, e.message ?: "TLS failed")
        is java.net.ConnectException -> ImapException(ImapException.Reason.UNREACHABLE, e.message ?: "Refused")
        is IOException -> ImapException(ImapException.Reason.IO, e.message ?: "The connection broke")
        else -> e
    }
}
