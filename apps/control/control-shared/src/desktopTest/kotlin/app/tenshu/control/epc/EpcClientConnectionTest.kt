package app.tenshu.control.epc

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.tenshu.core.Data
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.createTestContext
import org.tenshu.core.common.parser.BinaryParser
import org.tenshu.core.common.parser.BinarySerializer
import org.tenshu.core.core.dataFactory
import org.tenshu.core.core.schemaProvider
import org.tenshu.core.toTString
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * The proxy-side EPC server-push connection: `send(Data)` serialises with the same `BinarySerializer`
 * the other transports use and routes the bytes (in emission order) to the session's push fn, which a
 * paired app parses with the same `BinaryParser`.
 */
class EpcClientConnectionTest {

    private val context = createTestContext(createSyntheticTestRegistry())
    private val serializer = BinarySerializer()
    private val parser = BinaryParser(context.schemaProvider(), context.dataFactory())

    @Test
    fun serializes_and_routes_pushes_in_emission_order() = runBlocking {
        val clientId = "epc:abc"
        val router = EpcCallbackRouter()
        val received = Channel<ByteArray>(Channel.UNLIMITED)
        router.register(clientId) { received.trySend(it); true }
        val connection = EpcClientConnection(clientId, router, serializer)

        val first = "first".toTString(context)
        val second = "second".toTString(context)
        connection.send(first)
        connection.send(second)

        val r1 = withTimeout(5_000) { received.receive() }
        val r2 = withTimeout(5_000) { received.receive() }

        // Each push is exactly the serialized Data, delivered in emission order…
        assertContentEquals(serializer.serialize(first), r1)
        assertContentEquals(serializer.serialize(second), r2)
        // …and round-trips back through the same BinaryParser the client uses.
        assertContentEquals(r1, serializer.serialize(parser.parse<Data>(r1)))

        connection.destroy()
    }

    @Test
    fun drops_pushes_when_no_route_is_registered() = runBlocking {
        // Unregistered clientId → the consumer finds no route and drops the push (no crash).
        val connection = EpcClientConnection("epc:none", EpcCallbackRouter(), serializer)
        connection.send("ignored".toTString(context))
        connection.destroy()
    }

    @Test
    fun a_push_that_throws_does_not_stop_the_pushes_behind_it() = runBlocking {
        // The route seals onto the relay, so it throws whenever the append does: the device is
        // offline, or the relay answers an error. One failed push must cost that push alone.
        val clientId = "epc:abc"
        val router = EpcCallbackRouter()
        val received = Channel<ByteArray>(Channel.UNLIMITED)
        val attempts = AtomicInteger()
        router.register(clientId) { bytes ->
            // The 2nd and 4th pushes fail; the others must arrive, and in emission order. The 4th
            // fails with a cancellation that is not the consumer's own, as a cancelled HTTP call
            // would: it must not be taken for the connection being destroyed.
            when (attempts.incrementAndGet()) {
                2 -> throw IllegalStateException("append failed")
                4 -> throw CancellationException("the call was cancelled, not the consumer")
            }
            received.trySend(bytes)
            true
        }
        val connection = EpcClientConnection(clientId, router, serializer)

        val values = listOf("one", "two", "three", "four", "five").map { it.toTString(context) }
        values.forEach(connection::send)

        for (expected in listOf(values[0], values[2], values[4])) {
            assertContentEquals(serializer.serialize(expected), withTimeout(5_000) { received.receive() })
        }
        assertEquals(5, attempts.get())

        connection.destroy()
    }

    @Test
    fun destroy_ends_the_consumer_even_with_pushes_still_queued() = runBlocking {
        // A closed channel still hands out what it buffered, so a consumer that survived its own
        // cancellation would go on to push the queued values of a connection that is gone.
        val clientId = "epc:abc"
        val router = EpcCallbackRouter()
        val attempts = AtomicInteger()
        val firstStarted = CompletableDeferred<Unit>()
        val firstCancelled = CompletableDeferred<Unit>()
        router.register(clientId) {
            if (attempts.incrementAndGet() == 1) {
                firstStarted.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    firstCancelled.complete(Unit)
                }
            }
            true
        }
        val connection = EpcClientConnection(clientId, router, serializer)

        connection.send("in flight".toTString(context))
        withTimeout(5_000) { firstStarted.await() }
        connection.send("queued".toTString(context))
        connection.send("queued too".toTString(context))

        connection.destroy()

        withTimeout(5_000) { firstCancelled.await() }
        // Long enough for a surviving consumer to drain two buffered values.
        delay(300)
        assertEquals(1, attempts.get())
    }
}
