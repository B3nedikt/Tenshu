package org.tenshu.mail.proxy.imap

/**
 * How the connection to an IMAP server is protected (`docs/proposals/mail-private-email-service.md`
 * §3.11 *The IMAP client*).
 */
enum class ImapSecurity {
    /** TLS from the first byte, usually port 993. */
    TLS,

    /** A plain connection upgraded with `STARTTLS` before any login, usually port 143. */
    STARTTLS,

    /**
     * No TLS at all. ⚠ Only to a loopback address, where the server is a program on this machine
     * (Proton Mail Bridge, a test server): the connector refuses it for any other host.
     */
    NONE,
}

/**
 * The bytes of one connection to an IMAP server. The protocol is [ImapClient]'s; a transport only
 * moves bytes, so the client is the same on every platform and a test can script the server.
 */
interface ImapTransport {
    /** Reads up to [length] bytes into [into] from [offset]; returns how many, or -1 at the end. */
    suspend fun read(into: ByteArray, offset: Int, length: Int): Int

    suspend fun write(bytes: ByteArray)

    /**
     * Upgrades this connection to TLS in place, checking the server's certificate against the host
     * name it was opened to. Called once, right after the server agreed to `STARTTLS`.
     */
    suspend fun startTls()

    fun close()
}

/** Opens [ImapTransport]s. The platform's own, or a test's. */
fun interface ImapConnector {
    /**
     * Connects to [host] on [port], with TLS already negotiated when [security] is
     * [ImapSecurity.TLS]. Throws [ImapException] with [ImapException.Reason.INSECURE] for
     * [ImapSecurity.NONE] to a host that is not this machine.
     */
    suspend fun connect(host: String, port: Int, security: ImapSecurity): ImapTransport
}
