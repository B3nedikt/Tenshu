package org.tenshu.mail.edge

import java.util.concurrent.atomic.AtomicLong

/**
 * The bytes of message held in memory across every session at once, from the first `DATA` line
 * until the reply. A session charges each block as it fills it ([MessageBuffer]); past [limitBytes] the message is
 * refused with [Replies.EDGE_BUSY] and the rest of it is read and dropped, so many large messages
 * arriving together are deferred rather than exhausting the heap.
 */
class MessageMemory(val limitBytes: Long) {
    private val held = AtomicLong()

    /** Charges [bytes], or charges nothing and answers `false` when that would pass the limit. */
    fun tryReserve(bytes: Long): Boolean {
        while (true) {
            val now = held.get()
            if (now + bytes > limitBytes) return false
            if (held.compareAndSet(now, now + bytes)) return true
        }
    }

    fun release(bytes: Long) {
        held.addAndGet(-bytes)
    }

    /** What is charged now (tests). */
    val heldBytes: Long get() = held.get()
}

/**
 * One message while it is read: its bytes in blocks of [BLOCK_BYTES], each charged to [memory] whole.
 *
 * ⚠⚠ What is charged is what is held. Charging each line its length instead would let a message of empty lines hold
 * many times its charge, and the heap is sized from the charge ([EdgeConfig.messageMemoryBytes]).
 *
 * ⚠ Whoever makes one calls [discard] on every way out, an exception included, unless [take] gave the message away.
 */
class MessageBuffer(private val memory: MessageMemory, private val maxBytes: Long) {

    enum class Added { YES, TOO_BIG, NO_MEMORY }

    private val blocks = ArrayList<ByteArray>()
    private var usedInLast = 0
    private var size = 0L
    private var charged = 0L

    /** Appends [bytes] from [from] on; anything but [Added.YES] leaves the message incomplete. */
    fun add(bytes: ByteArray, from: Int): Added {
        if (size + bytes.size - from > maxBytes) return Added.TOO_BIG
        var at = from
        while (at < bytes.size) {
            if (blocks.isEmpty() || usedInLast == blocks.last().size) {
                // Never more than a whole message: a budget of exactly one message holds one.
                val block = minOf(BLOCK_BYTES.toLong(), maxBytes - charged)
                if (!memory.tryReserve(block)) return Added.NO_MEMORY
                charged += block
                blocks += ByteArray(block.toInt())
                usedInLast = 0
            }
            val count = minOf(bytes.size - at, blocks.last().size - usedInLast)
            bytes.copyInto(blocks.last(), usedInLast, at, at + count)
            usedInLast += count
            size += count
            at += count
        }
        return Added.YES
    }

    /** The message in one piece. ⚠ It stays charged at its exact size, which the caller releases. */
    fun take(): ByteArray {
        val message = ByteArray(size.toInt())
        var at = 0
        for (block in blocks) {
            val count = minOf(block.size, message.size - at)
            block.copyInto(message, at, 0, count)
            at += count
        }
        memory.release(charged - message.size)
        charged = 0
        blocks.clear()
        return message
    }

    /** Drops what was read and its charge; after [take], nothing. */
    fun discard() {
        memory.release(charged)
        charged = 0
        blocks.clear()
        usedInLast = 0
        size = 0
    }

    companion object {
        const val BLOCK_BYTES = 64 * 1024
    }
}
