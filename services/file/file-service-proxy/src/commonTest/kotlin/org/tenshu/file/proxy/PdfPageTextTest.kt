package org.tenshu.file.proxy

import kotlin.test.Test
import kotlin.test.assertEquals

/** [PdfPageText] (`drive-content-search.md` §20): a phone's page text reads as the desktop's. */
class PdfPageTextTest {

    @Test
    fun lineBreaksBecomeNewlines_whateverTheEngineWrote() {
        assertEquals("a\nb\nc\nd", PdfPageText.normalise("a\r\nb\rc\nd"))
        assertEquals("a\n\nb", PdfPageText.normalise("a\r\n\r\nb"))
    }

    @Test
    fun controlCharactersGo_aTabIsASpace_andTextIsKept() {
        assertEquals("Ge samt 45,90 €", PdfPageText.normalise("Ge\u0002\tsamt\u0000 45,90\u007F €"))
        assertEquals("😀 Straße", PdfPageText.normalise("😀 Straße"))
    }
}
