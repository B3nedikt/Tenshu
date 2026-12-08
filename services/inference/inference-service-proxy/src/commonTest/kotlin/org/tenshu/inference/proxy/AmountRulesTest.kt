package org.tenshu.inference.proxy

import org.tenshu.inference.AmountMention
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [AmountRules] (`core-chain-aggregates.md` A3).
 *
 * ⚠⚠ The corpus here is **written for the test**, shaped after real receipts and invoices, not
 * collected from them. It pins the rules; it does not measure them. A3's "measured against real
 * documents" is owed separately (§4.3).
 */
class AmountRulesTest {

    private fun amounts(text: String) = AmountRules.find(text).map { Triple(it.minor, it.currency, it.role) }

    // ── what counts as an amount ────────────────────────────────────────────────

    @Test
    fun bothDecimalConventions_andGrouping_readAsMinorUnits() {
        assertEquals(
            listOf(123456L, 123456L, 1249L, 1249L, 123456L),
            AmountRules.find("1.234,56 €\n€ 1,234.56\n12,49 EUR\nEUR 12.49\n1\u00A0234,56 €").map { it.minor },
        )
    }

    @Test
    fun aNumberWithoutExactlyTwoDecimals_isNotAnAmount() {
        // A quantity, a rate with one decimal, a price per kilo with three, an integer.
        assertEquals(emptyList(), amounts("0,250 kg €\n1,5 €\n3,995 €\n12 €"))
    }

    @Test
    fun datesVersionsAndPhoneNumbers_areNotAmounts() {
        assertEquals(
            emptyList(),
            amounts("Datum 12.03.2024 EUR\nVersion 1.234.56 EUR\nTel. +49 221 12.34.56 EUR\nIBAN DE89 3704 0044 0532 0130 00"),
        )
    }

    @Test
    fun aPercentageOrAQuantityAfterTheNumber_isNotMoney() {
        assertEquals(listOf(Triple(1900L, "EUR", null)), amounts("MwSt 19,00 % von 100,00 €".replace("von 100,00 €", "\n19,00 €")))
        assertEquals(emptyList(), amounts("Apfel 1,25 kg EUR\nRabatt 19,00 % EUR"))
    }

    @Test
    fun aUnitPrice_isNotCountedBesideTheLineTotal() {
        // ⚠ Both would otherwise land, and a sum over "marmalade" would count the jar twice.
        assertEquals(listOf(250L), AmountRules.find("Marmelade 2 x 1,25 €  2,50 €").map { it.minor })
        assertEquals(listOf(375L), AmountRules.find("3 Brötchen à 1,25 €  3,75 €").map { it.minor })
    }

    @Test
    fun aMinusMakesARefundNegative_beforeOrAfter_butNotOneGluedToAWord() {
        assertEquals(listOf(-25L), AmountRules.find("Pfand zurück -0,25 €").map { it.minor })
        assertEquals(listOf(-100L), AmountRules.find("Rabatt EUR 1,00-").map { it.minor })
        assertEquals(listOf(999L), AmountRules.find("Set-9,99 €").map { it.minor })
    }

    @Test
    fun aPlainSpaceGroupsDigitsOnlyOnATotalLine_andElsewhereNothingIsRead() {
        // ⚠ Off a total line `2 199,00` is position 2 at 199.00 or 2 199.00 €: no amount, never a guess —
        // and never the last three digits, which read a French `1 234,56 €` as 234.56.
        assertEquals(emptyList(), AmountRules.find("Pos 2 199,00 €").map { it.minor })
        assertEquals(emptyList(), AmountRules.find("Pompe à chaleur 1 234,56 €").map { it.minor })
        // On a total line of a document in a language that groups by spaces, it is read whole …
        assertEquals(listOf(Triple(123456L, "EUR", "total")), amounts("Facture n° 1\nTotal TTC 1 234,56 €"))
        // … and in any other, a count of 2 at 199.00 is as likely as 2 199.00: no guess.
        assertEquals(emptyList(), amounts("Rechnung\nSumme 2 199,00 €"))
        assertEquals(emptyList(), amounts("Total TTC 1 234,56 €"))
    }

    @Test
    fun aPricePerUnit_andAMagnitude_areNotMoneyPaid() {
        assertEquals(listOf(153L), AmountRules.find("0,512 kg x 2,99 EUR/kg     1,53 €").map { it.minor })
        assertEquals(emptyList(), amounts("Umsatz \$2.50bn\nBudget € 1,50 Mio.\nRaise \$1.20k"))
    }

    @Test
    fun aLineWithSeveralAmounts_keepsItsLast() {
        // An invoice row (unit price, line total) and a tax table row (net, tax, gross).
        assertEquals(listOf(1998L), AmountRules.find("Domain renewal   2   £9.99   £19.98").map { it.minor })
        assertEquals(listOf(1200L), AmountRules.find("Gesamt    10,08    1,92    12,00 €").map { it.minor })
    }

    @Test
    fun aForeignDollar_neverTakesTheDocumentsDollar() {
        assertEquals(listOf(null, "USD"), AmountRules.find("Real R\$ 50,00\nTotal USD 10.00").map { it.currency })
    }

    @Test
    fun aSignThatClosesThePreviousAmount_isNotBorrowedByTheNext() {
        // `12.03.` is a date; without the rule it took the `€` of `5,00 €`.
        assertEquals(listOf(500L), AmountRules.find("Gutschrift 5,00 € 12.03.").map { it.minor })
    }

    @Test
    fun aColumnNumberLabelledAsATimeARateOrACount_isNotAPrice() {
        val text = "Uhrzeit   14.30\nMwSt-Satz   19,00\nMenge   2,00 ST\nSUMME EUR 4,48"
        assertEquals(listOf(448L), AmountRules.find(text).map { it.minor })
    }

    // ── which currency ──────────────────────────────────────────────────────────

    @Test
    fun aBareDollar_isNeverGuessed() {
        assertEquals(listOf(Triple(400L, null, null)), amounts("marmalade jar $4.00"))
    }

    @Test
    fun aBareDollar_takesTheDocumentsDollar_onlyWhenItNamesOne() {
        assertEquals(listOf("USD", "USD"), AmountRules.find("Coffee $4.00\nTotal 4.00 USD").map { it.currency })
        // A document in euros that mentions a dollar price leaves the dollar unknown.
        assertEquals(listOf(null, "EUR"), AmountRules.find("List price $4.00\nTotal 3,70 €").map { it.currency })
    }

    @Test
    fun bareNumbers_takeTheDocumentsOneCurrency_orNoneWhenItNamesSeveral() {
        val receipt = "Marmelade    2,49\nBrot    1,99 A\nSUMME EUR 4,48"
        assertEquals(listOf("EUR", "EUR", "EUR"), AmountRules.find(receipt).map { it.currency })

        val mixed = "Fee    2,49\nUSD 5.00\nEUR 4,48"
        assertEquals(listOf(null, "USD", "EUR"), AmountRules.find(mixed).map { it.currency })
    }

    @Test
    fun aDocumentThatMarksNoMoneyAtAll_yieldsNothing() {
        // ⚠ Bare two-decimal numbers alone are measurements, scores, coordinates.
        assertEquals(emptyList(), amounts("Messwerte    12,34\nNote    1,30"))
    }

    @Test
    fun aBareNumberInProse_isNotAPrice_evenInADocumentAboutMoney() {
        assertEquals(listOf(3990L), AmountRules.find("Beitrag 39,90 €\nVersion 2.10 und Seite 3,50").map { it.minor })
    }

    @Test
    fun aCodeIsAWord() {
        assertEquals(emptyList(), amounts("EUROPALETTE 12,50\nXEUR 3,00"))
    }

    // ── v2: what real invoices taught (`core-chain-aggregates.md` §4.5) ─────────

    @Test
    fun aMinusBeforeTheCurrencySign_isARefund() {
        assertEquals(listOf(-1250L), AmountRules.find("Discounts 1 -€12.50 -€12.50").map { it.minor })
        assertEquals(listOf(-500L), AmountRules.find("Gutschrift -€ 5,00").map { it.minor })
        // ⚠ A dash set off by spaces is a separator: a payment, not a refund.
        assertEquals(listOf(12000L), AmountRules.find("Hotel - €120.00").map { it.minor })
        assertEquals(listOf(5000L to AmountMention.Roles.TOTAL), AmountRules.find("Total - €50.00").map { it.minor to it.role })
    }

    @Test
    fun aWordInsideASentence_isNotATitle_andAnInvoiceOutranksTheOfferItRefersTo() {
        // A supermarket promotion, a payment reference, a sentence mentioning an order confirmation.
        assertEquals(null, AmountRules.find("SUPERMARKT\nAngebot der Woche\nBrot    1,99\nSUMME EUR 1,99").last().role?.let(AmountMention.Roles::kindOf))
        assertEquals(null, AmountRules.find("INVOICE 4711\nPlease quote this number with payment\nTotal €20.00").single().role?.let(AmountMention.Roles::kindOf))
        assertEquals(null, AmountRules.find("Your order confirmation was sent by e-mail\nTotal €20.00").single().role?.let(AmountMention.Roles::kindOf))
        assertEquals(null, AmountRules.find("RECHNUNG Nr. 4711\nAngebot-Nr.: 1003 vom 01.02.\nGesamt-Betrag € 500,00").single().role?.let(AmountMention.Roles::kindOf))
    }

    @Test
    fun aSubtotalNamedTotalSomething_isNotTheTotal() {
        val invoice = "Total goods £100.00\nTotal delivery £4.95\nVAT £20.99\nInvoice total £125.94"
        assertEquals(listOf(null, null, null, null), AmountRules.find(invoice).map { it.role })
    }

    @Test
    fun aPaymentNamingACompanyWithCapitalInItsName_isKept() {
        assertEquals(listOf(4500L, 5000L), AmountRules.find("Capital One payment €45.00\nKapitalversicherung Beitrag 50,00 €").map { it.minor })
    }

    @Test
    fun legalBoilerplateNamesMoneyNobodyPaid() {
        val footer = "Hosting €58.64\nExample SAS — SAS au capital social de €50,000.00\n" +
            "a fixed compensation of €40.00 for recovery costs\nStammkapital: 25.000,00 €\nGeldbuße bis zu 500,00 €"
        assertEquals(listOf(5864L), AmountRules.find(footer).map { it.minor })
    }

    @Test
    fun aZeroIsNeverTheTotal_andMoreTotalWordsAreKnown() {
        val receipt = "Total of all deliveries and services EUR 212,40\nPayment made -212,40 €\nAmount due 0,00 €\nGesamtpreis 18,90 €\nTotal sum €240.00"
        assertEquals(
            // "Total of all deliveries" is a total; a payment line is not; a zero never is.
            listOf(AmountMention.Roles.TOTAL, null, null, AmountMention.Roles.TOTAL, AmountMention.Roles.TOTAL),
            AmountRules.find(receipt).map { it.role },
        )
    }

    @Test
    fun theDocumentsKind_comesFromItsTitle_andMarksEveryAmountInIt() {
        val offer = "A N G E B O T - Nr.: 100234\nDachfenster    12.600,00 €\nGesamt-Betrag € 18.420,00"
        assertEquals(listOf(AmountMention.Roles.QUOTE, "quote:total"), AmountRules.find(offer).map { it.role })

        val final = "SCHLUSSRECHNUNG - Nr.: 100388\nGesamt-Betrag € 18.420,00\n" + "\n".repeat(20) +
            "1.Abschlagsrechnung-Nr. 100311 Netto € -5.882,35"
        // ⚠ The installment it deducts is named in the body, not the title: still a final invoice.
        assertEquals("final:total", AmountRules.find(final).first().role)

        assertEquals("installment:total", AmountRules.find("1. ABSCHLAGSRECHNUNG\nGesamt-Betrag € 7.000,00").single().role)
        assertEquals("order:total", AmountRules.find("Order confirmation 700000123\nTotal EUR 212,40").single().role)
        // An ordinary invoice has no kind, and its total is just a total.
        assertEquals(AmountMention.Roles.TOTAL, AmountRules.find("INVOICE 2024-11\nTotal €64.20").single().role)
    }

    // ── role and position ───────────────────────────────────────────────────────

    @Test
    fun aTaxOrNetLine_orAProductNamedTotal_isNotATotal() {
        val text = "Summe MwSt 1,92 €\nTotal VAT £28.00\nTotal excl. VAT £139.98\nTotal Care Zahnpasta 2,49 €\nTotal due: £167.98"
        assertEquals(listOf(null, null, null, null, AmountMention.Roles.TOTAL), AmountRules.find(text).map { it.role })
    }

    @Test
    fun totalLinesAreMarked_subtotalsAreNot() {
        val text = "Zwischensumme 4,48 €\nSUMME 4,48 €\nSubtotal 4.48 USD\nTotal: 4.48 USD\nGesamtgewicht 2,50 kg €"
        assertEquals(
            listOf(null, AmountMention.Roles.TOTAL, null, AmountMention.Roles.TOTAL),
            AmountRules.find(text).map { it.role },
        )
    }

    @Test
    fun thePositionIsWhereTheNumberStartsInTheText_andTheLineIsTrimmed() {
        val text = "Kopf\n   Marmelade 2,49 €   \n"
        val found = AmountRules.find(text).single()
        assertEquals(text.indexOf("2,49"), found.position)
        assertEquals("Marmelade 2,49 €", found.line)
    }

    // ── the corpus ──────────────────────────────────────────────────────────────

    /** A document, and every amount a reader would say it holds: `minor / currency / total?`. */
    private class Sample(val name: String, val text: String, val expected: List<Triple<Long, String?, Boolean>>)

    private val corpus = listOf(
        Sample(
            "German supermarket receipt",
            """
            REWE Markt GmbH
            Domstr. 20, 50668 Köln
            Tel. 0221 123456
                                     EUR
            MARMELADE ERDBEER         2,49 A
            VOLLKORNBROT              1,99 A
            2 x 1,25
            MILCH 1,5%                2,50 A
            PFAND                    -0,25 A
            --------------------------------
            SUMME                EUR  6,73
            Geg. Karte           EUR  6,73
            MwSt  7% von 6,29 = 0,44
            12.03.2024 14:31  Bon-Nr. 4711
            """.trimIndent(),
            listOf(
                Triple(249L, "EUR", false), Triple(199L, "EUR", false), Triple(250L, "EUR", false),
                Triple(-25L, "EUR", false), Triple(673L, "EUR", true), Triple(673L, "EUR", false),
                // ⚠ Not the tax line's 6,29 and 0,44: prose, not a price column — missed by design.
            ),
        ),
        Sample(
            "English invoice",
            """
            INVOICE #2024-0193            Date: 03/12/2024
            Bill to: Jane Doe, 12 High St, London
            Description                 Qty   Unit price      Amount
            Website hosting (annual)      1     £120.00        £120.00
            Domain renewal                2     £9.99          £19.98
            Subtotal                                         £139.98
            VAT 20%                                           £28.00
            Total due                                        £167.98
            Payment within 14 days to sort code 12-34-56, account 12345678.
            """.trimIndent(),
            // One per row: the row's total, never its unit price beside it.
            listOf(
                Triple(12000L, "GBP", false), Triple(1998L, "GBP", false), Triple(13998L, "GBP", false),
                Triple(2800L, "GBP", false), Triple(16798L, "GBP", true),
            ),
        ),
        Sample(
            "US coffee receipt",
            """
            Blue Bottle Coffee
            Latte 12oz            $5.25
            Croissant             $4.50
            Tax 8.875%            $0.87
            Total                 $10.62
            Visa ****1234         $10.62
            """.trimIndent(),
            // ⚠ No document-level dollar: every currency stays unknown.
            listOf(
                Triple(525L, null, false), Triple(450L, null, false), Triple(87L, null, false),
                Triple(1062L, null, true), Triple(1062L, null, false),
            ),
        ),
        Sample(
            "German contract letter",
            """
            Sehr geehrte Frau Muster,
            Ihr monatlicher Beitrag ab dem 01.04.2024 beträgt 39,90 €.
            Die Vertragslaufzeit beträgt 24 Monate, Kündigungsfrist 3 Monate.
            Mit freundlichen Grüßen, Version 2.10
            """.trimIndent(),
            listOf(Triple(3990L, "EUR", false)),
        ),
        Sample(
            "A text with numbers and no money",
            """
            Trainingsplan Woche 12: 5,25 km in 31,40 min, Puls 142.
            Gewicht 72,30 kg, Schlaf 7,50 h, Koordinaten 50.94, 6.95
            """.trimIndent(),
            emptyList(),
        ),
    )

    @Test
    fun theCorpus_everyAmountFoundIsOneAReaderWouldName() {
        var expectedTotal = 0
        var foundRight = 0
        for (sample in corpus) {
            val found = AmountRules.find(sample.text).map { Triple(it.minor, it.currency, it.role == AmountMention.Roles.TOTAL) }
            // ⚠⚠ Precision is the contract: nothing found that a reader would not name — counted as
            // a multiset, so a false amount equal in value to a true one is still caught.
            val unmatched = sample.expected.toMutableList()
            val wrong = found.filterNot { unmatched.remove(it) }
            assertEquals(emptyList(), wrong, "${sample.name}: amounts a reader would not name")
            expectedTotal += sample.expected.size
            foundRight += sample.expected.size - unmatched.size
        }
        // Recall is reported, not required to be perfect: a missed amount is honest silence.
        assertTrue(foundRight * 10 >= expectedTotal * 9, "recall $foundRight / $expectedTotal fell below 90%")
    }
}
