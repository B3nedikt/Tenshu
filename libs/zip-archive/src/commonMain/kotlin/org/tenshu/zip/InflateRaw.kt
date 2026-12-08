package org.tenshu.zip

/**
 * What [inflateRaw] produced.
 *
 * @property complete the stream reached its final block. `false` is the [inflateRaw] limit: there
 *   was more, and it was not decompressed.
 * @property consumed how many input bytes were read: past a complete stream, the rest of the input
 *   is not DEFLATE, and a caller that owns the whole buffer may refuse it.
 */
class Inflated(val bytes: ByteArray, val complete: Boolean, val consumed: Int)

/** A DEFLATE stream that breaks the format. Never a limit: [Inflated.complete] says that. */
class DeflateFormatException(message: String) : RuntimeException(message)

/**
 * Raw DEFLATE (RFC 1951, no zlib wrapper), decompressed in common code to **at most [limit]
 * bytes** (`drive-content-search.md` CS4-D2).
 *
 * ⚠⚠ **The limit is the point.** An archive states each entry's uncompressed size, and a hostile
 * one states whatever it likes: an inflate sized by that claim allocates what the file asks for,
 * and one that is not sized by anything writes until the heap runs out — a thousand-to-one ratio
 * is ordinary DEFLATE. This one stops writing at [limit] whatever the input says, so the memory
 * and the work one entry costs are the caller's number, not the file's.
 *
 * ⚠ Plain and slow on purpose: a canonical-Huffman decode a bit at a time, after Mark Adler's
 * `puff.c`. It reads Office parts of a few megabytes; a 40 GB export wants the platform's inflate
 * ([jvmInflate]), which is what `:takeout-import` keeps using.
 *
 * @throws DeflateFormatException on a malformed stream, a truncated one included.
 */
fun inflateRaw(deflated: ByteArray, limit: Int): Inflated {
    require(limit >= 0) { "limit must not be negative: $limit" }
    return RawInflater(deflated, limit).run()
}

/** An [Inflate] for [ZipArchive] that never writes more than [limit] bytes of one entry. */
fun boundedInflate(limit: Int): Inflate = { deflated, uncompressedSize ->
    inflateRaw(deflated, minOf(uncompressedSize, limit)).bytes
}

private class RawInflater(private val input: ByteArray, private val limit: Int) {

    private var pos = 0
    private var bitBuffer = 0
    private var bitCount = 0

    private var out = ByteArray(minOf(limit, INITIAL_OUTPUT))
    private var written = 0

    /** Thrown by [put] at [limit]; caught by [run]. Never escapes. */
    private object LimitReached : RuntimeException()

    fun run(): Inflated {
        try {
            do {
                val last = bits(1)
                when (bits(2)) {
                    0 -> stored()
                    1 -> codes(FIXED_LENGTHS, FIXED_DISTANCES)
                    2 -> dynamic()
                    else -> throw DeflateFormatException("block type 3")
                }
            } while (last == 0)
        } catch (_: LimitReached) {
            return Inflated(out.copyOf(written), complete = false, consumed = pos)
        }
        return Inflated(out.copyOf(written), complete = true, consumed = pos)
    }

    private fun bits(need: Int): Int {
        var value = bitBuffer
        while (bitCount < need) {
            if (pos >= input.size) throw DeflateFormatException("the stream ends early")
            value = value or ((input[pos++].toInt() and 0xFF) shl bitCount)
            bitCount += 8
        }
        bitBuffer = value ushr need
        bitCount -= need
        return value and ((1 shl need) - 1)
    }

    private fun put(byte: Byte) {
        if (written == limit) throw LimitReached
        if (written == out.size) out = out.copyOf(minOf(limit, maxOf(out.size * 2, INITIAL_OUTPUT)))
        out[written++] = byte
    }

    private fun stored() {
        // A stored block starts on a byte boundary: what is left of the current byte is padding.
        bitBuffer = 0
        bitCount = 0
        if (pos + 4 > input.size) throw DeflateFormatException("the stream ends early")
        val length = (input[pos].toInt() and 0xFF) or ((input[pos + 1].toInt() and 0xFF) shl 8)
        val check = (input[pos + 2].toInt() and 0xFF) or ((input[pos + 3].toInt() and 0xFF) shl 8)
        pos += 4
        if (length != (check.inv() and 0xFFFF)) throw DeflateFormatException("stored length check")
        if (pos + length > input.size) throw DeflateFormatException("the stream ends early")
        repeat(length) { put(input[pos++]) }
    }

    private fun codes(lengths: Huffman, distances: Huffman) {
        while (true) {
            val symbol = decode(lengths)
            when {
                symbol < 256 -> put(symbol.toByte())
                symbol == 256 -> return
                else -> {
                    val lengthIndex = symbol - 257
                    if (lengthIndex >= LENGTH_BASE.size) throw DeflateFormatException("length symbol $symbol")
                    val length = LENGTH_BASE[lengthIndex] + bits(LENGTH_EXTRA[lengthIndex])
                    val distanceIndex = decode(distances)
                    if (distanceIndex >= DISTANCE_BASE.size) {
                        throw DeflateFormatException("distance symbol $distanceIndex")
                    }
                    val distance = DISTANCE_BASE[distanceIndex] + bits(DISTANCE_EXTRA[distanceIndex])
                    if (distance > written) throw DeflateFormatException("distance $distance past the start")
                    // ⚠ Byte by byte: a copy may overlap what it is writing (distance < length).
                    repeat(length) { put(out[written - distance]) }
                }
            }
        }
    }

    private fun dynamic() {
        val lengthCount = bits(5) + 257
        val distanceCount = bits(5) + 1
        val codeCount = bits(4) + 4
        if (lengthCount > 286 || distanceCount > 30) throw DeflateFormatException("too many codes")

        val lengths = IntArray(lengthCount + distanceCount)
        val codeLengths = IntArray(19)
        for (i in 0 until codeCount) codeLengths[CODE_LENGTH_ORDER[i]] = bits(3)
        val codeLengthCode = Huffman.of(codeLengths, 0, 19)
        if (codeLengthCode.left != 0) throw DeflateFormatException("incomplete code-length code")

        var index = 0
        while (index < lengths.size) {
            var symbol = decode(codeLengthCode)
            if (symbol < 16) {
                lengths[index++] = symbol
                continue
            }
            var length = 0
            when (symbol) {
                16 -> {
                    if (index == 0) throw DeflateFormatException("repeat with no previous length")
                    length = lengths[index - 1]
                    symbol = 3 + bits(2)
                }
                17 -> symbol = 3 + bits(3)
                else -> symbol = 11 + bits(7)
            }
            if (index + symbol > lengths.size) throw DeflateFormatException("too many lengths")
            repeat(symbol) { lengths[index++] = length }
        }
        if (lengths[256] == 0) throw DeflateFormatException("no end-of-block code")

        val lengthCode = Huffman.of(lengths, 0, lengthCount)
        // An incomplete code is allowed only when it has a single code (RFC 1951 §3.2.7).
        if (lengthCode.left < 0 || (lengthCode.left > 0 && lengthCount - lengthCode.count[0] != 1)) {
            throw DeflateFormatException("bad literal/length code")
        }
        val distanceCode = Huffman.of(lengths, lengthCount, distanceCount)
        if (distanceCode.left < 0 || (distanceCode.left > 0 && distanceCount - distanceCode.count[0] != 1)) {
            throw DeflateFormatException("bad distance code")
        }
        codes(lengthCode, distanceCode)
    }

    private fun decode(code: Huffman): Int {
        var bitsSoFar = 0
        var first = 0
        var index = 0
        for (length in 1..MAX_BITS) {
            bitsSoFar = bitsSoFar or bits(1)
            val count = code.count[length]
            if (bitsSoFar - count < first) return code.symbol[index + (bitsSoFar - first)]
            index += count
            first = (first + count) shl 1
            bitsSoFar = bitsSoFar shl 1
        }
        throw DeflateFormatException("no such code")
    }

    /**
     * A canonical Huffman code: how many codes of each length, and the symbols in code order.
     * [left] is 0 for a complete code, positive for an incomplete one, negative for an
     * over-subscribed one.
     */
    private class Huffman(val count: IntArray, val symbol: IntArray, val left: Int) {
        companion object {
            fun of(lengths: IntArray, from: Int, n: Int): Huffman {
                val count = IntArray(MAX_BITS + 1)
                for (i in 0 until n) count[lengths[from + i]]++
                val symbol = IntArray(n)
                if (count[0] == n) return Huffman(count, symbol, 0)
                var left = 1
                for (length in 1..MAX_BITS) {
                    left = (left shl 1) - count[length]
                    if (left < 0) return Huffman(count, symbol, left)
                }
                val offsets = IntArray(MAX_BITS + 1)
                for (length in 1 until MAX_BITS) offsets[length + 1] = offsets[length] + count[length]
                for (i in 0 until n) {
                    val length = lengths[from + i]
                    if (length != 0) symbol[offsets[length]++] = i
                }
                return Huffman(count, symbol, left)
            }
        }
    }

    private companion object {
        const val MAX_BITS = 15
        const val INITIAL_OUTPUT = 64 * 1024

        val LENGTH_BASE = intArrayOf(
            3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 17, 19, 23, 27, 31,
            35, 43, 51, 59, 67, 83, 99, 115, 131, 163, 195, 227, 258,
        )
        val LENGTH_EXTRA = intArrayOf(
            0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2,
            3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 0,
        )
        val DISTANCE_BASE = intArrayOf(
            1, 2, 3, 4, 5, 7, 9, 13, 17, 25, 33, 49, 65, 97, 129, 193,
            257, 385, 513, 769, 1025, 1537, 2049, 3073, 4097, 6145, 8193, 12289, 16385, 24577,
        )
        val DISTANCE_EXTRA = intArrayOf(
            0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6,
            7, 7, 8, 8, 9, 9, 10, 10, 11, 11, 12, 12, 13, 13,
        )
        val CODE_LENGTH_ORDER = intArrayOf(16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15)

        val FIXED_LENGTHS: Huffman = Huffman.of(
            IntArray(288) { symbol ->
                when {
                    symbol < 144 -> 8
                    symbol < 256 -> 9
                    symbol < 280 -> 7
                    else -> 8
                }
            },
            0,
            288,
        )
        val FIXED_DISTANCES: Huffman = Huffman.of(IntArray(30) { 5 }, 0, 30)
    }
}
