package org.tenshu.zip

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue

/** The system zlib's raw DEFLATE, read back by the common [inflateRaw]. */
class AppleDeflateTest {

    @Test
    fun whatTheSystemZlibWritesTheCommonInflateReads() {
        val random = Random(3)
        val words = listOf("Rechnung", "total", "€", "23,50", "the", "Überweisung", "\n")
        for (size in listOf(0, 1, 2_600, 70_000)) {
            val text = buildString { while (length < size) append(words[random.nextInt(words.size)]).append(' ') }
                .take(size).encodeToByteArray()
            val deflated = appleDeflate(text)
            val inflated = inflateRaw(deflated, text.size)
            assertContentEquals(text, inflated.bytes, "size $size")
            assertTrue(inflated.complete)
        }
    }

    @Test
    fun itIsThePlatformsDeflate() {
        assertTrue(platformDeflate === appleDeflate)
    }
}
