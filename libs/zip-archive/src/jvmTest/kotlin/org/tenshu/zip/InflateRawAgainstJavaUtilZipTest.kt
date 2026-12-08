package org.tenshu.zip

import java.util.zip.Deflater
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [inflateRaw] against what `java.util.zip` (zlib) writes: every level, every strategy, text and
 * noise, short and long. ⚠ A decoder tested only against its own vectors agrees with itself.
 */
class InflateRawAgainstJavaUtilZipTest {

    private fun deflate(data: ByteArray, level: Int, strategy: Int = Deflater.DEFAULT_STRATEGY): ByteArray {
        val deflater = Deflater(level, true)
        deflater.setStrategy(strategy)
        deflater.setInput(data)
        deflater.finish()
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        while (!deflater.finished()) out.write(buffer, 0, deflater.deflate(buffer))
        deflater.end()
        return out.toByteArray()
    }

    private fun text(random: Random, length: Int): ByteArray {
        val words = listOf("Rechnung", "total", "€", "23,50", "the", "Überweisung", "\n", "<w:t>", "&amp;")
        val builder = StringBuilder()
        while (builder.length < length) builder.append(words[random.nextInt(words.size)]).append(' ')
        return builder.toString().encodeToByteArray()
    }

    @Test
    fun everyLevelAndStrategyRoundTrips() {
        val random = Random(42)
        val strategies = listOf(Deflater.DEFAULT_STRATEGY, Deflater.FILTERED, Deflater.HUFFMAN_ONLY)
        for (size in listOf(0, 1, 100, 70_000, 300_000)) {
            val inputs = listOf(text(random, size), random.nextBytes(size))
            for (data in inputs) for (level in 0..9) for (strategy in strategies) {
                val inflated = inflateRaw(deflate(data, level, strategy), limit = data.size)
                assertContentEquals(data, inflated.bytes, "size $size, level $level, strategy $strategy")
                assertTrue(inflated.complete)
            }
        }
    }

    @Test
    fun aBombStopsAtTheLimit() {
        // 64 MiB of zeros deflates to about 64 KiB: a thousand to one.
        val deflated = deflate(ByteArray(64 shl 20), Deflater.BEST_COMPRESSION)
        assertTrue(deflated.size < 100_000)
        val inflated = inflateRaw(deflated, limit = 1 shl 20)
        assertEquals(1 shl 20, inflated.bytes.size)
        assertFalse(inflated.complete)
    }

    @Test
    fun noiseNeverHangsAndNeverExceedsTheLimit() {
        val random = Random(7)
        repeat(2_000) {
            val noise = random.nextBytes(random.nextInt(1, 2_000))
            val outcome = runCatching { inflateRaw(noise, limit = 10_000) }
            outcome.getOrNull()?.let { assertTrue(it.bytes.size <= 10_000) }
            outcome.exceptionOrNull()?.let { assertTrue(it is DeflateFormatException, "threw $it") }
        }
    }
}
