package org.tenshu.core.common.transport

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.transport.FakeSocketProxies.writeFrame
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * [UnixSocketTaskTransport.ping] — a hello re-sent on the open connection, the store-free liveness
 * check `ControlReachability` asks when a call goes overdue (`core-client-resubscription.md` §4.10).
 *
 * ⚠⚠ What it must never do is queue behind calls: the store-read probe it replaces did exactly that,
 * and read a busy Control as an unreachable one.
 */
class UnixSocketPingTest {

    private fun newSocketPath(tag: String): String =
        Files.createTempDirectory("uds-ping-$tag").resolve("t.sock").toAbsolutePath().toString()

    private fun connectedTransport(socketPath: String): UnixSocketTaskTransport {
        val transport = UnixSocketTaskTransport(TestProxy().parser, socketPath)
        // The fake has bound its socket before `serve` returns, so the first bind connects.
        transport.bind()
        check(transport.isConnected) { "transport never connected" }
        return transport
    }

    /** A busy Control: a call it has not answered yet must not hold up the ping. */
    @Test
    fun thePingIsAnsweredWhileACallIsStillOutstanding() = runBlocking {
        val socketPath = newSocketPath("busy")
        val release = CountDownLatch(1)
        val server = FakeSocketProxies.correlatedEcho(socketPath, release)
        val transport = connectedTransport(socketPath)
        try {
            assertEquals("hi", transport.call("hi".encodeToByteArray()).decodeToString())
            val held = async(Dispatchers.IO) { transport.call("hold".encodeToByteArray()) }

            assertEquals(true, withTimeout(3_000) { transport.ping() })

            release.countDown()
            assertEquals("hold", withTimeout(3_000) { held.await() }.decodeToString())
        } finally {
            release.countDown()
            transport.unbind()
            server.stop()
        }
    }

    /** A frozen Control never answers; its death ends the ping as `false`, and nothing leaks into a later hello. */
    @Test
    fun aFrozenProxyNeverAnswersAndItsDeathEndsThePing() = runBlocking {
        val socketPath = newSocketPath("frozen")
        val frozen = AtomicBoolean(false)
        val pingArrived = CompletableDeferred<Unit>()
        val server = FakeSocketProxies.serve(socketPath, "FreezableProxy") { ch, frame, _ ->
            when (frame.type) {
                StreamFramer.TYPE_HELLO ->
                    if (frozen.get()) pingArrived.complete(Unit)
                    else ch.writeFrame(StreamFramer.helloBody(StreamFramer.WIRE_REVISION), StreamFramer.TYPE_HELLO)
                StreamFramer.TYPE_CORRELATED_REQUEST -> {
                    val (id, body) = StreamFramer.unpackTagged(frame.payload)
                    ch.writeFrame(StreamFramer.packTagged(id, body), StreamFramer.TYPE_CORRELATED_RESPONSE)
                }
                else -> Unit
            }
        }
        val transport = connectedTransport(socketPath)
        try {
            transport.call("negotiate".encodeToByteArray())
            frozen.set(true)

            val ping = async(Dispatchers.IO) { transport.ping() }
            withTimeout(3_000) { pingArrived.await() }
            assertNull(withTimeoutOrNull(500) { ping.await() }, "a frozen proxy does not answer")

            thread(isDaemon = true) { server.stop() }
            assertEquals(false, withTimeout(5_000) { ping.await() }, "the channel died: gone")
        } finally {
            transport.unbind()
            server.stop()
        }
    }

    /** Before any hello exchange there is nothing to repeat: no answer, so the caller falls back. */
    @Test
    fun aChannelNotYetNegotiatedHasNoPing() = runBlocking {
        val socketPath = newSocketPath("fresh")
        val server = FakeSocketProxies.correlatedEcho(socketPath)
        val transport = connectedTransport(socketPath)
        try {
            assertNull(transport.ping())
        } finally {
            transport.unbind()
            server.stop()
        }
    }
}
