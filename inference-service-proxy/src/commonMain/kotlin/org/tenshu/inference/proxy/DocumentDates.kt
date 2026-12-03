package org.tenshu.inference.proxy

/**
 * **A document's own date, by rules** (`core-chain-aggregates.md` §4.6), as days since 1970-01-01.
 *
 * ⚠⚠ **Fail safe: no date rather than a wrong one.** A wrong date files a receipt under the wrong
 * month, and a total over that month is then wrong without anything on screen saying so. So:
 *  1. A **labelled** date wins, by tier: an issue label ("Rechnungsdatum", "Invoice date", "Date of
 *     issue", "Belegdatum"), then a bare "Datum" / "Date", then an order label ("Bestelldatum",
 *     "Order date"). The date taken is the first one AFTER the label on its line, or on the next line
 *     when the label stands alone. ⚠ A qualified label is not one: "Delivery date", "Date of birth",
 *     "Datum der Lieferung", "Reisedatum".
 *  2. Else the first date in the **title area**, the first [TITLE_LINES] lines.
 *  3. Never a date in the part of a line about a due date, a validity, an expiry, a delivery, a
 *     birth, a period or an appointment ("Fälligkeitsdatum", "Zahlbar bis", "gültig", "Lieferdatum",
 *     "geb.", "seit", "Termin"). The line is cut there, not dropped: "Rechnungsdatum: 05.02.2026
 *     Zahlbar bis 19.02.2026" keeps its first half.
 *  4. Never an ambiguous one. `03/04/2026` is March or April depending on the country, so a slash
 *     date is read only when one half is above 12. Dotted dates are day-first (German), dashed ones
 *     ISO (`2026-04-03`), and month names (English and German) say themselves.
 *  5. A year outside [MIN_YEAR]..[MAX_YEAR] is not a document date (a reference number, a postcode).
 */
object DocumentDates {

    /** The document's date as an epoch day, or `null` when the rules cannot tell. */
    fun find(text: String): Long? {
        val lines = text.lineSequence().map { it.trim() }.toList()
        // 1 — a labelled date, tier by tier: the first date AFTER the label, up to where the line
        // turns to another kind of date — so "Lieferdatum 03.02. Rechnungsdatum 05.02." finds the
        // second, and "Rechnungsdatum 05.02. Zahlbar bis 19.02." the first.
        for (tier in LABEL_TIERS) {
            for ((index, line) in lines.withIndex()) {
                val label = tier.findAll(line).firstOrNull { !qualified(line, it) } ?: continue
                val after = usable(line.substring(label.range.last + 1))
                datesOn(after).firstOrNull()?.let { return it }
                if (after.isBlank() || LABEL_ONLY.matches(line)) {
                    lines.getOrNull(index + 1)?.let { next -> datesOn(usable(next)).firstOrNull()?.let { return it } }
                }
            }
        }
        // 2 — the first date in the title area, each line cut where it turns to another kind of date.
        return lines.take(TITLE_LINES).firstNotNullOfOrNull { datesOn(usable(it)).firstOrNull() }
    }

    /** [line] up to where it starts talking about another kind of date. */
    private fun usable(line: String): String = NOT_ISSUE_DATE.find(line)?.let { line.substring(0, it.range.first) } ?: line

    /** A generic label qualified by what it dates: "Delivery date", "Date of birth", "Datum der Lieferung". */
    private fun qualified(line: String, label: MatchResult): Boolean {
        val around = line.substring(maxOf(0, label.range.first - 16), minOf(line.length, label.range.last + 18))
        return QUALIFIER.containsMatchIn(around)
    }

    /** Every unambiguous date on [line], in order. */
    private fun datesOn(line: String): List<Long> {
        val found = ArrayList<Pair<Int, Long>>()
        DOTTED.findAll(line).forEach { m -> day(m.year(3), m.int(2), m.int(1))?.let { found += m.range.first to it } }
        DOTTED_SHORT.findAll(line).forEach { m -> day(m.year(3), m.int(2), m.int(1))?.let { found += m.range.first to it } }
        ISO.findAll(line).forEach { m -> day(m.int(1), m.int(2), m.int(3))?.let { found += m.range.first to it } }
        SLASHED.findAll(line).forEach { m ->
            val a = m.int(1)
            val b = m.int(2)
            val year = m.year(3)
            // ⚠ Only when the order is not a guess: one half above 12 says which is the day.
            val date = when {
                a > 12 && b <= 12 -> day(year, b, a)
                b > 12 && a <= 12 -> day(year, a, b)
                else -> null
            }
            date?.let { found += m.range.first to it }
        }
        DAY_MONTH_NAME.findAll(line).forEach { m ->
            monthOf(m.groupValues[2])?.let { month -> day(m.year(3), month, m.int(1))?.let { found += m.range.first to it } }
        }
        MONTH_NAME_DAY.findAll(line).forEach { m ->
            monthOf(m.groupValues[1])?.let { month -> day(m.year(3), month, m.int(2))?.let { found += m.range.first to it } }
        }
        return found.sortedBy { it.first }.map { it.second }
    }

    private fun MatchResult.int(group: Int): Int = groupValues[group].toInt()

    /** A two-digit year: up to 50 is this century's, above it the last (`99` is 1999, not 2099). */
    private fun MatchResult.year(group: Int): Int = groupValues[group].toInt().let {
        when {
            it >= 100 -> it
            it <= 50 -> 2000 + it
            else -> 1900 + it
        }
    }

    private fun monthOf(name: String): Int? {
        val key = name.lowercase().trimEnd('.')
        return MONTHS.entries.firstOrNull { (prefixes, _) -> prefixes.any { key == it } }?.value
    }

    /** Days since 1970-01-01 for a valid calendar date in range, else `null`. */
    internal fun day(year: Int, month: Int, day: Int): Long? {
        if (year !in MIN_YEAR..MAX_YEAR || month !in 1..12) return null
        val leap = (year % 4 == 0 && year % 100 != 0) || year % 400 == 0
        val length = when (month) {
            2 -> if (leap) 29 else 28
            4, 6, 9, 11 -> 30
            else -> 31
        }
        if (day !in 1..length) return null
        // Howard Hinnant's days_from_civil.
        val y = if (month <= 2) year - 1 else year
        val era = (if (y >= 0) y else y - 399) / 400
        val yoe = y - era * 400
        val mp = (month + 9) % 12
        val doy = (153 * mp + 2) / 5 + day - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146097L + doe - 719468L
    }

    const val ID = "documentDates"
    const val VERSION = 1

    private const val TITLE_LINES = 15
    private const val MIN_YEAR = 1990
    private const val MAX_YEAR = 2100

    private fun label(vararg words: String) =
        Regex("""(?<![\p{L}])(?:${words.joinToString("|")})(?![\p{L}])""", RegexOption.IGNORE_CASE)

    /** Issue labels, then a bare "Datum"/"Date", then order labels. */
    private val LABEL_TIERS: List<Regex> = listOf(
        label("rechnungsdatum", "belegdatum", "ausstellungsdatum", "invoice date", "date of issue", "issue date", "receipt date", "issued"),
        label("datum", "date"),
        label("bestelldatum", "auftragsdatum", "order date"),
    )

    /** A word that makes a generic label about another date. */
    private val QUALIFIER = Regex(
        """(?<![\p{L}])(?:deliver\p{L}*|liefer\p{L}*|birth|geburt\p{L}*|travel|reise\p{L}*|start|end|beginn|termin\p{L}*|due|payment|zahlung\p{L}*|departure|abfahrt|arrival|ankunft|print|druck\p{L}*|valid\p{L}*)""",
        RegexOption.IGNORE_CASE,
    )

    /** A label with nothing but punctuation after it: the date is on the next line. */
    private val LABEL_ONLY = Regex(
        """\s*(?:rechnungsdatum|belegdatum|datum|invoice date|date of issue|issue date|date)\s*[:.]?\s*""",
        // ⚠ An option, never an inline `(?i)`: JavaScript's RegExp refuses that group outright.
        RegexOption.IGNORE_CASE,
    )

    /**
     * Where a line starts being about another kind of date. ⚠ Prefix forms: German builds compounds
     * ("Fälligkeitsdatum", "Gültigkeit", "Lieferdatum"), so a whole-word match would miss them.
     */
    private val NOT_ISSUE_DATE = Regex(
        """(?<![\p{L}])(?:fällig\p{L}*|faellig\p{L}*|due|zahlbar bis|gültig\p{L}*|gueltig\p{L}*|valid\p{L}*|ablauf\p{L}*|expir\p{L}*|liefer\p{L}*|leistungs\p{L}*|zeitraum|period|bis zum|until|geb\.|geboren|geburt\p{L}*|date of birth|seit|termin\p{L}*|abfahrt|ankunft|departure|arrival)""",
        RegexOption.IGNORE_CASE,
    )

    /** `5.2.2026`, `05.02.2026`: a four-digit year allows one-digit day and month. */
    private val DOTTED = Regex("""(?<![\d.])(\d{1,2})\.(\d{1,2})\.(\d{4})(?![\d.]\d)""")

    /** `05.02.26`: a two-digit year only with two-digit day and month — never "Version 1.2.34". */
    private val DOTTED_SHORT = Regex("""(?<![\d.])(\d{2})\.(\d{2})\.(\d{2})(?![\d.]\d|\d)""")
    private val ISO = Regex("""(?<!\d)(\d{4})-(\d{2})-(\d{2})(?!\d)""")
    private val SLASHED = Regex("""(?<![\d/])(\d{1,2})/(\d{1,2})/(\d{4})(?![\d/])""")
    private val DAY_MONTH_NAME = Regex("""(?<!\d)(\d{1,2})\.?\s+(\p{L}{3,10}\.?)\s+(\d{4})(?!\d)""")
    private val MONTH_NAME_DAY = Regex("""(?<![\p{L}])(\p{L}{3,10}\.?)\s+(\d{1,2}),?\s+(\d{4})(?!\d)""")

    private val MONTHS: Map<List<String>, Int> = mapOf(
        listOf("january", "jan", "januar", "jän", "jänner") to 1,
        listOf("february", "feb", "februar") to 2,
        listOf("march", "mar", "märz", "maerz", "mär") to 3,
        listOf("april", "apr") to 4,
        listOf("may", "mai") to 5,
        listOf("june", "jun", "juni") to 6,
        listOf("july", "jul", "juli") to 7,
        listOf("august", "aug") to 8,
        listOf("september", "sep", "sept") to 9,
        listOf("october", "oct", "oktober", "okt") to 10,
        listOf("november", "nov") to 11,
        listOf("december", "dec", "dezember", "dez") to 12,
    )
}
