package org.tenshu.inference.proxy

import org.tenshu.inference.AmountMention

/** One sum of money [AmountRules] found in a document's text. */
data class FoundAmount(
    /** Where the number starts in the text, in characters. */
    val position: Int,
    /** The line it sits on, trimmed. */
    val line: String,
    /** Integer minor units: `12,34 €` is `1234`. Negative for a refund or a discount line. */
    val minor: Long,
    /** ISO 4217, or `null` when the document does not say which. */
    val currency: String?,
    /** [AmountMention.Roles], or `null`. */
    val role: String?,
)

/**
 * **Finding amounts, by rules** (`core-chain-aggregates.md` A3). The words come from
 * [DocumentLanguages] — English, German and French today (§4.7) — and none is written here.
 *
 * ⚠⚠ **Precision over recall**: a wrong amount in a total is worse than a missing one, because the
 * user cannot see that it is wrong. So a number is an amount only when
 *  - it has **exactly two decimals**, in either convention (`1.234,56`, `1,234.56`, `12,34`,
 *    `12.34`; grouping by `.`, `,`, `'` or a no-break space in threes) — a quantity (`0,250 kg`), a
 *    date (`12.03.2024`), a version or a phone number does not. ⚠ A **plain** space groups only on
 *    a total line of a document titled in a language that groups by spaces (French): elsewhere
 *    `2 199,00` may be position or count 2 at 199.00, so it is no amount at all — and never its
 *    last three digits, which turned `1 234,56 €` into 234.56;
 *  - and it carries a **currency marker** beside it (`€`, `EUR`, `$`, `US$`, `£`, `CHF`, …), **or**
 *    it stands in a **price column** (set off by two spaces or a tab, at most a tax-class letter
 *    after it, no time/rate/quantity label before it) of a document that marks its money somewhere
 *    — a German receipt prints `EUR` once on its `SUMME` line and bare prices above it;
 *  - and it is not a rate, a unit price or a magnitude: no unit after it (`%`, `kg`, `/kg`, `k`,
 *    `Mio.`, …), no multiplier before it (`2 x`, `kg x`, `@`, `à`, `je`, `each`);
 *  - and it is the **last** amount on its line. A line with several is an invoice row (quantity,
 *    unit price, line total) or a tax table (net, tax, gross): the last is what was paid, and
 *    keeping the others would count the line twice in any sum over it.
 *
 * ⚠⚠ **A currency is never guessed.** A bare `$` is a US, Australian, Canadian or other dollar: it
 * stays unknown unless the document names exactly one dollar (`USD`, `US$`, `A$`, …); a `$` glued to
 * letters (`R$`, `HK$`, `S$`) is a foreign dollar and stays unknown always. A bare number takes the
 * document's one named currency, and stays unknown when there are several.
 *
 * ⚠ Bump [VERSION] whenever a rule changes: it is in every document's freshness stamp, so every
 * document is read again once and its mentions replaced (`DocumentIndexer`).
 */
object AmountRules {

    const val ID = "amountRules"
    // 2: a minus before the currency sign, legal-footer amounts, more total words, no zero total,
    //    and the kind of document (`core-chain-aggregates.md` §4.5) — measured on real invoices.
    // 3: language packs (§4.7) — French — and a plain-space grouped number never read in part.
    // 4: rows keyed by letters and digits before the amount, not by character offset
    //    (`AmountMentionWriter.keyPositions`), so every device re-keys its rows once.
    const val VERSION = 4

    /** [AmountMention.producedBy]. */
    const val PRODUCER = "$ID/$VERSION"

    fun find(text: String): List<FoundAmount> {
        val kind = documentKind(text)
        val spaceGroups = DocumentLanguages.titleLanguage(DocumentLanguages.titleLines(text))?.spaceGroupsDigits == true
        val candidates = ArrayList<Candidate>()
        var lineStart = 0
        while (lineStart <= text.length) {
            val lineEnd = text.indexOf('\n', lineStart).let { if (it < 0) text.length else it }
            val line = text.substring(lineStart, lineEnd)
            lastAmountOn(line, spaceGroups)?.let { candidate -> candidates += candidate.copy(position = lineStart + candidate.position) }
            if (lineEnd == text.length) break
            lineStart = lineEnd + 1
        }

        // The document's one named currency, if it names exactly one. ⚠ From markers that name a
        // currency — a bare `$` names none.
        val named = candidates.mapNotNull { it.marker?.currency }.toSet()
        val documentCurrency = named.singleOrNull()
        val anyMarked = candidates.any { it.marker != null }

        return candidates.mapNotNull { candidate ->
            val marker = candidate.marker
            val currency = when {
                marker?.currency != null -> marker.currency
                marker?.foreign == true -> null
                // A bare `$` takes the document's currency only when that is a dollar.
                marker != null -> documentCurrency?.takeIf { it in DOLLARS }
                // A bare number counts only in a document that marks its money somewhere.
                !anyMarked -> return@mapNotNull null
                else -> documentCurrency
            }
            // ⚠ A zero is never what a document totals to: "Amount due 0,00" is printed AFTER the
            // payment, and taking it as the total answered "you paid EUR 0.00" (measured, §4.5).
            val total = candidate.role != null && candidate.minor != 0L
            FoundAmount(candidate.position, candidate.line, candidate.minor, currency, AmountMention.Roles.of(kind, total))
        }
    }

    /**
     * The kind of document, from its **title** — the first [DocumentLanguages.TITLE_LINES] lines — or `null` for an
     * ordinary invoice or receipt. ⚠ Only the title: a final invoice lists the installment
     * invoices it deducts in its body. Letters spaced for a heading ("A N G E B O T") are read
     * as one word. Checked most specific first.
     */
    private fun documentKind(text: String): String? {
        val title = DocumentLanguages.titleLines(text)
        fun titled(pattern: Regex) = title.any { pattern.containsMatchIn(it) }
        // ⚠ A final or installment invoice is an invoice; anything else titled an invoice or a receipt
        // is an ordinary one, whatever offer or order it refers to ("Ihr Angebot Nr. …").
        INVOICE_KIND_TITLES.firstOrNull { (_, pattern) -> titled(pattern) }?.let { return it.first }
        if (titled(INVOICE_TITLE)) return null
        return OTHER_KIND_TITLES.firstOrNull { (_, pattern) -> titled(pattern) }?.first
    }

    /** The line's last amount, its [Candidate.position] within the line — or `null`. */
    private fun lastAmountOn(line: String, spaceGroups: Boolean): Candidate? {
        var last: Candidate? = null
        // ⚠ A number grouped by plain spaces: whole on a total line of a document in a language that
        // groups so, else nothing — never in part. "Summe 2 199,00" may be a count of 2 at 199.00.
        val spaced = SPACE_GROUPED.findAll(line).toList()
        val totalSpaced = if (!spaceGroups) emptyList() else spaced.filter { m -> roleOf(line, m.range.first) != null }
        val matches = (NUMBER.findAll(line).filter { m -> spaced.none { m.range.first in it.range } } + totalSpaced)
            .sortedBy { it.range.first }
        for (match in matches) {
            val start = match.range.first
            val end = match.range.last + 1
            val after = line.substring(end)
            val before = line.substring(0, start)
            val minor = minorOf(match, line, after) ?: continue
            if (UNIT_AFTER.containsMatchIn(after.removePrefix("-"))) continue
            // ⚠ Legal boilerplate names money nobody paid: a company's share capital, a fine, the
            // recovery costs a late payer owes. Measured: a company's share capital, printed in an
            // invoice footer would have been summed into a question naming the company.
            if (NOT_PAID_CONTEXT.containsMatchIn(line)) continue
            if (EACH_BEFORE.containsMatchIn(before)) continue
            val marker = markerAround(line, start, end)
            if (marker == null && !inPriceColumn(before, after)) continue
            last = Candidate(position = start, line = line.trim(), minor = minor, marker = marker, role = roleOf(line, start))
        }
        return last
    }

    private data class Candidate(val position: Int, val line: String, val minor: Long, val marker: Marker?, val role: String?)

    /**
     * A currency sign or code. [currency] is `null` for one that names none (`$`); [foreign] marks a
     * dollar of somewhere else (`R$`), which never takes the document's currency.
     */
    private class Marker(val currency: String?, val foreign: Boolean = false)

    private fun minorOf(match: MatchResult, line: String, after: String): Long? {
        // [SPACE_GROUPED] has the same groups 1, 3, 4 and 5; its grouping mark is a space.
        val grouping = match.groups[3]?.value
        val decimal = match.groups[4]!!.value
        // ⚠ The grouping mark and the decimal mark must differ: `1.234.56` is not an amount.
        if (grouping != null && grouping == decimal) return null
        val integer = match.groups[1]!!.value.filter { it.isDigit() }
        if (integer.length > MAX_INTEGER_DIGITS) return null
        val magnitude = integer.toLong() * 100 + match.groups[5]!!.value.toLong()
        // A sign is a minus standing alone before the number (`-0,25`, not `Set-9,99`), one before its
        // currency sign (`-€12.50`, measured), or one right after it — German receipts print a refund
        // as `0,25-`.
        val start = match.range.first
        val leading = (match.value.first().let { it == '-' || it == '−' } && (start == 0 || line[start - 1].isWhitespace())) ||
            MINUS_BEFORE_SIGN.containsMatchIn(line.substring(0, start))
        val trailing = after.startsWith("-") || after.startsWith("−")
        return if (leading || trailing) -magnitude else magnitude
    }

    /** The marker right after the number (`2,49 €`) or right before it (`€ 2,49`, `EUR 2,49`). */
    private fun markerAround(line: String, start: Int, end: Int): Marker? {
        val raw = line.substring(0, start).removeSuffix("-").removeSuffix("−")
        val before = raw.trimEnd()
        // A sign touching the number (`£19.98`) is this number's, whatever stands before it.
        val touching = raw.length == before.length
        val after = line.substring(end).removePrefix("-").removePrefix("−").trimStart()
        for ((token, currency) in MARKERS) {
            if (after.startsWith(token) && wordBoundaryAfter(after, token.length, token)) return Marker(currency)
        }
        for ((token, currency) in MARKERS) {
            if (!before.endsWith(token)) continue
            val at = before.length - token.length
            if (!wordBoundaryBefore(before, at, token)) continue
            // ⚠ A sign set off by a space after the previous amount (`5,00 € 12.03.`) closes that
            // amount, not this one.
            if (!touching && before.substring(0, at).trimEnd().lastOrNull()?.isDigit() == true) continue
            // ⚠ A `$` glued to letters is somewhere else's dollar: `R$`, `HK$`, `S$`.
            if (token == "$" && at > 0 && before[at - 1].isLetter()) return Marker(currency = null, foreign = true)
            return Marker(currency)
        }
        return null
    }

    // ⚠ A code is a word: `EUR` in `EURO-Paletten` or `XEUR` is not a currency. A sign needs no boundary.
    private fun wordBoundaryBefore(text: String, at: Int, token: String): Boolean =
        !token.first().isLetter() || at == 0 || !text[at - 1].isLetter()

    private fun wordBoundaryAfter(text: String, at: Int, token: String): Boolean =
        !token.last().isLetter() || at >= text.length || !text[at].isLetter()

    private fun inPriceColumn(before: String, after: String): Boolean =
        COLUMN_GAP.containsMatchIn(before) && TAX_CLASS_AFTER.matches(after) && !NOT_A_PRICE_LABEL.containsMatchIn(before)

    /**
     * [AmountMention.Roles.TOTAL] when the line starts with a total word and nothing but filler
     * stands between it and the amount (`SUMME EUR 6,73`, `Total due: £167.98`). ⚠ So "Summe MwSt",
     * "Total VAT", "Total excl. VAT" and a product called "Total Care" are not totals.
     */
    private fun roleOf(line: String, amountStart: Int): String? {
        val head = line.substring(0, amountStart).trim().lowercase()
        val prefix = TOTAL_PREFIXES.firstOrNull { prefix ->
            head.startsWith(prefix) && (head.length == prefix.length || !head[prefix.length].isLetter())
        } ?: return null
        var rest = head.substring(prefix.length)
        TOTAL_PHRASES.forEach { rest = rest.replace(it, " ") }
        val between = rest.split(NON_LETTERS).filter { it.isNotEmpty() }
        return if (between.all { it in TOTAL_FILLER }) AmountMention.Roles.TOTAL else null
    }

    /**
     * An optionally signed number with exactly two decimals. Groups: 1 the integer part, 3 its
     * grouping mark (if grouped), 4 the decimal mark, 5 the decimals.
     * ⚠ Not preceded by a digit or a separator, and not followed by another separator and digit —
     * so `12.03.2024`, `1.234.567` and `3.14159` never match in part.
     */
    private val NUMBER = Regex(
        """(?<![\d.,'])[-−]?((?:\d{1,3}(([.,'  ])\d{3})(?:\3\d{3})*)|\d+)([.,])(\d{2})(?![\d])(?![.,]\d)""",
    )

    /**
     * A number grouped by plain spaces (`1 234,56`), with [NUMBER]'s groups: 1 the integer part, 3
     * the grouping space, 4 the decimal mark, 5 the decimals. ⚠ Starting at its first digit, so a
     * [NUMBER] match inside it is recognised as a part.
     */
    private val SPACE_GROUPED = Regex(
        """(?<![\d.,'])[-−]?(\d{1,3}(( )\d{3})(?:\3\d{3})*)([.,])(\d{2})(?![\d])(?![.,]\d)""",
    )

    /** A unit right after the number makes it a quantity, a rate, a unit price or a magnitude. */
    private val UNIT_AFTER = Regex(
        """^\s?(?:(?:€|EUR|\$|£|CHF|USD|GBP)\s?)?(?:%|/|x\b|×|kg\b|g\b|mg\b|l\b|ml\b|km\b|m\b|cm\b|mm\b|h\b|min\b|stk\b|st\.|k\b|bn\b|mio\b|mrd\b|tsd\b|mln\b|million|billion)""",
        RegexOption.IGNORE_CASE,
    )

    /** A multiplier before the number makes it a unit price: `2 x`, `kg x`, `@`, or a pack's word (`je`, `each`, `à`). */
    private val EACH_BEFORE = Regex(
        """(?:(?:\d\s?|\s)[x×*]|@|(?:^|\s)(?:${DocumentLanguages.alternation(DocumentLanguages.ALL.flatMap { it.eachWords }.distinct())}))""" +
            """\s*(?:€|EUR|\$|£)?\s*$""",
        RegexOption.IGNORE_CASE,
    )

    private val COLUMN_GAP = Regex("""(?:\s{2,}|\t)$""")

    /** At most one tax-class letter after a column price (`2,49 A`). ⚠ Not two: `2,00 ST` is a quantity. */
    private val TAX_CLASS_AFTER = Regex("""\s*[A-Z*]?\s*""")

    /** A label that makes a bare column number a time, a date, a rate or a count, never a price. */
    private val NOT_A_PRICE_LABEL = DocumentLanguages.wordsRegex(DocumentLanguages.wordsOf { it.notAPriceLabels })

    private val NON_LETTERS = Regex("""[^\p{L}]+""")

    /**
     * A minus TOUCHING the sign (`-€12.50`, `-EUR 5,00`). ⚠ Never one set off by spaces: "Hotel - €120.00"
     * is a separator, and reading it as a minus turned a payment into a refund.
     */
    private val MINUS_BEFORE_SIGN = Regex("""(?:^|\s)[-−](?:(?:€|£|\$)\s?|(?:EUR|USD|GBP|CHF)\s)$""")

    /**
     * A line about money that was not paid: share capital, a fine, statutory recovery costs.
     * ⚠ Bounded phrases, never a bare "capital": "Capital One payment €45.00" was paid.
     */
    private val NOT_PAID_CONTEXT = DocumentLanguages.wordsRegex(DocumentLanguages.wordsOf { it.notPaid })

    private fun titleOf(pick: (DocumentLanguage) -> List<String>) = DocumentLanguages.titleRegex(DocumentLanguages.wordsOf(pick))

    /** The two invoice kinds, final first: either is an invoice, whatever else its title names. */
    private val INVOICE_KIND_TITLES: List<Pair<String, Regex>> = listOf(
        AmountMention.Roles.FINAL to titleOf { it.finalInvoiceTitles },
        AmountMention.Roles.INSTALLMENT to titleOf { it.installmentInvoiceTitles },
    )

    /** An ordinary invoice or receipt — it outranks an offer or order it mentions. */
    private val INVOICE_TITLE = titleOf { it.invoiceTitles }

    /** The kinds that are no invoice: an offer, then an order. */
    private val OTHER_KIND_TITLES: List<Pair<String, Regex>> = listOf(
        AmountMention.Roles.QUOTE to titleOf { it.quoteTitles },
        AmountMention.Roles.ORDER to titleOf { it.orderTitles },
    )

    private const val MAX_INTEGER_DIGITS = 13

    private val DOLLARS = setOf("USD", "AUD", "CAD", "NZD")

    /** Longest first, so `US$` wins over `$`. */
    private val MARKERS: List<Pair<String, String?>> = listOf(
        "US$" to "USD", "AU$" to "AUD", "CA$" to "CAD", "NZ$" to "NZD",
        "A$" to "AUD", "C$" to "CAD",
        "EUR" to "EUR", "USD" to "USD", "GBP" to "GBP", "CHF" to "CHF", "AUD" to "AUD", "CAD" to "CAD",
        "NZD" to "NZD", "SEK" to "SEK", "NOK" to "NOK", "DKK" to "DKK", "PLN" to "PLN", "CZK" to "CZK",
        "€" to "EUR", "£" to "GBP", "$" to null,
    )

    /**
     * A line that totals the document, longest first so "total à payer" is tried before "total".
     * ⚠ "Subtotal", "Zwischensumme" and "Sous-total" do not start with these.
     */
    private val TOTAL_PREFIXES: List<String> = DocumentLanguages.wordsOf { it.totalPrefixes }.sortedByDescending { it.length }

    /**
     * Whole phrases a total line may carry, measured: "Total of all deliveries and services". ⚠ As
     * phrases, never their words: "Total goods" and "Total delivery" are subtotals.
     */
    private val TOTAL_PHRASES: List<String> = DocumentLanguages.wordsOf { it.totalPhrases }

    /** The words a total line may carry between its label and its amount. */
    private val TOTAL_FILLER: Set<String> =
        (DocumentLanguages.wordsOf { it.totalFiller.toList() } + DocumentLanguages.CURRENCY_FILLER).toSet()
}
