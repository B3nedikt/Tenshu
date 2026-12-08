package org.tenshu.mail.common

import org.tenshu.mail.MailBodyFormat
import kotlin.test.Test
import kotlin.test.assertEquals

class MailBodyFormatTest {

    @Test
    fun theRowsStartNeverSplitsASurrogatePair() {
        val emoji = "\uD83D\uDE00"
        val text = "a".repeat(MailBodyFormat.INLINE_MAX_CHARS - 1) + emoji + "tail"
        val start = MailBodyFormat.rowStartOf(text)
        assertEquals("a".repeat(MailBodyFormat.INLINE_MAX_CHARS - 1), start)
        assertEquals(start, start.encodeToByteArray().decodeToString(), "no lone half to replace")
    }

    @Test
    fun aBodyThatFitsIsKeptWhole_andALongerOneIsCutAtTheLimit() {
        val fits = "b".repeat(MailBodyFormat.INLINE_MAX_CHARS)
        assertEquals(fits, MailBodyFormat.rowStartOf(fits))
        assertEquals(fits, MailBodyFormat.rowStartOf(fits + "more"))
    }
}
