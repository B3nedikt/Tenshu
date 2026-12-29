package org.tenshu.core.common.request

import org.tenshu.core.Data
import org.tenshu.core.common.impl.OperationDto
import org.tenshu.core.common.util.toInteger
import org.tenshu.core.request.RequestChain
import org.tenshu.core.schema.OperationSchema
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.random.Random

interface ExecutableRequestChain {

    val streamId: Long

    /** This chain with a freshly minted [streamId] — see [mintStreamId]. */
    fun createStreamId(): RequestChain
}

val RequestChain.streamId get() = (this as ExecutableRequestChain).streamId

fun RequestChain.createStreamId() = (this as ExecutableRequestChain).createStreamId()

/**
 * Appends the stream op [schema] with [params], plus a fresh stream id under [streamIdParam], to this
 * chain: the shape of every stream op called straight on a service (`downloadProgress(regionId)`,
 * `peopleIndexChanges()`, `contentFetchProgress(…)`).
 */
fun RequestChain.addStreamOperation(
    schema: OperationSchema,
    streamIdParam: String,
    params: Map<String, Data> = emptyMap(),
): RequestChain {
    val streamIdChain = createStreamId()
    val streamId = streamIdChain.streamId
    return streamIdChain.addArray(
        OperationDto(params = params + (streamIdParam to streamId.toInteger()), schema = schema)
    )
}

/**
 * A new stream id, never handed out before in this process.
 *
 * ⚠⚠ **One subscription, one id — never derived from what the stream reads.** It used to be the
 * callstack's hash, so every observer of one chain in a session had the same id, and the client
 * shared one interactor between them (`DefaultInteractorProvider`). That interactor counted
 * *registered callbacks*, not the observers it had been handed to, so an observer handed it while
 * another was live, which registered only after the last registered one had left, registered on a
 * closed stream: no start, no element, no end — a read that stayed silent for good. Every per-device
 * preference read in Photos observes one chain (`deviceSettings`) and is re-subscribed together with
 * the others on each sync-health cue, which is that race on every sync (`docs/tech-debt.md`, "Two
 * identical observers in one session share a stream id"; `IdenticalObserversStreamIdTest`). The hash
 * also joined *different* streams: every stream op on a service's empty chain hashed to `1`.
 *
 * Nothing needs an id to be derivable: the proxy reads it off the start op (`Stream.Params.STREAM_ID`)
 * and keys the subscription by it, and the client keeps the start callstack, id included, for its
 * replay after a proxy restart (`DefaultInteractorProvider.resubscribeAll`).
 *
 * A counter from a random base, so ids never repeat within a process, and two processes that ever
 * shared a proxy session would not start on the same ids. ⚠ Kept below 2^53: an id is a `TInteger` on
 * the wire and must survive a JavaScript number.
 */
@OptIn(ExperimentalAtomicApi::class)
fun mintStreamId(): Long = nextStreamId.incrementAndFetch()

@OptIn(ExperimentalAtomicApi::class)
private val nextStreamId = AtomicLong(Random.nextLong(1L, 1L shl 48))
