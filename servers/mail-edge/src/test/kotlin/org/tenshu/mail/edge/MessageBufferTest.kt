package org.tenshu.mail.edge

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What a message being read is charged is what it holds (§3.10 *M1b-2 as built*, memory). */
class MessageBufferTest {

    private val block = MessageBuffer.BLOCK_BYTES.toLong()

    @Test
    fun shortLinesAreChargedByTheBlock_andTakenWhole() {
        val memory = MessageMemory(100 * block)
        val buffer = MessageBuffer(memory, maxBytes = 50 * block)
        val lines = List(100_000) { if (it % 3 == 0) "\r\n" else "line $it\r\n" }
        lines.forEach { assertEquals(MessageBuffer.Added.YES, buffer.add(it.toByteArray(), 0)) }
        val whole = lines.joinToString("").toByteArray()
        assertEquals((whole.size + block - 1) / block * block, memory.heldBytes, "whole blocks")
        val taken = buffer.take()
        assertContentEquals(whole, taken)
        assertEquals(taken.size.toLong(), memory.heldBytes, "the caller's to release")
        buffer.discard()
        assertEquals(taken.size.toLong(), memory.heldBytes, "nothing is released twice")
    }

    @Test
    fun aPieceLongerThanABlock_andAnOffset_areKept() {
        val memory = MessageMemory(100 * block)
        val buffer = MessageBuffer(memory, maxBytes = 50 * block)
        val piece = ByteArray((3 * block + 7).toInt()) { (it % 251).toByte() }
        assertEquals(MessageBuffer.Added.YES, buffer.add(piece, 1))
        assertContentEquals(piece.copyOfRange(1, piece.size), buffer.take())
    }

    @Test
    fun aRefusal_leavesNothingChargedOnceDiscarded() {
        val memory = MessageMemory(2 * block)
        val tooBig = MessageBuffer(memory, maxBytes = block + 10)
        assertEquals(MessageBuffer.Added.YES, tooBig.add(ByteArray(block.toInt() + 10), 0), "exactly the limit")
        assertEquals(block + 10, memory.heldBytes, "never more than one message's limit")
        assertEquals(MessageBuffer.Added.TOO_BIG, tooBig.add(ByteArray(1), 0))
        val noRoom = MessageBuffer(memory, maxBytes = 10 * block)
        assertEquals(MessageBuffer.Added.NO_MEMORY, noRoom.add(ByteArray(1), 0))
        noRoom.discard()
        tooBig.discard()
        assertEquals(0, memory.heldBytes)
        assertTrue(memory.tryReserve(2 * block))
    }
}
