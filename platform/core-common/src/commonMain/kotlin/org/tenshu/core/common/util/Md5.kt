package org.tenshu.core.common.util

private val S = intArrayOf(
    7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22,
    5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20,
    4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23,
    6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21
)

private val K = intArrayOf(
    0xd76aa478.toInt(), 0xe8c7b756.toInt(), 0x242070db, 0xc1bdceee.toInt(),
    0xf57c0faf.toInt(), 0x4787c62a, 0xa8304613.toInt(), 0xfd469501.toInt(),
    0x698098d8, 0x8b44f7af.toInt(), 0xffff5bb1.toInt(), 0x895cd7be.toInt(),
    0x6b901122, 0xfd987193.toInt(), 0xa679438e.toInt(), 0x49b40821,
    0xf61e2562.toInt(), 0xc040b340.toInt(), 0x265e5a51, 0xe9b6c7aa.toInt(),
    0xd62f105d.toInt(), 0x02441453, 0xd8a1e681.toInt(), 0xe7d3fbc8.toInt(),
    0x21e1cde6, 0xc33707d6.toInt(), 0xf4d50d87.toInt(), 0x455a14ed,
    0xa9e3e905.toInt(), 0xfcefa3f8.toInt(), 0x676f02d9, 0x8d2a4c8a.toInt(),
    0xfffa3942.toInt(), 0x8771f681.toInt(), 0x6d9d6122, 0xfde5380c.toInt(),
    0xa4beea44.toInt(), 0x4bdecfa9, 0xf6bb4b60.toInt(), 0xbebfbc70.toInt(),
    0x289b7ec6, 0xeaa127fa.toInt(), 0xd4ef3085.toInt(), 0x04881d05,
    0xd9d4d039.toInt(), 0xe6db99e5.toInt(), 0x1fa27cf8, 0xc4ac5665.toInt(),
    0xf4292244.toInt(), 0x432aff97, 0xab9423a7.toInt(), 0xfc93a039.toInt(),
    0x655b59c3, 0x8f0ccc92.toInt(), 0xffeff47d.toInt(), 0x85845dd1.toInt(),
    0x6fa87e4f, 0xfe2ce6e0.toInt(), 0xa3014314.toInt(), 0x4e0811a1,
    0xf7537e82.toInt(), 0xbd3af235.toInt(), 0x2ad7d2bb, 0xeb86d391.toInt()
)

/**
 * MD5 in plain Kotlin, so every target hashes identically (`idToUuid` is the main caller; its bytes
 * are on the wire — `IdToUuidWireBytesTest`).
 *
 * Works on the input in place: no padded copy of the message, no per-block slice and no boxed
 * padding list — the tail block(s) are assembled in one 128-byte scratch array.
 */
fun md5Hash(input: ByteArray): ByteArray {
    // a0, b0, c0, d0 — an array, not captured locals, so the block function allocates nothing.
    val state = intArrayOf(0x67452301, 0xefcdab89.toInt(), 0x98badcfe.toInt(), 0x10325476)
    val words = IntArray(16)

    // Every whole 64-byte block straight from the input.
    val fullBlocks = input.size / 64
    for (b in 0 until fullBlocks) md5Block(state, words, input, b * 64)

    // The tail: the remaining bytes, 0x80, zero padding to 56 mod 64, then the bit length
    // little-endian — one block, or two when the tail leaves no room for the length.
    val rest = input.size - fullBlocks * 64
    val tailSize = if (rest < 56) 64 else 128
    val tail = ByteArray(tailSize)
    input.copyInto(tail, 0, fullBlocks * 64, input.size)
    tail[rest] = 0x80.toByte()
    val bitLen = input.size * 8L
    for (i in 0..7) tail[tailSize - 8 + i] = ((bitLen shr (8 * i)) and 0xFF).toByte()
    md5Block(state, words, tail, 0)
    if (tailSize == 128) md5Block(state, words, tail, 64)

    val out = ByteArray(16)
    for (i in 0 until 4) writeLE(out, i * 4, state[i])
    return out
}

@Suppress("LocalVariableName")
private fun md5Block(state: IntArray, M: IntArray, src: ByteArray, offset: Int) {
    for (j in 0 until 16) {
        val p = offset + j * 4
        M[j] = (src[p].toInt() and 0xFF) or
            ((src[p + 1].toInt() and 0xFF) shl 8) or
            ((src[p + 2].toInt() and 0xFF) shl 16) or
            ((src[p + 3].toInt() and 0xFF) shl 24)
    }

    var A = state[0]
    var B = state[1]
    var C = state[2]
    var D = state[3]

    for (j in 0 until 64) {
        val F: Int
        val g: Int
        when (j shr 4) {
            0 -> {
                F = (B and C) or (B.inv() and D)
                g = j
            }

            1 -> {
                F = (D and B) or (D.inv() and C)
                g = (5 * j + 1) and 15
            }

            2 -> {
                F = B xor C xor D
                g = (3 * j + 5) and 15
            }

            else -> {
                F = C xor (B or D.inv())
                g = (7 * j) and 15
            }
        }

        val temp = D
        D = C
        C = B
        B += (A + F + K[j] + M[g]).rotateLeft(S[j])
        A = temp
    }

    state[0] += A
    state[1] += B
    state[2] += C
    state[3] += D
}

private fun writeLE(out: ByteArray, offset: Int, value: Int) {
    out[offset] = (value and 0xFF).toByte()
    out[offset + 1] = ((value shr 8) and 0xFF).toByte()
    out[offset + 2] = ((value shr 16) and 0xFF).toByte()
    out[offset + 3] = ((value shr 24) and 0xFF).toByte()
}
