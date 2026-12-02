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
 * **Finding amounts, by rules** (`core-chain-aggregates.md` A3). English and German first.
 *
 * ⚠⚠ **Precision over recall**: a wrong amount in a total is worse than a missing one, because the
 * user cannot see that it is wrong. So a number is an amount only when
 *  - it has **exactly two decimals**, in either convention (`1.234,56`, `1,234.56`, `12,34`,
 *    `12.34`; grouping by `.`, `,`, `'` or a no-break space in threes — never a plain space, which
 *    joins a position number to a price) — a quantity (`0,250 kg`), a date (`12.03.2024`), a
 *    version or a phone number does not;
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
    const val VERSION = 2

    /** [AmountMention.producedBy]. */
    const val PRODUCER = "$ID/$VERSION"

    fun find(text: String): List<FoundAmount> {
        val kind = documentKind(text)
        val candidates = ArrayList<Candidate>()
        var lineStart = 0
        while (lineStart <= text.length) {
            val lineEnd = text.indexOf('\n', lineStart).let { if (it < 0) text.length else it }
            val line = text.substring(lineStart, lineEnd)
            lastAmountOn(line)?.let { candidate -> candidates += candidate.copy(position = lineStart + candidate.position) }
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
     * The kind of document, from its **title** — the first [TITLE_LINES] lines — or `null` for an
     * ordinary invoice or receipt. ⚠ Only the title: a final invoice lists the installment
     * invoices it deducts in its body. Letters spaced for a heading ("A N G E B O T") are read
     * as one word. Checked most specific first.
     */
    private fun documentKind(text: String): String? {
        val title = text.lineSequence().take(TITLE_LINES)
            .map { line -> line.replace(SPACED_LETTERS, "").lowercase() }
            .toList()
        fun titled(pattern: Regex) = title.any { pattern.containsMatchIn(it) }
        // ⚠ A final or installment invoice is an invoice; anything else titled an invoice or a receipt
        // is an ordinary one, whatever offer or order it refers to ("Ihr Angebot Nr. …").
        KIND_TITLES.take(2).firstOrNull { (_, pattern) -> titled(pattern) }?.let { return it.first }
        if (titled(INVOICE_TITLE)) return null
        return KIND_TITLES.drop(2).firstOrNull { (_, pattern) -> titled(pattern) }?.first
    }

    /** The line's last amount, its [Candidate.position] within the line — or `null`. */
    private fun lastAmountOn(line: String): Candidate? {
        var last: Candidate? = null
        for (match in NUMBER.findAll(line)) {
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

    /** A unit right after the number makes it a quantity, a rate, a unit price or a magnitude. */
    private val UNIT_AFTER = Regex(
        """^\s?(?:(?:€|EUR|\$|£|CHF|USD|GBP)\s?)?(?:%|/|x\b|×|kg\b|g\b|mg\b|l\b|ml\b|km\b|m\b|cm\b|mm\b|h\b|min\b|stk\b|st\.|k\b|bn\b|mio\b|mrd\b|tsd\b|mln\b|million|billion)""",
        RegexOption.IGNORE_CASE,
    )

    /** A multiplier before the number makes it a unit price: `2 x`, `kg x`, `@`, `à`, `je`, `each`. */
    private val EACH_BEFORE = Regex(
        """(?:(?:\d\s?|\s)[x×*]|@|(?:^|\s)(?:à|je|each))\s*(?:€|EUR|\$|£)?\s*$""",
        RegexOption.IGNORE_CASE,
    )

    private val COLUMN_GAP = Regex("""(?:\s{2,}|\t)$""")

    /** At most one tax-class letter after a column price (`2,49 A`). ⚠ Not two: `2,00 ST` is a quantity. */
    private val TAX_CLASS_AFTER = Regex("""\s*[A-Z*]?\s*""")

    /** A label that makes a bare column number a time, a date, a rate or a count, never a price. */
    private val NOT_A_PRICE_LABEL = Regex(
        """(?:^|[^\p{L}])(?:uhrzeit|zeit|time|datum|date|satz|rate|menge|qty|quantity|anzahl|gewicht|weight|stück|pieces)(?:[^\p{L}]|$)""",
        // ⚠ An option, never an inline `(?i)`: JavaScript's RegExp refuses that group outright.
        RegexOption.IGNORE_CASE,
    )

    private val NON_LETTERS = Regex("""[^\p{L}]+""")

    /** `-€`, `- €`, `-EUR ` right before the number. */
    /**
     * A minus TOUCHING the sign (`-€12.50`, `-EUR 5,00`). ⚠ Never one set off by spaces: "Hotel - €120.00"
     * is a separator, and reading it as a minus turned a payment into a refund.
     */
    private val MINUS_BEFORE_SIGN = Regex("""(?:^|\s)[-−](?:(?:€|£|\$)\s?|(?:EUR|USD|GBP|CHF)\s)$""")

    /** A line about money that was not paid: share capital, a fine, statutory recovery costs. */
    /** ⚠ Bounded phrases, never a bare "capital": "Capital One payment €45.00" was paid. */
    private val NOT_PAID_CONTEXT = Regex(
        """(?<![\p{L}])(?:share capital|capital social|capital stock|stammkapital|grundkapital|recovery costs|geldbuße|geldbusse|bußgeld|bussgeld|vertragsstrafe)(?![\p{L}])""",
        RegexOption.IGNORE_CASE,
    )

    private const val TITLE_LINES = 15

    /** "A N G E B O T" → "ANGEBOT": a single letter, a space, a single letter. */
    private val SPACED_LETTERS = Regex("""(?<=(?:^|\s)\p{L}) (?=\p{L}(?:\s|$))""")

    /**
     * A title line: [words] at the start of the line (after an ordinal, "1. "), followed by nothing, a
     * number, or a mark that introduces one — "SCHLUSSRECHNUNG - Nr.: …", "Order confirmation 7000…",
     * "ANGEBOT". ⚠ Never a word inside a sentence: "Angebot der Woche" on a receipt, "please quote
     * this number", "your order confirmation was sent" are not titles.
     */
    private fun titleOf(vararg words: String) = Regex(
        """^\s*(?:\d+\.\s*)?(?:${words.joinToString("|")})(?:\s*(?:[-:#.]|nr\b|no\b|number\b|nummer\b|\d)|\s*$)""",
    )

    /** Kinds by title, most specific first: the two invoice kinds, then offer, then order. */
    private val KIND_TITLES: List<Pair<String, Regex>> = listOf(
        AmountMention.Roles.FINAL to titleOf("schlussrechnung", "schlussabrechnung", "final invoice"),
        AmountMention.Roles.INSTALLMENT to titleOf(
            "abschlagsrechnung", "teilrechnung", "anzahlungsrechnung", "installment invoice", "progress invoice",
            "down payment invoice",
        ),
        AmountMention.Roles.QUOTE to titleOf("angebot", "kostenvoranschlag", "schätzung", "quotation", "estimate"),
        AmountMention.Roles.ORDER to titleOf("auftragsbestätigung", "bestellbestätigung", "order confirmation"),
    )

    /** An ordinary invoice or receipt — it outranks an offer or order it mentions. */
    private val INVOICE_TITLE = titleOf("rechnung", "invoice", "tax invoice", "receipt", "sales receipt", "quittung", "kassenbon", "beleg")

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

    /** A line that totals the document. ⚠ "Subtotal" and "Zwischensumme" do not start with these. */
    private val TOTAL_PREFIXES = listOf(
        "grand total", "total", "amount due", "balance due", "amount payable",
        "gesamtbetrag", "gesamtpreis", "rechnungsbetrag", "endbetrag", "endpreis", "zahlbetrag", "zu zahlen", "summe", "gesamt",
    )

    /**
     * Whole phrases a total line may carry, measured: "Total of all deliveries and services". ⚠ As
     * phrases, never their words: "Total goods" and "Total delivery" are subtotals.
     */
    private val TOTAL_PHRASES = listOf("of all deliveries and services", "aller lieferungen und leistungen")

    /** The words a total line may carry between its label and its amount. */
    private val TOTAL_FILLER = setOf(
        "due", "to", "pay", "payable", "amount", "sum", "incl", "inkl", "brutto", "gross", "betrag", "zu", "zahlen",
        "eur", "usd", "gbp", "chf", "aud", "cad", "nzd", "sek", "nok", "dkk", "pln", "czk",
    )
}
