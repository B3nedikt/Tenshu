package org.tenshu.inference.proxy

import org.tenshu.inference.AmountMention
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [DocumentLanguages] and the first language added as a pack, French (`core-chain-aggregates.md`
 * §4.7). ⚠ Synthetic documents only, shaped after French invoices and receipts.
 */
class DocumentLanguagesTest {

    private fun amounts(text: String) = AmountRules.find(text).map { Triple(it.minor, it.currency, it.role) }
    private fun date(year: Int, month: Int, day: Int) = DocumentDates.day(year, month, day)

    // ── the word syntax ─────────────────────────────────────────────────────────

    @Test
    fun aWordIsWhole_aStarTakesACompound_aSpaceAnyRun_anApostropheEitherKind() {
        val regex = DocumentLanguages.wordsRegex(listOf("liefer*", "date d'émission", "seit"))
        assertTrue(regex.containsMatchIn("Lieferdatum 03.02."))
        assertTrue(regex.containsMatchIn("Date   d’émission : 05/02/2026"))
        assertTrue(regex.containsMatchIn("Kunde seit 2010"))
        // ⚠ Never inside another word: "Seite" is a page, not "seit".
        assertFalse(regex.containsMatchIn("Seite 1 von 2"))
        assertFalse(regex.containsMatchIn("Auslieferung"))
    }

    @Test
    fun syntaxCharacters_areLiteral() {
        assertTrue(DocumentLanguages.wordsRegex(listOf("geb.")).containsMatchIn("Patient geb. 1985"))
        assertFalse(DocumentLanguages.wordsRegex(listOf("geb.")).containsMatchIn("Patient gebX 1985"))
    }

    @Test
    fun aFoldingLanguage_alsoReadsItsWordsWithoutAccents() {
        assertEquals("echeance", DocumentLanguages.fold("échéance"))
        assertEquals(listOf("reçu", "recu"), DocumentLanguages.spelled(DocumentLanguages.FR, listOf("reçu")))
        // ⚠ German spells its unaccented forms itself.
        assertEquals(listOf("fällig*"), DocumentLanguages.spelled(DocumentLanguages.DE, listOf("fällig*")))
    }

    @Test
    fun everyPackHasTheWordsTheRulesNeed() {
        for (language in DocumentLanguages.ALL) {
            assertTrue(language.invoiceTitles.isNotEmpty(), language.tag)
            assertTrue(language.totalPrefixes.isNotEmpty(), language.tag)
            assertTrue(language.issueDateLabels.isNotEmpty(), language.tag)
            assertTrue(language.notIssueDate.isNotEmpty(), language.tag)
            // Lower case: the total and title rules compare against a lower-cased line.
            assertEquals(language.totalPrefixes, language.totalPrefixes.map { it.lowercase() }, language.tag)
        }
    }

    // ── French amounts ──────────────────────────────────────────────────────────

    @Test
    fun aFrenchInvoice_itsTotalTtc_notItsTotalHtNorItsTva() {
        val text = """
            FACTURE N° F-2026-0042
            Désignation                Qté   P.U. HT     Montant HT
            Entretien chaudière         1    120,00 €    120,00 €
            Total HT                                     120,00 €
            TVA 20 %                                      24,00 €
            Total TTC                                    144,00 €
            Net à payer                                  144,00 €
        """.trimIndent()
        val found = amounts(text)
        assertEquals(listOf(14400L, 14400L), found.filter { it.third == AmountMention.Roles.TOTAL }.map { it.first })
        assertTrue(found.none { it.first == 2400L && it.third == AmountMention.Roles.TOTAL }, "TVA is not a total")
        assertTrue(found.none { it.first == 12000L && it.third == AmountMention.Roles.TOTAL }, "Total HT is before tax")
    }

    @Test
    fun frenchTotalWords_neverMakeAnEnglishPreTaxLineATotal() {
        // ⚠ Filler is shared by every pack: "net" would make "Total net" — before tax — the total.
        assertNull(amounts("Invoice\nTotal net 100,00 €").single().third)
        assertNull(amounts("Invoice\nTotal net amount 100.00 EUR").single().third)
        assertNull(amounts("Invoice\nTotal a 50.00 EUR").single().third)
        assertEquals("total", amounts("Facture\nMontant total TTC 120,00 €").single().third)
    }

    @Test
    fun capitalsWithoutAccents_areReadToo() {
        assertEquals(listOf(Triple(4590L, "EUR", "total")), amounts("NET A PAYER 45,90 EUR"))
    }

    @Test
    fun theLegalFooter_capitalAndRecoveryIndemnity_wasNotPaid() {
        val text = """
            Facture n° 12
            Total TTC 60,00 €
            SAS au capital de 10.000,00 €
            Indemnité forfaitaire pour frais de recouvrement : 40,00 €
        """.trimIndent()
        assertEquals(listOf(Triple(6000L, "EUR", "total")), amounts(text))
    }

    @Test
    fun frenchDocumentKinds_fromTheTitle() {
        assertEquals("installment:total", amounts("FACTURE D'ACOMPTE N° 7\nTotal TTC 1.000,00 €").single().third)
        assertEquals("final:total", amounts("Facture de solde n° 9\nNet à payer 2.500,00 €").single().third)
        assertEquals("quote:total", amounts("DEVIS N° 2026-12\nTotal TTC 980,00 €").single().third)
        assertEquals("order:total", amounts("Bon de commande n° 55\nTotal 19,90 €").single().third)
        // ⚠ An invoice naming the quote it follows is an invoice.
        assertEquals("total", amounts("Facture n° 3\nSuivant devis n° 12\nTotal TTC 80,00 €").single().third)
    }

    @Test
    fun aUnitPriceAfterA_isNotPaid() {
        assertEquals(listOf(1500L), AmountRules.find("3 cafés à 2,50 €   15,00 €").map { it.minor })
    }

    @Test
    fun aSousTotal_isNoTotal() {
        assertNull(amounts("Sous-total 30,00 €").single().third)
    }

    // ── French dates ────────────────────────────────────────────────────────────

    @Test
    fun aFrenchSlashDate_isDayFirstAfterAFrenchLabel() {
        assertEquals(date(2026, 4, 3), DocumentDates.find("Facture n° 12\nDate de facture : 03/04/2026"))
        assertEquals(date(2026, 4, 3), DocumentDates.find("Rechnung\nDatum: 03/04/2026"))
        // ⚠ The English "Date" is shared with the US, and French prints it too: no guess …
        assertNull(DocumentDates.find("Invoice\n" + "\n".repeat(16) + "Date: 03/04/2026"))
        assertNull(DocumentDates.find("Invoice\n03/04/2026"))
        // … unless the document's title is in one day-first language, and only then.
        assertEquals(date(2026, 4, 3), DocumentDates.find("FACTURE N° 12\n" + "\n".repeat(16) + "Date : 03/04/2026"))
        assertEquals(date(2026, 4, 3), DocumentDates.find("Rechnung\n03/04/2026"))
        assertNull(DocumentDates.find("Rechnung\nInvoice\n" + "\n".repeat(16) + "Date: 03/04/2026"))
        // ⚠ A title word another language shares decides nothing: "Ticket" is English too.
        assertNull(DocumentDates.find("Ticket\n03/04/2026"))
        // A day-first label with a month-first date contradicts itself: none — and the "Date" inside
        // "Date de facture" is French too, never an English label to read it month-first.
        assertNull(DocumentDates.find("Facture\n" + "\n".repeat(16) + "Date de facture : 04/23/2026"))
        assertNull(DocumentDates.find("\n".repeat(16) + "Date de facture : 04/23/2026"))
    }

    @Test
    fun anEcheanceOrADeliveryDate_isNeverTheDocumentsDate() {
        assertEquals(
            date(2026, 2, 5),
            DocumentDates.find("Facture n° 12\nDate de livraison : 01/02/2026\nDate d'échéance : 05/03/2026\nDate : 05/02/2026"),
        )
        assertEquals(date(2026, 2, 5), DocumentDates.find("FACTURE\nDate d'émission 05/02/2026   Échéance 05/03/2026"))
        assertNull(DocumentDates.find("Devis\nValable jusqu'au 30/06/2026"))
        // "limite" makes a payment date of a label whose qualifier stands past the window.
        assertEquals(
            date(2026, 3, 1),
            DocumentDates.find("Facture n° 12\nDate limite de paiement : 10/04/2026\nDate : 01/03/2026"),
        )
        assertNull(DocumentDates.find("Facture n° 12\nDate limite de règlement : 10/04/2026"))
        // ⚠ The label alone, its date on the next line: only the qualifier keeps that line unread.
        assertNull(DocumentDates.find("Facture n° 12\n" + "\n".repeat(16) + "Date limite de paiement :\n10/04/2026"))
        // An English delivery date is never the document's either.
        assertNull(DocumentDates.find("Invoice\nDelivery date: 13/04/2026"))
    }

    @Test
    fun frenchMonthNames_includingFirstAndAbbreviations() {
        assertEquals(date(2026, 2, 1), DocumentDates.find("Paris, le 1er février 2026\nFacture n° 3"))
        assertEquals(date(2026, 7, 14), DocumentDates.find("Reçu\n14 juil. 2026"))
        assertEquals(date(2026, 8, 3), DocumentDates.find("RECU\n3 AOUT 2026"))
    }

    @Test
    fun aFrenchOrderDate_isTheThirdTier() {
        // Below the title area, so only the order label can find it — "commande" must not qualify it.
        assertEquals(date(2026, 4, 3), DocumentDates.find("Bon de commande\n" + "\n".repeat(16) + "Date de commande : 03/04/2026"))
    }

    @Test
    fun aCitedLawsDate_isNeverTheDocumentsDate() {
        // Measured: a short attestation's title area reached the sentence citing a law by its date.
        assertNull(DocumentDates.find("ATTESTATION\nJe soussigné\nSanctions prévues par la loi n° 2016-1321 du 7 octobre 2016."))
        assertNull(DocumentDates.find("ATTESTATION\nConformément au décret n° 2019-1 du 2 janvier 2019."))
        assertNull(DocumentDates.find("Bescheinigung\ngemäß § 14 UStG vom 01.01.2020"))
        assertNull(DocumentDates.find("Certificate\nunder the Data Protection Act of 23 May 2018"))
    }

    @Test
    fun aDueDateAfterTheIssueDate_doesNotQualifyItsLabel() {
        // ⚠ The qualifier window stops at the label's own date.
        // Below the title area, so only the label can find it.
        assertEquals(date(2026, 3, 1), DocumentDates.find("Invoice\n" + "\n".repeat(16) + "Invoice date 01.03.2026 Due date 15.03.2026"))
    }
}
