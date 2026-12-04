package org.tenshu.mia.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.TResult
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TestProxy
import org.tenshu.core.file.system.createFolder
import org.tenshu.core.file.system.uploadFile
import org.tenshu.core.getOrNull
import org.tenshu.core.toTBoolean
import org.tenshu.file.proxy.liveContentIdsAt
import org.tenshu.inference.FileTextMatch
import org.tenshu.inference.InferenceCapability
import org.tenshu.inference.proxy.AmountMentionWriter
import org.tenshu.inference.proxy.ContentSearchComponents
import org.tenshu.inference.proxy.ExtractorStamp
import org.tenshu.inference.proxy.InMemoryTextIndex
import org.tenshu.inference.proxy.LiveDocuments
import org.tenshu.mia.MiaAnswer
import org.tenshu.mia.MiaHit
import org.tenshu.mia.MiaSource
import org.tenshu.mia.askMia
import org.tenshu.preference.DeviceSetting
import org.tenshu.preference.Preference
import org.tenshu.preference.RealmSetting
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A4 — *"how much did I pay for marmalade"*: the utterance reaches `filesContaining`, the documents'
 * `AmountMention`s are read and cited, and the answer is one sum per currency.
 *
 * ⚠ The mentions are written by the real [AmountMentionWriter] over the real [AmountRules] text, as
 * the document pass writes them; only the index is in memory.
 *
 * ⚠⚠ Most cases are about the answer NOT being a bare total: an unknown currency, a document saved
 * twice, no amount, nothing found — each must be said, never folded into a number.
 */
class AskMiaSumPaidTest {

    private val nowMs = 1_700_000_000_000L
    private val extractor = ExtractorStamp("test-plain", 1)
    private val index = InMemoryTextIndex()
    private val components = ContentSearchComponents(index, LiveDocuments { context, paths -> context.liveContentIdsAt(paths) })

    private fun proxy(scope: kotlinx.coroutines.CoroutineScope) = createMiaProxy(scope, contentSearch = components)

    private fun <T> TestProxy.write(preference: Preference<T>, value: T, deviceId: String? = null) {
        executionContext.saveData(
            if (deviceId == null) {
                RealmSetting.create(tContext, preference.id, preference.adapter.toData(value, tContext))
            } else {
                DeviceSetting.create(tContext, deviceId, preference.id, preference.adapter.toData(value, tContext))
            },
        )
    }

    private fun TestProxy.consentToDocumentText() {
        write(InferenceCapability.TEXT_IN_DOCUMENTS.realmConsent, true)
        write(InferenceCapability.TEXT_IN_DOCUMENTS.deviceConsent, true, deviceId = MIA_TEST_DEVICE)
    }

    /** Uploads each document, indexes its text, and writes its mentions as the document pass does. */
    private suspend fun TestProxy.documents(vararg documents: Pair<String, String>) {
        fileService().defaultFileSystem.createFolder("/docs")
        val generation = index.generation()
        val mentions = AmountMentionWriter().session(executionContext)
        documents.forEach { (name, text) ->
            assertTrue(
                fileService().defaultFileSystem.uploadFile("/docs", name, text.encodeToByteArray()) is TResult.Success,
                "seeding /docs/$name should succeed",
            )
            val path = "/docs/$name"
            val contentId = executionContext.liveContentIdsAt(listOf(path))[path] ?: error("no content id for $path")
            index.put(generation, contentId, extractor, text, FileTextMatch.Sources.TEXT_LAYER, truncated = false)
            index.link(generation, path, contentId)
            mentions.replace(contentId, text)
        }
    }

    private suspend fun TestProxy.ask(utterance: String): MiaAnswer =
        miaService().askMia(utterance, nowMs, "UTC").getOrNull() ?: error("askMia failed for \"$utterance\"")

    private fun MiaAnswer.hitList(): List<MiaHit> = hits.toList().filterIsInstance<MiaHit>()

    private fun MiaAnswer.text(): String = explanation.get()

    private val rewe = "REWE Markt\nMarmelade Erdbeer    2,49\nBrot    1,99\nSUMME EUR 4,48"
    private val edeka = "EDEKA\nMarmelade Orange    3,10\nSUMME EUR 3,10"
    private val bakery = "Bäckerei Schmidt\nBrötchen    0,80\nSUMME EUR 0,80"

    @Test
    fun theLinesThatNameIt_areAddedUp_perCurrency_andEachIsCited() = runTest {
        val proxy = proxy(backgroundScope).apply {
            consentToDocumentText()
            documents("rewe.txt" to rewe, "edeka.txt" to edeka, "bakery.txt" to bakery)
        }

        val answer = proxy.ask("how much did I pay for marmelade")

        assertEquals(MiaAnswer.VERDICT_ANSWERED, answer.verdict.get(), answer.text())
        assertTrue("EUR 5.59" in answer.text(), answer.text())
        assertTrue("2 lines in 2 documents" in answer.text(), answer.text())
        // ⚠ Every line added is shown, and only those: not the bread, not the totals.
        assertEquals(
            setOf("rewe.txt" to "Marmelade Erdbeer    2,49", "edeka.txt" to "Marmelade Orange    3,10"),
            answer.hitList().map { it.title.get() to it.subtitle.get() }.toSet(),
        )
    }

    @Test
    fun whenNoLineNamesIt_theDocumentsTotalsAreUsed_andTheAnswerSaysSo() = runTest {
        val proxy = proxy(backgroundScope).apply {
            consentToDocumentText()
            documents("rewe.txt" to rewe, "edeka.txt" to edeka)
        }

        val answer = proxy.ask("wie viel habe ich für edeka ausgegeben")

        assertEquals(MiaAnswer.VERDICT_ANSWERED, answer.verdict.get(), answer.text())
        assertTrue("No line names" in answer.text() && "EUR 3.10" in answer.text(), answer.text())
        assertEquals(listOf("SUMME EUR 3,10"), answer.hitList().map { it.subtitle.get() })
    }

    /** ⚠⚠ B1: a receipt prints its total twice ("Summe", then "Zu zahlen"); it is counted once. */
    @Test
    fun aDocumentsTotalIsCountedOnce_evenWhenItPrintsItTwice() = runTest {
        val proxy = proxy(backgroundScope).apply {
            consentToDocumentText()
            documents("rewe.txt" to "REWE Markt\nBrot    1,99\nMilch    2,49\nSUMME EUR 4,48\nZu zahlen EUR 4,48")
        }

        val answer = proxy.ask("wie viel habe ich für rewe ausgegeben")

        assertTrue("EUR 4.48" in answer.text() && "EUR 8.96" !in answer.text(), answer.text())
        assertEquals(listOf("Zu zahlen EUR 4,48"), answer.hitList().map { it.subtitle.get() })
    }

    /** S1: "tea" is a word, not a piece of "steak". A long word may still end a German compound. */
    @Test
    fun aLineMustNameTheThingAsAWord_butAGermanCompoundEndingInItCounts() = runTest {
        val proxy = proxy(backgroundScope).apply {
            consentToDocumentText()
            documents(
                "dinner.txt" to "Steakhouse\nSteak    24,00\nGreen tea    3,50\nSUMME EUR 27,50",
                "rewe.txt" to "REWE\nErdbeermarmelade    2,49\nSUMME EUR 2,49",
            )
        }

        assertTrue("EUR 3.50" in proxy.ask("how much did I pay for tea").text())
        assertTrue("EUR 2.49" in proxy.ask("how much did I pay for marmelade").text())
    }

    /** S2: a document that mentions it but has no amount line naming it is said, not dropped. */
    @Test
    fun aDocumentWithNoAmountLineNamingIt_isNamed_notSilentlyLeftOut() = runTest {
        val proxy = proxy(backgroundScope).apply {
            consentToDocumentText()
            documents("rewe.txt" to rewe, "note.txt" to "Marmelade kaufen!\nBudget    10,00\nSUMME EUR 10,00")
        }

        val answer = proxy.ask("how much did I pay for marmelade")

        assertTrue("EUR 2.49" in answer.text(), answer.text())
        assertTrue("1 other document mentions it" in answer.text(), answer.text())
    }

    // ── what real invoices taught (`core-chain-aggregates.md` §4.5) ───────────────

    private val offer = "A N G E B O T - Nr.: 100234\nDachfenster Holz    12.600,00 €\nGesamt-Betrag € 18.420,00"
    private val installment = "1. ABSCHLAGSRECHNUNG - Nr.: 100311\nDachfenster Abschlag    7.000,00 €\nGesamt-Betrag € 7.000,00"
    private val final = "SCHLUSSRECHNUNG - Nr.: 100388\nDachfenster Holz    12.600,00 €\nGesamt-Betrag € 18.420,00"

    @Test
    fun anOffer_isLeftOutOfTheSum_andNamed() = runTest {
        val proxy = proxy(backgroundScope).apply {
            consentToDocumentText()
            documents("angebot.txt" to offer, "schluss.txt" to final)
        }

        val answer = proxy.ask("how much did I pay for dachfenster")

        assertTrue("EUR 12600.00" in answer.text(), answer.text())
        assertTrue("EUR 25200.00" !in answer.text(), answer.text())
        assertTrue("Left out: 1 offer or estimate (EUR 12600.00)" in answer.text(), answer.text())
    }

    @Test
    fun onlyOffers_isAnHonestNoMatch_notAPayment() = runTest {
        val proxy = proxy(backgroundScope).apply {
            consentToDocumentText()
            documents("angebot.txt" to offer)
        }

        val answer = proxy.ask("how much did I pay for dachfenster")

        assertEquals(MiaAnswer.VERDICT_NO_MATCH, answer.verdict.get(), answer.text())
        assertTrue("nothing that says it was paid" in answer.text(), answer.text())
    }

    /** ⚠⚠ Measured: a final invoice's total contains its installments; adding both doubled the figure. */
    @Test
    fun installmentsBesideAFinalInvoice_areNamed_notAdded() = runTest {
        val proxy = proxy(backgroundScope).apply {
            consentToDocumentText()
            documents("abschlag.txt" to installment, "schluss.txt" to final)
        }

        val answer = proxy.ask("was hat die dachfenster gekostet")

        assertTrue("EUR 12600.00" in answer.text() && "EUR 19600.00" !in answer.text(), answer.text())
        assertTrue("Left out: 1 installment invoice (EUR 7000.00), which the final invoice's total covers" in answer.text(), answer.text())
    }

    /** S4: an installment of another job does not fit inside this final invoice — added and flagged. */
    @Test
    fun installmentsThatDoNotFitTheFinalInvoice_areAdded_andFlagged() = runTest {
        val proxy = proxy(backgroundScope).apply {
            consentToDocumentText()
            documents(
                "schluss.txt" to "SCHLUSSRECHNUNG - Nr.: 100388\nDachfenster Holz    1.200,00 €\nGesamt-Betrag € 1.200,00",
                "abschlag.txt" to "1. ABSCHLAGSRECHNUNG - Nr.: 100977\nDachfenster Abschlag    7.000,00 €\nGesamt-Betrag € 7.000,00",
            )
        }

        val answer = proxy.ask("how much did I pay for dachfenster")

        assertTrue("EUR 8200.00" in answer.text(), answer.text())
        assertTrue("does not cover them" in answer.text(), answer.text())
    }

    /** S6: twelve monthly invoices of one amount are a subscription, not "one payment". */
    @Test
    fun aRecurringAmount_isNotFlaggedAsOnePayment() = runTest {
        val proxy = proxy(backgroundScope).apply {
            consentToDocumentText()
            documents(*(1..4).map { "m$it.txt" to "INVOICE 300$it\nStreamflix\nTotal €12.99" }.toTypedArray())
        }

        val answer = proxy.ask("how much did I pay for streamflix")

        assertTrue("EUR 51.96" in answer.text(), answer.text())
        assertTrue("may be one payment" !in answer.text(), answer.text())
    }

    @Test
    fun installmentsWithoutAFinalInvoice_areAddedUp() = runTest {
        val proxy = proxy(backgroundScope).apply {
            consentToDocumentText()
            documents("abschlag.txt" to installment)
        }

        assertTrue("EUR 7000.00" in proxy.ask("how much did I pay for dachfenster").text())
    }

    @Test
    fun theSameAmountInTwoDocuments_isFlaggedAsPossiblyOnePayment() = runTest {
        val proxy = proxy(backgroundScope).apply {
            consentToDocumentText()
            documents(
                "invoice.txt" to "INVOICE 5550101\nProline Software\nTotal €64.20",
                "receipt.txt" to "RECEIPT 9000-0001\nProline Software\nTotal €64.20",
            )
        }

        // ⚠ Through the totals: the same-amount flag is about documents, not about line items.
        val answer = proxy.ask("how much did I pay for proline")

        assertTrue("EUR 128.40" in answer.text(), answer.text())
        assertTrue("the same amount (EUR 64.20) in 2 documents" in answer.text(), answer.text())
    }

    @Test
    fun aLinePrintedTwiceInOneDocument_isCountedOnce() = runTest {
        val proxy = proxy(backgroundScope).apply {
            consentToDocumentText()
            documents("ticket.txt" to "Ticket\nEUR 145.60 SKYLINE AIR\nPage 2\nEUR 145.60 SKYLINE AIR")
        }

        val answer = proxy.ask("how much did I pay for skyline")

        assertTrue("EUR 145.60" in answer.text() && "EUR 291.20" !in answer.text(), answer.text())
        assertTrue("An identical line within one document is counted once" in answer.text(), answer.text())
        assertEquals(1, answer.hitList().size)
    }

    @Test
    fun anOrderConfirmationBesideItsReceipt_isFlagged() = runTest {
        val proxy = proxy(backgroundScope).apply {
            consentToDocumentText()
            documents(
                "order.txt" to "Order confirmation 700000123\nShopmart\nTotal EUR 212,40",
                "receipt.txt" to "Sales receipt 700000123\nShopmart\nTotal EUR 212,40",
            )
        }

        val answer = proxy.ask("how much did I pay for shopmart")

        assertTrue("order confirmation" in answer.text(), answer.text())
    }

    // ── over a span of time (§4.6) ────────────────────────────────────────────────

    /** ⚠ `nowMs` is 2023-11-14; "last month" is October 2023, by each document's OWN date. */
    @Test
    fun aSpan_countsTheDocumentsDatedInIt_andNamesTheUndatedOnes() = runTest {
        val proxy = proxy(backgroundScope).apply {
            consentToDocumentText()
            documents(
                "october.txt" to "Café Nord\nDatum: 12.10.2023\nKaffee    3,20\nSUMME EUR 3,20",
                "september.txt" to "Café Nord\nDatum: 12.09.2023\nKaffee    2,90\nSUMME EUR 2,90",
                "undated.txt" to "Café Nord\nKaffee    3,50\nSUMME EUR 3,50",
            )
        }

        val answer = proxy.ask("how much did I spend on kaffee last month")

        assertTrue("EUR 3.20" in answer.text() && "EUR 6.10" !in answer.text(), answer.text())
        assertTrue("1 document that mentions it has no date I could read" in answer.text(), answer.text())
        assertEquals(listOf("october.txt"), answer.hitList().map { it.title.get() })
    }

    @Test
    fun aSpanWithNoDocumentDatedInIt_isAnHonestNoMatch() = runTest {
        val proxy = proxy(backgroundScope).apply {
            consentToDocumentText()
            documents("september.txt" to "Café Nord\nDatum: 12.09.2023\nKaffee    2,90\nSUMME EUR 2,90")
        }

        val answer = proxy.ask("how much did I spend on kaffee last month")

        assertEquals(MiaAnswer.VERDICT_NO_MATCH, answer.verdict.get(), answer.text())
        assertTrue("is dated" in answer.text(), answer.text())
    }

    @Test
    fun anAmountInAnUnknownCurrency_isNamed_neverAddedToAnotherCurrency() = runTest {
        val proxy = proxy(backgroundScope).apply {
            consentToDocumentText()
            documents("rewe.txt" to rewe, "trip.txt" to "Airport shop\nmarmelade jar \$4.00")
        }

        val answer = proxy.ask("how much did I spend on marmelade")

        assertTrue("EUR 2.49" in answer.text(), answer.text())
        assertTrue("Not counted: 1 amount whose currency I couldn't tell (4.00)" in answer.text(), answer.text())
    }

    @Test
    fun aDocumentSavedTwice_isCountedOnce() = runTest {
        val proxy = proxy(backgroundScope).apply {
            consentToDocumentText()
            documents("rewe.txt" to rewe, "rewe (1).txt" to rewe)
        }

        val answer = proxy.ask("how much did I pay for marmelade")

        assertTrue("EUR 2.49" in answer.text(), answer.text())
        assertTrue("counted once" in answer.text(), answer.text())
        assertEquals(1, answer.hitList().size)
    }

    @Test
    fun documentsThatMentionItButHoldNoAmount_areAnHonestNoMatch_neverAZero() = runTest {
        val proxy = proxy(backgroundScope).apply {
            consentToDocumentText()
            documents("recipe.txt" to "Marmelade: Erdbeeren und Zucker kochen.")
        }

        val answer = proxy.ask("how much did I pay for marmelade")

        assertEquals(MiaAnswer.VERDICT_NO_MATCH, answer.verdict.get())
        assertTrue("no amount" in answer.text() && "0" !in answer.text(), answer.text())
    }

    /** ⚠⚠ A mention read that fills its bound may have stopped short: refused, never a low total. */
    @Test
    fun moreAmountsThanOneReadHolds_isRefused_neverAShortTotal() = runTest {
        val manyLines = (1..QueryPlanLowering.MENTIONS_LIMIT).joinToString("\n") { "Marmelade $it    1,00" } + "\nSUMME EUR 9,99"
        val proxy = proxy(backgroundScope).apply {
            consentToDocumentText()
            documents("big.txt" to manyLines)
        }

        val answer = proxy.ask("how much did I pay for marmelade")

        assertEquals(MiaAnswer.VERDICT_UNAVAILABLE, answer.verdict.get(), answer.text())
        assertTrue("more amounts than I can add up" in answer.text(), answer.text())
    }

    @Test
    fun nothingMentionsIt_isAnHonestNoMatch() = runTest {
        val proxy = proxy(backgroundScope).apply {
            consentToDocumentText()
            documents("rewe.txt" to rewe)
        }

        val answer = proxy.ask("how much did I pay for caviar")

        assertEquals(MiaAnswer.VERDICT_NO_MATCH, answer.verdict.get())
        assertTrue("nothing to add up" in answer.text(), answer.text())
    }

    @Test
    fun withDocumentSearchSwitchedOff_theAnswerSaysWhy_notThatNothingWasPaid() = runTest {
        val proxy = proxy(backgroundScope).apply { documents("rewe.txt" to rewe) }

        val answer = proxy.ask("how much did I pay for marmelade")

        assertEquals(MiaAnswer.VERDICT_UNAVAILABLE, answer.verdict.get(), answer.text())
        // ⚠ The switch's own sentence, not the generic one a refused chain would also give.
        assertEquals(
            org.tenshu.mia.proxy.impl.contentSearchUnavailableText(org.tenshu.inference.ContentSearchUnavailable.Reasons.NO_CONSENT),
            answer.text(),
        )
    }

    @Test
    fun revokingDocumentText_refusesByName() = runTest {
        val proxy = proxy(backgroundScope).apply {
            consentToDocumentText()
            documents("rewe.txt" to rewe)
            executionContext.saveData(RealmSetting.create(tContext, MiaSource.DOCUMENT_TEXT.preference.id, false.toTBoolean(tContext)))
        }

        val answer = proxy.ask("how much did I pay for marmelade")

        assertTrue("not allowed" in answer.text(), answer.text())
        assertEquals(0, answer.hitList().size)
    }
}
