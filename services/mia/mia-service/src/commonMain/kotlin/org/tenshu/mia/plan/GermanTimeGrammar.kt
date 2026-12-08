package org.tenshu.mia.plan

import kotlinx.datetime.TimeZone

/**
 * **German time spans** → the same [TimeWindow] [TimeGrammar] resolves (`core-chain-aggregates.md`
 * §4.8, `mia-query-layer.md` MQ-D4).
 *
 * ⭐ **A translator, not a second calendar.** A German span is parsed into the English grammar's own
 * words — "im letzten Monat" → `last month`, "vor zwei Wochen" → `two weeks ago`, "im März 2025" →
 * `march 2025` — and [TimeGrammar] resolves those. So the week start, "the most recent March that
 * has begun", "last summer" in November and winter's year boundary are decided once, in one place,
 * and a German question means what its English twin means.
 *
 * ⚠⚠ **Strict: every word of the span is accounted for, or there is no span.** [canonical] returns
 * `null` for anything it cannot read whole, and the caller refuses the question rather than drop the
 * words it did not understand — a span dropped is a total over all time, said confidently.
 *
 * What it reads, each with an optional leading "im" / "in" / "in der" / "am", or a bare article
 * ("den letzten Monat"):
 *  - `heute`, `gestern`, `vorgestern`, `heuer` (Austrian "this year"), `Vorjahr`, `Vormonat`,
 *    `Vorwoche`;
 *  - `diese(n/s) Woche/Monat/Jahr`, `letzte(n/s)` / `vorige(n/s)` / `vergangene(n/s)` the same, and
 *    `vorletzte(n/s)` — two back, as "two weeks ago" (the week, month or year, never the day);
 *  - a month, with or without a year (`März`, `im März 2025`, `Jänner`, `Okt`), a year (`2025`,
 *    `im Jahr 2025`);
 *  - a season (`im Sommer`, `letzten Winter`, `Frühjahr`) — northern-hemisphere and meteorological,
 *    as [TimeGrammar]'s;
 *  - a weekday (`am Montag`, `letzten Montag`): the most recent one that has passed;
 *  - `vor N Tagen/Wochen/Monaten/Jahren`, N a digit or a word up to twelve (`vor einem Monat`).
 *
 * ⚠ Not read, and so refused by the spend question: open spans ("seit März"), ranges ("von März bis
 * Mai"), "in den letzten zwei Wochen" (a rolling span the English grammar has no word for either),
 * and the [UNREADABLE] words — "Wochenende", "Quartal", "Weihnachten", "neulich" — which are time
 * words all the same, so a thing holding one is refused rather than searched for.
 */
object GermanTimeGrammar {

    /** The window [words] name, or `null` unless all of them are one German span. */
    fun resolve(words: List<String>, nowMs: Long, zone: TimeZone): TimeWindow? =
        canonical(words)?.let { TimeGrammar.resolve(it, nowMs, zone) }

    /**
     * Whether [word] can only be part of a time span in German — what makes a span the caller must
     * read or refuse. ⚠ Not the little words ("im", "am", "vor", "ein"), which are everywhere.
     */
    fun isTimeWord(word: String): Boolean =
        word in DAYS || word in MONTHS || word in SEASONS || word in WEEKDAYS || word in UNITS || word in AGO_UNITS ||
            word in LAST || word in THIS || word in BEFORE_LAST || word in UNREADABLE || isYear(word)

    /** [words] as the English grammar's words, or `null` when they are not exactly one German span. */
    fun canonical(words: List<String>): List<String>? {
        val rest = words.map { normalise(it) }.filter { it.isNotEmpty() }.let(::withoutLeadingPreposition)
        if (rest.isEmpty()) return null
        val first = rest[0]
        return when (rest.size) {
            1 -> when {
                first in DAYS -> DAYS.getValue(first)
                first in MONTHS -> listOf(MONTHS.getValue(first))
                first in SEASONS -> listOf(SEASONS.getValue(first))
                first in WEEKDAYS -> listOf(WEEKDAYS.getValue(first))
                isYear(first) -> listOf(first)
                else -> null
            }
            2 -> {
                val second = rest[1]
                when {
                    first in MONTHS && isYear(second) -> listOf(MONTHS.getValue(first), second)
                    first == "jahr" && isYear(second) -> listOf(second)
                    first in THIS && second in UNITS -> listOf("this", UNITS.getValue(second))
                    first in LAST && second in UNITS -> listOf("last", UNITS.getValue(second))
                    // "vorletzten Monat" is the month two back: "two months ago" snaps to it.
                    first in BEFORE_LAST && second in UNITS -> listOf("two", UNITS.getValue(second) + "s", "ago")
                    first in THIS && second in SEASONS -> listOf("this", SEASONS.getValue(second))
                    first in LAST && second in SEASONS -> listOf("last", SEASONS.getValue(second))
                    first in LAST && second in WEEKDAYS -> listOf("last", WEEKDAYS.getValue(second))
                    else -> null
                }
            }
            3 -> {
                val count = COUNTS[rest[1]] ?: rest[1].toIntOrNull()?.takeIf { it in 1..999 }
                val unit = AGO_UNITS[rest[2]]
                if (first == "vor" && count != null && unit != null) listOf(count.toString(), unit, "ago") else null
            }
            else -> null
        }
    }

    /**
     * "im", "in", "am", "an", then an article ("in der letzten Woche"), or a bare article alone ("den
     * letzten Monat", "des letzten Monats"). ⚠ At most two words, and only at the start; "in diesem
     * Monat" keeps "diesem".
     */
    private fun withoutLeadingPreposition(words: List<String>): List<String> {
        val afterPreposition = if (words.firstOrNull() in PREPOSITIONS) words.drop(1) else words
        return if (afterPreposition.firstOrNull() in ARTICLES) afterPreposition.drop(1) else afterPreposition
    }

    private fun normalise(word: String): String = word.lowercase().trim('.', ',', '?', '!', '"', '“', '”', '„')

    private fun isYear(word: String): Boolean = word.length == 4 && word.all { it.isDigit() } && word.toInt() in 1900..2999

    private val PREPOSITIONS = setOf("im", "in", "am", "an")
    private val ARTICLES = setOf("der", "dem", "den", "des", "die", "das")

    private val DAYS: Map<String, List<String>> = mapOf(
        "heute" to listOf("today"),
        "gestern" to listOf("yesterday"),
        "vorgestern" to listOf("2", "days", "ago"),
        "heuer" to listOf("this", "year"),
        "vorjahr" to listOf("last", "year"),
        "vormonat" to listOf("last", "month"),
        "vorwoche" to listOf("last", "week"),
    )

    /**
     * Time words no span here can hold: read, they would need a calendar this grammar does not have
     * (a weekend, a quarter, a holiday, "recently"). ⚠ Still time words, so they are refused where
     * they stand, never searched for as part of the thing.
     */
    private val UNREADABLE: Set<String> = setOf(
        "wochenende", "wochenendes", "quartal", "quartals", "halbjahr", "halbjahres", "weihnachten", "ostern",
        "silvester", "neulich", "kürzlich", "kuerzlich", "kurzem", "kw", "kalenderwoche", "abend", "abends",
        "morgen", "vormittag", "nachmittag", "nacht",
    )

    private fun inflected(stem: String) = listOf("e", "en", "er", "es", "em").map { stem + it }

    private val THIS: Set<String> = inflected("dies").toSet()
    private val LAST: Set<String> = (inflected("letzt") + inflected("vorig") + inflected("vergangen")).toSet()
    private val BEFORE_LAST: Set<String> = inflected("vorletzt").toSet()

    /** The units "this/last" take: singular, and the genitive a speaker may use ("des letzten Monats"). */
    private val UNITS: Map<String, String> = mapOf(
        "woche" to "week", "monat" to "month", "monats" to "month", "jahr" to "year", "jahres" to "year", "jahrs" to "year",
    )

    /** The units "vor N" takes, in the dative plural ("vor zwei Wochen") and singular ("vor einem Monat"). */
    private val AGO_UNITS: Map<String, String> = mapOf(
        "tag" to "days", "tagen" to "days", "woche" to "weeks", "wochen" to "weeks", "monat" to "months",
        "monaten" to "months", "jahr" to "years", "jahren" to "years",
    )

    private val COUNTS: Map<String, Int> = mapOf(
        "einem" to 1, "einer" to 1, "eins" to 1, "zwei" to 2, "drei" to 3, "vier" to 4, "fünf" to 5, "fuenf" to 5,
        "sechs" to 6, "sieben" to 7, "acht" to 8, "neun" to 9, "zehn" to 10, "elf" to 11, "zwölf" to 12, "zwoelf" to 12,
    )

    private val MONTHS: Map<String, String> = mapOf(
        "januar" to "january", "jänner" to "january", "jaenner" to "january", "februar" to "february",
        "feber" to "february", "märz" to "march", "maerz" to "march", "marz" to "march", "april" to "april",
        "mai" to "may", "juni" to "june", "juli" to "july", "august" to "august", "september" to "september",
        "oktober" to "october", "november" to "november", "dezember" to "december",
        // The abbreviations, as written ("im Okt."); "mai" is already whole.
        "jan" to "january", "feb" to "february", "mär" to "march", "apr" to "april", "jun" to "june",
        "jul" to "july", "aug" to "august", "sep" to "september", "sept" to "september", "okt" to "october",
        "nov" to "november", "dez" to "december",
    )

    private val SEASONS: Map<String, String> = mapOf(
        "frühling" to "spring", "fruehling" to "spring", "frühjahr" to "spring", "fruehjahr" to "spring",
        "sommer" to "summer", "herbst" to "autumn", "winter" to "winter",
    )

    private val WEEKDAYS: Map<String, String> = mapOf(
        "montag" to "monday", "dienstag" to "tuesday", "mittwoch" to "wednesday", "donnerstag" to "thursday",
        "freitag" to "friday", "samstag" to "saturday", "sonnabend" to "saturday", "sonntag" to "sunday",
    )
}
