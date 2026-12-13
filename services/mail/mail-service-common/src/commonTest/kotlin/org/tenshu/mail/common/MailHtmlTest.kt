package org.tenshu.mail.common

import org.tenshu.mail.MailHtml
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * `MailHtml`: the only way this version shows an HTML body. ⚠⚠ The result is text: nothing in it
 * can load or run.
 */
class MailHtmlTest {

    @Test
    fun paragraphsAndBreaksBecomeLines() {
        assertEquals("One\nTwo\n\nThree", MailHtml.toPlainText("<p>One<br>Two</p><p>Three</p>"))
    }

    /** A preheader of invisible padding leaves no line, so the preview starts at the text. */
    @Test
    fun aLineOfInvisibleCharactersIsBlank() {
        assertEquals("Hello", MailHtml.toPlainText("<div style=\"display:none\">&#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; &#847;&nbsp;&zwnj;&nbsp;&#8203;&shy; </div><p>Hello</p>"))
        // A visible letter among them keeps the line, joiners and all.
        assertEquals("a\u200Db", MailHtml.toPlainText("<p>a\u200Db</p>"))
    }

    @Test
    fun scriptsStylesAndTheHeadLeaveNoText() {
        val html = """
            <html><head><title>T</title><style>body { color: red }</style></head>
            <body>Hi<script type="text/javascript">document.write('evil')</script><noscript>no</noscript>!</body></html>
        """.trimIndent()
        assertEquals("Hi !", MailHtml.toPlainText(html))
    }

    /** A remote image, a frame or a link target never reaches the text: there is nothing to fetch. */
    @Test
    fun remoteContentLeavesNoTrace() {
        val text = MailHtml.toPlainText(
            """<img src="https://tracker.example/p.gif"><iframe src="https://x.example"></iframe><a href="https://evil.example">Click</a>""",
        )
        assertEquals("Click", text)
        assertFalse("example" in text)
    }

    @Test
    fun entitiesAreDecodedOnce() {
        assertEquals("a < b & c > d \"e\" 'f' é 😀 &lt;", MailHtml.toPlainText("a &lt; b &amp; c &gt; d &quot;e&quot; &#39;f&#39; &#233; &#x1F600; &amp;lt;"))
    }

    @Test
    fun aControlCharacterEntityIsDropped() {
        assertEquals("ab", MailHtml.toPlainText("a&#0;&#7;b"))
    }

    @Test
    fun malformedMarkupYieldsTextAndNeverThrows() {
        for (html in listOf("<p", "<script>never closed", "<!-- open comment", "<<<>>>", "&#99999999;", "</>", "<a href='x>text")) {
            MailHtml.toPlainText(html)
        }
        // An unclosed element loses its tag, not the rest of the body: shown as text, never run.
        assertEquals("never closed", MailHtml.toPlainText("<script>never closed"))
        assertEquals("Hello Bob", MailHtml.toPlainText("<style>Hello Bob"))
    }

    @Test
    fun anEntityThatDecodesToAnAmpersandStartsNoOtherEntity() {
        assertEquals("&lt; &lt; &gt;", MailHtml.toPlainText("&#38;lt; &amp;lt; &#x26;gt;"))
    }

    @Test
    fun commonNamedEntitiesAreDecoded_andUnknownOnesStayAsWritten() {
        assertEquals("It\u2019s \u00A9 2026\u2026 &bogus;", MailHtml.toPlainText("It&rsquo;s &copy; 2026&hellip; &bogus;"))
    }

    @Test
    fun bidiOverridesAndRawControlCharactersAreDropped() {
        assertEquals("abcdef", MailHtml.toPlainText("a&#8238;b\u202Ec\u0007d&#x2066;e\u0085f"))
    }

    @Test
    fun anUppercaseScriptIsStillHidden() {
        assertEquals("ok", MailHtml.toPlainText("<SCRIPT>bad()</SCRIPT>ok"))
    }

    /**
     * ⚠⚠ A contact's body built to be slow is read in linear time: every unclosed `<`, comment or
     * hidden element at the 2 MiB a body may be. A pass that rescans the rest of the text from each
     * of them takes tens of minutes here.
     */
    @Test
    fun aBodyBuiltToBeSlowIsReadQuickly() {
        val size = 2 * 1024 * 1024
        val bodies = listOf("<a", "<script>", "</", "<!--", "<style x", "<!x", "<p>x")
            .map { piece -> piece.repeat(size / piece.length) }
        for (body in bodies) {
            val start = TimeSource.Monotonic.markNow()
            MailHtml.toPlainText(body)
            val took = start.elapsedNow()
            // wall-clock: speed is the behaviour under test; linear runs in under a second, quadratic in minutes.
            assertTrue(took < 10.seconds, "${body.take(12)}… took $took")
        }
    }

    @Test
    fun anUnclosedHiddenElementLosesOnlyItsTag() {
        assertEquals("ab", MailHtml.toPlainText("a<style>b"))
        assertEquals("a\nb", MailHtml.toPlainText("<script>x</script >a<p>b"))
        assertEquals("a<b", MailHtml.toPlainText("a<b"))
        assertEquals("x", MailHtml.toPlainText("<scripts>x"), "a longer name is not the hidden element")
    }

    /** The scanners read every body as the patterns they replaced did, `<!--…(-->|$)` and the rest. */
    @Test
    fun theScannersAgreeWithThePatternsTheyReplaced() {
        val pieces = listOf(
            "<", ">", "/", "script", "SCRIPT", "style", "p", "br", "a", "div", " ", "\n", "x", "y",
            "<!--", "-->", "!", "?", "&amp;", "-", "</", "<p>", "</script>", "<script>", "<b>", "=\"",
        )
        val random = Random(20261207)
        repeat(2_000) {
            val html = buildString { repeat(random.nextInt(1, 40)) { append(pieces[random.nextInt(pieces.size)]) } }
            assertEquals(byPatterns(html), MailHtml.toPlainText(html), html)
        }
    }

    private fun byPatterns(html: String): String {
        val comment = Regex("<!--[\\s\\S]*?(-->|$)")
        val tag = Regex("</?([A-Za-z][A-Za-z0-9-]*)[^>]*>|<[!?][^>]*>")
        val blocks = setOf(
            "p", "div", "br", "li", "ul", "ol", "tr", "table", "h1", "h2", "h3", "h4", "h5", "h6",
            "blockquote", "pre", "hr", "section", "article", "header", "footer",
        )
        var text = comment.replace(html, "")
        for (element in listOf("script", "style", "head", "title", "template", "noscript", "iframe", "object", "svg")) {
            text = Regex("<$element\\b[^>]*>[\\s\\S]*?</$element\\s*>", RegexOption.IGNORE_CASE).replace(text, " ")
        }
        text = text.replace('\n', ' ')
        text = tag.replace(text) { if (it.groupValues[1].lowercase() in blocks) "\n" else "" }
        // The rest of `toPlainText` is unchanged and shared: run it on what the patterns left.
        return MailHtml.toPlainText(text.replace("<", "&lt;").replace("\n", "<br>"))
    }
}
