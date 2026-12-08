package org.tenshu.zip

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue

/** `java.util.zip`'s raw DEFLATE, read back by the common [inflateRaw]. */
class JvmDeflateTest {

    @Test
    fun whatTheJvmWritesTheCommonInflateReads() {
        val random = Random(3)
        for (size in listOf(0, 1, 2_600, 70_000)) {
            val text = random.nextBytes(size / 4).joinToString(" ").take(size).encodeToByteArray()
            val inflated = inflateRaw(jvmDeflate(text), text.size)
            assertContentEquals(text, inflated.bytes, "size $size")
            assertTrue(inflated.complete)
        }
    }

    @Test
    fun itIsThePlatformsDeflate() {
        assertTrue(platformDeflate === jvmDeflate)
    }
}
