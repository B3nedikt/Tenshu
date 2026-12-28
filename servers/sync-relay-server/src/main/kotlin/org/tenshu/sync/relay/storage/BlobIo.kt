package org.tenshu.sync.relay.storage

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/**
 * The threads blob reads, writes and deletes run on.
 *
 * ⚠⚠ [BlobStore] is blocking, and on S3 every call is a network round trip. Ktor's Netty engine runs
 * handlers on a pool the size of the CPU count, so a handler calling the store directly parks one of
 * the two or so threads the whole relay answers on: a few slow downloads stop sync for every realm.
 * A route that reaches the store does so under one of these.
 *
 * ⚠ Two pools, so anonymous share readers can only ever use up their own: however many there are, an
 * authenticated device's upload or download still finds a thread.
 */
object BlobIo {
    /** Authenticated content and share writes, operator and closure work, and the scheduled sweeps. */
    val trusted: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(32, "blob-io")

    /** `GET /share/{id}/chunk/{i}`, which carries no credential. */
    val anonymous: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(8, "blob-io-anonymous")

    /** `/health` alone, so a probe waits for the store and never for someone's downloads. It runs one at a time. */
    val health: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1, "blob-io-health")
}
