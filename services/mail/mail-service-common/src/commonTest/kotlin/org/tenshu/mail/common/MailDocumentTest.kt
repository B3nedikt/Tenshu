package org.tenshu.mail.common

import org.tenshu.mail.MailBlock
import org.tenshu.mail.MailDocument
import org.tenshu.mail.MailHtml
import org.tenshu.mail.MailRun
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * `MailHtml.toDocument`: an HTML body as text and structure. ⚠⚠ Nothing in the result can load or
 * run: no image source, no script, and no link but an `http` or `https` one.
 */
class MailDocumentTest {

    private fun read(html: String) = MailHtml.toDocument(html)

    private fun MailDocument.texts() = blocks.map { block -> block.runs.joinToString("") { it.text } }

    /** A block of invisible padding is no block: it would be an empty line atop the message. */
    @Test
    fun aBlockOfInvisibleCharactersIsNotKept() {
        assertEquals(listOf("Hello"), read("<div style=\"display:none\">&#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; </div><p>Hello</p>").texts())
    }

    /** ⚠⚠ A `cid:` image names a part of the message, and is never a source to fetch. */
    @Test
    fun aCidImageNamesItsPartAndIsNeverASource() {
        val runs = read(
            "<p><img src=\"cid:logo%40example.com\" alt=\"Logo\"><img src=\" CID:a%C3%A9b \">" +
                "<img src=\"https://x.example/a.png\"><img src=\"cid:\"><img src=\"cid:a b\"><img src=\"cid:a%E2%80%AEb\"></p>",
        ).blocks.single().runs
        assertEquals(listOf("logo@example.com", "aéb", null, null, null, null), runs.map { it.imageCid })
        assertEquals(listOf(null, null, "https://x.example/a.png", null, null, null), runs.map { it.imageSource })
        // A percent sign that starts no escape is itself.
        assertEquals("100%x", MailHtml.contentIdOf("cid:100%x"))
        assertNull(MailHtml.contentIdOf("https://x.example/cid:a"))
    }

    @Test
    fun paragraphsHeadingsAndBreaksAreBlocks() {
        val document = read("<h2>Title</h2><p>One<br>Two</p><div>Three</div>")
        assertEquals(listOf("Title", "One\nTwo", "Three"), document.texts())
        assertEquals(MailBlock.Kind.HEADING, document.blocks[0].kind)
        assertEquals(2, document.blocks[0].headingLevel)
        assertEquals(MailBlock.Kind.PARAGRAPH, document.blocks[1].kind)
    }

    @Test
    fun whiteSpaceIsOneSpaceOutsidePre_andKeptInside() {
        val document = read("<p>  a \n\t b  </p><pre>x\n  y</pre>")
        assertEquals(listOf("a b", "x\n  y"), document.texts())
        assertEquals(MailBlock.Kind.PREFORMATTED, document.blocks[1].kind)
    }

    @Test
    fun inlineStylesBecomeRuns() {
        val runs = read("<p>a <b>bold <i>both</i></b> <u>u</u><s>s</s><code>c</code></p>").blocks.single().runs
        assertEquals(
            listOf(
                MailRun("a "),
                MailRun("bold ", bold = true),
                MailRun("both", bold = true, italic = true),
                MailRun(" "),
                MailRun("u", underline = true),
                MailRun("s", strike = true),
                MailRun("c", code = true),
            ),
            runs,
        )
    }

    @Test
    fun listsCarryTheirMarkerAndDepth() {
        val document = read("<ul><li>a</li><li>b<ol start='3'><li>c</li><li><p>d</p></li></ol></li></ul>")
        assertEquals(listOf("a", "b", "c", "d"), document.texts())
        assertEquals(listOf("•", "•", "3.", "4."), document.blocks.map { it.marker })
        assertEquals(listOf(1, 1, 2, 2), document.blocks.map { it.listDepth })
    }

    @Test
    fun quotesNestAndRulesStandAlone() {
        val document = read("<p>reply</p><hr><blockquote>old<blockquote>older</blockquote></blockquote>")
        assertEquals(listOf(MailBlock.Kind.PARAGRAPH, MailBlock.Kind.RULE, MailBlock.Kind.PARAGRAPH, MailBlock.Kind.PARAGRAPH), document.blocks.map { it.kind })
        assertEquals(listOf(0, 0, 1, 2), document.blocks.map { it.quoteDepth })
    }

    @Test
    fun aTableIsReadCellByCell() {
        assertEquals(listOf("a", "b", "c"), read("<table><tr><td>a</td><td>b</td></tr><tr><th>c</th></tr></table>").texts())
    }

    /** ⚠⚠ Only an `http` or `https` target survives, after removing what a browser would ignore. */
    @Test
    fun onlyAWebLinkKeepsItsTarget() {
        fun target(href: String) = read("<a href=\"$href\">x</a>").blocks.single().runs.single().link
        assertEquals("https://example.org/a?b=1&c=2", target("https://example.org/a?b=1&amp;c=2"))
        assertEquals("HTTP://Example.org", target("HTTP://Example.org"))
        for (href in listOf(
            "javascript:alert(1)", "JaVaScRiPt:alert(1)", "java\nscript:alert(1)", "java&#x09;script:alert(1)",
            " javascript:alert(1)", "data:text/html,<b>", "vbscript:x", "file:///etc/passwd", "mailto:a@b.c",
            "cid:part1", "/relative", "#top", "https://", "", "https://bank.example@evil.example/",
            "https://bank.example:x@evil.example", "https://:443/",
        )) {
            assertNull(target(href), href)
        }
        // An invisible character is removed, so the target asked about is the one that opens.
        assertEquals("https://bank.example/", target("https://bank\u200B.example/\uFEFF"))
        // The link's text stays.
        assertEquals("x", read("<a href=\"javascript:alert(1)\">x</a>").texts().single())
    }

    @Test
    fun linkAttributesAreReadWhateverTheirQuotingOrOrder() {
        fun target(tag: String) = read("$tag x</a>").blocks.single().runs.single().link
        assertEquals("https://a.example", target("<a class=x HREF=https://a.example>"))
        assertEquals("https://b.example", target("<a title='t' href = 'https://b.example' >"))
        assertEquals("https://c.example", target("<a data-href=\"https://evil.example\" href=\"https://c.example\">"))
        assertNull(target("<a hreflang=\"https://evil.example\">"))
    }

    /** ⚠⚠ An image keeps its `alt` text, and its source only when that is `https`. */
    @Test
    fun anImageKeepsItsAltAndOnlyAnHttpsSource() {
        val runs = read("<p><a href='https://shop.example'><img src='https://img.example/logo.png' alt=' Our\n logo '></a><img src=x></p>").blocks.single().runs
        assertEquals(
            listOf(MailRun("Our logo", link = "https://shop.example", image = true, imageSource = "https://img.example/logo.png"), MailRun("", image = true)),
            runs,
        )
        fun source(src: String) = read("<img src=\"$src\">").blocks.single().runs.single().imageSource
        for (src in listOf(
            "http://img.example/p.gif", "data:image/png;base64,AAAA", "cid:part1@x", "file:///etc/passwd", "//img.example/p.gif",
            "javascript:x", "https://user@img.example/p.gif", "",
        )) {
            assertNull(source(src), src)
        }
        assertEquals("https://img.example/p.gif", source("HTTPS://img\u200B.example/p.gif".replace("HTTPS", "https")))
    }

    @Test
    fun hiddenElementsCommentsAndEntitiesReadAsInThePlainText() {
        val document = read("<head><title>T</title><style>p{}</style></head><!-- c --><p>a &amp; b&#8238;<script>x()</script>!</p>")
        assertEquals(listOf("a & b !"), document.texts())
        assertEquals(listOf("never closed"), read("<script>never closed").texts())
    }

    @Test
    fun emptyBlocksAreDropped_andAMarkerWaitsForItsText() {
        val document = read("<div><p> </p><li><div></div><p>item</p></li></div>")
        assertEquals(listOf("item"), document.texts())
        assertEquals("•", document.blocks.single().marker)
    }

    /** ⚠ Breaks before any text, and past one empty line, are dropped, as the plain-text reading does. */
    @Test
    fun runsOfBreaksAreBounded() {
        assertEquals(listOf("a\n\nb"), read("<p><br><br>a<br><br> <br><br>b<br><br></p>").texts())
        assertEquals(listOf("a\n\nb"), read("<pre>\n\na\n\n\n\n\nb\n\n</pre>").texts())
        assertEquals(listOf("a\n  b"), read("<pre>a\r\n  b</pre>").texts())
    }

    @Test
    fun malformedMarkupNeverThrows() {
        for (html in listOf(
            "<p", "<a href='never closed>text", "</b></b></blockquote></ul></li>x", "<ol start=x><li>a", "<<<>>>",
            "<a href=>x</a>", "<img alt=>", "<h7>x</h7>", "<a\nhref\n=\n'https://a.example'\n>x</a>",
        )) {
            read(html)
        }
        assertEquals(listOf("x"), read("</b></b></blockquote></ul></li>x").texts())
        assertEquals(0, read("</blockquote></blockquote>x").blocks.single().quoteDepth)
    }

    /** ⚠ A layout bomb: nesting past [MailHtml.MAX_DEPTH] is shown at it, and blocks past [MailHtml.MAX_BLOCKS] run on. */
    @Test
    fun nestingAndBlockCountAreBounded() {
        val deep = read("<blockquote>".repeat(500) + "<ul>".repeat(500) + "<li>x")
        assertEquals(MailHtml.MAX_DEPTH, deep.blocks.single().quoteDepth)
        assertEquals(MailHtml.MAX_DEPTH, deep.blocks.single().listDepth)

        val many = read("<p>x</p>".repeat(MailHtml.MAX_BLOCKS * 3) + "<p>end</p>")
        assertEquals(MailHtml.MAX_BLOCKS, many.blocks.size)
        // Nothing is lost: the rest runs on in the last block.
        assertEquals(MailHtml.MAX_BLOCKS * 3 + 1, many.texts().sumOf { block -> block.split('\n').count { it.isNotBlank() } })
        assertTrue(many.texts().last().endsWith("end"))
    }

    /** ⚠ Past the cap the rest of the body runs on in a block that keeps the kind it had then. */
    @Test
    fun theRunOnBlockKeepsItsFirstKindAndMarker() {
        val document = read("<hr>".repeat(MailHtml.MAX_BLOCKS - 1) + "<ul><li>first</li><li>second</li></ul><pre>code</pre><p></p><p></p><p>last</p><pre>")
        val last = document.blocks.last()
        assertEquals(MailBlock.Kind.PARAGRAPH, last.kind)
        assertEquals("\u2022", last.marker)
        assertEquals("first\n\nsecond\n\ncode\n\nlast", last.runs.joinToString("") { it.text })
    }

    /** ⚠ A block keeps a bounded number of runs; the rest of its text is plain, never mis-styled. */
    @Test
    fun runsPerBlockAreBounded() {
        val runs = read("<p>" + "a<b>b</b>".repeat(5_000) + "<a href='https://x.example'>end</a></p>").blocks.single().runs
        assertTrue(runs.size <= 1_000, "${runs.size} runs")
        assertEquals("ab".repeat(5_000) + "end", runs.joinToString("") { it.text })
        assertNull(runs.last().link)
        assertFalse(runs.last().bold)
    }

    @Test
    fun anOrderedListNumbersFromAnyStart() {
        assertEquals(listOf("-3.", "-2."), read("<ol start=-3><li>a<li>b</ol>").blocks.map { it.marker })
        assertEquals(listOf("2147483647.", "2147483647."), read("<ol start=2147483647><li>a<li>b</ol>").blocks.map { it.marker })
    }

    /**
     * ⚠⚠ A body built to be slow is read in linear time, at the 2 MiB a body may be: every unclosed
     * tag, quote, comment or hidden element, and every nesting.
     */
    @Test
    fun aBodyBuiltToBeSlowIsReadQuickly() {
        val size = 2 * 1024 * 1024
        val pieces = listOf(
            "<a", "<a href='", "<a href=\"x", "<img alt='", "<script>", "</", "<!--", "<b>", "<blockquote>", "<ul><li>",
            "<p>x", "<ol start=", "&amp;", "<a href=https://x.example>y", "<hr>", "a<b>b</b>", "<img alt=x>",
        )
        for (piece in pieces) {
            val body = piece.repeat(size / piece.length)
            val start = TimeSource.Monotonic.markNow()
            read(body)
            val took = start.elapsedNow()
            // wall-clock: speed is the behaviour under test; linear runs in under a second, quadratic in minutes.
            assertTrue(took < 10.seconds, "$piece took $took")
        }
        // Past the cap, in a block that opens with a long blank stretch: nothing rescans it.
        val start = TimeSource.Monotonic.markNow()
        read("<hr>".repeat(MailHtml.MAX_BLOCKS) + "<pre>" + " ".repeat(1_000_000) + "<b>x" + "<p>".repeat(330_000))
        // wall-clock: speed is the behaviour under test, as above.
        assertTrue(start.elapsedNow() < 10.seconds, "run-on took ${start.elapsedNow()}")
    }
}
