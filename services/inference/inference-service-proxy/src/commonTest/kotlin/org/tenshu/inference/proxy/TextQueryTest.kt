package org.tenshu.inference.proxy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TextQueryTest {

    @Test
    fun aQueryIsItsWhitespaceSeparatedTermsOnce() {
        assertEquals(listOf("invoice", "2024-113"), queryTerms("  invoice\t2024-113\n Invoice ", 256))
        assertEquals(emptyList(), queryTerms("   \n", 256))
    }

    /** ⚠ A search box is not a query language: nothing is stripped, nothing is interpreted. */
    @Test
    fun operatorsAndQuotesAreTermsLikeAnyOther() {
        assertEquals(listOf("\"a", "b\"", "OR", "-c", "d*"), queryTerms("\"a b\" OR -c d*", 256))
    }

    @Test
    fun aQueryIsBoundedInLengthAndInTerms() {
        assertEquals(listOf("abc"), queryTerms("abcdef", maxChars = 3))
        assertEquals(MAX_QUERY_TERMS, queryTerms((1..50).joinToString(" ") { "t$it" }, 256).size)
    }

    @Test
    fun aSnippetIsNeverLongerThanItsCap() {
        val text = "word ".repeat(500) + "needle " + "word ".repeat(500)
        for (max in listOf(1, 2, 10, 40, 160)) {
            val snippet = snippetAround(text, listOf("needle"), max)
            assertTrue(snippet.length <= max, "cap $max gave ${snippet.length}: $snippet")
        }
        assertTrue("needle" in snippetAround(text, listOf("needle"), 160))
        assertEquals("", snippetAround(text, listOf("needle"), 0))
    }

    @Test
    fun aShortTextIsItsOwnSnippetWithWhitespaceCollapsed() {
        assertEquals("one two three", snippetAround("one\n\n  two\tthree", listOf("two"), 160))
    }

    @Test
    fun aCutIsMarkedOnTheSideItWasMade() {
        val snippet = snippetAround("a".repeat(100) + " needle " + "b".repeat(400), listOf("needle"), 40)
        assertTrue(snippet.startsWith("…") && snippet.endsWith("…"), snippet)
        assertTrue(snippetAround("needle " + "b".repeat(400), listOf("needle"), 40).startsWith("needle"))
    }

    /** ⚠ A window edge must not split a surrogate pair: half an emoji is an invalid string on the wire. */
    @Test
    fun aSnippetNeverEndsOrStartsInsideASurrogatePair() {
        val text = "😀".repeat(300) + "needle" + "😀".repeat(300)
        for (max in 5..60) {
            val snippet = snippetAround(text, listOf("needle"), max)
            assertTrue(snippet.length <= max)
            snippet.forEachIndexed { i, c ->
                if (c.isHighSurrogate()) assertTrue(i + 1 < snippet.length && snippet[i + 1].isLowSurrogate(), "cap $max: $snippet")
                if (c.isLowSurrogate()) assertTrue(i > 0 && snippet[i - 1].isHighSurrogate(), "cap $max: $snippet")
            }
        }
    }

    @Test
    fun anExtractorStampRoundTripsThroughItsToken() {
        assertEquals(ExtractorStamp("plainText", 3), ExtractorStamp.parse(ExtractorStamp("plainText", 3).token))
        assertEquals(ExtractorStamp("pdf/box", 12), ExtractorStamp.parse("pdf/box/12"))
        assertEquals(null, ExtractorStamp.parse("no-version"))
    }

    /** What no document can match and an index may choke on never reaches it as a term. */
    @Test
    fun controlCharactersSeparateTerms_andHalfASurrogatePairIsDropped() {
        assertEquals(listOf("in", "voice"), queryTerms("in\u0000voice", 256))
        // "a😀" is three chars; cutting at two leaves a lone high surrogate.
        assertEquals(listOf("a"), queryTerms("a\uD83D\uDE00", 2))
        assertEquals(listOf("a\uD83D\uDE00"), queryTerms("a\uD83D\uDE00", 3))
    }
}
