package org.tenshu.inference.proxy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * [DocumentDates] (`core-chain-aggregates.md` §4.6). ⚠ Synthetic documents only, shaped after real
 * receipts and invoices.
 */
class DocumentDatesTest {

    private fun date(year: Int, month: Int, day: Int) = DocumentDates.day(year, month, day)

    @Test
    fun theEpochDayIsTheCalendarsOwn() {
        assertEquals(10957L, date(2000, 1, 1))
        assertEquals(19723L, date(2024, 1, 1))
        assertEquals(19782L, date(2024, 2, 29))
        assertNull(date(2023, 2, 29))
        assertNull(date(2024, 13, 1))
    }

    @Test
    fun aLabelledDate_winsOverAnyOtherDateInTheTitle() {
        val text = "SHOP GmbH, Tel. 0221 12.03.\nLieferung 01.02.2026\nRechnungsdatum: 05.02.2026\nSumme 12,00 €"
        assertEquals(date(2026, 2, 5), DocumentDates.find(text))
    }

    @Test
    fun aLabelAloneOnItsLine_takesTheDateOnTheNext() {
        assertEquals(date(2026, 3, 14), DocumentDates.find("Invoice\nDate of issue\nMarch 14, 2026\nTotal €12.00"))
    }

    @Test
    fun aDueDateOrAValidity_isNeverTheDocumentsDate() {
        assertEquals(date(2026, 3, 1), DocumentDates.find("INVOICE\n€12.00 due March 30, 2026\nDate: 01.03.2026"))
        assertNull(DocumentDates.find("ANGEBOT\nGültig bis 30.06.2026\nGesamt 100,00 €"))
    }

    @Test
    fun withoutALabel_theFirstDateInTheTitleArea() {
        assertEquals(date(2026, 11, 3), DocumentDates.find("Receipt\nShop Ltd\n2026-11-03 14:31\nTotal €3.20"))
        assertEquals(date(2026, 3, 12), DocumentDates.find("REWE Markt\n12.03.26 14:31 Bon-Nr. 4711\nSUMME EUR 4,48"))
    }

    @Test
    fun aSlashDate_onlyWhenItCannotBeMisread() {
        // 03/04/2026 is March or April depending on the country: no date rather than a guess.
        assertNull(DocumentDates.find("Receipt\n03/04/2026\nTotal €3.20"))
        assertEquals(date(2026, 4, 23), DocumentDates.find("Receipt\n23/04/2026\nTotal €3.20"))
        assertEquals(date(2026, 4, 23), DocumentDates.find("Receipt\n04/23/2026\nTotal $3.20"))
    }

    @Test
    fun monthNames_inEnglishAndGerman() {
        assertEquals(date(2026, 3, 27), DocumentDates.find("Rechnung\nDatum: 27. März 2026"))
        assertEquals(date(2026, 11, 3), DocumentDates.find("Invoice\nIssued Nov 3, 2026"))
        assertEquals(date(2026, 7, 5), DocumentDates.find("Invoice\n5 July 2026"))
    }

    @Test
    fun aNumberThatOnlyLooksLikeADate_isNot() {
        // An amount, a version, a reference number: none is a date.
        assertNull(DocumentDates.find("Total 12.03 €\nVersion 1.2.3\nNr. 2026-0193"))
        // A year outside any plausible document.
        assertNull(DocumentDates.find("Ref 01.01.1066"))
    }

    // ── the review's counter-cases ───────────────────────────────────────────────

    @Test
    fun anIssueLabel_outranksAnOrderOrDeliveryLabelAboveIt_andTheDateAfterTheLabelIsTaken() {
        val text = "Shop\nBestelldatum: 01.02.2026\nDelivery date 03.02.2026\nLieferdatum 03.02.2026 Rechnungsdatum 05.02.2026"
        assertEquals(date(2026, 2, 5), DocumentDates.find(text))
    }

    @Test
    fun aQualifiedLabel_isNotTheDocumentsDate() {
        assertNull(DocumentDates.find("Arztbrief\n" + "\n".repeat(16) + "Date of birth: 14.03.1985\nTravel date 02.04.2026"))
        assertEquals(date(2026, 4, 2), DocumentDates.find("Ticket\nDatum der Lieferung 01.04.2026\nDatum: 02.04.2026"))
    }

    @Test
    fun aLineIsCutWhereItTurnsToAnotherDate_notDropped() {
        assertEquals(date(2026, 2, 5), DocumentDates.find("Firma\nKunde seit 01.01.2010\nRechnungsdatum: 05.02.2026   Zahlbar bis 19.02.2026"))
    }

    @Test
    fun compoundsAndPersonalDates_areNeverTheDocumentsDate() {
        // ⚠ A birth date synced as a document's date would be wrong AND personal.
        assertNull(DocumentDates.find("Befund\nPatient geb. 14.03.1985\nFälligkeitsdatum 01.05.2026\nTermin am 03.05.2026"))
    }

    @Test
    fun theNextLineRule_refusesADueDateToo() {
        assertNull(DocumentDates.find("Invoice\nDate\nDue 30.03.2026"))
    }

    @Test
    fun twoDigitYears_andShortVersionNumbers() {
        assertEquals(date(1999, 1, 1), DocumentDates.find("Beleg\n01.01.99"))
        assertNull(DocumentDates.find("Beleg\nVersion 1.2.34"))
    }

    @Test
    fun aDocumentWithNoDate_hasNone() {
        assertNull(DocumentDates.find("Dear aunt, thank you for the socks."))
    }
}
