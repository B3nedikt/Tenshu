package org.tenshu.sync.relay.routing

import io.ktor.http.ContentType
import io.ktor.server.netty.NettyApplicationCall
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.routing.RoutingCall
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull

/**
 * How many large response bodies may be in memory at once, for one client network and in all.
 *
 * ⚠⚠ A rate limit does not bound this: a client that asks and then reads slowly keeps every body it asked for on the
 * heap until it has read them. A caller holds a slot from before the body is read until the engine has taken all of it.
 *
 * ⚠ One that finds none free waits for up to [waitMs], which costs no body: many people opening one link at once is
 * ordinary, and a viewer gives the whole download up on the first refusal. At `0` it does not wait.
 */
internal class BodySlots(private val perClient: Int, total: Int, private val waitMs: Long) {
    private class Client(permits: Int) {
        val slots = Semaphore(permits)

        /** Requests holding or waiting for a slot: at none, the entry goes. */
        var users = 0
    }

    private val all = Semaphore(total)
    private val clients = HashMap<String, Client>()

    /** Runs [block] holding a slot for [client]. @return false if none came free in time, and [block] did not run. */
    suspend fun withSlot(client: String, block: suspend () -> Unit): Boolean {
        val mine = synchronized(clients) { clients.getOrPut(client) { Client(perClient) }.also { it.users++ } }
        var heldMine = false
        var heldOfAll = false
        try {
            if (waitMs == 0L) {
                heldMine = mine.slots.tryAcquire()
                heldOfAll = heldMine && all.tryAcquire()
            } else {
                // ⚠ Recorded inside: the time may run out just after a permit was granted, and the answer is then null too.
                withTimeoutOrNull(waitMs) {
                    mine.slots.acquire()
                    heldMine = true
                    all.acquire()
                    heldOfAll = true
                }
            }
            if (!heldOfAll) return false
            block()
            return true
        } finally {
            if (heldOfAll) all.release()
            if (heldMine) mine.slots.release()
            synchronized(clients) { if (--mine.users == 0) clients.remove(client) }
        }
    }
}

/** Answers [call] with [bytes] and returns when they have left the relay's memory: what a [BodySlots] slot is held for. */
internal suspend fun respondHeld(call: RoutingCall, contentType: ContentType, bytes: ByteArray) {
    var body: ByteWriteChannel? = null
    // In pieces, each waiting until the client took enough of the ones before.
    call.respondBytesWriter(contentType, contentLength = bytes.size.toLong()) {
        body = this
        for (from in bytes.indices step BODY_PIECE_BYTES) {
            writeFully(bytes, from, minOf(from + BODY_PIECE_BYTES, bytes.size))
            flush()
        }
    }
    awaitTaken(call, body)
}

/**
 * Suspends until the engine has handed all of [body] to the connection, or the connection is gone.
 *
 * ⚠⚠ The response call returns with up to 2 MiB still in the engine's buffers: a whole chunk as clients cut them, so
 * without this a [BodySlots] slot would be free again with its body still in memory. ⚠ Nothing tells a channel that was
 * already closed that its client left, hence the look at the connection; the engine closes one that takes nothing for
 * its write timeout (10 s).
 */
private suspend fun awaitTaken(call: RoutingCall, body: ByteWriteChannel?) {
    val unread = body as? ByteReadChannel ?: return
    val connection = (call.pipelineCall.engineCall as? NettyApplicationCall)?.context?.channel()
    while (!unread.isClosedForRead && connection?.isActive != false) delay(BODY_TAKEN_POLL_MS)
}

private const val BODY_TAKEN_POLL_MS: Long = 20

/** How much of a body is handed to the engine at a time. */
private const val BODY_PIECE_BYTES: Int = 64 * 1024

/** A viewer reads one chunk at a time; this leaves room for several behind one address. */
internal const val MAX_SHARE_BODIES_PER_CLIENT: Int = 8

/** 256 MiB of chunks at [MAX_SHARE_CHUNK_BYTES], and up to 2 MiB more for each in the engine. */
internal const val MAX_SHARE_BODIES: Int = 32

internal const val SHARE_BODY_WAIT_MS: Long = 20_000
