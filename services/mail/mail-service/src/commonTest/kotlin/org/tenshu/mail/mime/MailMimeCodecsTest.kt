package org.tenshu.mail.mime

import kotlin.test.Test
import kotlin.test.assertEquals

class MailMimeCodecsTest {

    /** The check before the decoder refuses exactly what the decoder would, so no message reads differently for it. */
    @Test
    fun strictUtf8RefusesWhatTheDecoderRefuses() {
        fun check(vararg bytes: Int) {
            val raw = ByteArray(bytes.size) { bytes[it].toByte() }
            val decoded = runCatching { raw.decodeToString(throwOnInvalidSequence = true) }.getOrNull()
            assertEquals(decoded, MailMimeCodecs.strictUtf8(raw), bytes.joinToString(" ") { it.toString(16) })
        }
        // Where the rules change: the ends of every range of RFC 3629's table.
        val edges = listOf(0x00, 0x41, 0x7F, 0x80, 0x8F, 0x90, 0x9F, 0xA0, 0xBF, 0xC0, 0xC1, 0xC2, 0xDF, 0xE0, 0xE1, 0xEC, 0xED, 0xEE, 0xEF, 0xF0, 0xF1, 0xF3, 0xF4, 0xF5, 0xFF)
        check()
        for (a in edges) {
            check(a)
            for (b in edges) {
                check(a, b)
                for (c in edges) {
                    check(a, b, c)
                    if (a >= 0xF0) for (d in edges) check(a, b, c, d)
                }
            }
        }
        check(0x41, 0xF0, 0x9F, 0x98, 0x80, 0x42)
        assertEquals("b", MailMimeCodecs.strictUtf8("a\u00e4b".encodeToByteArray(), 3, 4))
        assertEquals(null, MailMimeCodecs.strictUtf8("a\u00e4b".encodeToByteArray(), 0, 2))
    }
}
