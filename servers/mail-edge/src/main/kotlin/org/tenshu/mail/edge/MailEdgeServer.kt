package org.tenshu.mail.edge

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The edge's listening socket: one thread per session, at most [EdgeConfig.maxSessions] at once.
 * Postfix's own process limit bounds how many proxy sessions it opens; past this one, a session gets
 * [Replies.BUSY] and is closed, which Postfix turns into a `451` for its client.
 */
class MailEdgeServer(
    private val config: EdgeConfig,
    private val registry: EdgeRegistry,
    private val delivery: Delivery,
    private val floodCap: FloodCap,
) : AutoCloseable {

    private val server = ServerSocket(config.port, 128, InetAddress.getByName(config.bindHost))
    private val sessions = Semaphore(config.maxSessions)
    private val threadIds = AtomicInteger()
    private val pool: ExecutorService = Executors.newCachedThreadPool { r ->
        Thread(r, "smtp-session-${threadIds.incrementAndGet()}").apply { isDaemon = true }
    }
    private val acceptor = Thread(::acceptLoop, "smtp-accept").apply { isDaemon = true }

    /** The port bound; [EdgeConfig.port] `0` picks a free one (tests). */
    val port: Int get() = server.localPort

    fun start(): MailEdgeServer {
        acceptor.start()
        EdgeLog.started(config, port)
        return this
    }

    private fun acceptLoop() {
        while (!server.isClosed) {
            val socket: Socket = try {
                server.accept()
            } catch (e: SocketException) {
                return
            }
            if (!sessions.tryAcquire()) {
                EdgeLog.busy()
                runCatching {
                    socket.getOutputStream().write((Replies.BUSY.line() + "\r\n").toByteArray())
                    socket.close()
                }
                continue
            }
            pool.execute {
                try {
                    SmtpSession(socket, config, registry, delivery, floodCap).run()
                } finally {
                    sessions.release()
                }
            }
        }
    }

    override fun close() {
        runCatching { server.close() }
        pool.shutdownNow()
        pool.awaitTermination(5, TimeUnit.SECONDS)
    }
}
