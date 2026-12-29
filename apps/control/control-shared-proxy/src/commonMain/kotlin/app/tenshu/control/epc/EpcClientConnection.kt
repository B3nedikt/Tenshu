package app.tenshu.control.epc

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import org.tenshu.core.Data
import org.tenshu.core.common.parser.BinarySerializer
import org.tenshu.core.common.proxy.ClientConnection

/**
 * The proxy's [ClientConnection] for an EPC-paired client (`epc:<sessionId>`). When an op on this
 * client's session registers an observer/stream and it fires, the proxy's `StreamRegistry` calls
 * [send]; this serialises the pushed [Data] and routes it (via [EpcCallbackRouter]) into the session's
 * `EpcRendezvousAcceptor.pushCallback`, which seals it onto the relay as a CALLBACK frame the client's
 * `EpcRendezvousChannel.onCallback` then receives.
 *
 * Serialisation matches the other transports' push path (`UnixSocketClientConnection.send` →
 * `serializer.serialize(data)`, inline bytes, no OOB tokeniser — the EPC seal carries everything),
 * so the client parses it with the same `BinaryParser`. A **single ordered consumer** drains the
 * outbound queue so a stream's initial value and later updates reach the app in emission order (the
 * acceptor's seal counter would otherwise be assigned in whatever order racing pushes sealed).
 *
 * ⚠⚠ **A push that fails is dropped, and the consumer carries on.** The route appends to the relay,
 * so it throws whenever the relay refuses the frame (too large, the direction's frame cap) or cannot
 * be reached. The consumer's scope has no exception handler: a failure that left the loop would
 * reach the platform's default handler (a crash of Control on Android) and would end the only
 * consumer, leaving every later push of the session queued and never sent. A cancellation that is
 * not this consumer's own (the HTTP call's, say) is a failed push like any other.
 *
 * There is no retry. A failing push already holds the queue, and the acceptor's seal lock with it,
 * until the HTTP client gives up; retrying would multiply that wait for every push behind it.
 *
 * Nothing resends a dropped push, so what it costs the paired app depends on what it carried:
 *  - a stream's **signal** is made good by the next one, if a later write produces one;
 *  - a **changed row** is made good the next time that same row changes, since a change carries the
 *    whole row;
 *  - a **removal**, or the rows of a dropped **initial value**, are not: the proxy has already
 *    recorded the new state as sent, so the app's copy stays wrong until it **subscribes again**;
 *  - a stream's **end** is not either: the app is never told the proxy closed the stream.
 *
 * ⚠ Dropping keeps the session only where the relay refused one frame. The dropped frame was sealed
 * before the append failed, so its sequence number is skipped, and `EpcSession.open` asks only for
 * an increasing sequence. With the relay unreachable the acceptor's own poll fails too and ends the
 * hosting, which unregisters the route.
 */
class EpcClientConnection(
    private val clientId: String,
    private val router: EpcCallbackRouter,
    private val serializer: BinarySerializer,
) : ClientConnection {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val outbound = Channel<ByteArray>(Channel.UNLIMITED)

    init {
        scope.launch {
            for (bytes in outbound) {
                try {
                    // Look up per-push: a torn-down session unregisters, after which pushes drop.
                    router.route(clientId)?.invoke(bytes)
                } catch (e: Throwable) {
                    // Only this consumer's own cancellation may end it. A CancellationException
                    // from inside the push with the consumer still active is a failed push.
                    if (e is CancellationException) currentCoroutineContext().ensureActive()
                    // ⚠ The class name only. The failure's message and cause can carry the relay
                    // URL, and that URL contains the session id.
                    println("[epc-push] push dropped: ${e::class.simpleName}")
                }
            }
        }
    }

    override fun init() {}

    override fun send(data: Data) {
        // Serialise on the calling (stream-registry) thread to capture the value at emission time,
        // then hand off to the ordered consumer. trySend never blocks on an UNLIMITED channel.
        outbound.trySend(serializer.serialize(data))
    }

    override fun destroy() {
        outbound.close()
        scope.cancel()
    }
}
