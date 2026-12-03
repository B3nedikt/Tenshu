package org.tenshu.mia.plan

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.toInstant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [GermanTimeGrammar] (`core-chain-aggregates.md` §4.8). ⭐ Every span is pinned to its English
 * twin's window, so the two grammars cannot drift apart: the German one only translates.
 */
class GermanTimeGrammarTest {

    private val zone = TimeZone.UTC

    /** Wednesday, 15 July 2026, 12:00 UTC. */
    private val now = LocalDateTime(2026, 7, 15, 12, 0).toInstant(TimeZone.UTC).toEpochMilliseconds()

    private fun german(span: String) = GermanTimeGrammar.resolve(span.split(' '), now, zone)
    private fun english(span: String) = TimeGrammar.resolve(span.split(' '), now, zone)
    private fun day(year: Int, month: Int, day: Int) = LocalDate(year, month, day).atStartOfDayIn(zone).toEpochMilliseconds()

    @Test
    fun everySpanMeansWhatItsEnglishTwinMeans() {
        val twins = listOf(
            "heute" to "today",
            "gestern" to "yesterday",
            "vorgestern" to "2 days ago",
            "diese Woche" to "this week",
            "in dieser Woche" to "this week",
            "letzte Woche" to "last week",
            "in der letzten Woche" to "last week",
            "vorige Woche" to "last week",
            "diesen Monat" to "this month",
            "im letzten Monat" to "last month",
            "vergangenen Monat" to "last month",
            "letztes Jahr" to "last year",
            "im vergangenen Jahr" to "last year",
            "dieses Jahr" to "this year",
            "im März" to "march",
            "März 2025" to "march 2025",
            "im Jänner" to "january",
            "im Mai" to "may",
            "2025" to "2025",
            "im Jahr 2024" to "2024",
            "im Sommer" to "summer",
            "letzten Winter" to "last winter",
            "im Frühjahr" to "spring",
            "am Montag" to "monday",
            "letzten Freitag" to "last friday",
            "vor zwei Wochen" to "two weeks ago",
            "vor 3 Tagen" to "3 days ago",
            "vor einem Monat" to "a month ago",
            "vor einem Jahr" to "a year ago",
            "den letzten Monat" to "last month",
            "des letzten Monats" to "last month",
            "heuer" to "this year",
            "im Vorjahr" to "last year",
            "Vormonat" to "last month",
            "im Okt." to "october",
        )
        for ((de, en) in twins) {
            val expected = english(en)
            assertTrue(expected != null, en)
            assertEquals(expected!!.startMs to expected.endMsExclusive, german(de)?.let { it.startMs to it.endMsExclusive }, "$de ≠ $en")
        }
    }

    @Test
    fun vorletzte_isTwoBack_asAWholeWeekMonthOrYear() {
        assertEquals(day(2026, 5, 1), german("vorletzten Monat")?.startMs)
        assertEquals(day(2026, 6, 1), german("vorletzten Monat")?.endMsExclusive)
        assertEquals(day(2024, 1, 1), german("vorletztes Jahr")?.startMs)
        // The week two back, Monday to Monday.
        assertEquals(day(2026, 6, 29), german("vorletzte Woche")?.startMs)
    }

    @Test
    fun aMonthWithoutAYear_isTheMostRecentThatHasBegun() {
        // Asked in July: March is this year's, December last year's.
        assertEquals(day(2026, 3, 1), german("im März")?.startMs)
        assertEquals(day(2025, 12, 1), german("im Dezember")?.startMs)
    }

    /** ⚠⚠ Strict: a span not read whole is no span — the caller refuses rather than drop words. */
    @Test
    fun anythingNotReadWhole_isNoSpan() {
        for (span in listOf(
            "seit März", "von März bis Mai", "in den letzten zwei Wochen", "letzten Monat Kaffee", "gestern Abend",
            "im", "letzten", "vor Wochen", "Kaffee", "März März", "am 3. März",
            // ⚠ Its first words are a span, the rest is not: still no span.
            "letzten Monat oder Jahr", "im März und April",
        )) {
            assertNull(GermanTimeGrammar.canonical(span.split(' ')), span)
        }
    }

    @Test
    fun aTimeWord_isOneOnlyATimeSpanCanHold() {
        assertTrue(GermanTimeGrammar.isTimeWord("märz"))
        assertTrue(GermanTimeGrammar.isTimeWord("letzten"))
        assertTrue(GermanTimeGrammar.isTimeWord("sommer"))
        // The little words are everywhere and decide nothing.
        for (word in listOf("im", "am", "vor", "ein", "kaffee")) assertFalse(GermanTimeGrammar.isTimeWord(word), word)
        // ⚠ A time word no span here can hold is still one: refused, never searched as a thing.
        assertTrue(GermanTimeGrammar.isTimeWord("wochenende"))
        assertNull(GermanTimeGrammar.canonical(listOf("am", "wochenende")))
    }
}
